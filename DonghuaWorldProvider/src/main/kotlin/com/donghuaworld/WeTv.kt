package com.donghuaworld

import com.lagradost.cloudstream3.app
import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** WeTV Arabic subtitles, fetched directly (no external server). */
object WeTv {
    private val H = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
        "Referer" to "https://wetv.vip/",
        "Origin" to "https://wetv.vip"
    )
    private const val ALPHABET = "ABCEFGHIJKLNOPQRSTVWXYZabcefgijklmnpqrsuvwxz0124679"
    private const val KEY_HEX = "1A1B9AB1383F069E6C988521B1896704"
    private const val IV_HEX = "8229F38FBB1307977D4A4B455162D391"

    private class Track(val srt: String, val duration: Double)

    private val vidsCache = ConcurrentHashMap<String, List<String>>()
    private val trackCache = ConcurrentHashMap<String, Track>()

    // ---------- crypto / helpers ----------
    private fun md5(s: String) = MessageDigest.getInstance("MD5").digest(s.toByteArray())
        .joinToString("") { "%02x".format(it) }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun ckey(vid: String, ts: String, guid: String): String {
        val nonce = (1..11).map { ALPHABET.random() }.joinToString("")
        val rand = md5(nonce + "1234").take(8)
        val json = "{\"vid\":\"$vid\",\"sdkVer\":\"1.0.0\",\"nonce\":\"$nonce\",\"rand\":\"$rand\"," +
            "\"appVer\":\"3.0.0\",\"guid\":\"$guid\",\"platform\":\"4830701\",\"ts\":\"$ts\"," +
            "\"sj\":\"{\\\"cp\\\":\\\"\\\",\\\"csal\\\":[\\\"m5h0zchrh5\\\"]}\"," +
            "\"bj\":\"{\\\"spa\\\":1,\\\"ea\\\":3}\"}"
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(hex(KEY_HEX), "AES"), IvParameterSpec(hex(IV_HEX)))
        return "--01" + c.doFinal(json.toByteArray()).joinToString("") { "%02X".format(it) }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun vttToSrt(vtt: String): String {
        val out = StringBuilder()
        var idx = 1
        val time = Regex("""(\d{2}:\d{2}:\d{2}|\d{2}:\d{2})\.(\d{3})""")
        for (block in vtt.trim().split(Regex("""\r?\n\s*\r?\n"""))) {
            var lines = block.lines().map { it.trimEnd('\r') }.filter { it.isNotBlank() }
            if (lines.isEmpty() || lines[0].startsWith("WEBVTT") || lines[0].startsWith("Kind:") ||
                lines[0].startsWith("Language:") || lines[0].startsWith("NOTE") || lines[0].startsWith("STYLE")) continue
            if (lines[0].matches(Regex("""\d+"""))) lines = lines.drop(1)
            if (lines.isEmpty()) continue
            val parts = time.findAll(lines[0]).toList()
            if (parts.size < 2) continue
            fun fmt(m: MatchResult) = (if (m.groupValues[1].length == 8) m.groupValues[1] else "00:" + m.groupValues[1]) + "," + m.groupValues[2]
            val text = lines.drop(1).joinToString("\n") { it.replace(Regex("<[^>]+>"), "") }.trim()
            if (text.isNotEmpty()) out.append("$idx\n${fmt(parts[0])} --> ${fmt(parts[1])}\n$text\n\n").also { idx++ }
        }
        return out.toString()
    }

    // ---------- WeTV lookups ----------
    private suspend fun episodesPage(cid: String, size: Int, page: Int): JSONObject? = runCatching {
        val j = JSONObject(app.get(
            "https://wetv.vip/api/getVideoInfoListByCid?cid=${enc(cid)}&type=episode&size=$size&page=$page",
            headers = H + mapOf("Referer" to "https://wetv.vip/ar/play/$cid", "x-wetv-locale" to "ar"),
            timeout = 15L
        ).text)
        val rc = j.opt("retCode")
        if (rc != null && rc != JSONObject.NULL && rc.toString() != "0") null else j.optJSONObject("data")
    }.getOrNull()

    private class Cand(val cid: String, val total: Int, val firstTitle: String)

    private val candCache = ConcurrentHashMap<String, List<Cand>>()

    private suspend fun candidates(query: String): List<Cand> {
        val key = query.lowercase()
        candCache[key]?.let { return it }
        val html = runCatching {
            app.get("https://wetv.vip/ar/search?q=${enc(query)}",
                headers = H + mapOf("Referer" to "https://wetv.vip/ar", "x-wetv-locale" to "ar"), timeout = 15L).text
        }.getOrNull() ?: return emptyList()
        val cids = Regex("""/ar/play/([a-z0-9]{10,20})""").findAll(html).map { it.groupValues[1] }.distinct().toList()
        val out = mutableListOf<Cand>()
        for (cid in cids.take(8)) {
            val inner = episodesPage(cid, 50, 1) ?: continue
            val items = inner.optJSONArray("data")
            val n = items?.length() ?: 0
            if (n == 0) continue
            val total = inner.optInt("total").takeIf { it > 0 } ?: n
            out.add(Cand(cid, total, items?.optJSONObject(0)?.optString("title").orEmpty()))
        }
        if (out.isNotEmpty()) candCache[key] = out
        return out
    }

    /** Best WeTV series for this query that actually contains the requested episode. */
    private suspend fun bestCid(query: String, episode: Int, log: StringBuilder): String? {
        val cands = candidates(query)
        if (cands.isEmpty()) return null
        val words = Regex("""[a-zA-Z0-9\u0600-\u06FF]{3,}""").findAll(query).map { it.value.lowercase() }.toList()
        val bad = listOf("thai ver", "dub", "quick browsing", "mini stories", "recap", "cut", "trailer", "teaser", "clip", "special")
        fun score(c: Cand): List<Int> {
            val low = c.firstTitle.lowercase()
            return listOf(
                if (c.total >= episode) 1 else 0,
                words.count { it in low },
                if (bad.any { it in low }) 0 else 1,
                c.total
            )
        }
        val best = cands.maxWithOrNull { a, b ->
            val x = score(a); val y = score(b)
            var r = 0
            for (k in x.indices) { r = x[k].compareTo(y[k]); if (r != 0) break }
            r
        } ?: return null
        log.append(" cands=").append(cands.joinToString(",") { "${it.cid.take(5)}:${it.total}" })
        return best.cid
    }

    private suspend fun vidFor(cid: String, episode: Int): String? {
        val vids = vidsCache[cid] ?: run {
            val epMap = sortedMapOf<Int, String>()
            val ordered = mutableListOf<String>()
            var page = 1
            while (page <= 30) {
                val inner = episodesPage(cid, 50, page) ?: break
                val items = inner.optJSONArray("data") ?: break
                if (items.length() == 0) break
                var added = 0
                for (i in 0 until items.length()) {
                    val o = items.optJSONObject(i) ?: continue
                    val v = o.optString("id").ifBlank { o.optString("vid") }.trim()
                    if (v.isEmpty()) continue
                    val digits = o.optString("episode").ifBlank { o.optString("man_episode") }.filter { c -> c.isDigit() }
                    if (digits.isNotEmpty()) {
                        val n = digits.toInt()
                        if (n > 0 && n !in epMap) { epMap[n] = v; added++ }
                    }
                    if (v !in ordered) { ordered.add(v); if (digits.isEmpty()) added++ }
                }
                if (!inner.optBoolean("hasNext") || added == 0) break
                page++
            }
            val built = if (epMap.isNotEmpty()) (1..epMap.lastKey()).mapNotNull { n -> epMap[n] ?: ordered.getOrNull(n - 1) } else ordered
            built.also { if (it.isNotEmpty()) vidsCache[cid] = it }
        }
        return vids.getOrNull(episode - 1)
    }

    private suspend fun track(vid: String, cid: String, log: StringBuilder): Track? {
        trackCache[vid]?.let { return it }
        val guid = md5("wetv-$vid").take(16)
        val ts = (System.currentTimeMillis() / 1000).toString()
        val params = linkedMapOf(
            "callback" to "cb_wetv", "charge" to "0", "otype" to "json", "defnpayver" to "0", "spau" to "1",
            "spaudio" to "1", "spwm" to "1", "sphls" to "1", "spsrt" to "2", "spcaptiontype" to "1",
            "spgzip" to "1", "cmd" to "2", "clip" to "4", "dtype" to "3", "sphttps" to "1",
            "host" to "wetv.vip", "refer" to "wetv.vip", "ehost" to "https://wetv.vip/ar/play/$cid/$vid",
            "platform" to "4830701", "sdtfrom" to "7001", "appVer" to "3.0.0", "unid" to "", "auth_from" to "",
            "auth_ext" to "", "vid" to vid, "defn" to "shd", "fhdswitch" to "0", "guid" to guid,
            "flowid" to md5("$vid-$ts").take(16), "country_code" to "1336859", "lang_code" to "54",
            "logintoken" to "", "drm" to "32", "encryptVer" to "3.2", "cKey" to ckey(vid, ts, guid),
            "tm" to ts, "cid" to cid
        )
        val query = params.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        val raw = app.get("https://play.wetv.vip/getvinfo?$query", headers = H, timeout = 15L).text.trim()
        val m = Regex("""cb_wetv\((\{.*\})\)\s*;?\s*$""", RegexOption.DOT_MATCHES_ALL).find(raw)
        if (m == null) { log.append(" getvinfo-bad:").append(raw.take(60)); return null }
        val data = JSONObject(m.groupValues[1])
        val em = data.opt("em")
        if (em != null && em != JSONObject.NULL && em.toString() != "0") { log.append(" em=").append(em); return null }
        val fi = data.optJSONObject("sfl")?.optJSONArray("fi")
        if (fi == null) { log.append(" no-sfl"); return null }
        val tracks = (0 until fi.length()).mapNotNull { fi.optJSONObject(it) }.filter { it.optString("url").isNotBlank() }
        val t = tracks.firstOrNull { it.optString("lang").uppercase() == "AR" } ?: tracks.firstOrNull()
        if (t == null) { log.append(" no-track"); return null }
        val m3u8Url = t.getString("url")
        val m3u8 = app.get(m3u8Url, headers = H, timeout = 15L).text
        val vtts = m3u8.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { URI(m3u8Url).resolve(it).toString() }
        if (vtts.isEmpty()) { log.append(" no-vtt"); return null }
        val chunks = mutableListOf<String>()
        for (u in vtts) chunks.add(app.get(u, headers = H, timeout = 20L).text)
        val srt = vttToSrt(chunks.joinToString("\n\n"))
        if (srt.isBlank()) { log.append(" empty-srt"); return null }
        val duration = data.optJSONObject("vl")?.optJSONArray("vi")?.optJSONObject(0)?.optString("td")?.toDoubleOrNull() ?: 0.0
        return Track(srt, duration).also { trackCache[vid] = it }
    }

    // ---------- timing correction (cut opening song) ----------
    private class Cue(val s: Double, val e: Double, val t: String)

    private fun parse(srt: String): List<Cue> {
        val re = Regex("""(\d+):(\d+):(\d+),(\d+) --> (\d+):(\d+):(\d+),(\d+)[^\n]*\n(.*?)(?=\n\s*\n|\z)""", RegexOption.DOT_MATCHES_ALL)
        return re.findAll(srt.replace("\r", "")).map { m ->
            val g = m.groupValues.slice(1..8).map { it.toInt() }
            Cue(g[0] * 3600.0 + g[1] * 60 + g[2] + g[3] / 1000.0, g[4] * 3600.0 + g[5] * 60 + g[6] + g[7] / 1000.0, m.groupValues[9].trim())
        }.toList()
    }

    private fun stamp(t: Double): String {
        val ms = Math.round(maxOf(t, 0.0) * 1000)
        return "%02d:%02d:%02d,%03d".format(ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000)
    }

    private fun sync(srt: String, videoDur: Double, refDur: Double): String? {
        if (videoDur <= 0 || refDur <= 0) return null
        val delta = refDur - videoDur
        val cues = parse(srt)
        if (cues.isEmpty() || Math.abs(delta) < 8 || Math.abs(delta) > 240) return null
        val out: List<Cue>
        if (delta < 0) {
            out = cues.map { Cue(it.s - delta, it.e - delta, it.t) }
        } else {
            val spans = mutableListOf<DoubleArray>()
            for (c in cues) {
                if ("♪" !in c.t || c.s > 420) continue
                if (spans.isNotEmpty() && c.s - spans.last()[1] < 15) spans.last()[1] = c.e else spans.add(doubleArrayOf(c.s, c.e))
            }
            var prev = 0.0
            for (c in cues) {
                if (c.s > 420) break
                if (c.s - prev >= 30) spans.add(doubleArrayOf(prev, c.s))
                prev = maxOf(prev, c.e)
            }
            val ok = spans.filter { Math.abs((it[1] - it[0]) - delta) <= 40 }
            if (ok.isEmpty()) return null
            val start = ok.minByOrNull { Math.abs((it[1] - it[0]) - delta) }!![0]
            out = cues.mapNotNull { c ->
                when {
                    c.s < start -> c
                    c.s >= start + delta - 1 -> Cue(c.s - delta, c.e - delta, c.t)
                    else -> null
                }
            }
        }
        return out.mapIndexed { i, c -> "${i + 1}\n${stamp(c.s)} --> ${stamp(c.e)}\n${c.t}\n" }.joinToString("\n")
    }

    // ---------- public ----------
    @Volatile var diag = ""

    fun debugSub(text: String): Pair<String, String> =
        "WeTV debug" to SubServer.publish("dbg" + text.hashCode(), "1\n00:00:00,000 --> 00:00:10,000\n$text\n")

    /** Returns (label, local url) pairs; empty when WeTV has nothing (see [diag]). */
    suspend fun subtitles(names: List<String>, episode: Int, videoDuration: Int): List<Pair<String, String>> {
        val log = StringBuilder("[wetv-r3] names=" + names.joinToString("|").take(80) + " ep=$episode dur=$videoDuration")
        try {
            var cid: String? = null
            for (n in names) { cid = bestCid(n, episode, log); if (cid != null) { log.append(" via=").append(n.take(30)); break } }
            if (cid == null) { log.append(" NO-CID"); diag = log.toString(); return emptyList() }
            log.append(" cid=").append(cid)
            val vid = vidFor(cid, episode)
            if (vid == null) { log.append(" NO-VID"); diag = log.toString(); return emptyList() }
            log.append(" vid=").append(vid)
            val tr = track(vid, cid, log)
            if (tr == null) { log.append(" NO-TRACK"); diag = log.toString(); return emptyList() }
            val list = mutableListOf<Pair<String, String>>()
            sync(tr.srt, videoDuration.toDouble(), tr.duration)?.let {
                list.add("Arabic (WeTV sync)" to SubServer.publish(md5("$vid-sync-$videoDuration"), it))
            }
            list.add("Arabic (WeTV)" to SubServer.publish(md5("$vid-orig"), tr.srt))
            log.append(" OK wetvdur=${tr.duration}")
            diag = log.toString()
            return list
        } catch (e: Exception) {
            diag = log.append(" ERR ").append(e.toString().take(100)).toString()
            return emptyList()
        }
    }
}

/** Tiny localhost HTTP server so the player can load a subtitle that only exists in memory. */
object SubServer {
    private val store = ConcurrentHashMap<String, String>()
    @Volatile private var port = 0

    @Synchronized
    fun publish(key: String, text: String): String {
        if (port == 0) start()
        store[key] = text
        return "http://127.0.0.1:$port/$key.srt"
    }

    private fun start() {
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        port = ss.localPort
        Thread {
            while (true) {
                val s = try { ss.accept() } catch (e: Exception) { break }
                Thread { handle(s) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun handle(s: Socket) {
        s.use {
            val r = it.getInputStream().bufferedReader()
            val first = r.readLine() ?: return
            while (true) { val l = r.readLine(); if (l.isNullOrEmpty()) break }
            val key = first.split(" ").getOrNull(1)?.removePrefix("/")?.substringBefore("?")?.removeSuffix(".srt")
            val body = key?.let { k -> store[k] }?.toByteArray(Charsets.UTF_8)
            val out = it.getOutputStream()
            if (body == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            } else {
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/x-subrip; charset=utf-8\r\n" +
                    "Access-Control-Allow-Origin: *\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
                out.write(body)
            }
            out.flush()
        }
    }
}

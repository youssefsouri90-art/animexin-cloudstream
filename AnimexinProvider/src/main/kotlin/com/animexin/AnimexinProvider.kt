package com.animexin

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

class AnimexinProvider : MainAPI() {
    override var mainUrl = "https://animexin.dev"
    override var name = "Animexin"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val tmdbKey = "4d15cca3b68f75e9a08080dbe6a0568b"
    private val ua = mapOf("User-Agent" to
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
    private val uaDm = mapOf("User-Agent" to
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36")

    private var videoDuration = 0
    private val imgHeaders get() = ua + ("Referer" to "$mainUrl/")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    override val mainPage = mainPageOf(
        "order=update" to "Latest Release",
        "order=popular" to "Popular",
        "status=completed&order=update" to "Completed"
    )

    private fun imgOf(a: org.jsoup.nodes.Element): String? {
        val img = a.selectFirst("img") ?: return null
        val c = listOf("data-src", "data-lazy-src", "data-original", "src").map { img.attr(it) } +
            listOf(img.attr("srcset"), img.attr("data-srcset")).map { it.trim().substringBefore(" ") }
        return c.firstOrNull { it.startsWith("http") }
    }

    private fun cards(doc: org.jsoup.nodes.Document): List<SearchResponse> =
        doc.select(".listupd .bsx > a").mapNotNull { a ->
            val url = a.attr("href")
            val title = a.attr("title")
            if (title.isBlank() || "-episode-" in url) return@mapNotNull null
            newAnimeSearchResponse(title, url, TvType.Anime) {
                posterUrl = imgOf(a)
                posterHeaders = imgHeaders
            }
        }.distinctBy { it.url }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val list = cards(app.get("$mainUrl/anime/?${request.data}&page=$page", headers = ua).document)
        return newHomePageResponse(request.name, list, hasNext = list.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> =
        cards(app.get("$mainUrl/?s=${enc(query)}", headers = ua).document)

    override suspend fun load(url: String): LoadResponse {
        val res = app.get(url, headers = ua)
        val doc = res.document
        val title = doc.selectFirst("h1")?.text()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content") ?: name
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
        val plot = doc.selectFirst("meta[property=og:description]")?.attr("content")
        val season = Regex("(?i)season\\s*(\\d+)").find(title)?.groupValues?.get(1)?.toInt() ?: 1
        val clean = title.replace(Regex("(?i)\\s*(season\\s*\\d+|\\[.*?]|\\(.*?\\)|subtitles?.*$)"), "").trim()

        val epRegex = Regex("""-episode-(\d+)""")
        var links = doc.select(".eplister a[href*=-episode-]").map { it.attr("href") }
        if (links.isEmpty() && "/anime/" in url)
            links = doc.select("a[href*=-episode-]").map { it.attr("href") }
        val episodes = links.asSequence()
            .mapNotNull { link -> epRegex.find(link)?.let { link to it.groupValues[1].toInt() } }
            .distinctBy { it.second }
            .sortedBy { it.second }
            .map { (link, num) ->
                newEpisode("$link#s=$season&e=$num&t=${enc(clean)}") {
                    this.episode = num
                    this.name = "Episode $num"
                }
            }.toList()

        return if (episodes.isEmpty()) {
            newMovieLoadResponse(title, url, TvType.AnimeMovie, url) {
                posterUrl = poster
                posterHeaders = imgHeaders
                this.plot = plot
            }
        } else {
            newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
                posterUrl = poster
                posterHeaders = imgHeaders
                this.plot = plot
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = data.substringBefore("#")
        videoDuration = 0

        val html = app.get(pageUrl, headers = ua).text
        val iframe = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        fun src(s: String) = iframe.find(s)?.groupValues?.get(1)
            ?.replace("&amp;", "&")?.let { if (it.startsWith("//")) "https:$it" else it }

        var servers = Regex("""<option[^>]*value="([^"]{20,})"[^>]*>([^<]*)</option>""")
            .findAll(html).mapNotNull { m ->
                val decoded = runCatching { base64Decode(m.groupValues[1].trim()) }.getOrNull()
                decoded?.let { src(it) }?.let { m.groupValues[2].trim() to it }
            }.toList()
        if (servers.isEmpty()) servers = listOfNotNull(src(html)?.let { "Default" to it })

        var found = false
        val emit: (ExtractorLink) -> Unit = { found = true; callback(it) }

        // Servers are recognised by URL, so renamed labels keep working.
        suspend fun run(list: List<Pair<String, String>>) {
            list.distinctBy { it.second }.forEach { (_, url) ->
                val u = url.lowercase()
                runCatching {
                    when {
                        "dailymotion" in u -> dailymotion(url, pageUrl, emit)
                        "rumble.com" in u -> rumble(url, pageUrl, emit)
                        "gdriveplayer" in u -> gdrive(url, pageUrl, emit)
                        Regex("dood|d000d|ds2play|dsvplay|d0o0d|do7go|vide0\\.net")
                            .containsMatchIn(u) -> dood(url, pageUrl, emit)
                    }
                }
            }
        }

        val (allSub, others) = servers.partition {
            Regex("(?i)all[\\s-]*sub").containsMatchIn(it.first)
        }
        run(allSub)
        if (!found) run(others)
        // after the links, so the video duration is known
        if ("#" in data) loadSubs(data.substringAfter("#"), subtitleCallback)
        return found
    }

    // WeTV subtitles are fetched directly (see WeTv.kt); failures never affect playback.
    private suspend fun loadSubs(fragment: String, cb: (SubtitleFile) -> Unit) {
        runCatching {
            val p = fragment.split("&").associate { it.substringBefore("=") to it.substringAfter("=") }
            val title = URLDecoder.decode(p["t"] ?: return, "UTF-8")
            val ep = p["e"]?.toIntOrNull() ?: return
            val queries = listOf(title, title.substringBefore(":"),
                title.replace(Regex("(?i)\\b(the|season \\d+)\\b"), ""))
                .map { it.trim() }.filter { it.length > 2 }.distinct()
            val names = mutableListOf<String>()
            for (q in queries) {
                runCatching {
                    val arr = JSONObject(app.get(
                        "https://api.themoviedb.org/3/search/tv?api_key=$tmdbKey&query=${enc(q)}").text)
                        .getJSONArray("results")
                    val pick = (0 until arr.length()).firstOrNull {
                        arr.getJSONObject(it).optString("original_language") == "zh"
                    } ?: if (arr.length() > 0) 0 else -1
                    if (pick >= 0) names.add(arr.getJSONObject(pick).getString("name"))
                }
            }
            names.addAll(queries)
            val found = WeTv.subtitles(names.distinct(), ep, videoDuration)
            found.forEach { (label, url) -> cb(newSubtitleFile(label, url)) }
            if (found.isEmpty()) WeTv.debugSub(WeTv.diag).let { cb(newSubtitleFile(it.first, it.second)) }
        }.onFailure { e ->
            WeTv.debugSub("loadSubs ERR " + e.toString().take(120)).let { cb(newSubtitleFile(it.first, it.second)) }
        }
    }

    private suspend fun direct(
        label: String, url: String, height: Int, hdrs: Map<String, String>,
        cb: (ExtractorLink) -> Unit
    ) {
        cb(newExtractorLink(name, label, url, ExtractorLinkType.VIDEO) {
            quality = if (height > 0) height else Qualities.Unknown.value
            headers = hdrs
            referer = hdrs["Referer"] ?: ""
        })
    }

    private suspend fun hls(label: String, url: String, hdrs: Map<String, String>, cb: (ExtractorLink) -> Unit) {
        cb(newExtractorLink(name, "$label Auto", url, ExtractorLinkType.M3U8) {
            quality = Qualities.Unknown.value
            headers = hdrs
            referer = hdrs["Referer"] ?: ""
        })
    }

    private suspend fun dailymotion(url: String, pageUrl: String, cb: (ExtractorLink) -> Unit) {
        val id = Regex("[?&]video=([^&]+)|/video/([^?_/]+)").find(url)
            ?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() } ?: return
        val player = Regex("/player/(\\w+)\\.html").find(url)?.groupValues?.get(1)
        fun hex() = (1..32).map { "0123456789ABCDEF".random() }.joinToString("")
        val v1 = hex()
        val ts = (10000..99999).random()
        val h = uaDm + mapOf("Referer" to pageUrl, "Origin" to mainUrl, "Cookie" to "v1st=$v1; ts=$ts")
        val plain = "https://www.dailymotion.com/player/metadata/video/$id"
        val full = "$plain?embedder=${enc(pageUrl)}&geo=1" +
            (player?.let { "&player-id=$it" } ?: "") +
            "&locale=en-US&dmV1st=$v1&dmTs=$ts&is_native_app=0"

        for (api in listOf(full, "$plain?embedder=${enc(pageUrl)}", plain)) {
            val res = runCatching { app.get(api, headers = h) }.getOrNull() ?: continue
            val meta = runCatching { JSONObject(res.text) }.getOrNull() ?: continue
            val q = meta.optJSONObject("qualities") ?: continue
            if (videoDuration == 0) videoDuration = meta.optInt("duration")
            var any = false
            q.keys().forEach { key ->
                val arr = q.getJSONArray(key)
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val link = item.optString("url")
                    if (link.isBlank()) continue
                    if (item.optString("type") == "application/x-mpegURL") {
                        hls("Dailymotion HD", link, uaDm, cb)
                        hls("Dailymotion", link, ua, cb)
                        any = true
                    } else if (key.toIntOrNull() != null) {
                        direct("Dailymotion", link, key.toInt(), ua, cb)
                        any = true
                    }
                }
            }
            if (any) return
        }
    }

    private suspend fun rumble(url: String, pageUrl: String, cb: (ExtractorLink) -> Unit) {
        val id = Regex("/embed/([^/?]+)").find(url)?.groupValues?.get(1) ?: return
        val j = JSONObject(app.get("https://rumble.com/embedJS/u3/?request=video&ver=2&v=$id",
            headers = ua + ("Referer" to pageUrl)).text)
        val h = ua + ("Referer" to "https://rumble.com/")
        if (videoDuration == 0) videoDuration = j.optInt("duration")
        val seen = mutableSetOf<String>()
        for (root in listOfNotNull(j.optJSONObject("ua"), j.optJSONObject("u"))) {
            for (fmt in listOf("mp4", "webm")) {
                val group = root.optJSONObject(fmt) ?: continue
                for (key in group.keys().asSequence().toList()) {
                    val item = group.optJSONObject(key) ?: continue
                    val link = item.optString("url")
                    val height = item.optJSONObject("meta")?.optInt("h")?.takeIf { it > 0 }
                        ?: key.toIntOrNull() ?: continue
                    if (link.isNotBlank() && seen.add(link)) direct("Rumble", link, height, h, cb)
                }
            }
            val m3u8 = root.optJSONObject("hls")?.optJSONObject("auto")?.optString("url")
            if (!m3u8.isNullOrBlank() && seen.add(m3u8)) hls("Rumble", m3u8, h, cb)
        }
    }

    // gdriveplayer hides its player script behind a simple XOR; decode it and read the HLS path.
    private suspend fun gdrive(url: String, pageUrl: String, cb: (ExtractorLink) -> Unit) {
        val origin = Regex("https?://[^/]+").find(url)?.value ?: return
        val html = app.get(url, headers = ua + ("Referer" to pageUrl)).text
        val m = Regex("""var k="([^"]+)",b=atob\("([^"]+)"\)""").find(html) ?: return
        val key = m.groupValues[1]
        val raw = android.util.Base64.decode(m.groupValues[2], android.util.Base64.DEFAULT)
        val js = String(ByteArray(raw.size) { (raw[it].toInt() xor key[it % key.length].code).toByte() }, Charsets.UTF_8)
        val path = Regex("HLS=\"([^\"]+)\"").find(js)?.groupValues?.get(1)?.replace("\\/", "/") ?: return
        hls("GDrive", "$origin/$path", ua + ("Referer" to "$origin/"), cb)
    }

    private suspend fun dood(url: String, pageUrl: String, cb: (ExtractorLink) -> Unit) {
        val res = app.get(url.replace("/d/", "/e/"), headers = ua + ("Referer" to pageUrl))
        val origin = Regex("https?://[^/]+").find(res.url)?.value ?: return
        val path = Regex("""/pass_md5/[^'"\s]+""").find(res.text)?.value ?: return
        val base = app.get(origin + path, headers = ua + ("Referer" to res.url)).text.trim()
        if (!base.startsWith("http")) return
        val chars = ('A'..'Z') + ('a'..'z') + ('0'..'9')
        val rand = (1..10).map { chars.random() }.joinToString("")
        val link = "$base$rand?token=${path.substringAfterLast("/")}&expiry=${System.currentTimeMillis()}"
        direct("Dood", link, 0, ua + ("Referer" to "$origin/"), cb)
    }
}

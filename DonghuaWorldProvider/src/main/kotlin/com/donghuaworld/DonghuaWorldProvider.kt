package com.donghuaworld

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder

class DonghuaWorldProvider : MainAPI() {
    override var mainUrl = "https://donghuaworld.com"
    override var name = "DonghuaWorld"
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

        val epRegex = Regex("""-episode-(\d+)(?:-(\d+))?(?:-4k)?-multi""")
        var links = doc.select(".eplister a[href*=-episode-]").map { it.attr("href") }
        if (links.isEmpty() && "/anime/" in url)
            links = doc.select("a[href*=-episode-]").map { it.attr("href") }
        val parsed = links.distinct().mapNotNull { l ->
            epRegex.find(l)?.let { Triple(l, it.groupValues[1].toInt(), it.groupValues[2].toIntOrNull()) }
        }
        val episodes = parsed.filter { it.third == null }.map { it.second }.distinct().sorted().map { num ->
            // 4K pages first, then plain pages, then batch posts covering the episode
            val pages = (parsed.filter { it.third == null && it.second == num }
                .map { it.first }.sortedBy { if ("-4k-" in it) 0 else 1 } +
                parsed.filter { it.third != null && num in it.second..it.third!! }.map { it.first }).distinct()
            newEpisode("${pages.first()}#s=$season&e=$num&t=${enc(clean)}&alt=${enc(pages.drop(1).joinToString(","))}") {
                this.episode = num
                this.name = "Episode $num"
            }
        }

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
        val frag = if ("#" in data) data.substringAfter("#") else ""
        val alt = Regex("alt=([^&]*)").find(frag)?.groupValues?.get(1)
            ?.let { URLDecoder.decode(it, "UTF-8") }?.split(",")?.filter { it.isNotBlank() }.orEmpty()
        videoDuration = 0

        var found = false
        val emit: (ExtractorLink) -> Unit = { found = true; callback(it) }

        for (pageUrl in listOf(data.substringBefore("#")) + alt) {
            val embeds = runCatching { extractEmbeds(app.get(pageUrl, headers = ua).text) }.getOrDefault(emptyList())
            for (e in embeds) {
                val u = e.lowercase()
                runCatching {
                    when {
                        "dailymotion" in u -> dailymotion(e, pageUrl, emit)
                        "rumble.com" in u -> rumble(e, pageUrl, emit)
                        else -> generic(e, pageUrl, emit)
                    }
                }
            }
            if (found) break
        }
        // after the links, so the video duration is known
        if ("#" in data) loadSubs(frag, subtitleCallback)
        return found
    }

    private fun extractEmbeds(html: String): List<String> {
        val out = linkedSetOf<String>()
        fun add(raw: String) {
            val u = raw.replace("&amp;", "&").replace("\\/", "/").let { if (it.startsWith("//")) "https:$it" else it }
            if (!u.startsWith("http")) return
            if (Regex("(?i)histats|google|facebook|twitter|t\\.me|whatsapp|gravatar|wp-content|wp-json|disqus").containsMatchIn(u)) return
            out.add(u)
        }
        listOf(
            """https?://geo\.dailymotion\.com/player/\w+\.html\?video=\w+""",
            """https?://(?:www\.)?dailymotion\.com/(?:embed/)?video/\w+""",
            """https?://rumble\.com/embed/\w+/?"""
        ).forEach { p -> Regex(p).findAll(html).forEach { add(it.value) } }
        Regex("""<iframe[^>]+(?:src|data-src|data-lazy-src)=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(html).forEach { add(it.groupValues[1]) }
        Regex("""(?:value|data-[\w-]+)=["']([A-Za-z0-9+/=]{24,})["']""").findAll(html).forEach { m ->
            val d = runCatching { base64Decode(m.groupValues[1]) }.getOrNull() ?: return@forEach
            val f = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(d)
            if (f != null) add(f.groupValues[1]) else if (d.trim().startsWith("http")) add(d.trim())
        }
        return out.toList()
    }

    // Best effort for the site's own player: look for HLS / direct files in the page.
    private suspend fun generic(url: String, pageUrl: String, cb: (ExtractorLink) -> Unit) {
        val origin = Regex("https?://[^/]+").find(url)?.value ?: return
        val html = app.get(url, headers = ua + ("Referer" to pageUrl)).text
            .replace("\\/", "/").replace("&amp;", "&")
        val h = ua + mapOf("Referer" to url, "Origin" to origin)
        val seen = mutableSetOf<String>()
        Regex("""https?://[^"'\s<>\\]+?\.m3u8[^"'\s<>\\]*""").findAll(html).take(3).forEach {
            if (seen.add(it.value)) hls(origin.substringAfter("//"), it.value, h, cb)
        }
        Regex("""https?://[^"'\s<>\\]+?\.(?:mp4|webm)(?:\?[^"'\s<>\\]*)?""").findAll(html).forEach {
            if (seen.add(it.value)) direct(origin.substringAfter("//"), it.value, 0, h, cb)
        }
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
}

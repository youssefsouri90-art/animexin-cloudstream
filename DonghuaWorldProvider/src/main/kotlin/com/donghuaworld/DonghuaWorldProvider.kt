package com.donghuaworld

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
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
    private val subsApi = "http://127.0.0.1:8787"
    private val ua = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36",
        "Accept" to "application/json, text/plain, */*",
        "Referer" to "$mainUrl/"
    )
    private val uaDm = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    )

    private var videoDuration = 0
    private val imgHeaders get() = ua + ("Referer" to "$mainUrl/")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    override val mainPage = mainPageOf(
        "views" to "Popular",
        "rating" to "Top Rated",
        "latest" to "Latest Release"
    )

    private fun absMedia(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return when {
            raw.startsWith("http") -> raw
            raw.startsWith("/") -> "$mainUrl$raw"
            else -> "$mainUrl/$raw"
        }
    }

    private fun parseSeriesArray(raw: String): List<SearchResponse> {
        val trimmed = raw.trimStart()
        val arr: JSONArray = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> {
                val root = JSONObject(trimmed)
                listOf("data", "results", "series", "items")
                    .mapNotNull { root.optJSONArray(it) }
                    .firstOrNull() ?: JSONArray()
            }
            else -> JSONArray()
        }
        val out = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val slug = obj.optString("slug").ifBlank { obj.optString("id") }
            val title = obj.optString("title").ifBlank { obj.optString("name") }
            if (title.isBlank() || slug.isBlank()) continue
            val poster = absMedia(
                obj.optString("poster_url").ifBlank {
                    obj.optString("cover_url").ifBlank {
                        obj.optString("poster").ifBlank { obj.optString("thumbnail") }
                    }
                }
            )
            val tvType = if (obj.optString("series_type").contains("Movie", ignoreCase = true)) {
                TvType.AnimeMovie
            } else {
                TvType.Anime
            }
            out.add(
                newAnimeSearchResponse(title, "$mainUrl/api/series/${enc(slug)}", tvType) {
                    posterUrl = poster
                    posterHeaders = imgHeaders
                }
            )
        }
        return out.distinctBy { it.url }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$mainUrl/api/series/popular?tab=${enc(request.data)}&limit=20&page=$page"
        val list = parseSeriesArray(app.get(url, headers = ua).text)
        return newHomePageResponse(request.name, list, hasNext = list.size >= 20)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val body = app.get("$mainUrl/api/search?q=${enc(query)}", headers = ua).text
        return parseSeriesArray(body)
    }

    override suspend fun load(url: String): LoadResponse {
        val apiUrl = if ("/api/series/" in url) url else {
            val slug = url.trimEnd('/').substringAfterLast('/')
            "$mainUrl/api/series/${enc(slug)}"
        }
        val raw = app.get(apiUrl, headers = ua).text
        val trimmed = raw.trimStart()
        val root = if (trimmed.startsWith("[")) JSONArray(trimmed).optJSONObject(0) ?: JSONObject() else JSONObject(trimmed)
        val data = root.optJSONObject("data") ?: root.optJSONObject("series") ?: root

        val seriesId = data.optInt("id", 0)
        val slug = data.optString("slug").ifBlank { apiUrl.trimEnd('/').substringAfterLast('/') }
        val title = data.optString("title").ifBlank { data.optString("name").ifBlank { name } }
        val poster = absMedia(data.optString("poster_url").ifBlank { data.optString("cover_url") })
        val plot = data.optString("synopsis").ifBlank { null }
        val season = Regex("(?i)season\\s*(\\d+)").find(data.optString("season").ifBlank { title })
            ?.groupValues?.get(1)?.toInt() ?: 1
        val clean = title.replace(Regex("(?i)\\s*(season\\s*\\d+|\\[.*?]|\\(.*?\\)|subtitles?.*$)"), "").trim()

        val epEndpoint = if (seriesId > 0) {
            "$mainUrl/api/series/$seriesId/episodes?sort=asc&rangeStart=1&rangeEnd=500"
        } else {
            "$mainUrl/api/series/${enc(slug)}/episodes"
        }
        val epRaw = runCatching { app.get(epEndpoint, headers = ua).text }.getOrDefault("")
        val epArr = runCatching {
            val t = epRaw.trimStart()
            when {
                t.startsWith("[") -> JSONArray(t)
                t.startsWith("{") -> JSONObject(t).optJSONArray("episodes") ?: JSONArray()
                else -> JSONArray()
            }
        }.getOrDefault(JSONArray())

        val grouped = linkedMapOf<Int, MutableList<JSONObject>>()
        for (i in 0 until epArr.length()) {
            val epObj = epArr.optJSONObject(i) ?: continue
            val epNum = epObj.optInt("episode_number", i + 1)
            grouped.getOrPut(epNum) { mutableListOf() }.add(epObj)
        }

        val episodes = grouped.entries.sortedBy { it.key }.map { (epNum, list) ->
            val sorted = list.sortedBy { obj ->
                val t = obj.optString("title") + " " + obj.optString("slug")
                if (t.contains("4K", ignoreCase = true)) 0 else 1
            }
            val primary = sorted.first()
            val epId = primary.optString("id")
            val epSlug = primary.optString("slug")
            val payload = "$mainUrl/api/series/$seriesId/episode/$epNum#epId=${enc(epId)}&epSlug=${enc(epSlug)}&s=$season&e=$epNum&t=${enc(clean)}"
            newEpisode(payload) {
                this.episode = epNum
                this.name = primary.optString("title").ifBlank { "Episode $epNum" }
            }
        }

        return if (episodes.isEmpty()) {
            newMovieLoadResponse(title, url, TvType.AnimeMovie, apiUrl) {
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
        val params = if (frag.isNotBlank()) {
            frag.split("&").associate {
                val k = it.substringBefore("=")
                val v = URLDecoder.decode(it.substringAfter("=", ""), "UTF-8")
                k to v
            }
        } else emptyMap()
        videoDuration = 0
        if (frag.isNotBlank()) runCatching { loadSubs(frag, subtitleCallback) }

        var found = false
        val emit: (ExtractorLink) -> Unit = { found = true; callback(it) }

        val desktopUa = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        val desktopHeaders = ua + ("User-Agent" to desktopUa) + ("Referer" to "$mainUrl/") + ("Origin" to mainUrl)
        val relayHeaders = mapOf(
            "User-Agent" to desktopUa,
            "Referer" to "https://playi.donghuaworld.com/",
            "Origin" to "https://playi.donghuaworld.com"
        )
        val streamHeaders = mapOf(
            "User-Agent" to desktopUa,
            "Referer" to "https://playi.donghuaworld.com/"
        )

        fun collectHlsUrls(node: Any?, out: MutableSet<String>) {
            when (node) {
                is org.json.JSONObject -> {
                    node.optString("url").takeIf { it.isNotBlank() }?.let { out.add(it) }
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        collectHlsUrls(node.opt(keys.next()), out)
                    }
                }
                is org.json.JSONArray -> {
                    for (i in 0 until node.length()) {
                        collectHlsUrls(node.opt(i), out)
                    }
                }
            }
        }

        val epApiUrl = data.substringBefore("#")
        val raw = runCatching { app.get(epApiUrl, headers = desktopHeaders).text }.getOrDefault("")
        val servers = extractServers(raw)

        val ordered = servers.sortedBy { embed ->
            val l = embed.lowercase()
            when {
                "playi.donghuaworld.com" in l -> 0
                "dailymotion" in l -> 1
                "rumble.com" in l -> 2
                else -> 3
            }
        }

        for (embed in ordered) {
            val lower = embed.lowercase()
            runCatching {
                when {
                    "playi.donghuaworld.com" in lower -> {
                        val src = Regex("""src=["']([^"']+)["']""").find(embed)
                            ?.groupValues?.get(1)
                            ?.replace("&amp;", "&")
                            ?: embed
                        val id = src.substringAfterLast("/").substringBefore("?").trim()
                        if (id.isNotEmpty()) {
                            val relayUrl = "https://playing.donghuaworld.com/?json=1&id=$id"
                            val relayRaw = app.get(relayUrl, headers = relayHeaders).text
                            val relayJson = org.json.JSONObject(relayRaw)
                            if (relayJson.optBoolean("ok", false)) {
                                val dataObj = relayJson.optJSONObject("data")
                                val uaObj = dataObj?.optJSONObject("ua")?.takeIf { it.length() > 0 }
                                    ?: dataObj?.optJSONObject("u")
                                val hlsUrls = linkedSetOf<String>()
                                collectHlsUrls(uaObj?.opt("hls"), hlsUrls)
                                if (hlsUrls.isEmpty()) {
                                    collectHlsUrls(dataObj?.optJSONObject("u")?.opt("hls"), hlsUrls)
                                }
                                for (hlsUrl in hlsUrls) {
                                    hls("Dark Server", hlsUrl, streamHeaders, emit)
                                }
                            }
                        }
                        if (!found) {
                            rumble(embed, "https://playi.donghuaworld.com/", emit)
                        }
                    }
                    "dailymotion" in lower -> dailymotion(embed, mainUrl, emit)
                    "rumble.com" in lower -> rumble(embed, mainUrl, emit)
                    else -> generic(embed, mainUrl, emit)
                }
            }
        }

        return found
    }

    private fun extractServers(raw: String): List<String> {
        val out = linkedSetOf<String>()
        val root = runCatching { JSONObject(raw) }.getOrNull()
        val arr = root?.optJSONArray("servers") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val srv = arr.optJSONObject(i) ?: continue
            val embedField = srv.optString("embed_url").replace("\\/", "/").replace("&amp;", "&")
            val srcMatch = Regex("""src=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(embedField)
            val candidate = srcMatch?.groupValues?.get(1) ?: embedField.trim()
            if (candidate.startsWith("http")) out.add(candidate)
        }
        if (out.isEmpty()) {
            Regex("""https?://(?:geo\.)?dailymotion\.com/player/\w+\.html\?video=[\w]+|https?://rumble\.com/embed/[\w]+/?|https?://playi\.(?:donghuaworld|dragoworld)\.com/[^\s"'<>\\]+""")
                .findAll(raw.replace("\\/", "/").replace("&amp;", "&"))
                .forEach { out.add(it.value) }
        }
        return out.toList()
    }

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

    private suspend fun loadSubs(fragment: String, cb: (SubtitleFile) -> Unit) {
        runCatching {
            val p = fragment.split("&").associate { it.substringBefore("=") to it.substringAfter("=") }
            val title = URLDecoder.decode(p["t"] ?: return, "UTF-8")
            val queries = listOf(
                title,
                title.substringBefore(":"),
                title.replace(Regex("(?i)\\b(the|season \\d+)\\b"), "")
            ).map { it.trim() }.filter { it.length > 2 }.distinct()
            var id = 0
            for (q in queries) {
                val arr = JSONObject(
                    app.get("https://api.themoviedb.org/3/search/tv?api_key=$tmdbKey&query=${enc(q)}").text
                ).getJSONArray("results")
                val pick = (0 until arr.length()).firstOrNull {
                    arr.getJSONObject(it).optString("original_language") == "zh"
                } ?: if (arr.length() > 0) 0 else -1
                if (pick >= 0) {
                    id = arr.getJSONObject(pick).getInt("id")
                    break
                }
            }
            if (id == 0) return
            val body = app.get(
                "$subsApi/subs?tmdb=$id&s=${p["s"]}&ep=${p["e"]}&dur=$videoDuration",
                timeout = 20L
            ).text.trim()
            val list = if (body.startsWith("[")) JSONArray(body)
            else JSONObject(body).getJSONArray("subtitles")
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                val subUrl = o.optString("url")
                if (subUrl.isNotBlank()) cb(newSubtitleFile(o.optString("lang", "ar"), subUrl))
            }
        }
    }

    private suspend fun dailymotion(url: String, pageUrl: String, cb: (ExtractorLink) -> Unit) {
        val id = Regex("""(?:video/|video=)([\w]+)""").find(url)?.groupValues?.get(1) ?: return
        val metaUrl = "https://www.dailymotion.com/player/metadata/video/$id?embedder=${enc(pageUrl)}"
        val meta = runCatching { JSONObject(app.get(metaUrl, headers = uaDm).text) }.getOrNull() ?: return
        val qualities = meta.optJSONObject("qualities") ?: return
        val autoArr = qualities.optJSONArray("auto") ?: return
        val m3u8 = autoArr.optJSONObject(0)?.optString("url") ?: return
        hls("Dailymotion", m3u8, uaDm + ("Referer" to pageUrl), cb)
    }

    private suspend fun rumble(url: String, pageUrl: String, cb: (ExtractorLink) -> Unit) {
        val id = Regex("""/embed/([\w]+)""").find(url)?.groupValues?.get(1) ?: return
        val raw = app.get("https://rumble.com/embedJS/u3/?request=video&ver=2&v=$id", headers = ua + ("Referer" to pageUrl)).text
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val hlsUrl = obj.optJSONObject("u")?.optJSONObject("hls")?.optJSONObject("auto")?.optString("url")
        if (!hlsUrl.isNullOrBlank()) hls("Rumble", hlsUrl, ua + ("Referer" to "https://rumble.com/"), cb)
    }

    private suspend fun hls(name: String, url: String, hdrs: Map<String, String>, cb: (ExtractorLink) -> Unit) {
        cb(
            newExtractorLink(
                source = name,
                name = "$name HLS",
                url = url,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = hdrs["Referer"] ?: "$mainUrl/"
                this.headers = hdrs
            }
        )
    }

    private suspend fun direct(name: String, url: String, quality: Int, hdrs: Map<String, String>, cb: (ExtractorLink) -> Unit) {
        cb(
            newExtractorLink(
                source = name,
                name = "$name Direct",
                url = url,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = hdrs["Referer"] ?: "$mainUrl/"
                this.headers = hdrs
                this.quality = quality
            }
        )
    }
}

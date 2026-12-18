package com.gotaku

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import java.net.URLEncoder

class GotakuProvider : MainAPI() {
    override var mainUrl = "https://gotaku.to"
    override var name = "Gotaku"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val ua = mapOf("User-Agent" to
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
    private val json = ua + mapOf("Accept" to "application/json", "Referer" to "$mainUrl/")

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    override val mainPage = mainPageOf("" to "Browse")

    private fun cards(body: String): List<SearchResponse> {
        val arr = JSONObject(body).optJSONArray("data") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val id = o.optString("id").ifBlank { return@mapNotNull null }
            newAnimeSearchResponse(o.optString("name"), "$mainUrl/title/$id", TvType.Anime) {
                posterUrl = o.optString("poster_url").ifBlank { null }
            }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val list = cards(app.get("$mainUrl/api/v1/titles?page=$page", headers = json).text)
        return newHomePageResponse(request.name, list, hasNext = list.isNotEmpty() && page < 10)
    }

    override suspend fun search(query: String): List<SearchResponse> =
        cards(app.get("$mainUrl/api/v1/titles?q=${enc(query)}", headers = json).text)

    override suspend fun load(url: String): LoadResponse {
        val id = url.substringAfter("/title/").substringBefore("?").substringBefore("/")
        val t = JSONObject(app.get("$mainUrl/api/v1/titles/$id", headers = json).text)
            .getJSONObject("data").getJSONObject("title")
        val eps = t.optJSONObject("episodes")
        val count = listOf(eps?.optInt("latest_sub") ?: 0, eps?.optInt("latest_dub") ?: 0,
            eps?.optInt("total") ?: 0).maxOrNull()?.coerceAtLeast(1) ?: 1
        val genres = t.optJSONArray("genres")?.let { g ->
            (0 until g.length()).map { g.getJSONObject(it).optString("name") }
        }
        val episodes = (1..count).map { n ->
            newEpisode("$mainUrl/title/$id?ep=$n") {
                episode = n
                name = "Episode $n"
            }
        }
        return newTvSeriesLoadResponse(t.optString("name"), "$mainUrl/title/$id", TvType.Anime, episodes) {
            posterUrl = t.optString("poster_url").ifBlank { null }
            backgroundPosterUrl = t.optString("backdrop_url").ifBlank { null }
            plot = t.optString("synopsis").ifBlank { null }
            year = t.optString("year").toIntOrNull()
            tags = genres
        }
    }

    // The site seals its API and player, so the real page is loaded in a WebView and the
    // playlist / caption requests the page itself makes are captured.
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Step 1: load the watch page and catch the player iframe address.
        val first = WebViewResolver(Regex("""gotakuplay\.[a-z]+/embed/[\w-]+"""))
        val embed = first.resolveUsingWebView(data).first?.url?.toString() ?: return false

        // Step 2: open the player itself and make it start loading its stream.
        val start = """
            (function(){
              var n=0, t=setInterval(function(){
                var p=document.querySelector('media-player');
                if(p){ try{ p.startLoading(); }catch(e){} try{ p.play(); }catch(e){} }
                if(++n>20) clearInterval(t);
              },500);
            })();
        """.trimIndent()
        val second = WebViewResolver(
            Regex("""\.m3u8|/manifest"""),
            additionalUrls = listOf(Regex("""/captions|\.vtt|\.srt""")),
            script = start,
            scriptCallback = {}
        )
        val (main, extra) = second.resolveUsingWebView(embed, referer = "$mainUrl/")
        val req = main ?: return false
        val url = req.url.toString()
        val hdrs = req.headers.toMap()
        extra.map { it.url.toString() }.distinct().forEach { u ->
            subtitleCallback(newSubtitleFile("Site: " + u.substringAfter("//").take(50), u))
        }
        // Diagnostics: what does the captured address really return?
        suspend fun dbg(tag: String, text: String) {
            text.replace(Regex("\\s+"), " ").chunked(75).take(5).forEachIndexed { i, c ->
                callback(newExtractorLink(name, "DBG $tag${i + 1}: $c", "https://debug.invalid/$tag$i", ExtractorLinkType.VIDEO) {})
            }
        }
        dbg("A", "URL " + url.substringAfter("//").take(150))
        dbg("H", "HDR " + hdrs.keys.joinToString(","))
        val probe = runCatching { app.get(url, headers = hdrs) }.getOrNull()
        dbg("R", if (probe == null) "request failed" else
            "${probe.code} ${probe.headers["content-type"]} len=${probe.text.length} " + probe.text.take(300))
        dbg("X", "EXTRA " + extra.joinToString(" | ") { it.url.toString().substringAfter("//").take(80) })
        callback(newExtractorLink(name, "Gotaku", url, ExtractorLinkType.M3U8) {
            quality = Qualities.Unknown.value
            headers = hdrs
            referer = hdrs["Referer"] ?: "https://gotakuplay.nl/"
        })
        return true
    }
}

package com.cinmawatch

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.net.URLEncoder

/**
 * CimaGo+ (سينماغو+), https://cinma.watch — Arabic-UI movies/series/
 * anime catalog (TMDB posters, ~5.5k titles). Verified live
 * 2026-12-19 (raw HTML + JSON API):
 * - JSON API: GET /api/content?limit=<n>&type=movie|series|anime
 *   (type filter verified), &search=<q> (verified, Arabic/English),
 *   GET /api/content/<id> (detail incl. episodes[] with
 *   id/season/episode/title), GET /api/content/<id>/servers ->
 *   [{name, source, embedUrl}] aggregator embeds (vidlink, videasy,
 *   vidzee, vidfast, vidplus, vidsrc.cc, vidsrc.su, 111movies).
 *   Detail pages are /title/<id>/<slug>, watch is /watch/<id>.
 * - Playback: the site's own HLS proxy
 *   /api/stream/<id>/master.m3u8 (episodes:
 *   /api/stream/episode/<epId>/master.m3u8) answered 404
 *   "No video source" / 502 on the titles sampled by curl, and the
 *   aggregator embeds are JS SPAs with no stream URL in raw HTML
 *   (vidlink 200 SPA, vidsrc/videasy unreachable from curl). So
 *   loadLinks tries, in order: the HLS proxy (probed; dropped when
 *   it 404s), then every server embed scraped first and handed to
 *   the built-in extractors. Playback is therefore NOT verified
 *   end-to-end by curl and needs on-device confirmation; DEBUG
 *   links report exactly which step failed.
 */
class CinmaWatchProvider : MainAPI() {
    override var mainUrl = "https://cinma.watch"
    override var name = "abdo_cinmawatch"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/api/content?limit=40" to "جديد الموقع",
        "$mainUrl/api/content?limit=40&type=movie" to "أفلام",
        "$mainUrl/api/content?limit=40&type=series" to "مسلسلات",
        "$mainUrl/api/content?limit=40&type=anime" to "أنمي"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val json = runCatching {
            app.get(request.data, referer = Shared.enc("$mainUrl/")).text
        }.getOrNull().orEmpty()
        val cards = parseItems(json)
        return newHomePageResponse(request.name, cards, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/api/content?limit=40&search=" +
            URLEncoder.encode(query, "UTF-8")
        val json = runCatching {
            app.get(url, referer = Shared.enc("$mainUrl/")).text
        }.getOrNull().orEmpty()
        return parseItems(json)
    }

    private fun parseItems(json: String): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (m in ITEM_REGEX.findAll(json)) {
            val id = m.groupValues[1]
            val title = unescapeJson(m.groupValues[2]).trim()
            val type = m.groupValues[3]
            val poster = m.groupValues[4].replace("\\/", "/")
                .ifBlank { null }
            if (title.isEmpty() || Shared.isAdult(title)) continue
            val href = "$mainUrl/title/$id"
            if (!seen.add(href)) continue
            val tvType = when (type) {
                "series" -> TvType.TvSeries
                "anime" -> TvType.Anime
                else -> TvType.Movie
            }
            results += newMovieSearchResponse(title, href, tvType) {
                this.posterUrl = poster
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val id = Regex("""/title/(\d+)""").find(url)?.groupValues?.get(1)
            ?: throw ErrorLoadingException("No content id in $url")
        val json = app.get(
            "$mainUrl/api/content/$id", referer = Shared.enc("$mainUrl/")
        ).text
        val title = jsonString(json, "title_ar")?.ifBlank { null }
            ?: jsonString(json, "title")?.ifBlank { null }
            ?: jsonString(json, "title_en").orEmpty()
        if (Shared.isAdult(title)) {
            throw ErrorLoadingException("Adult content is not supported")
        }
        val type = jsonString(json, "type").orEmpty()
        val poster = jsonString(json, "poster")?.replace("\\/", "/")
        val plot = jsonString(json, "description_ar")?.ifBlank { null }
            ?: jsonString(json, "description")?.ifBlank { null }
        val year = jsonString(json, "year")?.toIntOrNull()
        val tags = jsonString(json, "genres")
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            .orEmpty()

        val episodes = mutableListOf<Episode>()
        for (m in EPISODE_REGEX.findAll(json)) {
            val epId = m.groupValues[1]
            val season = m.groupValues[2].toIntOrNull() ?: 1
            val episode = m.groupValues[3].toIntOrNull() ?: continue
            // Episode data carries both ids: contentId|episodeId.
            episodes += newEpisode("$id|$epId") {
                this.name = "الحلقة $episode"
                this.season = season
                this.episode = episode
                this.posterUrl = poster
            }
        }

        return if (type == "series" || type == "anime" || episodes.isNotEmpty()) {
            val tvType = if (type == "anime") TvType.Anime else TvType.TvSeries
            val eps = if (episodes.isNotEmpty()) {
                episodes.distinctBy { "${it.season}|${it.episode}" }
                    .sortedWith(
                        compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE })
                    )
            } else {
                listOf(
                    newEpisode("$id|") {
                        this.name = title
                        this.season = 1
                        this.episode = 1
                        this.posterUrl = poster
                    }
                )
            }
            newTvSeriesLoadResponse(title, url, tvType, eps) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, "$id|") {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val debug = mutableListOf<String>()
        val contentId = data.substringBefore('|')
            .filter { it.isDigit() }
        val episodeId = data.substringAfter('|', "")
            .filter { it.isDigit() }
        val candidates = mutableListOf<Candidate>()

        // 1) The site's own HLS proxy (probed in Shared; a 404
        //    "No video source" is dropped there).
        if (episodeId.isNotEmpty()) {
            candidates += Candidate(
                "CimaGo",
                "$mainUrl/api/stream/episode/$episodeId/master.m3u8",
                "$mainUrl/watch/$contentId"
            )
        } else if (contentId.isNotEmpty()) {
            candidates += Candidate(
                "CimaGo",
                "$mainUrl/api/stream/$contentId/master.m3u8",
                "$mainUrl/watch/$contentId"
            )
        }

        // 2) Aggregator server embeds from the API.
        if (contentId.isNotEmpty()) {
            val json = runCatching {
                val response = app.get(
                    "$mainUrl/api/content/$contentId/servers",
                    referer = Shared.enc("$mainUrl/watch/$contentId")
                )
                debug += "serversApi=${response.code}"
                response.text
            }.getOrNull().orEmpty()
            for (m in SERVER_REGEX.findAll(json)) {
                val embed = m.groupValues[1].replace("\\/", "/")
                if (!embed.startsWith("http")) continue
                candidates += Candidate(
                    Shared.hostLabel(embed), embed,
                    "$mainUrl/watch/$contentId"
                )
            }
        }
        return Shared.resolveAll(name, candidates, subtitleCallback, callback, debug)
    }

    private fun jsonString(json: String, key: String): String? =
        Regex(""""$key"\s*:\s*"((?:[^"\\]|\\.)*)"""")
            .find(json)?.groupValues?.get(1)?.let { unescapeJson(it) }

    private fun unescapeJson(text: String): String {
        var out = text.replace("\\/", "/").replace("\\\"", "\"")
            .replace("\\n", "\n")
        out = Regex("""\\u([0-9a-fA-F]{4})""").replace(out) {
            it.groupValues[1].toInt(16).toChar().toString()
        }
        return out
    }

    companion object {
        // List items: id, title, type, poster appear in this order
        // in the API response; [^}]* keeps the match inside one item
        // for the fields before poster, and title/type are adjacent.
        private val ITEM_REGEX = Regex(
            """"id":(\d+),"title":"((?:[^"\\]|\\.)*)","title_en":"(?:[^"\\]|\\.)*","type":"([^"]*)","poster":"((?:[^"\\]|\\.)*)""""
        )
        private val EPISODE_REGEX = Regex(
            """"id":(\d+),"content_id":\d+,"season":(\d+),"episode":(\d+)"""
        )
        private val SERVER_REGEX = Regex(
            """"embedUrl"\s*:\s*"((?:[^"\\]|\\.)*)""""
        )
    }
}

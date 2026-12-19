package com.arabictoons

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Arabic-Toons (عالم الكرتون), https://arabic-toons.com — Arabic dubbed
 * cartoons/anime series and movies. Verified live 2026-12-19 (raw HTML):
 * - Sections: / (latest episodes .episode-card + movies .cinema-card),
 *   /cartoon.php (series list, a[href*=-anime-streaming.html]),
 *   /movies.php (a[href*=-movies-streaming.html]). Books
 *   (-books-reading.html) are excluded. No server pagination; the
 *   letter index (all-tri.html) returns the same list, so main page
 *   is single-page per section.
 * - Search: GET /search_results.php?q=<q>&ajax=1 -> JSON
 *   {results:{movies:[...],series:[...],books:[...]}} with
 *   id/title/subtitle/image/type/order. Movie URL =
 *   /movie-<order>-movies-streaming.html, series URL =
 *   /<slugified subtitle>-<order>-anime-streaming.html (both verified
 *   200 with the real title). Books are dropped.
 * - Detail: series page h1 + og:image, episode anchors
 *   a[href$=#sets] with text "الحلقة N" (href ...-<epId>.html#sets);
 *   movie page is a single title. Poster img src / og:image.
 * - Playback: the episode/movie page itself carries a signed direct
 *   MP4 in JS: const videoSrc = "https://stream.foupix.com:8443/...mp4
 *   ?tkn=...&tms=...&ua=...&ips=...&v=..." (single rendition, no
 *   quality variants). Verified by curl range request: 206 video/mp4.
 *   The token is time/IP/UA bound, so loadLinks fetches the page
 *   fresh and extracts the current URL; it is emitted as the labeled
 *   fallback (unknown quality, nothing <=720p exists on the site).
 */
class ArabicToonsProvider : MainAPI() {
    override var mainUrl = "https://arabic-toons.com"
    override var name = "abdo_arabictoons"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "أحدث الحلقات والأفلام",
        "$mainUrl/cartoon.php" to "مسلسلات كرتون",
        "$mainUrl/movies.php" to "أفلام كرتون وأنمي"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val document: Document =
            app.get(request.data, referer = Shared.enc("$mainUrl/")).document
        val cards = document.parseCards()
        return newHomePageResponse(request.name, cards, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search_results.php?q=" +
            URLEncoder.encode(query, "UTF-8") + "&ajax=1"
        val json = runCatching {
            app.get(url, referer = Shared.enc("$mainUrl/")).text
        }.getOrNull().orEmpty()
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (m in SEARCH_ITEM_REGEX.findAll(json)) {
            val id = m.groupValues[1]
            val title = unescapeJson(m.groupValues[2]).trim()
            val subtitle = unescapeJson(m.groupValues[3]).trim()
            val image = m.groupValues[4].replace("\\/", "/")
            val type = m.groupValues[5]
            val order = m.groupValues[6].ifBlank { id }
            if (title.isEmpty() || Shared.isAdult(title)) continue
            val href: String
            val tvType: TvType
            when (type) {
                "movie" -> {
                    href = "$mainUrl/movie-$order-movies-streaming.html"
                    tvType = TvType.Movie
                }
                "series" -> {
                    val slug = slugify(subtitle).ifBlank { "series" }
                    href = "$mainUrl/$slug-$order-anime-streaming.html"
                    tvType = TvType.Anime
                }
                else -> continue // books etc. are not streaming content
            }
            if (!seen.add(href)) continue
            val poster = when {
                image.startsWith("http") -> image
                image.contains("images/") -> "$mainUrl/$image"
                image.isNotBlank() -> "$mainUrl/images/anime/$image"
                else -> null
            }
            results += newMovieSearchResponse(
                Shared.cleanTitle(title), href, tvType
            ) { this.posterUrl = poster }
        }
        return results
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val anchors: List<Element> = select(
            "a[href*=-anime-streaming.html], a[href*=-movies-streaming.html], " +
                "a[href$=#sets]"
        )
        for (link in anchors) {
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!href.startsWith(mainUrl) || href.contains("-books-")) continue
            val isEpisodeCard = href.endsWith("#sets")
            // Episode cards point at one episode; the series page is
            // derived by stripping the episode id segment.
            val target = if (isEpisodeCard) {
                href.removeSuffix("#sets")
                    .replace(Regex("""-\d+\.html$"""), "-anime-streaming.html")
            } else href
            if (!seen.add(target)) continue
            val rawTitle = link.attr("title").trim()
                .ifBlank {
                    link.selectFirst(".episode-title, .cinema-title, h3")
                        ?.text()?.trim().orEmpty()
                }
                .ifBlank { link.selectFirst("img")?.attr("alt")?.trim().orEmpty() }
            if (rawTitle.isEmpty() || Shared.isAdult(rawTitle)) continue
            val img: Element? = link.selectFirst("img")
            var poster: String? = img?.attr("src")?.ifBlank { null }
                ?: img?.attr("data-src")?.ifBlank { null }
            if (poster?.contains("placeholder") == true) poster = null
            poster = poster?.let { fixUrlNull(it) }
            val type = if (target.contains("-movies-streaming")) {
                TvType.Movie
            } else TvType.Anime
            results += newMovieSearchResponse(
                Shared.cleanSeriesTitle(rawTitle), target, type
            ) { this.posterUrl = poster }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document: Document =
            app.get(url, referer = Shared.enc("$mainUrl/")).document
        val rawTitle: String = document.selectFirst("h1")?.text()?.trim()
            ?.ifBlank { null }
            ?: document.selectFirst("meta[property=og:title]")
                ?.attr("content")?.trim().orEmpty()
        val poster: String? = fixUrlNull(
            document.selectFirst("meta[property=og:image]")?.attr("content")
        )
        val plot: String? = document
            .selectFirst("meta[property=og:description]")?.attr("content")
            ?.trim()?.ifBlank { null }
        val isMovie = url.contains("-movies-streaming")

        if (isMovie) {
            return newMovieLoadResponse(
                Shared.cleanTitle(rawTitle), url, TvType.Movie, url
            ) {
                this.posterUrl = poster
                this.plot = plot
            }
        }

        val episodeMap = linkedMapOf<Int, Episode>()
        val anchors: List<Element> = document.select("a[href$=#sets]")
        for (anchor in anchors) {
            val href: String = fixUrlNull(anchor.attr("href")) ?: continue
            val epNum = Shared.episodeOf(anchor.text())
                ?: Regex("""(\d+)""").find(anchor.text())
                    ?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            if (episodeMap.containsKey(epNum)) continue
            episodeMap[epNum] = newEpisode(href) {
                this.name = "الحلقة $epNum"
                this.season = Shared.seasonOf(rawTitle) ?: 1
                this.episode = epNum
                this.posterUrl = poster
            }
        }
        val episodes = if (episodeMap.isNotEmpty()) {
            episodeMap.values.sortedBy { it.episode ?: Int.MAX_VALUE }
        } else {
            listOf(
                newEpisode(url) {
                    this.name = Shared.cleanTitle(rawTitle)
                    this.season = Shared.seasonOf(rawTitle) ?: 1
                    this.episode = Shared.episodeOf(rawTitle) ?: 1
                    this.posterUrl = poster
                }
            )
        }
        return newTvSeriesLoadResponse(
            Shared.cleanSeriesTitle(rawTitle), url, TvType.Anime, episodes
        ) {
            this.posterUrl = poster
            this.plot = plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val debug = mutableListOf<String>()
        val pageUrl = data.substringBefore('#')
        val html = runCatching {
            val response = app.get(pageUrl, referer = Shared.enc("$mainUrl/"))
            debug += "page=${response.code}"
            response.text
        }.getOrNull().orEmpty()
        val candidates = mutableListOf<Candidate>()
        val videoSrc = VIDEO_SRC_REGEX.find(html)?.groupValues?.get(1)
            ?.replace("\\/", "/")
        if (!videoSrc.isNullOrBlank()) {
            candidates += Candidate("ArabicToons", videoSrc, pageUrl)
        }
        debug += "videoSrc=${if (videoSrc.isNullOrBlank()) 0 else 1}"
        return Shared.resolveAll(name, candidates, subtitleCallback, callback, debug)
    }

    private fun slugify(text: String): String = text.lowercase()
        .replace(Regex("""[^a-z0-9]+"""), "-").trim('-')

    private fun unescapeJson(text: String): String {
        var out = text.replace("\\/", "/").replace("\\\"", "\"")
        out = Regex("""\\u([0-9a-fA-F]{4})""").replace(out) {
            it.groupValues[1].toInt(16).toChar().toString()
        }
        return out
    }

    companion object {
        private val VIDEO_SRC_REGEX =
            Regex("""videoSrc\s*=\s*"([^"]+\.mp4[^"]*)"""")
        private val SEARCH_ITEM_REGEX = Regex(
            """"id":"([^"]*)","title":"((?:[^"\\]|\\.)*)","subtitle":"((?:[^"\\]|\\.)*)","image":"((?:[^"\\]|\\.)*)","type":"([^"]*)","order":"([^"]*)""""
        )
    }
}

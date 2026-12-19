package com.shofha

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Shofha TV (شوفها), https://w.shofha.tv (shofha.tv redirects here) —
 * general Arabic/foreign/Turkish/Korean/anime movies and series.
 * Verified live 2026-12-19 (raw HTML, desktop UA):
 * - Cards: .pm-video-thumb a[href*=watch.php?vid=] (title attr,
 *   img data-echo poster; src is a lazy placeholder) + h3.caption.
 *   Featured: a.header-featured-item.
 * - Sections: /newvideos.php, /topvideos.php,
 *   /category.php?cat=<slug> (english/arabic/turkish/korean/indian/
 *   asian/egyptian/khaliji/dubbed/ramadan series + movies, anime).
 *   The site's adult-movies category is deliberately NOT included,
 *   and adult titles are filtered everywhere. Pagination &page=<n>.
 * - Search: /search.php?keywords=<q> (verified, cards returned).
 * - Detail: /watch.php?vid=<id> is one movie/episode; h1 title,
 *   og:description. Series pages carry .SeasonsTabs with
 *   .season-content[id=season_season_<n>] .AiredEPS a (em = episode
 *   number) — only those anchors are episodes, never recommendations.
 * - Playback: watch page iframe = /embed.php?vid=<id>; that page's
 *   #server-select option[value] lists the real embed servers
 *   (sampled: liiivideo, VK, Vidmoly, Voe, Videzz, Filemoon-like,
 *   Uqload). Verified by curl: Vidmoly embed carries master.m3u8 in
 *   packed JS. The site embed page itself is never emitted.
 */
class ShofhaProvider : MainAPI() {
    override var mainUrl = "https://w.shofha.tv"
    override var name = "abdo_shofha"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/newvideos.php" to "جديد الموقع",
        "$mainUrl/topvideos.php" to "الأكثر مشاهدة",
        "$mainUrl/category.php?cat=english-series" to "مسلسلات أجنبية",
        "$mainUrl/category.php?cat=english-movies" to "أفلام أجنبية",
        "$mainUrl/category.php?cat=arabic-series" to "مسلسلات عربية",
        "$mainUrl/category.php?cat=arabic-movies" to "أفلام عربية",
        "$mainUrl/category.php?cat=turkish-series" to "مسلسلات تركية",
        "$mainUrl/category.php?cat=korean-series" to "مسلسلات كورية",
        "$mainUrl/category.php?cat=indian-series" to "مسلسلات هندية",
        "$mainUrl/category.php?cat=anime-series" to "مسلسلات أنمي",
        "$mainUrl/category.php?cat=anime-movies" to "أفلام أنمي",
        "$mainUrl/category.php?cat=ramadan-series" to "مسلسلات رمضان"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data + (if (request.data.contains('?')) "&" else "?") +
            "page=$page"
        val document: Document =
            app.get(url, referer = Shared.enc("$mainUrl/")).document
        val cards = document.parseCards()
        return newHomePageResponse(request.name, cards, hasNext = cards.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search.php?keywords=" +
            URLEncoder.encode(query, "UTF-8")
        val document: Document =
            app.get(url, referer = Shared.enc("$mainUrl/")).document
        return document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val anchors: List<Element> = select(
            ".pm-video-thumb a[href*=watch.php], a.header-featured-item[href*=watch.php]"
        )
        for (link in anchors) {
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!href.contains("watch.php?vid=")) continue
            if (!seen.add(href)) continue
            val rawTitle = link.attr("title").trim()
                .ifBlank {
                    link.selectFirst("img")?.attr("alt")?.trim().orEmpty()
                }
                .ifBlank {
                    link.parent()?.selectFirst("h3.caption")?.text()
                        ?.trim().orEmpty()
                }
            if (rawTitle.isEmpty() || Shared.isAdult(rawTitle)) continue
            val img: Element? = link.selectFirst("img")
            var poster: String? = img?.attr("data-echo")?.ifBlank { null }
                ?: img?.attr("data-src")?.ifBlank { null }
                ?: img?.attr("src")?.ifBlank { null }
            if (poster?.contains("echo-lzld") == true) poster = null
            poster = poster?.let { fixUrlNull(it) }
            val type = when {
                rawTitle.contains("انمي") || rawTitle.contains("أنمي") ->
                    TvType.Anime
                rawTitle.contains("مسلسل") ||
                    Shared.episodeOf(rawTitle) != null -> TvType.TvSeries
                else -> TvType.Movie
            }
            results += newMovieSearchResponse(
                Shared.cleanSeriesTitle(rawTitle), href, type
            ) {
                this.posterUrl = poster
                this.year = Shared.yearOf(rawTitle)
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document: Document =
            app.get(url, referer = Shared.enc("$mainUrl/")).document
        val rawTitle: String = document.selectFirst("h1")?.text()?.trim()
            ?.ifBlank { null }
            ?: document.selectFirst("meta[property=og:title]")
                ?.attr("content")?.substringBefore("- شوفها")
                ?.trim().orEmpty()
        if (Shared.isAdult(rawTitle)) {
            throw ErrorLoadingException("Adult content is not supported")
        }
        // og:image is a generated social thumb; prefer a real poster
        // from the page when present.
        val poster: String? = fixUrlNull(
            document.selectFirst(".pm-video-thumb img, .video-poster img")
                ?.attr("data-echo")?.ifBlank { null }
                ?: document.selectFirst("meta[property=og:image]")
                    ?.attr("content")
        )
        val plot: String? = document
            .selectFirst("meta[property=og:description]")?.attr("content")
            ?.trim()?.ifBlank { null }
        val year = Shared.yearOf(rawTitle)

        val episodeMap = linkedMapOf<String, Episode>()
        val seasonBlocks: List<Element> =
            document.select(".SeasonsTabs .season-content")
        for (block in seasonBlocks) {
            val season = Regex("""(\d+)\s*$""").find(block.id())
                ?.groupValues?.get(1)?.toIntOrNull()
                ?: Shared.seasonOf(rawTitle) ?: 1
            val anchors: List<Element> = block.select(".AiredEPS a[href]")
            for (anchor in anchors) {
                val href: String = fixUrlNull(anchor.attr("href")) ?: continue
                if (!href.contains("watch.php?vid=")) continue
                val n = anchor.selectFirst("em")?.text()?.trim()
                    ?.toIntOrNull()
                    ?: Shared.episodeOf(anchor.text()) ?: continue
                val key = "$season|$n"
                if (episodeMap.containsKey(key)) continue
                episodeMap[key] = newEpisode(href) {
                    this.name = "الحلقة $n"
                    this.season = season
                    this.episode = n
                    this.posterUrl = poster
                }
            }
        }

        val isSeries = episodeMap.isNotEmpty() ||
            rawTitle.contains("مسلسل") || Shared.episodeOf(rawTitle) != null
        return if (isSeries) {
            val episodes = if (episodeMap.isNotEmpty()) {
                episodeMap.values.sortedWith(
                    compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE })
                )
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
            val type = if (rawTitle.contains("انمي") ||
                rawTitle.contains("أنمي")
            ) TvType.Anime else TvType.TvSeries
            newTvSeriesLoadResponse(
                Shared.cleanSeriesTitle(rawTitle), url, type, episodes
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        } else {
            newMovieLoadResponse(
                Shared.cleanTitle(rawTitle), url, TvType.Movie, url
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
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
        val vid = Regex("""vid=([A-Za-z0-9]+)""").find(data)
            ?.groupValues?.get(1)
        val candidates = mutableListOf<Candidate>()
        if (vid != null) {
            val embedPage = "$mainUrl/embed.php?vid=$vid"
            val document: Document? = runCatching {
                val response = app.get(embedPage, referer = Shared.enc(data))
                debug += "embedPage=${response.code}"
                response.document
            }.getOrNull()
            val options: List<Element> =
                document?.select("#server-select option[value]").orEmpty()
            for (option in options) {
                val embed = option.attr("value").trim()
                if (!embed.startsWith("http")) continue
                if (embed.contains("shofha.tv")) continue
                candidates += Candidate(Shared.hostLabel(embed), embed, embedPage)
            }
        }
        if (candidates.isEmpty()) {
            // Fallback: iframes on the watch page itself (never the
            // site's own embed.php page as a stream).
            val document: Document? = runCatching {
                app.get(data, referer = Shared.enc("$mainUrl/")).document
            }.getOrNull()
            val iframes: List<Element> =
                document?.select("iframe[src]").orEmpty()
            for (iframe in iframes) {
                val src: String = fixUrlNull(iframe.attr("src")) ?: continue
                if (!src.startsWith("http") || src.contains("shofha.tv")) continue
                candidates += Candidate(Shared.hostLabel(src), src, data)
            }
        }
        return Shared.resolveAll(name, candidates, subtitleCallback, callback, debug)
    }
}

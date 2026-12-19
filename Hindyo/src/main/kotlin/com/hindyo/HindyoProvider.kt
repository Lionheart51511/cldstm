package com.hindyo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Hindyo (هنديو), https://hindyo.com (redirects to /home3/) — Indian
 * series/movies plus Turkish/Asian series in Arabic. Verified live
 * 2026-12-19 (raw HTML):
 * - Cards: article.master-card a.card-thumb (img.poster-img src,
 *   .badge-episode/.badge-movie, quality badge ignored) +
 *   h3.show-title a. Search results use .show-card .card-title a.
 * - Sections: /home3/, /category/indian-series/,
 *   /category/indian-tv-series-dubbed/, Arabic-slug categories for
 *   Indian movies / Turkish / Asian series, /most-viewed/,
 *   /most-rated/. Pagination ?page=<n>.
 * - Search: /search.php?q=<q> (Arabic query verified, episode cards).
 * - Detail: episode posts (Arabic slug …-الحلقة-N/ or …-حلقة-N/) with
 *   h1, og:image, story, an episode list of same-series anchors
 *   (الحلقة N) and server buttons:
 *   button.server-btn onclick="changeServer(\"<embed>\", this)".
 *   Sampled servers: vidlo.us embed (404 on the sampled episode),
 *   megamax.me/iframe (SPA), vinovo.to/e (VidBom — resolved through
 *   the proven Vinovo API extractor in Shared). Download links are
 *   landing pages and are never emitted.
 */
class HindyoProvider : MainAPI() {
    override var mainUrl = "https://hindyo.com"
    override var name = "abdo_hindyo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/home3/" to "جديد الموقع",
        "$mainUrl/category/indian-series/" to "مسلسلات هندية مترجمة",
        "$mainUrl/category/indian-tv-series-dubbed/" to "مسلسلات هندية مدبلجة",
        "$mainUrl/category/%D8%A7%D9%81%D9%84%D8%A7%D9%85-%D9%87%D9%86%D8%AF%D9%8A%D8%A9-%D9%85%D8%AA%D8%B1%D8%AC%D9%85%D8%A9/" to "أفلام هندية مترجمة",
        "$mainUrl/category/%D8%A7%D9%84%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A7%D9%84%D8%AA%D8%B1%D9%83%D9%8A%D8%A9-%D9%85%D8%AA%D8%B1%D8%AC%D9%85%D8%A9/" to "مسلسلات تركية مترجمة",
        "$mainUrl/category/%D8%A7%D9%84%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A7%D9%84%D8%A7%D8%B3%D9%8A%D9%88%D9%8A%D8%A9/" to "مسلسلات آسيوية",
        "$mainUrl/most-viewed/" to "الأكثر مشاهدة",
        "$mainUrl/most-rated/" to "الأعلى تقييماً"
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
        val url = "$mainUrl/search.php?q=" + URLEncoder.encode(query, "UTF-8")
        val document: Document =
            app.get(url, referer = Shared.enc("$mainUrl/")).document
        return document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val cards: List<Element> =
            select("article.master-card, .master-card, .show-card")
        for (card in cards) {
            val link: Element = card.selectFirst(
                "h3.show-title a[href], .card-title a[href], a.card-thumb[href], a[href]"
            ) ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!href.startsWith(mainUrl)) continue
            val path = href.removePrefix(mainUrl)
            if (path.startsWith("/category/") || path.startsWith("/search")) continue
            if (!seen.add(href)) continue
            val rawTitle = card.selectFirst("h3.show-title, .card-title")
                ?.text()?.trim().orEmpty()
                .ifBlank { link.attr("title").trim() }
                .ifBlank {
                    card.selectFirst("img")?.attr("alt")?.trim().orEmpty()
                }
            if (rawTitle.isEmpty() || Shared.isAdult(rawTitle)) continue
            val img: Element? = card.selectFirst("img.poster-img, img")
            var poster: String? = img?.attr("src")?.ifBlank { null }
                ?: img?.attr("data-src")?.ifBlank { null }
            if (poster?.startsWith("data:") == true) {
                poster = img?.attr("data-src")?.ifBlank { null }
            }
            poster = poster?.let { fixUrlNull(it) }
            val isMovie = card.selectFirst(".badge-movie") != null ||
                rawTitle.startsWith("فيلم")
            results += newMovieSearchResponse(
                Shared.cleanSeriesTitle(rawTitle), href,
                if (isMovie) TvType.Movie else TvType.TvSeries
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
                ?.attr("content")?.substringBefore("- موقع هنديو")
                ?.trim().orEmpty()
        val poster: String? = fixUrlNull(
            document.selectFirst("meta[property=og:image]")?.attr("content")
        )
        val plot: String? = document
            .selectFirst("meta[property=og:description]")?.attr("content")
            ?.trim()?.ifBlank { null }
        val epNum = Shared.episodeOf(rawTitle)
        val year = Shared.yearOf(rawTitle)

        if (epNum == null && !rawTitle.contains("مسلسل")) {
            return newMovieLoadResponse(
                Shared.cleanTitle(rawTitle), url, TvType.Movie, url
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        }

        // Same-series episode anchors share the slug base
        // (…-الحلقة-N/); keep only those, never recommendations.
        val base = url.substringBefore('?').trimEnd('/')
            .replace(Regex("""-(?:%D8%A7%D9%84%D8%AD%D9%84%D9%82%D8%A9|%D8%AD%D9%84%D9%82%D8%A9|الحلقة|حلقة)-\d+$"""), "")
        val episodeMap = linkedMapOf<Int, Episode>()
        val anchors: List<Element> = document.select("a[href]")
        for (anchor in anchors) {
            val href: String = fixUrlNull(anchor.attr("href")) ?: continue
            if (!href.startsWith(base)) continue
            val n = Shared.episodeOf(anchor.text()) ?: continue
            if (episodeMap.containsKey(n)) continue
            episodeMap[n] = newEpisode(href) {
                this.name = "الحلقة $n"
                this.season = Shared.seasonOf(rawTitle) ?: 1
                this.episode = n
                this.posterUrl = poster
            }
        }
        if (epNum != null && !episodeMap.containsKey(epNum)) {
            episodeMap[epNum] = newEpisode(url) {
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
                    this.episode = epNum ?: 1
                    this.posterUrl = poster
                }
            )
        }
        return newTvSeriesLoadResponse(
            Shared.cleanSeriesTitle(rawTitle), url, TvType.TvSeries, episodes
        ) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val debug = mutableListOf<String>()
        val html = runCatching {
            val response = app.get(data, referer = Shared.enc("$mainUrl/"))
            debug += "page=${response.code}"
            response.text
        }.getOrNull().orEmpty()
        val candidates = mutableListOf<Candidate>()
        for (m in SERVER_REGEX.findAll(html)) {
            val embed = m.groupValues[1].replace("\\/", "/")
                .replace("&quot;", "\"").trim()
            if (!embed.startsWith("http")) continue
            candidates += Candidate(Shared.hostLabel(embed), embed, data)
        }
        if (candidates.isEmpty()) {
            val first = FIRST_SERVER_REGEX.find(html)?.groupValues?.get(1)
                ?.replace("\\/", "/")
            if (!first.isNullOrBlank() && first.startsWith("http")) {
                candidates += Candidate(Shared.hostLabel(first), first, data)
            }
        }
        return Shared.resolveAll(name, candidates, subtitleCallback, callback, debug)
    }

    companion object {
        private val SERVER_REGEX =
            Regex("""changeServer\(\s*(?:&quot;|["'])(https?:\\?/\\?/[^"'&]+?)(?:&quot;|["'])""")
        private val FIRST_SERVER_REGEX =
            Regex("""firstServerUrl\s*=\s*["'](https?://[^"']+)["']""")
    }
}

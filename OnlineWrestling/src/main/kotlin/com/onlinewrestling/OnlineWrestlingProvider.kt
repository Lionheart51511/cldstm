package com.onlinewrestling

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Online Wrestling (مصارعة أون لاين), https://online-wrestling.info —
 * Arabic wrestling shows (Raw, SmackDown, NXT, AEW, monthly PPVs,
 * WrestleMania). Verified live 2026-12-19 (raw HTML):
 * - WordPress (jannah theme, custom show pages). Category cards:
 *   a.post-thumb (img data-src poster; src is a data: placeholder,
 *   aria-label title) + h2.post-title a. Pagination page/<n>/.
 * - Sections are the show categories only (news/results/live
 *   categories deliberately excluded):
 *   /category/عروض-المصارعة/, العروض-الشهرية, عروض-الرو,
 *   عروض-سماك-داون, عروض-aew, راسلمينيا (percent-encoded slugs).
 * - Search: /?s=<q> (verified). Results are filtered to show posts
 *   (title contains عرض/كامل or slug contains full-show) so news and
 *   results posts do not leak in.
 * - Detail: a show post links its parts ("الجزء الأول/الثاني/الثالث
 *   مشاهدة الآن" -> ../part-<n>-<slug>/) — parts become episodes.
 *   A part page (or a single-part show) carries the player iframe
 *   (sampled: vinovo.to/e/<code>, plus a vinovo /d/ download link
 *   converted to /e/ form). Playback resolves through the proven
 *   Vinovo API extractor in Shared; other embed hosts are scraped
 *   first, built-in extractors are fallback.
 */
class OnlineWrestlingProvider : MainAPI() {
    override var mainUrl = "https://online-wrestling.info"
    override var name = "abdo_onlinewrestling"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/category/%D8%B9%D8%B1%D9%88%D8%B6-%D8%A7%D9%84%D9%85%D8%B5%D8%A7%D8%B1%D8%B9%D8%A9/" to "عروض المصارعة",
        "$mainUrl/category/%D8%A7%D9%84%D8%B9%D8%B1%D9%88%D8%B6-%D8%A7%D9%84%D8%B4%D9%87%D8%B1%D9%8A%D8%A9/" to "العروض الشهرية",
        "$mainUrl/category/%D8%B9%D8%B1%D9%88%D8%B6-%D8%A7%D9%84%D8%B1%D9%88/" to "عروض الرو",
        "$mainUrl/category/%D8%B9%D8%B1%D9%88%D8%B6-%D8%B3%D9%85%D8%A7%D9%83-%D8%AF%D8%A7%D9%88%D9%86/" to "عروض سماك داون",
        "$mainUrl/category/%D8%B9%D8%B1%D9%88%D8%B6-aew/" to "عروض AEW",
        "$mainUrl/category/%D8%B1%D8%A7%D8%B3%D9%84%D9%85%D9%8A%D9%86%D9%8A%D8%A7/" to "راسلمينيا"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data.trimEnd('/') + "/page/$page/"
        val document: Document =
            app.get(url, referer = Shared.enc("$mainUrl/")).document
        val cards = document.parseCards(onlyShows = false)
        return newHomePageResponse(request.name, cards, hasNext = cards.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=" + URLEncoder.encode(query, "UTF-8")
        val document: Document =
            app.get(url, referer = Shared.enc("$mainUrl/")).document
        return document.parseCards(onlyShows = true)
    }

    private fun Document.parseCards(onlyShows: Boolean): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val titles: List<Element> = select("h2.post-title a[href], .post-title a[href]")
        for (link in titles) {
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!href.startsWith(mainUrl)) continue
            val path = href.removePrefix(mainUrl)
            if (path.startsWith("/category/") || path.startsWith("/tag/") ||
                path.startsWith("/author/")
            ) continue
            // Part posts are episodes of a show, not standalone cards.
            if (path.contains("/part-")) continue
            val rawTitle = link.text().trim()
                .ifBlank { link.attr("title").trim() }
            if (rawTitle.isEmpty() || Shared.isAdult(rawTitle)) continue
            if (onlyShows && !isShow(rawTitle, path)) continue
            if (!seen.add(href)) continue
            val card: Element? = link.parent()?.parent()
            val img: Element? = card?.selectFirst("a.post-thumb img, img")
            var poster: String? = img?.attr("data-src")?.ifBlank { null }
                ?: img?.attr("src")?.ifBlank { null }
            if (poster?.startsWith("data:") == true) poster = null
            poster = poster?.let { fixUrlNull(it) }
            results += newMovieSearchResponse(
                rawTitle, href, TvType.TvSeries
            ) {
                this.posterUrl = poster
                this.year = Shared.yearOf(rawTitle)
            }
        }
        return results
    }

    private fun isShow(title: String, path: String): Boolean =
        path.contains("full-show") || title.contains("عرض") ||
            title.contains("كامل")

    override suspend fun load(url: String): LoadResponse {
        val document: Document =
            app.get(url, referer = Shared.enc("$mainUrl/")).document
        val rawTitle: String = document
            .selectFirst("meta[property=og:title]")?.attr("content")
            ?.substringBefore("- مصارعة")?.trim()?.ifBlank { null }
            ?: document.selectFirst("h1")?.text()?.trim().orEmpty()
        val poster: String? = fixUrlNull(
            document.selectFirst("meta[property=og:image]")?.attr("content")
        )
        val plot: String? = document
            .selectFirst("meta[property=og:description]")?.attr("content")
            ?.trim()?.ifBlank { null }
        val year = Shared.yearOf(rawTitle)

        val partMap = linkedMapOf<Int, Episode>()
        val anchors: List<Element> = document.select("a[href]")
        for (anchor in anchors) {
            val href: String = fixUrlNull(anchor.attr("href")) ?: continue
            if (!href.startsWith(mainUrl) || !href.contains("/part-")) continue
            val n = Regex("""/part-(\d+)-""").find(href)
                ?.groupValues?.get(1)?.toIntOrNull() ?: continue
            if (partMap.containsKey(n)) continue
            partMap[n] = newEpisode(href) {
                this.name = "الجزء $n"
                this.season = 1
                this.episode = n
                this.posterUrl = poster
            }
        }

        return if (partMap.isNotEmpty()) {
            newTvSeriesLoadResponse(
                rawTitle, url, TvType.TvSeries,
                partMap.values.sortedBy { it.episode ?: Int.MAX_VALUE }
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        } else {
            newMovieLoadResponse(rawTitle, url, TvType.Movie, url) {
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
        val document: Document? = runCatching {
            val response = app.get(data, referer = Shared.enc("$mainUrl/"))
            debug += "page=${response.code}"
            response.document
        }.getOrNull()
        val candidates = mutableListOf<Candidate>()
        val iframes: List<Element> = document?.select("iframe[src]").orEmpty()
        for (iframe in iframes) {
            var src: String = fixUrlNull(iframe.attr("src")) ?: continue
            if (src.startsWith("//")) src = "https:$src"
            if (!src.startsWith("http")) continue
            if (src.contains("online-wrestling.info")) continue
            candidates += Candidate(Shared.hostLabel(src), src, data)
        }
        // Download links on stream hosts convert to embed form
        // (vinovo /d/<code> -> /e/<code>), deduped by Shared.
        val anchors: List<Element> = document?.select("a[href]").orEmpty()
        for (anchor in anchors) {
            var href: String = fixUrlNull(anchor.attr("href")) ?: continue
            if (href.startsWith("//")) href = "https:$href"
            if (!href.startsWith("http")) continue
            val lower = href.lowercase()
            val embed = when {
                lower.contains("vinovo.") && lower.contains("/d/") ->
                    href.replace("/d/", "/e/")
                lower.contains("/e/") || lower.contains("/embed") -> href
                else -> continue
            }
            if (candidates.any { it.url == embed }) continue
            candidates += Candidate(
                Shared.hostLabel(embed) + " (تحميل)", embed, data
            )
        }
        return Shared.resolveAll(name, candidates, subtitleCallback, callback, debug)
    }
}

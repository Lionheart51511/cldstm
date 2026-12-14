package com.wecima

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchQuality
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * WeCima provider (wecima_abdo).
 *
 * Site structure verified by raw-HTML inspection of the live mirror
 * https://wecima.beauty on 2026-12-15 (https://weciema.net itself
 * 301-redirects via wecima.meme to weciema.name, which answers every
 * non-browser request with a Cloudflare interactive challenge, 403):
 * - Sections: / , /movies, /moslslat, /category/<arabic-slug>-<id>
 *   (pagination ?page=N on all of them; every section below returned
 *   200 with real cards). No +18 section exists on the site.
 * - Search: GET /search?q=<query> (form action="/search", input name="q"),
 *   pagination &page=N. Arabic and English queries both return cards.
 * - Cards: a.wei-card[href=/watch/<slug> | /series/<slug>], poster in
 *   img[src=/uploads/posters/...], title .wei-card-caption span, year in
 *   its <small>, rating .wei-card-rating b, genre .wei-card-genre,
 *   quality badge .wei-card-badges span (e.g. "1080P, 720P, 480P").
 * - Movie/episode page: /watch/<slug> (episodes: /watch/<slug>-s<S>-e<E>),
 *   h1 title, og:image poster, .wei-watch-fact[title=السنة/المدة/اللغة],
 *   .wei-watch-rating "8.0/10", a.wei-watch-category, plot in
 *   .wei-story p.alpha-import-plot, cast .wei-series-cast li.
 * - Series page: /series/<slug>, season tabs nav.wei-tabs a
 *   (?season=N), episodes .wei-episode-grid a[href=/watch/<slug>-sS-eE].
 * - Playback: button[data-server] embed URLs under "سيرفرات المشاهدة"
 *   (abyssplayer, turboembed, anafast, vidspeeds, vidoba, forafile,
 *   byselapuix, savefiles, uqload, vidmoly on the inspected film;
 *   vidspeed, vidoba, vidsp, arabveturk, cimalight, uqload on the
 *   inspected episode). Embeds are scraped ourselves first (direct or
 *   packed-JS m3u8/mp4 — vidspeeds master verified with real 360p+480p
 *   variants, uqload with 360p+720p), built-in extractors only after.
 *   Byse hosts (human verification) are skipped, never bypassed.
 */
class WeCimaProvider : MainAPI() {
    override var mainUrl = Utils.MAIN_URL
    override var name = "wecima_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "/" to "جديد الموقع",
        "/movies" to "أحدث الأفلام",
        "/moslslat" to "أحدث المسلسلات والحلقات",
        "/category/افلام-اجنبى-مترجم-22" to "أفلام أجنبي",
        "/category/أفلام-عربى-اون-لاين-24" to "أفلام عربي",
        "/category/افلام-هندي-29" to "أفلام هندي",
        "/category/افلام-تركية-26" to "أفلام تركية",
        "/category/افلام-اسيوية-55" to "أفلام آسيوية",
        "/category/افلام-انمي-23" to "أفلام أنمي",
        "/category/انمى-وكرتون-8" to "أنمي وكرتون",
        "/category/مسلسلات-أجنبية-17" to "مسلسلات أجنبية",
        "/category/مسلسلات-عربية-3" to "مسلسلات عربية",
        "/category/مسلسلات-تركية-2026-مترجمة-ومدبلجة-16" to "مسلسلات تركية 2026",
        "/category/مسلسلات-رمضان-2026-14" to "مسلسلات رمضان 2026",
        "/category/مسلسلات-كورية-27" to "مسلسلات كورية",
        "/category/مسلسلات-اسيوية-9" to "مسلسلات آسيوية",
        "/category/مسلسلات-هندية-13" to "مسلسلات هندية",
        "/category/برامج-تلفزيون-11" to "برامج تلفزيون"
    )

    private fun pageHeaders(referer: String = mainUrl): Map<String, String> {
        return mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to Utils.encodeUrl(referer),
            "Accept-Language" to "ar-EG,ar;q=0.9,en;q=0.8"
        )
    }

    private suspend fun fetchDocument(url: String, referer: String = mainUrl): Document {
        val target: String = Utils.encodeUrl(Utils.normalizeUrl(url))
        return app.get(target, headers = pageHeaders(referer)).document
    }

    private fun pagedUrl(path: String, page: Int): String {
        val base: String = if (path.startsWith("http")) path else mainUrl + path
        if (page <= 1) return base
        return base + (if (base.contains("?")) "&page=$page" else "?page=$page")
    }

    // ---------- Cards ----------

    private val episodeSlugRegex = Regex("""-s(\d+)-e(\d+)(?:[/?#]|$)""")

    private fun typeFrom(url: String, title: String, genre: String?): TvType {
        val g: String = genre.orEmpty()
        return when {
            title.contains("انمي") || title.contains("أنمي") ||
                g.contains("انمي") || g.contains("أنمي") || g.contains("كرتون") -> TvType.Anime
            url.contains("/series/") || episodeSlugRegex.containsMatchIn(url) ||
                title.startsWith("مسلسل") -> TvType.TvSeries
            else -> TvType.Movie
        }
    }

    private fun cleanTitle(raw: String): String {
        return raw.trim()
            .replace(Regex("""^(فيلم|مسلسل|انمي|أنمي|برنامج)\s+"""), "")
            .replace(Regex("""\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل|اون لاين)\s*$"""), "")
            .trim()
            .ifBlank { raw.trim() }
    }

    private fun cardToSearchResponse(card: Element): SearchResponse? {
        val href: String = card.absUrl("href").ifBlank { card.attr("href") }
        if (href.isBlank()) return null
        val url: String = Utils.normalizeUrl(href)
        if (!url.contains("/watch/") && !url.contains("/series/")) return null

        val rawTitle: String = card.selectFirst(".wei-card-caption span")?.text()?.trim()
            ?: card.selectFirst(".wei-card-caption")?.text()?.trim()
            ?: card.attr("title").trim()
        if (rawTitle.isBlank()) return null
        val title: String = cleanTitle(rawTitle)

        val img: Element? = card.selectFirst("img")
        val poster: String? = img?.absUrl("src")?.takeIf { it.isNotBlank() }
            ?: img?.attr("data-src")?.trim()?.takeIf { it.isNotBlank() }
                ?.let { Utils.resolveUrl(mainUrl, it) }
        val year: Int? = card.selectFirst(".wei-card-caption small")?.text()?.trim()?.toIntOrNull()
            ?: Utils.yearFromText(rawTitle)
        val rating: Double? = card.selectFirst(".wei-card-rating b")?.text()?.trim()?.toDoubleOrNull()
        val score = rating?.takeIf { it in 0.1..10.0 }?.let { Score.from10(it) }
        val genre: String? = card.selectFirst(".wei-card-genre")?.text()?.trim()
        val badge: String? = card.selectFirst(".wei-card-badges span")?.text()?.trim()
        val quality: SearchQuality? = when {
            badge == null -> null
            badge.contains("1080") || badge.contains("720") -> SearchQuality.HD
            badge.contains("480") || badge.contains("360") -> SearchQuality.SD
            badge.contains("CAM", ignoreCase = true) -> SearchQuality.Cam
            else -> null
        }
        val type: TvType = typeFrom(url, rawTitle, genre)

        return when (type) {
            TvType.Anime -> newAnimeSearchResponse(title, url) {
                posterUrl = poster?.let { Utils.encodeUrl(it) }
                this.year = year
                this.score = score
            }
            TvType.TvSeries -> newTvSeriesSearchResponse(title, url, type) {
                posterUrl = poster?.let { Utils.encodeUrl(it) }
                this.year = year
                this.score = score
                this.quality = quality
            }
            else -> newMovieSearchResponse(title, url, type) {
                posterUrl = poster?.let { Utils.encodeUrl(it) }
                this.year = year
                this.score = score
                this.quality = quality
            }
        }
    }

    private fun parseCards(doc: Document): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        for (card in doc.select("a.wei-card")) {
            val cardElement: Element = card
            val response: SearchResponse = cardToSearchResponse(cardElement) ?: continue
            if (seen.add(response.url)) results.add(response)
        }
        return results
    }

    private fun hasNextPage(doc: Document, page: Int, itemCount: Int): Boolean {
        if (itemCount == 0) return false
        val nextLink: Boolean = doc.select("a[href]").any {
            val href: String = it.attr("href")
            href.contains("page=${page + 1}")
        }
        return nextLink || itemCount >= 12
    }

    // ---------- Main page & search ----------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc: Document = fetchDocument(pagedUrl(request.data, page))
        val items: List<SearchResponse> = parseCards(doc)
        return newHomePageResponse(request, items, hasNextPage(doc, page, items.size))
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val url: String = "$mainUrl/search?q=" + Utils.encodeQuery(query) +
            if (page > 1) "&page=$page" else ""
        val doc: Document = fetchDocument(url)
        val items: List<SearchResponse> = parseCards(doc)
        return newSearchResponseList(items, hasNextPage(doc, page, items.size))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return search(query, 1).items
    }

    // ---------- Load ----------

    private fun seriesUrlFromEpisode(episodeUrl: String): String? {
        val path: String = episodeUrl.substringBefore('?').substringBefore('#').trimEnd('/')
        val slug: String = path.substringAfterLast('/')
        val m = Regex("""^(.+)-s\d+-e\d+$""").find(slug) ?: return null
        return "$mainUrl/series/${m.groupValues[1]}"
    }

    private fun parseEpisodesFrom(doc: Document, poster: String?, into: MutableMap<Pair<Int, Int>, Episode>) {
        for (anchor in doc.select(".wei-episode-grid a[href], .wei-episode-buttons a[href]")) {
            val anchorElement: Element = anchor
            val href: String = anchorElement.absUrl("href").ifBlank { anchorElement.attr("href") }
            if (href.isBlank()) continue
            val url: String = Utils.normalizeUrl(href)
            val m = episodeSlugRegex.find(url) ?: continue
            val season: Int = m.groupValues[1].toIntOrNull() ?: continue
            val episode: Int = m.groupValues[2].toIntOrNull() ?: continue
            val key: Pair<Int, Int> = season to episode
            if (into.containsKey(key)) continue
            into[key] = newEpisode(url) {
                name = "الحلقة $episode"
                this.season = season
                this.episode = episode
                posterUrl = poster
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val normalized: String = Utils.normalizeUrl(url)
        // An episode card opens its series page (all seasons/episodes).
        val seriesUrl: String? = seriesUrlFromEpisode(normalized)
        var targetUrl: String = seriesUrl ?: normalized
        var doc: Document = try {
            fetchDocument(targetUrl)
        } catch (e: Exception) {
            if (seriesUrl == null) throw e
            targetUrl = normalized
            fetchDocument(targetUrl)
        }
        // If the guessed series page has no episodes, fall back to the
        // episode page itself rather than showing an empty series.
        if (seriesUrl != null && doc.select(".wei-episode-grid a[href]").isEmpty()) {
            targetUrl = normalized
            doc = fetchDocument(targetUrl)
        }

        val rawName: String = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore('|').trim()
        val name: String = cleanTitle(rawName)
        val poster: String? = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.trim()?.takeIf { it.isNotBlank() }
            ?.let { Utils.encodeUrl(Utils.normalizeUrl(it)) }
            ?: doc.selectFirst(".wei-detail-poster img, .wei-series-poster img")
                ?.absUrl("src")?.takeIf { it.isNotBlank() }
                ?.let { Utils.encodeUrl(Utils.normalizeUrl(it)) }

        fun fact(title: String): String? {
            val el: Element? = doc.selectFirst(".wei-watch-fact[title=$title] bdi")
                ?: doc.selectFirst(".wei-watch-fact[title=$title]")
            return el?.text()?.trim()?.takeIf { it.isNotBlank() }
        }

        val year: Int? = fact("السنة")?.let { Utils.yearFromText(it) } ?: Utils.yearFromText(rawName)
        val duration: Int? = fact("المدة")?.let { text ->
            val parts: List<Int> = text.split(':').mapNotNull { it.trim().toIntOrNull() }
            when (parts.size) {
                3 -> parts[0] * 60 + parts[1]
                2 -> parts[0]
                else -> null
            }
        }
        val rating: Double? = Regex("""(\d+(?:\.\d+)?)\s*/\s*10""")
            .find(doc.selectFirst(".wei-watch-rating")?.text().orEmpty())
            ?.groupValues?.get(1)?.toDoubleOrNull()
        val score = rating?.takeIf { it in 0.1..10.0 }?.let { Score.from10(it) }
        val category: String? = doc.selectFirst("a.wei-watch-category")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
        val plot: String? = doc.selectFirst(".wei-story p.alpha-import-plot")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: doc.select(".wei-story p").map { it.text().trim() }
                .filter { it.length > 60 }.maxByOrNull { it.length }
        val actorNames: List<String> = doc.select(".wei-series-cast li").map { li ->
            val liElement: Element = li
            liElement.ownText().trim().ifBlank {
                liElement.text().replace("تمثيل", "").trim()
            }
        }.filter { it.isNotBlank() }.distinct()
        val tags: List<String> = listOfNotNull(category)
        val recommendations: List<SearchResponse> =
            parseCards(doc).filter { it.url != targetUrl && it.url != normalized }.take(15)

        // Episodes across all season tabs (?season=N), capped for speed.
        val episodeMap = LinkedHashMap<Pair<Int, Int>, Episode>()
        parseEpisodesFrom(doc, poster, episodeMap)
        if (episodeMap.isNotEmpty() || targetUrl.contains("/series/")) {
            val seasonUrls = LinkedHashSet<String>()
            for (tab in doc.select("nav.wei-tabs a[href]")) {
                val tabElement: Element = tab
                val href: String = tabElement.absUrl("href").ifBlank { tabElement.attr("href") }
                if (href.isNotBlank()) seasonUrls.add(Utils.normalizeUrl(href))
            }
            for (seasonUrl in seasonUrls.take(10)) {
                if (seasonUrl == targetUrl) continue
                try {
                    val seasonDoc: Document = fetchDocument(seasonUrl, targetUrl)
                    parseEpisodesFrom(seasonDoc, poster, episodeMap)
                } catch (e: Exception) {
                    // a missing season page must not break the whole load
                }
            }
        }
        val episodes: List<Episode> = episodeMap.values.sortedWith(
            compareBy<Episode> { it.season ?: 0 }.thenBy { it.episode ?: 0 }
        )

        val isSeries: Boolean = episodes.isNotEmpty() || targetUrl.contains("/series/")
        val type: TvType = when {
            rawName.contains("انمي") || rawName.contains("أنمي") ||
                category?.contains("انمي") == true || category?.contains("أنمي") == true ||
                category?.contains("كرتون") == true -> TvType.Anime
            isSeries -> TvType.TvSeries
            else -> TvType.Movie
        }

        return if (isSeries) {
            val finalEpisodes: List<Episode> = episodes.ifEmpty {
                listOf(newEpisode(normalized) { this.name = name; posterUrl = poster })
            }
            newTvSeriesLoadResponse(name, targetUrl, type, finalEpisodes) {
                posterUrl = poster
                this.year = year
                this.plot = plot
                this.score = score
                this.tags = tags
                this.duration = duration
                actors = actorNames.map { ActorData(Actor(it)) }
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(name, targetUrl, type, targetUrl) {
                posterUrl = poster
                this.year = year
                this.plot = plot
                this.score = score
                this.tags = tags
                this.duration = duration
                actors = actorNames.map { ActorData(Actor(it)) }
                this.recommendations = recommendations
            }
        }
    }

    // ---------- Load links ----------

    private fun serverPriority(embedUrl: String): Int {
        val host: String = Utils.originOf(embedUrl).lowercase()
        return when {
            host.contains("vidspeed") -> 0   // verified 360p+480p variants
            host.contains("vidoba") -> 1
            host.contains("uqload") -> 2     // verified 360p+720p variants
            host.contains("anafast") -> 3
            host.contains("vidmoly") -> 4
            host.contains("forafile") -> 5
            host.contains("cimalight") -> 6
            host.contains("arabveturk") -> 7
            host.contains("vidsp") -> 8
            host.contains("abyss") -> 9
            host.contains("turbo") -> 10
            host.contains("savefiles") -> 11
            else -> 50
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl: String = Utils.normalizeUrl(data)
        val doc: Document = try {
            fetchDocument(pageUrl)
        } catch (e: Exception) {
            return false
        }

        data class Server(val label: String, val embedUrl: String)

        val servers = mutableListOf<Server>()
        val seenEmbeds = HashSet<String>()
        for (button in doc.select("button[data-server]")) {
            val buttonElement: Element = button
            val embedUrl: String = buttonElement.attr("data-server").trim()
            if (!embedUrl.startsWith("http")) continue
            if (!seenEmbeds.add(embedUrl)) continue
            // Byse demands human verification; skipped, never bypassed.
            if (EmbedScraper.isHumanVerificationHost(embedUrl)) continue
            val number: String = Regex("""\d+""").find(buttonElement.text())?.value.orEmpty()
            val label: String = Utils.hostLabel(embedUrl) +
                if (number.isNotBlank()) " (سيرفر $number)" else ""
            servers.add(Server(label, embedUrl))
        }
        servers.sortBy { serverPriority(it.embedUrl) }

        // Buffer every candidate first, then filter once at title level:
        // 360/480/720 only, single labeled fallback if nothing <=720 exists.
        val collected = mutableListOf<ExtractorLink>()
        val collect: (ExtractorLink) -> Unit = { collected.add(it) }
        val seen = HashSet<String>()
        var debugServers = 0
        for (server in servers) {
            debugServers++
            try {
                EmbedScraper.resolve(
                    server.label, server.embedUrl, pageUrl, 0, seen,
                    subtitleCallback, collect
                )
            } catch (e: Exception) {
                // one dead server must not kill the rest
            }
        }

        if (collected.isEmpty()) {
            // Last resort: download anchors (same hosts, /d/ forms), capped.
            var probes = 0
            for (anchor in doc.select("a[href]")) {
                if (probes >= 6) break
                val anchorElement: Element = anchor
                if (!anchorElement.text().contains("تحميل")) continue
                val href: String = anchorElement.absUrl("href").ifBlank { anchorElement.attr("href") }
                if (!href.startsWith("http")) continue
                if (EmbedScraper.isHumanVerificationHost(href)) continue
                probes++
                try {
                    EmbedScraper.resolve(
                        Utils.hostLabel(href) + " (تحميل)", href, pageUrl, 0, seen,
                        subtitleCallback, collect
                    )
                } catch (e: Exception) {
                    // ignore dead download hosts
                }
            }
        }

        val finalLinks: List<ExtractorLink> = StreamEmit.selectLinks(collected)
        finalLinks.forEach(callback)

        if (finalLinks.isEmpty()) {
            // DEBUG link only when there are zero stream links.
            callback(
                newExtractorLink(
                    name,
                    "DEBUG: servers=$debugServers collected=${collected.size} url=$pageUrl",
                    pageUrl,
                    ExtractorLinkType.VIDEO
                ) {
                    referer = Utils.encodeUrl(pageUrl)
                    quality = Qualities.Unknown.value
                    headers = pageHeaders(pageUrl)
                }
            )
        }
        return true
    }
}

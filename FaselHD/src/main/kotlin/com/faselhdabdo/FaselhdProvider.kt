package com.faselhdabdo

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
import com.lagradost.cloudstream3.TrailerData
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

class FaselhdProvider : MainAPI() {
    override var mainUrl = Utils.MAIN_URL
    override var name = "faselhd_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "/movies" to "الأفلام",
        "/series" to "المسلسلات",
        "/recent" to "المضاف حديثًا",
        "/trends" to "الأكثر مشاهدة",
        "/category/أفلام-أجنبية/" to "أفلام أجنبية",
        "/category/أفلام-آسيوية/" to "أفلام آسيوية",
        "/category/أفلام-أنمي/" to "أفلام أنمي",
        "/category/مسلسلات-أنمي/" to "مسلسلات أنمي",
        "/category/مسلسلات-أجنبية/" to "مسلسلات أجنبية",
        "/category/مسلسلات-آسيوية/" to "مسلسلات آسيوية"
    )

    private fun pageHeaders(referer: String = mainUrl): Map<String, String> {
        return mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to Utils.encodeUrl(referer),
            "Accept-Language" to "ar,en;q=0.8"
        )
    }

    private suspend fun fetchDocument(url: String, referer: String = mainUrl): Document {
        return app.get(Utils.encodeUrl(Utils.normalizeUrl(url)), headers = pageHeaders(referer)).document
    }

    /**
     * Fetch a page and also return the final URL after redirects.
     * faselhd.online redirects to a rotating vd#### mirror; the final URL's origin
     * is where session cookies live and where /ajax/embed must be POSTed.
     * The mirror host itself is never hardcoded — it is derived at runtime.
     */
    private suspend fun fetchPage(url: String, referer: String = mainUrl): Pair<Document, String> {
        val response = app.get(Utils.encodeUrl(Utils.normalizeUrl(url)), headers = pageHeaders(referer))
        val finalUrl = response.url.ifBlank { Utils.normalizeUrl(url) }
        return response.document to finalUrl
    }

    // ---------- Cards ----------

    private fun isDetailUrl(decodedUrl: String): Boolean {
        val isDetail = decodedUrl.contains("/فيلم-") || decodedUrl.contains("/مسلسل-") || decodedUrl.contains("/انمي-")
        return isDetail && Regex("""-\d+""").containsMatchIn(decodedUrl)
    }

    private fun typeFrom(decodedUrl: String, category: String?): TvType {
        val cat = category.orEmpty()
        return when {
            cat.contains("أنمي") || decodedUrl.contains("/انمي-") -> TvType.Anime
            decodedUrl.contains("/مسلسل-") || cat.contains("مسلسلات") -> TvType.TvSeries
            else -> TvType.Movie
        }
    }

    private fun extractPoster(card: Element): String? {
        // 1) real <img src>
        card.selectFirst("img[src]")?.absUrl("src")?.takeIf { it.isNotBlank() }?.let {
            return Utils.encodeUrl(Utils.normalizeUrl(it))
        }
        // 2) lazy data-src (the /movies card format: div.media-cover[data-src])
        card.selectFirst("[data-src]")?.let { el: Element ->
            val v: String = el.attr("data-src").trim()
            if (v.isNotBlank()) return Utils.encodeUrl(Utils.normalizeUrl(Utils.resolveUrl(mainUrl, v)))
        }
        // 3) data-bg
        card.selectFirst("[data-bg]")?.let { el: Element ->
            val v: String = el.attr("data-bg").trim()
            if (v.isNotBlank()) return Utils.encodeUrl(Utils.normalizeUrl(Utils.resolveUrl(mainUrl, v)))
        }
        // 4) inline style background-image
        for (el in card.select("[style]")) {
            val m = Regex("""url\(\s*['"]?([^'")]+)['"]?\s*\)""").find(el.attr("style"))
            if (m != null) {
                return Utils.encodeUrl(Utils.normalizeUrl(Utils.resolveUrl(mainUrl, m.groupValues[1].trim())))
            }
        }
        // 5) srcset
        card.selectFirst("img[srcset]")?.attr("srcset")?.split(',')?.firstOrNull()?.trim()?.substringBefore(' ')
            ?.takeIf { it.isNotBlank() }?.let {
                return Utils.encodeUrl(Utils.normalizeUrl(Utils.resolveUrl(mainUrl, it)))
            }
        // 6) any cover URL inside the card markup
        val cover = Regex("""(/public/upload/cover/[^\s"'<>]+)""").find(card.html())
        if (cover != null) {
            return Utils.encodeUrl(Utils.normalizeUrl(mainUrl + cover.groupValues[1]))
        }
        return null
    }

    private fun searchQualityFromBadge(badge: String?): SearchQuality? {
        val b = badge?.trim().orEmpty()
        return when {
            b.contains("Ultra", ignoreCase = true) -> SearchQuality.UHD
            b.equals("HD", ignoreCase = true) -> SearchQuality.HD
            b.equals("SD", ignoreCase = true) -> SearchQuality.SD
            b.contains("CAM", ignoreCase = true) -> SearchQuality.Cam
            else -> null
        }
    }

    private fun cardToSearchResponse(card: Element): SearchResponse? {
        val mediaLink = card.selectFirst("a.list-media") ?: card.selectFirst("a[href]") ?: return null
        val href = mediaLink.absUrl("href").ifBlank { mediaLink.attr("href") }
        if (href.isBlank()) return null
        val url = Utils.normalizeUrl(href)
        val decoded = Utils.decodeUrl(url)
        if (!isDetailUrl(decoded)) return null

        val title = card.selectFirst("a.list-title")?.text()?.trim()
            ?: card.selectFirst("h3 a")?.text()?.trim()
            ?: mediaLink.attr("title").trim().ifBlank { null }
            ?: mediaLink.text().trim()
        if (title.isBlank()) return null

        val category = card.selectFirst("a.list-category")?.text()?.trim()
        val type = typeFrom(decoded, category)
        val poster = extractPoster(card)
        val rating = card.selectFirst("div.imdb span")?.text()?.trim()?.toDoubleOrNull()
            ?: Regex("""(\d+(?:\.\d+)?)""").find(card.selectFirst("div.imdb")?.text().orEmpty())?.groupValues?.get(1)?.toDoubleOrNull()
        val year = Utils.yearFromText(title)
        val quality = searchQualityFromBadge(card.selectFirst("div.quality")?.text())
        val score = rating?.takeIf { it in 0.1..10.0 }?.let { Score.from10(it) }

        return when (type) {
            TvType.Anime -> newAnimeSearchResponse(title, url) {
                posterUrl = poster
                this.year = year
                this.score = score
            }
            TvType.TvSeries -> newTvSeriesSearchResponse(title, url, type) {
                posterUrl = poster
                this.year = year
                this.score = score
                this.quality = quality
            }
            else -> newMovieSearchResponse(title, url, type) {
                posterUrl = poster
                this.year = year
                this.score = score
                this.quality = quality
            }
        }
    }

    private fun parseCards(doc: Document): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = HashSet<String>()
        val cards = doc.select("div.list-movie")
        if (cards.isNotEmpty()) {
            for (card in cards) {
                val response = cardToSearchResponse(card) ?: continue
                if (seen.add(response.url)) results.add(response)
            }
            return results
        }
        // Fallback: scan detail anchors and climb to a card-like ancestor.
        for (anchor in doc.select("a[href]")) {
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            if (href.isBlank()) continue
            val url = Utils.normalizeUrl(href)
            if (!isDetailUrl(Utils.decodeUrl(url))) continue
            if (!seen.add(url)) continue
            val ancestor = anchor.parents().firstOrNull { it.selectFirst("img, [data-src], [data-bg]") != null } ?: anchor
            val response = cardToSearchResponse(ancestor) ?: continue
            results.add(response)
        }
        return results
    }

    private fun hasNextPage(doc: Document, page: Int, itemCount: Int): Boolean {
        if (itemCount == 0) return false
        val nextLink = doc.select("a[href]").any { it.attr("href").contains("page=${page + 1}") }
        return nextLink || itemCount >= 20
    }

    // ---------- Main page & search ----------

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data
        val url = mainUrl + Utils.encodeUrl(path) + if (page > 1) "?page=$page" else ""
        val doc = fetchDocument(url)
        val items = parseCards(doc)
        return newHomePageResponse(request, items, hasNextPage(doc, page, items.size))
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val url = "$mainUrl/search?q=" + Utils.encodeQuery(query) + if (page > 1) "&page=$page" else ""
        val doc = fetchDocument(url)
        val items = parseCards(doc)
        return newSearchResponseList(items, hasNextPage(doc, page, items.size))
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return search(query, 1).items
    }

    // ---------- Load ----------

    private val episodeRegex = Regex("""-الموسم-(\d+)-الحلقة-(\d+)-""")

    private fun seriesUrlFromEpisode(episodeUrl: String): String {
        val decoded = Utils.decodeUrl(episodeUrl)
        val base = decoded.substringBefore("-الموسم-")
        return Utils.encodeUrl(Utils.normalizeUrl("$base/"))
    }

    private fun parseEpisodes(doc: Document, poster: String?): List<Episode> {
        val byKey = LinkedHashMap<Pair<Int, Int>, Episode>()
        for (anchor in doc.select("a[href]")) {
            val href = anchor.absUrl("href").ifBlank { anchor.attr("href") }
            if (href.isBlank()) continue
            val url = Utils.normalizeUrl(href)
            val decoded = Utils.decodeUrl(url)
            val m = episodeRegex.find(decoded) ?: continue
            val season = m.groupValues[1].toIntOrNull() ?: continue
            val episode = m.groupValues[2].toIntOrNull() ?: continue
            val key = season to episode
            if (byKey.containsKey(key)) continue
            val text = anchor.text().trim()
            byKey[key] = newEpisode(url) {
                name = if (text.contains("الحلقة")) text else "الحلقة $episode"
                this.season = season
                this.episode = episode
                posterUrl = poster
            }
        }
        return byKey.values.sortedWith(compareBy<Episode> { it.season ?: 0 }.thenBy { it.episode ?: 0 })
    }

    override suspend fun load(url: String): LoadResponse {
        val normalized = Utils.normalizeUrl(url)
        val decodedInput = Utils.decodeUrl(normalized)
        val targetUrl = if (episodeRegex.containsMatchIn(decodedInput)) {
            seriesUrlFromEpisode(normalized)
        } else {
            normalized
        }
        val doc = fetchDocument(targetUrl)

        fun attrText(label: String): String? {
            return doc.select("div.video-attr")
                .firstOrNull { it.selectFirst(".attr")?.text()?.contains(label) == true }
                ?.selectFirst(".text")?.text()?.trim()
        }

        val name = doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore('|').trim()
        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?.let { Utils.encodeUrl(Utils.normalizeUrl(it)) }
            ?: doc.selectFirst("img[src*=upload/cover]")?.absUrl("src")?.takeIf { it.isNotBlank() }
                ?.let { Utils.encodeUrl(Utils.normalizeUrl(it)) }
        val year = attrText("تاريخ الإصدار")?.let { Utils.yearFromText(it) } ?: Utils.yearFromText(name)
        val duration = attrText("مدة الفيديو")?.let { Regex("""\d+""").find(it)?.value?.toIntOrNull() }
        val plot = attrText("ملخص")
        val scoreValue = Regex("""★\s*(\d+(?:\.\d+)?)\s*/\s*10""").find(doc.text())?.groupValues?.get(1)?.toDoubleOrNull()
            ?: Regex("""IMDb[^\d]*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE).find(doc.text())?.groupValues?.get(1)?.toDoubleOrNull()
        val score = scoreValue?.takeIf { it in 0.1..10.0 }?.let { Score.from10(it) }
        val actorNames = doc.select("div.video-attr")
            .firstOrNull { it.selectFirst(".attr")?.text()?.contains("الممثلون") == true }
            ?.select(".text a")?.map { it.text().trim() }?.filter { it.isNotBlank() }
            ?: emptyList()
        val tags = doc.select(".tags a").map { it.text().trim() }.filter { it.isNotBlank() }
        val trailer = doc.selectFirst("a[data-trailer-open]")?.absUrl("href")?.takeIf { it.isNotBlank() }
            ?: Regex("""https://www\.youtube\.com/watch\?v=[\w-]+""").find(doc.html())?.value
        val categoryText = doc.selectFirst("a[href*=category]")?.text()?.trim()
        val recommendations = parseCards(doc).filter { it.url != targetUrl }.take(15)

        val episodes = parseEpisodes(doc, poster)
        val decodedTarget = Utils.decodeUrl(targetUrl)
        val isSeries = episodes.isNotEmpty() || decodedTarget.contains("/مسلسل-")
        val type = when {
            categoryText?.contains("أنمي") == true || decodedTarget.contains("/انمي-") -> TvType.Anime
            isSeries -> TvType.TvSeries
            else -> TvType.Movie
        }

        return if (isSeries) {
            newTvSeriesLoadResponse(name, targetUrl, type, episodes) {
                posterUrl = poster
                this.year = year
                this.plot = plot
                this.score = score
                this.tags = tags
                this.duration = duration
                actors = actorNames.map { ActorData(Actor(it)) }
                this.recommendations = recommendations
                if (!trailer.isNullOrBlank()) trailers = mutableListOf(TrailerData(trailer, null, false))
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
                if (!trailer.isNullOrBlank()) trailers = mutableListOf(TrailerData(trailer, null, false))
            }
        }
    }

    // ---------- Load links ----------

    private data class ServerButton(val name: String, val embedId: String)

    private fun serverPriority(name: String): Int {
        val n = name.lowercase()
        return when {
            n.contains("vinovo") -> 0
            n.contains("lulu") -> 1
            n.contains("vidara") -> 2
            n.contains("mxdrop") -> 3
            n.contains("vidmoly") -> 4
            n.contains("uqload") -> 5
            n.contains("dood") -> 6
            n.contains("byse") -> 99
            else -> 50
        }
    }

    private sealed class EmbedResult {
        data class Iframe(val url: String) : EmbedResult()
        data class Direct(val urls: List<String>) : EmbedResult()
    }

    private suspend fun resolveEmbed(embedId: String, pageUrl: String, siteOrigin: String): EmbedResult? {
        // POST /ajax/embed on the same origin that served the page (after redirects),
        // so session cookies and the POST body survive mirror rotation.
        // Falls back to the canonical origin if the mirror origin returns nothing.
        val origins = listOf(siteOrigin, mainUrl).distinct()
        var fragment = ""
        var usedOrigin = siteOrigin
        for (origin in origins) {
            val headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Referer" to Utils.encodeUrl(pageUrl),
                "Origin" to origin,
                "X-Requested-With" to "XMLHttpRequest"
            )
            fragment = try {
                app.post("$origin/ajax/embed", data = mapOf("id" to embedId), headers = headers).text
            } catch (e: Exception) {
                ""
            }
            if (fragment.isNotBlank()) {
                usedOrigin = origin
                break
            }
        }
        if (fragment.isBlank()) return null
        val doc = org.jsoup.Jsoup.parse(fragment, usedOrigin)
        val iframeSrc = doc.selectFirst("iframe[src]")?.absUrl("src")?.takeIf { it.isNotBlank() }
        if (iframeSrc != null) return EmbedResult.Iframe(iframeSrc)
        val sources = doc.select("video source[src], source[src]")
            .map { it.absUrl("src") }.filter { it.isNotBlank() }
        if (sources.isNotEmpty()) return EmbedResult.Direct(sources)
        val direct = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
            .findAll(fragment).map { it.value }.toList()
        return if (direct.isNotEmpty()) EmbedResult.Direct(direct) else null
    }

    private suspend fun dispatchExtractor(
        embedUrl: String,
        serverName: String,
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val host = Utils.originOf(embedUrl).lowercase()
        return when {
            host.contains("vinovo") -> VinovoExtractor.extract(embedUrl, pageUrl, subtitleCallback, callback)
            // Byse requires human verification before playback; we never bypass it.
            host.contains("byse") -> 0
            host.contains("vidara") || host.contains("pioqthn") ->
                VidaraExtractor.extract(embedUrl, pageUrl, subtitleCallback, callback)
            host.contains("lulu") -> XfsExtractor.extract(embedUrl, pageUrl, "Lulustream", subtitleCallback, callback)
            else -> XfsExtractor.extract(embedUrl, pageUrl, serverName, subtitleCallback, callback)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = Utils.normalizeUrl(data)
        val (doc, finalUrl) = try {
            fetchPage(pageUrl)
        } catch (e: Exception) {
            return false
        }
        // Origin that actually served the page (canonical or current mirror, derived at runtime).
        val siteOrigin = Utils.originOf(finalUrl)

        val servers = doc.select("button[data-embed]").mapNotNull { button ->
            val id = button.attr("data-embed").trim()
            if (!id.matches(Regex("""[1-9]\d*"""))) return@mapNotNull null
            val serverName = button.selectFirst("span.name")?.text()?.trim()
                ?: button.text().trim().ifBlank { "Server" }
            ServerButton(serverName, id)
        }.sortedBy { serverPriority(it.name) }

        // Buffer every link first: the site lists each quality as its own
        // server button (e.g. "FASELHD - Server 1 (1080p)"), so per-server
        // filtering leaks 1080 next to 720/360. Global filter below.
        val collected = mutableListOf<ExtractorLink>()
        val collect: (ExtractorLink) -> Unit = { collected.add(it) }
        var emitted = 0
        if (servers.isNotEmpty()) {
            for (server in servers) {
                if (serverPriority(server.name) >= 99) continue // Byse: human verification, never bypassed
                val result = resolveEmbed(server.embedId, finalUrl, siteOrigin) ?: continue
                emitted += when (result) {
                    is EmbedResult.Iframe -> dispatchExtractor(result.url, server.name, finalUrl, subtitleCallback, collect)
                    is EmbedResult.Direct -> {
                        val headers = StreamEmit.browserHeaders(finalUrl, siteOrigin)
                        var count = 0
                        for (directUrl in result.urls) {
                            count += StreamEmit.emitStream(directUrl, headers, server.name, Utils.qualityHintFromText(server.name), collect)
                        }
                        count
                    }
                }
            }
        } else {
            // Fallback: scan the page HTML for known embed URL patterns.
            val html = doc.html()
            val embedPatterns = listOf(
                Regex("""https?://(?:www\.)?vinovo\.to/e/[\w-]+"""),
                Regex("""https?://(?:www\.)?luluvido\.com/e/[\w-]+"""),
                Regex("""https?://(?:www\.)?vidara\.so/e/[\w-]+"""),
                Regex("""https?://(?:www\.)?mxdrop\.(?:sx|click)/e/[\w-]+"""),
                Regex("""https?://(?:www\.)?vidmoly\.(?:org|to)/embed-[\w-]+\.html"""),
                Regex("""https?://(?:www\.)?uqload\.vc/e/[\w-]+"""),
                Regex("""https?://(?:www\.)?playmogo\.com/e/[\w-]+""")
            )
            val found = LinkedHashSet<String>()
            for (pattern in embedPatterns) {
                for (m in pattern.findAll(html)) found.add(m.value)
            }
            for (embedUrl in found) {
                emitted += dispatchExtractor(embedUrl, "Server", finalUrl, subtitleCallback, collect)
            }
        }

        fun effectiveQuality(link: ExtractorLink): Int =
            if (link.quality > 0) link.quality else Utils.qualityHintFromText(link.name) ?: 0
        val low = collected.filter { effectiveQuality(it) in 1..720 }
        val finalLinks = if (low.isNotEmpty()) {
            low.sortedWith(compareBy<ExtractorLink> { effectiveQuality(it) }.thenBy { it.name })
        } else if (collected.isNotEmpty()) {
            val lowest = collected.minWithOrNull(
                compareBy<ExtractorLink> { val q = effectiveQuality(it); if (q <= 0) Int.MAX_VALUE else q }
            )!!
            // StreamEmit already labels >720/unknown links "(fallback)".
            listOf(lowest)
        } else emptyList()
        finalLinks.forEach(callback)

        if (finalLinks.isEmpty()) {
            // DEBUG link is shown only when there are no stream links at all.
            callback(
                newExtractorLink("faselhd_abdo", "DEBUG", pageUrl, ExtractorLinkType.VIDEO) {
                    referer = Utils.encodeUrl(pageUrl)
                    quality = Qualities.Unknown.value
                    headers = pageHeaders(pageUrl)
                }
            )
            return true
        }
        return true
    }
}

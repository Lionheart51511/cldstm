package com.cimanowtv

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * CimaNow (cimanow.cc) — WordPress site, inspected live Dec 2026.
 *
 * - Catalog home is /home/ (root / is a subscription landing page).
 * - Listings: /%D8%A7%D9%84%D8%A7%D8%AD%D8%AF%D8%AB/ (latest), /category/%D8%A7%D9%84%D8%A7%D9%81%D9%84%D8%A7%D9%85/, /category/%D8%A7%D9%84%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA/,
 *   /category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A7%D9%86%D9%85%D9%8A/ — pagination <listing>/page/<n>/, 30 cards/page.
 * - Search: WordPress /?s=<query>. A hero slider renders above results,
 *   so cards are scoped to section.posts.
 * - Cards: article.post > a wrapping badge <ul> + poster <img>. The full
 *   title is in img[alt]; li.title holds GENRES, li.year the year,
 *   li.episode the episode number. Posters live on media6.cimanow.cc.
 * - Detail: h1 title, plot in li.story, duration like "03:17 ساعة".
 *   Season pages are /selary/<slug>/ with episode links in section#details;
 *   episode slugs contain ج<season>-ح<episode>.
 * - Watch button href is an ad interstitial
 *   (rm.freex2line.online/loadon/?link=<base64>) whose base64 decodes to
 *   <detail-url>watching/. That page is referer/cookie gated and its
 *   server embeds could not be verified live, so loadLinks replicates
 *   the flow (decode link, fetch /watching/ with interstitial referer,
 *   collect iframes, data attributes, onclick and script URLs) defensively.
 */
class CimaNowTvProvider : MainAPI() {
    override var mainUrl = "https://cimanow.cc"
    override var name = "cimanowtv_abdo"
    override var lang = "ar"

    // Must stay in sync with tvTypes in CimaNow/build.gradle.kts.
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    // cimanow.cc sits behind Cloudflare; plain requests get a challenge
    // page with no cards, so every request goes through CloudflareKiller.
    private val interceptor = CloudflareKiller()

    override val hasMainPage = true
    override val hasDownloadSupport = true

    override val mainPage = mainPageOf(
        "$mainUrl/%D8%A7%D9%84%D8%A7%D8%AD%D8%AF%D8%AB/" to "الأحدث",
        "$mainUrl/category/%D8%A7%D9%84%D8%A7%D9%81%D9%84%D8%A7%D9%85/" to "الأفلام",
        "$mainUrl/category/%D8%A7%D9%84%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA/" to "المسلسلات",
        "$mainUrl/category/%D8%A7%D9%81%D9%84%D8%A7%D9%85-%D8%A7%D8%AC%D9%86%D8%A8%D9%8A%D8%A9/" to "أفلام أجنبية",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A7%D9%86%D9%85%D9%8A/" to "أنمي",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else "${request.data}page/$page/"
        val document = app.get(url, referer = "$mainUrl/home/", interceptor = interceptor).document
        val home = document.selectCards()
        return newHomePageResponse(request.name, home, hasNext = home.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val document = app.get("$mainUrl/?s=$encoded", referer = "$mainUrl/home/", interceptor = interceptor).document
        return document.selectCards()
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url, referer = "$mainUrl/home/", interceptor = interceptor).document

        val rawTitle = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val title = cleanTitle(rawTitle)
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?: document.select("main > img, article img, img")
                .mapNotNull { it.posterUrl() }
                .firstOrNull { !it.contains("لوجو") && !it.contains("%d9%84%d9%88%d8%ac%d9%88") }
        val plot = document.selectFirst("li.story")?.text()
            ?.replace("**", "")?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[name=description]")?.attr("content")
                ?.trim()?.takeIf { it.isNotEmpty() }
            ?: Regex("""عن المحتوى\s*:\s*(.{40,}?)(?=\s{2,}|$)""")
                .find(document.text())?.groupValues?.get(1)?.trim()
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        val duration = DURATION_REGEX.find(document.text())?.let {
            val h = it.groupValues[1].toIntOrNull() ?: 0
            val m = it.groupValues[2].toIntOrNull() ?: 0
            (h * 60 + m).takeIf { total -> total > 0 }
        }
        val tags = document.select("li.title").firstOrNull()?.text()
            ?.split("،", ",")?.map { it.trim() }?.filter { it.isNotEmpty() }
        val recommendations = document.selectCards()
            .filter { it.url != url }
            .distinctBy { it.url }
            .take(20)

        val episodes = document.episodes()
        val type = typeOf(rawTitle, url)

        return if (episodes.isNotEmpty() || type == TvType.TvSeries) {
            val episodeList = episodes.ifEmpty {
                listOf(newEpisode(url) { this.name = title; this.episode = 1 })
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodeList) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.duration = duration
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, type, url) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.duration = duration
                this.recommendations = recommendations
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val detail = app.get(data, referer = "$mainUrl/home/", interceptor = interceptor).document

        // Candidates on the detail page itself, then on the gated
        // /watching/ page reached through the interstitial mechanism.
        val candidates = linkedSetOf<String>()
        candidates += detail.serverCandidates()

        // Walk the interstitial chain: the gate requires ?token=<sha256>
        // plus a freex2line referer. Fetching the interstitial pages may
        // reveal the tokenized watching URL in their scripts/links.
        val interstitialUrls = detail.select("a[href*=freex2line], a[href*=loadon]")
            .map { it.attr("href") }
        var tokenWatching: String? = null
        for (start in interstitialUrls) {
            var current: String? = start
            repeat(4) {
                val page = runCatching {
                    app.get(current!!, referer = enc(data), interceptor = interceptor)
                }.getOrNull() ?: return@repeat
                val text = page.text
                val tokenMatch = Regex("""watching/\?token=[a-f0-9]{32,}""").find(text)
                if (tokenMatch != null) {
                    tokenWatching = data.trimEnd('/') + "/" + tokenMatch.value
                    return@repeat
                }
                current = Regex("""https?://[^\s"'<>]+""").findAll(text)
                    .map { it.value }
                    .firstOrNull {
                        it.contains("freex2line") || it.contains("href.li") ||
                            it.contains("redirectingfree") || it.contains("blog-post")
                    } ?: return@repeat
            }
            if (tokenWatching != null) break
        }

        // Real-browser path: load the interstitial in a WebView, auto-click
        // the download/watch button after its countdown, and intercept the
        // tokenized /watching/ navigation (or a direct embed request).
        if (tokenWatching == null && interstitialUrls.isNotEmpty()) {
            val resolver = WebViewResolver(
                interceptUrl = Regex("""watching/\?token=|filemoon|forafile|ok\.ru|vk\.com|vkvideo"""),
                script = """
                    setInterval(function() {
                      var b = document.querySelector('#downloadbtn, .downloadbtn, a[href*="watching"]');
                      if (b) { b.click(); }
                    }, 2000);
                """.trimIndent(),
                timeout = 45_000L,
            )
            val resolved = runCatching {
                resolver.resolveUsingWebView(interstitialUrls.first(), referer = data)
            }.getOrNull()
            val hit = resolved?.first?.url?.toString()
            if (hit != null && hit.contains("watching")) {
                tokenWatching = hit
            } else if (hit != null) {
                candidates += hit
            }
            resolved?.second?.forEach { req ->
                val u = req.url.toString()
                if (u.contains("watching") && tokenWatching == null) tokenWatching = u
                else if (!u.contains("freex2line")) candidates += u
            }
        }

        val watchingUrl = tokenWatching ?: detail.watchingUrl(data)
        if (watchingUrl != null) {
            val referers = listOf(
                "https://rm.freex2line.online/2020/02/blog-post.html/",
                "https://web.freex2line.online/",
                "https://rm.freex2line.online/",
                "https://www.freex2line.online/2020/02/blog-post.html/",
                enc(data),
                "$mainUrl/home/",
            )
            for (referer in referers) {
                val watching = runCatching {
                    app.get(
                        watchingUrl,
                        headers = mapOf("Referer" to referer),
                        interceptor = interceptor,
                    ).document
                }.getOrNull() ?: continue
                val foundHere = watching.serverCandidates()
                if (foundHere.isNotEmpty()) {
                    candidates += foundHere
                    break
                }
            }
        }

        val seen = linkedSetOf<String>()
        for (candidate in candidates) {
            val lower = candidate.lowercase()
            val label = shortHost(candidate)
            when {
                lower.contains(".m3u8") || lower.contains(".mp4") -> {
                    if (emitStream(label, candidate, data, callback, seen,
                            qualityHint = qualityOf(candidate)) > 0) {
                        found = true
                    }
                }
                else -> {
                    val collected = mutableListOf<ExtractorLink>()
                    val ok = runCatching {
                        loadExtractor(candidate, enc(data), subtitleCallback) {
                            collected += it
                        }
                    }.getOrDefault(false)
                    if (expandLinks(label, collected, data, callback, seen) > 0 || ok) {
                        found = true
                    }
                }
            }
        }
        return found
    }


    /** Percent-encode non-ASCII so Arabic slugs are legal in headers. */
    private fun enc(url: String): String {
        val sb = StringBuilder()
        for (b in url.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if (c < 128) sb.append(c.toChar())
            else sb.append('%').append(String.format("%02X", c))
        }
        return sb.toString()
    }

    private fun shortHost(url: String): String =
        url.substringAfter("://").substringBefore("/").substringBefore(":")
            .removePrefix("www.").substringBefore(".")
            .ifBlank { name }

    /**
     * Emit a stream link. For HLS masters: original as "Auto" first
     * (the previously working link), then one link per #EXT-X-STREAM-INF
     * variant labeled with its height, highest first, max 6.
     * Same implementation as qfilm_abdo / egybest_2_abdo v2.
     */
    private suspend fun emitStream(
        label: String,
        streamUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>,
        headers: Map<String, String> = emptyMap(),
        qualityHint: Int = 0,
        extractorData: String? = null,
        audioTracks: List<com.lagradost.cloudstream3.AudioFile> = emptyList()
    ): Int {
        if (!seen.add(streamUrl)) return 0
        val safeHeaders = headers.mapValues { (k, v) ->
            if (k.equals("Referer", ignoreCase = true)) enc(v) else v
        }
        val isM3u8 = streamUrl.lowercase().contains(".m3u8")
        callback(
            newExtractorLink(
                name, "$label Auto", streamUrl,
                if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = enc(referer)
                if (qualityHint > 0) this.quality = qualityHint
                if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                this.extractorData = extractorData
                if (audioTracks.isNotEmpty()) this.audioTracks = audioTracks
            }
        )
        if (!isM3u8) return 1
        var emitted = 1
        val playlist = runCatching {
            app.get(streamUrl, referer = enc(referer), headers = safeHeaders).text
        }.getOrNull() ?: return emitted
        if (!playlist.contains("#EXT-X-STREAM-INF")) return emitted
        val variants = mutableListOf<Pair<Int, String>>()
        val lines = playlist.lines()
        for (i in lines.indices) {
            val line = lines[i].trim()
            if (!line.startsWith("#EXT-X-STREAM-INF")) continue
            val height = Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                ?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val uri = lines.drop(i + 1).firstOrNull {
                it.isNotBlank() && !it.startsWith("#")
            }?.trim() ?: continue
            val resolved = runCatching {
                java.net.URL(java.net.URL(streamUrl), uri).toString()
            }.getOrNull() ?: continue
            variants += height to resolved
        }
        for ((height, variantUrl) in variants
            .distinctBy { it.second }
            .sortedByDescending { it.first }
            .take(6)
        ) {
            if (!seen.add(variantUrl)) continue
            callback(
                newExtractorLink(
                    name, "$label ${height}p", variantUrl, ExtractorLinkType.M3U8
                ) {
                    this.referer = enc(referer)
                    this.quality = height
                    if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                    this.extractorData = extractorData
                    if (audioTracks.isNotEmpty()) this.audioTracks = audioTracks
                }
            )
            emitted++
        }
        return emitted
    }

    /**
     * Expand links collected from loadExtractor: HLS masters go through
     * emitStream (Auto + quality variants, headers preserved), other
     * links pass through unchanged apart from an encoded referer.
     */
    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        var emitted = 0
        for (link in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                emitted += emitStream(
                    label.ifBlank { link.name }, link.url,
                    link.referer.ifBlank { fallbackReferer }, callback, seen,
                    link.headers, link.quality, link.extractorData, link.audioTracks
                )
            } else if (seen.add(link.url)) {
                link.referer = enc(link.referer.ifBlank { fallbackReferer })
                callback(link)
                emitted++
            }
        }
        return emitted
    }

    // ---------------------------------------------------------------- cards

    private fun Document.selectCards(): List<SearchResponse> {
        // Scope to section.posts: a hero slider with featured cards renders
        // above listing/search results and must not leak into results.
        val cards: List<Element> = select("section.posts article.post a[href]").toList()
            .ifEmpty { select("article.post a[href]").toList() }
            .ifEmpty {
                // Broad fallback: any link wrapping an uploads poster whose
                // alt is a full title, excluding nav/category links.
                val fallback = mutableListOf<Element>()
                for (el in select("a[href]:has(img)")) {
                    val href: String = el.attr("href")
                    val img = el.selectFirst("img")
                    if (href.startsWith(mainUrl) && !href.contains("/category/") &&
                        img != null &&
                        (img.attr("data-src") + img.attr("src")).contains("wp-content/uploads") &&
                        img.attr("alt").isNotBlank()
                    ) {
                        fallback += el
                    }
                }
                fallback
            }
        return cards.mapNotNull { it.toSearchResponse() }.distinctBy { it.url }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = fixUrlNull(attr("href"))?.takeIf { it.startsWith(mainUrl) } ?: return null
        val img = selectFirst("img") ?: return null
        val rawTitle = img.attr("alt").trim().takeIf { it.isNotEmpty() }
            ?: attr("title").trim().takeIf { it.isNotEmpty() }
            ?: return null
        val title = cleanTitle(rawTitle)
        val poster = img.posterUrl()
        val year = selectFirst("li.year")?.text()?.let {
            YEAR_REGEX.find(it)?.value?.toIntOrNull()
        } ?: YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()

        return when (typeOf(rawTitle, href)) {
            TvType.TvSeries -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
            TvType.Anime -> newMovieSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
                this.year = year
            }
            else -> newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    /** Real poster URL (media6.cimanow.cc uploads), skipping placeholders. */
    private fun Element.posterUrl(): String? {
        val candidates = listOf(
            attr("data-src"), attr("data-lazy-src"), attr("data-original"),
            attr("srcset").substringBefore(" "), attr("src"),
        ).filter { it.isNotBlank() }
        val real = candidates.firstOrNull { it.contains("wp-content/uploads") }
            ?: candidates.firstOrNull { !it.contains("placeholder", ignoreCase = true) }
        return fixUrlNull(real)
    }

    /** "فيلم Avatar 2025 مترجم" -> "Avatar" */
    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("""^(فيلم|مسلسل|برنامج|مسرحية|حفلة)\s+"""), "")
        .replace(Regex("""\s+(مترجم|مترجمة|مدبلج|مدبلجة)\s*$"""), "")
        .replace(Regex("""\s+(19|20)\d{2}\s*$"""), "")
        .trim()
        .ifEmpty { raw.trim() }

    private fun typeOf(title: String, url: String): TvType {
        val decoded = runCatching { java.net.URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)
        return when {
            decoded.contains("انمي") || title.contains("انمي") -> TvType.Anime
            title.startsWith("مسلسل") || title.startsWith("برنامج") ||
                decoded.contains("/selary/") || decoded.contains("مسلسل") ||
                EPISODE_SLUG_REGEX.containsMatchIn(decoded) -> TvType.TvSeries
            else -> TvType.Movie
        }
    }

    // --------------------------------------------------------------- detail

    private fun Document.episodes() =
        select("section#details a[href], .seasons a[href]")
            .mapNotNull { link ->
                val href = fixUrlNull(link.attr("href")) ?: return@mapNotNull null
                val decoded = runCatching {
                    java.net.URLDecoder.decode(href, "UTF-8")
                }.getOrDefault(href)
                val match = EPISODE_SLUG_REGEX.find(decoded)
                val number = match?.groupValues?.get(2)?.toIntOrNull()
                    ?: EPISODE_TEXT_REGEX.find(link.text())?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                val season = match?.groupValues?.get(1)?.toIntOrNull() ?: 1
                newEpisode(href) {
                    this.name = "الحلقة $number"
                    this.episode = number
                    this.season = season
                }
            }
            .distinctBy { it.season to it.episode }
            .sortedWith(compareBy({ it.season }, { it.episode }))

    // -------------------------------------------------------------- servers

    /**
     * The watch button points at an ad interstitial whose base64 `link`
     * parameter decodes to <detail-url>watching/. Fall back to appending
     * watching/ to the detail URL.
     */
    private fun Document.watchingUrl(detailUrl: String): String? {
        for (link in select("a[href*=freex2line], a[href*=loadon]")) {
            val href = link.attr("href")
            val encoded = href.substringAfter("link=", "").substringBefore("&")
            if (encoded.isNotEmpty()) {
                val decoded = runCatching {
                    val base64 = java.net.URLDecoder.decode(encoded, "UTF-8")
                    String(android.util.Base64.decode(base64, android.util.Base64.DEFAULT))
                }.getOrNull()
                if (decoded != null && decoded.startsWith("http")) return decoded
            }
        }
        return detailUrl.trimEnd('/') + "/watching/"
    }

    private fun Document.serverCandidates(): List<String> {
        val candidates = linkedSetOf<String>()

        select("iframe[src], embed[src], video[src], source[src]").forEach { el ->
            fixUrlNull(el.attr("src"))?.let { candidates += it }
        }

        for (el in select("[data-src], [data-url], [data-link], [data-embed], [data-video], [onclick]")) {
            for (attr in el.attributes()) {
                URL_REGEX.findAll(attr.value).forEach { candidates += it.value }
            }
        }

        select("a[href]").forEach { el ->
            val href: String = el.attr("href")
            if (href.startsWith("http") && !href.startsWith(mainUrl)) {
                candidates += fixUrl(href)
            }
        }

        for (script in select("script")) {
            for (match in URL_REGEX.findAll(script.data())) {
                val u = match.value
                if (u.contains(".m3u8") || u.contains(".mp4") ||
                    u.contains("embed") || u.contains("player")
                ) {
                    candidates += u.replace("\\/", "/")
                }
            }
        }

        return candidates.filter { candidate ->
            val lower = candidate.lowercase()
            !lower.contains("wp-content/uploads") &&
                !lower.contains("freex2line") &&
                !lower.endsWith(".jpg") && !lower.endsWith(".png") &&
                !lower.contains("facebook.com") && !lower.contains("twitter.com") &&
                !lower.contains("t.me/") && !lower.contains("youtube.com") &&
                !lower.contains("1xbet") && !lower.contains("1xlite")
        }
    }

    private fun qualityOf(url: String): Int =
        QUALITY_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    companion object {
        private val YEAR_REGEX = Regex("""\b(19|20)\d{2}\b""")
        private val DURATION_REGEX = Regex("""(\d+):(\d{2})\s*ساعة""")
        private val EPISODE_SLUG_REGEX = Regex("""ج(\d+)-ح(\d+)""")
        private val EPISODE_TEXT_REGEX = Regex("""(?:الحلقة\s*)?(\d{1,3})\s*/""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        private val URL_REGEX = Regex("""https?://[^\s"'<>\\)]+""")
    }
}

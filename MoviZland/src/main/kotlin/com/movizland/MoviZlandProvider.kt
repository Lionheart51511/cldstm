package com.movizland

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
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
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * MoviZland (movizland.tv) — inspected 2026-12-13 from raw HTML (curl).
 *
 * - No login/paywall/Cloudflare gate on home, sections, detail or watch
 *   pages (all 200). NOTE: the WordPress search form target /?s=<q> IS
 *   Cloudflare-challenged (403 "Just a moment..."), but the pretty
 *   /search/<query>/ route returns real results (200) and is used here,
 *   with /wp-json/wp/v2/search as a poster-less fallback.
 * - Sections (30 cards/page, pagination /page/<n>/): /aflam/,
 *   /mosalsalat/ and /aflam|mosalsalat/{arabic,foreign,turkish,indian,
 *   anime}/ — each verified to return 30 archive cards.
 * - Cards: article.archive-card[data-url][data-title][data-image] >
 *   a.archive-card-link > img + h2.archive-card-title +
 *   .archive-card-status (year or "آخر حلقة: N"). Search cards:
 *   article.search-card > a.search-card-image[href] > img +
 *   h2.search-card-title a. Related: article.related-card (same data-*).
 * - Movie detail is a root Arabic slug; series live at
 *   /series/<slug>/ (taxonomy page) and each episode is its own root
 *   post. Both detail kinds carry a.episode-card links to episode posts
 *   (.episode-number = episode no; season is in the slug/title text,
 *   e.g. الموسم الاول الحلقة 5). Detail metadata: h1/.detail-title,
 *   .detail-meta .rating, .detail-story/.video-description,
 *   a.cat-item + .detail-genres a, og:image poster.
 * - Playback: detail "مشاهدة الآن" -> <detail>/watch/. Watch page lists
 *   button.server-card[data-src=<embed>] (.server-text strong = name,
 *   e.g. سيرفر 12; 5 servers on the inspected movie, 14 on the inspected
 *   episode: 1vid, vidspeed, hgcloud, vk, mxdrop, ok.ru, vidmoly, voe,
 *   uqload, mixdrop, ...) plus iframe#videoPlayer[data-src] = first
 *   server. Download sources: a.download-item[href] > span (host) +
 *   strong (quality, e.g. 1080p); 8 on the movie, 18 on the episode.
 * - Embed pages hide the stream in Dean Edwards packed JS; unpacking
 *   1vid/vidspeed embeds yielded real master.m3u8 URLs (verified).
 */
class MoviZlandProvider : MainAPI() {
    override var mainUrl = "https://movizland.tv"
    override var name = "movizland_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/aflam/" to "أحدث الأفلام",
        "$mainUrl/mosalsalat/" to "أحدث المسلسلات",
        "$mainUrl/aflam/foreign/" to "أفلام أجنبي",
        "$mainUrl/aflam/arabic/" to "أفلام عربي",
        "$mainUrl/aflam/turkish/" to "أفلام تركي",
        "$mainUrl/aflam/indian/" to "أفلام هندي",
        "$mainUrl/aflam/anime/" to "أفلام أنمي",
        "$mainUrl/mosalsalat/foreign/" to "مسلسلات أجنبي",
        "$mainUrl/mosalsalat/arabic/" to "مسلسلات عربي",
        "$mainUrl/mosalsalat/turkish/" to "مسلسلات تركي",
        "$mainUrl/mosalsalat/anime/" to "أنمي مترجم",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url: String = if (page <= 1) request.data
        else request.data.trimEnd('/') + "/page/$page/"
        val document: Document = app.get(url, referer = "$mainUrl/").document
        val items: List<SearchResponse> = document.parseCards()
        return newHomePageResponse(request.name, items, hasNext = items.size >= 20)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded: String = URLEncoder.encode(query.trim(), "UTF-8").replace("+", "%20")
        val document: Document = app.get(
            "$mainUrl/search/$encoded/", referer = "$mainUrl/"
        ).document
        var results: List<SearchResponse> = document.parseCards()
        if (results.isEmpty()) results = wpJsonSearch(query)
        val q: String = query.lowercase().trim()
        val words: List<String> = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return results.sortedByDescending { r: SearchResponse ->
            val title: String = r.name.lowercase()
            (if (title == q) 200 else 0) + (if (title.contains(q)) 100 else 0) +
                words.count { title.contains(it) } * 10
        }
    }

    /** Fallback if /search/ is ever gated: WP REST search (no posters). */
    private suspend fun wpJsonSearch(query: String): List<SearchResponse> {
        val encoded: String = URLEncoder.encode(query.trim(), "UTF-8")
        val text: String = runCatching {
            app.get(
                "$mainUrl/wp-json/wp/v2/search?search=$encoded&per_page=30",
                referer = "$mainUrl/"
            ).text
        }.getOrNull() ?: return emptyList()
        return WP_JSON_REGEX.findAll(text).mapNotNull { m: MatchResult ->
            val title: String = cleanTitle(unescapeJson(m.groupValues[1]))
            val href: String = fixUrlNull(unescapeJson(m.groupValues[2]))
                ?: return@mapNotNull null
            if (title.isEmpty() || !href.startsWith(mainUrl)) return@mapNotNull null
            toSearchResponse(title, href, null, yearOf(title))
        }.distinctBy { it.url }.toList()
    }

    private fun unescapeJson(s: String): String =
        s.replace("\\/", "/").replace("\\\"", "\"")
            .replace(Regex("""\\u([0-9a-fA-F]{4})""")) { m: MatchResult ->
                m.groupValues[1].toInt(16).toChar().toString()
            }

    private fun Document.parseCards(): List<SearchResponse> {
        val cards: Elements = select(
            "article.archive-card, article.search-card, article.related-card"
        )
        return cards.mapNotNull { el: Element -> el.toCardResponse() }
            .distinctBy { it.url }
    }

    private fun Element.toCardResponse(): SearchResponse? {
        val dataUrl: String = attr("data-url")
        val link: Element? = selectFirst(
            "a.archive-card-link[href], a.search-card-image[href], " +
                "h2.archive-card-title a[href], h2.search-card-title a[href], a[href]"
        )
        val href: String = fixUrlNull(
            dataUrl.takeIf { it.isNotBlank() } ?: link?.attr("href")
        ) ?: return null
        if (!href.startsWith(mainUrl)) return null
        val rawTitle: String = attr("data-title").trim().takeIf { it.isNotEmpty() }
            ?: selectFirst(".archive-card-title, .search-card-title, .related-card-title")
                ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: link?.attr("title")?.trim()?.takeIf { it.isNotEmpty() }
            ?: selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val title: String = cleanTitle(rawTitle)
        if (title.isEmpty()) return null
        val img: Element? = selectFirst("img")
        val poster: String? = fixUrlNull(
            attr("data-image").takeIf { it.isNotBlank() }
                ?: img?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("src")
        )
        val status: String = selectFirst(".archive-card-status, .related-card-status")
            ?.text()?.trim().orEmpty()
        val year: Int? = yearOf(status) ?: yearOf(rawTitle)
        return toSearchResponse(title, href, poster, year, rawTitle)
    }

    private fun toSearchResponse(
        title: String,
        href: String,
        poster: String?,
        year: Int?,
        rawTitle: String = title
    ): SearchResponse {
        val isSeries: Boolean = href.contains("/series/") ||
            rawTitle.contains("مسلسل") || rawTitle.contains("الحلقة")
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private fun cleanTitle(raw: String): String {
        var title: String = raw.trim()
        // Strip repeated leading مشاهدة/مشاهده (site titles often double it).
        while (true) {
            val stripped: String = title
                .removePrefix("مشاهدة").removePrefix("مشاهده").trim()
            if (stripped == title) break
            title = stripped
        }
        return title.removeSuffix("| موفيز لاند").trim()
    }

    private fun yearOf(text: String): Int? =
        YEAR_REGEX.findAll(text).lastOrNull()?.value?.toIntOrNull()

    override suspend fun load(url: String): LoadResponse {
        val document: Document = app.get(url, referer = "$mainUrl/").document
        val rawTitle: String = document.selectFirst("h1")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst(".detail-title")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: url.substringAfterLast('/')
        val title: String = cleanTitle(rawTitle)
        val poster: String? = document
            .selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
        val plot: String? = document.selectFirst(".detail-story")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst(".video-description")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
        val score: Double? = document.selectFirst(".detail-meta .rating")?.text()
            ?.let { Regex("""\d+(?:\.\d+)?""").find(it)?.value?.toDoubleOrNull() }
            ?.takeIf { it in 0.1..10.0 }
        val year: Int? = document.selectFirst(".detail-meta")?.text()
            ?.let { yearOf(it) } ?: yearOf(rawTitle)
        val tags: List<String> = document.select("a.cat-item, .detail-genres a")
            .map { el: Element -> el.text().trim() }
            .filter { it.isNotEmpty() }.distinct()
        val recommendations: List<SearchResponse> = document.parseCards()
            .filter { it.url != url }

        val episodeLinks: Elements = document.select("a.episode-card[href]")
        val isSeries: Boolean = url.contains("/series/") || episodeLinks.isNotEmpty() ||
            rawTitle.contains("مسلسل") || rawTitle.contains("الحلقة")

        return if (isSeries) {
            val episodes = episodeLinks.mapNotNull { el: Element ->
                val href: String = fixUrlNull(el.attr("href")) ?: return@mapNotNull null
                val decoded: String = runCatching {
                    URLDecoder.decode(href, "UTF-8")
                }.getOrDefault(href)
                val epNo: Int? = el.selectFirst(".episode-number")?.text()?.trim()
                    ?.toIntOrNull()
                    ?: EPISODE_REGEX.find(decoded)?.groupValues?.get(1)?.toIntOrNull()
                val season: Int = seasonOf(decoded)
                newEpisode(href) {
                    this.name = if (epNo != null) "الحلقة $epNo" else "حلقة"
                    this.season = season
                    this.episode = epNo
                    this.posterUrl = poster
                }
            }.distinctBy { it.data }
                .sortedWith(
                    compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE })
                )
            newTvSeriesLoadResponse(
                title, url, TvType.TvSeries,
                episodes.ifEmpty {
                    listOf(newEpisode(url) {
                        this.name = title; this.season = 1; this.episode = 1
                        this.posterUrl = poster
                    })
                }
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score?.let { Score.from10(it) }
                this.recommendations = recommendations
            }
        } else {
            val type: TvType = if (tags.any {
                    it.contains("أنمي") || it.contains("انمي")
                }) TvType.Anime else TvType.Movie
            newMovieLoadResponse(title, url, type, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score?.let { Score.from10(it) }
                this.recommendations = recommendations
            }
        }
    }

    /** Season from slug/title text: الموسم الاول / الموسم 2 / season-2. */
    private fun seasonOf(text: String): Int {
        val m: MatchResult = SEASON_REGEX.find(text) ?: return 1
        val value: String = m.groupValues[1].trim()
        value.toIntOrNull()?.let { return it }
        return SEASON_WORDS[value] ?: 1
    }

    /** Percent-encode non-ASCII so any Arabic slug is legal in headers. */
    private fun enc(url: String): String {
        val sb = StringBuilder()
        for (b in url.toByteArray(Charsets.UTF_8)) {
            val c: Int = b.toInt() and 0xFF
            if (c < 128) sb.append(c.toChar())
            else sb.append('%').append(String.format("%02X", c))
        }
        return sb.toString()
    }

    private val debugLog = mutableListOf<String>()

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        debugLog.clear()
        val detailUrl: String = data.substringBefore("|").trim()
        val watchUrl: String = if (detailUrl.trimEnd('/').endsWith("/watch")) {
            detailUrl.trimEnd('/') + "/"
        } else {
            detailUrl.trimEnd('/') + "/watch/"
        }
        var found: Int = 0
        val seen: MutableSet<String> = linkedSetOf()
        // Buffer every link so low qualities (360/480, the user's most
        // used) can be emitted first instead of buried after 12 servers
        // and 18 download items. Verified 2026-12-13: 360/480 renditions
        // exist only on anafast/vidoba/vidspeeds masters; 1vid/vidmoly
        // carry a single 584-720p variant; downloads are all 1080p.
        val collected: MutableList<ExtractorLink> = mutableListOf()
        val collect: (ExtractorLink) -> Unit = { collected += it }
        try {
            val resp = app.get(watchUrl, referer = enc(detailUrl))
            debugLog += "watch=${resp.code}"
            val document: Document = resp.document

            // Watch servers first: button.server-card[data-src].
            val servers: MutableList<Pair<String, String>> = mutableListOf()
            val serverCards: Elements = document.select("button.server-card[data-src]")
            for (el: Element in serverCards) {
                val embed: String = el.attr("data-src").trim()
                    .replace("&amp;", "&")
                if (embed.isBlank()) continue
                val label: String = el.selectFirst(".server-text strong")?.text()?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: el.attr("aria-label").removePrefix("تشغيل").trim()
                        .takeIf { it.isNotEmpty() }
                    ?: hostOf(embed)
                servers += label to fixUrl(embed)
            }
            val iframeSrc: String = document
                .selectFirst("iframe#videoPlayer[data-src]")?.attr("data-src")
                ?.trim()?.replace("&amp;", "&").orEmpty()
            if (iframeSrc.isNotBlank() &&
                servers.none { it.second == fixUrl(iframeSrc) }
            ) {
                servers.add(0, hostOf(iframeSrc) to fixUrl(iframeSrc))
            }
            debugLog += "servers=${servers.size}"

            // Low-quality hosts first so 360/480 links exist even if a
            // later server is slow or dead.
            val orderedServers: List<Pair<String, String>> = servers.sortedBy { (_, embed) ->
                val host: String = hostOf(embed)
                if (LOW_QUALITY_HOSTS.any { host.contains(it) }) 0 else 1
            }
            for ((label, embed) in orderedServers) {
                found += resolveEmbed(label, embed, watchUrl, 0, subtitleCallback, collect, seen)
            }

            // Download sources: a.download-item (host + quality). All
            // sampled titles carry 1080p only, so cap attempts and try
            // any lower quality first if the site ever adds one.
            val downloadItems: List<Element> = document.select("a.download-item[href]")
                .sortedBy { el: Element ->
                    el.selectFirst("strong")?.text()
                        ?.let { Regex("""(\d{3,4})""").find(it)?.groupValues?.get(1) }
                        ?.toIntOrNull() ?: Int.MAX_VALUE
                }
                .take(8)
            debugLog += "downloads=${downloadItems.size}"
            for (el: Element in downloadItems) {
                val href: String = fixUrlNull(el.attr("href")) ?: continue
                val host: String = el.selectFirst("span")?.text()?.trim()
                    ?.takeIf { it.isNotEmpty() } ?: hostOf(href)
                val quality: Int = el.selectFirst("strong")?.text()
                    ?.let { Regex("""(\d{3,4})""").find(it)?.groupValues?.get(1) }
                    ?.toIntOrNull() ?: 0
                val label: String = if (quality > 0) "$host ${quality}p (تحميل)"
                else "$host (تحميل)"
                found += resolveEmbed(
                    label, href, watchUrl, quality, subtitleCallback, collect, seen
                )
            }
        } catch (e: Exception) {
            debugLog += "EXC ${e.javaClass.simpleName}: ${e.message?.take(80)}"
        }
        // Emit low qualities first (360/480), then Auto, then the rest
        // ascending, so the user's preferred qualities top the list.
        collected.sortedWith(
            compareBy<ExtractorLink> { link: ExtractorLink ->
                val q: Int = effectiveQuality(link)
                when {
                    q in 1..480 -> 0
                    link.name.endsWith("Auto") -> 1
                    q > 480 -> 2
                    else -> 3
                }
            }.thenBy { link: ExtractorLink -> effectiveQuality(link) }
        ).forEach(callback)
        if (found == 0) {
            callback(
                newExtractorLink(
                    name,
                    "DEBUG: ${watchUrl.substringAfter(mainUrl)} " +
                        debugLog.joinToString(" ").take(400),
                    watchUrl, ExtractorLinkType.VIDEO
                ) { this.referer = enc("$mainUrl/") }
            )
        }
        return true
    }

    private fun effectiveQuality(link: ExtractorLink): Int {
        if (link.quality > 0) return link.quality
        return Regex("""(\d{3,4})p""").find(link.name)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun hostOf(url: String): String =
        runCatching { java.net.URL(url).host.removePrefix("www.") }
            .getOrDefault("Server")

    /** Scrape the embed ourselves first; only then built-in extractors. */
    private suspend fun resolveEmbed(
        label: String,
        embed: String,
        referer: String,
        qualityHint: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        var emitted: Int = scrapeEmbed(label, embed, referer, qualityHint, callback, seen)
        if (emitted == 0) {
            val collected: MutableList<ExtractorLink> = mutableListOf()
            runCatching {
                loadExtractor(embed, enc(referer), subtitleCallback) { collected += it }
            }
            emitted = expandLinks(label, collected, referer, qualityHint, callback, seen)
            if (collected.isNotEmpty() || emitted > 0) {
                debugLog += "$label extractor=${collected.size} emitted=$emitted"
            }
        }
        return emitted
    }

    /** Fetch an embed page and pull direct m3u8/mp4 URLs from its scripts,
     *  including Dean Edwards packed JS. Never emits the embed page itself. */
    private suspend fun scrapeEmbed(
        label: String,
        embed: String,
        referer: String,
        qualityHint: Int,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        val resp = runCatching { app.get(embed, referer = enc(referer)) }.getOrNull()
            ?: return 0
        if (resp.code !in 200..299) return 0
        val texts: MutableList<String> = mutableListOf(resp.text)
        unpackPacked(resp.text)?.let { texts += it }
        var emitted: Int = 0
        for (text: String in texts) {
            for (m: MatchResult in STREAM_URL_REGEX.findAll(text)) {
                val streamUrl: String = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')')
                emitted += emitStream(
                    label, streamUrl, embed, qualityHint, callback, seen
                )
            }
        }
        if (emitted > 0) debugLog += "$label streams=$emitted"
        return emitted
    }

    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        qualityHint: Int,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        var emitted: Int = 0
        for (link: ExtractorLink in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                emitted += emitStream(
                    label, link.url, link.referer.ifBlank { fallbackReferer },
                    if (link.quality > 0) link.quality else qualityHint,
                    callback, seen, link.headers, link.extractorData, link.audioTracks
                )
            } else if (seen.add(link.url)) {
                link.referer = enc(link.referer.ifBlank { fallbackReferer })
                if (link.quality <= 0 && qualityHint > 0) link.quality = qualityHint
                callback(link)
                emitted++
            }
        }
        return emitted
    }

    /** Auto link plus every per-variant quality link, lowest first and
     *  one link per height (masters repeat heights per codec), labeled
     *  with the server (and download quality when known). Final list
     *  order is set in loadLinks: 360/480 first, then Auto, then rest. */
    private suspend fun emitStream(
        label: String,
        streamUrl: String,
        referer: String,
        qualityHint: Int = 0,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>,
        headers: Map<String, String> = emptyMap(),
        extractorData: String? = null,
        audioTracks: List<com.lagradost.cloudstream3.AudioFile> = emptyList()
    ): Int {
        if (!seen.add(streamUrl)) return 0
        val safeHeaders: Map<String, String> = headers.mapValues { (k, v) ->
            if (k.equals("Referer", ignoreCase = true)) enc(v) else v
        }
        val isM3u8: Boolean = streamUrl.lowercase().contains(".m3u8")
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
        var emitted: Int = 1
        val playlist: String = runCatching {
            app.get(streamUrl, referer = enc(referer), headers = safeHeaders).text
        }.getOrNull() ?: return emitted
        if (!playlist.contains("#EXT-X-STREAM-INF")) return emitted
        val variants: MutableList<Pair<Int, String>> = mutableListOf()
        val lines: List<String> = playlist.lines()
        for (i: Int in lines.indices) {
            val line: String = lines[i].trim()
            if (!line.startsWith("#EXT-X-STREAM-INF")) continue
            val height: Int = Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                ?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val uri: String = lines.drop(i + 1).firstOrNull {
                it.isNotBlank() && !it.startsWith("#")
            }?.trim() ?: continue
            val resolved: String = runCatching {
                java.net.URL(java.net.URL(streamUrl), uri).toString()
            }.getOrNull() ?: continue
            variants += height to resolved
        }
        for ((height, variantUrl) in variants
            .distinctBy { it.first }
            .sortedBy { it.first }
            .take(10)
        ) {
            if (!seen.add(variantUrl)) continue
            callback(
                newExtractorLink(
                    name, "$label ${height}p", variantUrl, ExtractorLinkType.M3U8
                ) {
                    this.referer = enc(referer)
                    this.quality = height
                    if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                }
            )
            emitted++
        }
        return emitted
    }

    private fun unpackPacked(html: String): String? {
        var searchFrom: Int = 0
        while (true) {
            val splitIdx: Int = html.indexOf(".split('|')", searchFrom)
            if (splitIdx < 0) return null
            searchFrom = splitIdx + 1
            val result: String? = unpackAt(html, splitIdx)
            if (result != null && STREAM_URL_REGEX.containsMatchIn(result)) return result
            if (result != null && html.indexOf(".split('|')", searchFrom) < 0) return result
        }
    }

    private fun unpackAt(html: String, splitIdx: Int): String? {
        val marker: MatchResult = Regex("""',(\d+),(\d+),'""")
            .findAll(html.substring(0, splitIdx)).lastOrNull() ?: return null
        val radix: Int = marker.groupValues[1].toIntOrNull() ?: return null
        val count: Int = marker.groupValues[2].toIntOrNull() ?: return null
        val words: List<String> =
            html.substring(marker.range.last + 1, splitIdx - 1).split('|')
        val payloadStart: Int = html.lastIndexOf("}('", marker.range.first)
        if (payloadStart < 0) return null
        var payload: String = html.substring(payloadStart + 3, marker.range.first)
        fun encode(n: Int): String {
            val chars: String =
                "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
            return if (n < radix) chars[n].toString()
            else encode(n / radix) + chars[n % radix]
        }
        for (i: Int in count - 1 downTo 0) {
            val word: String = words.getOrNull(i).orEmpty()
            if (word.isNotEmpty()) {
                payload = payload.replace(
                    Regex("\\b" + Regex.escape(encode(i)) + "\\b"), word
                )
            }
        }
        return payload
    }

    companion object {
        // Hosts whose masters carry 360/480 renditions (verified
        // 2026-12-13 across 3 movies + 3 episodes).
        private val LOW_QUALITY_HOSTS = listOf("anafast", "vidoba", "vidspeed")
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val SEASON_REGEX = Regex(
            """(?:الموسم|season[-\s]?)\s*(الاول|الأول|الثاني|الثالث|الرابع|الخامس|السادس|السابع|الثامن|التاسع|العاشر|\d+)""",
            RegexOption.IGNORE_CASE
        )
        private val SEASON_WORDS: Map<String, Int> = mapOf(
            "الاول" to 1, "الأول" to 1, "الثاني" to 2, "الثالث" to 3,
            "الرابع" to 4, "الخامس" to 5, "السادس" to 6, "السابع" to 7,
            "الثامن" to 8, "التاسع" to 9, "العاشر" to 10
        )
        private val WP_JSON_REGEX =
            Regex(""""title"\s*:\s*"([^"]+)"\s*,\s*"url"\s*:\s*"([^"]+)"""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
    }
}

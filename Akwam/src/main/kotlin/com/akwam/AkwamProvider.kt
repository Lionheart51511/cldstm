package com.akwam

import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Akwam (اكوام) — current live domain verified 2026-12-15 via web
 * search + curl raw HTML: https://akwam.ss (200, no Cloudflare gate,
 * no login/paywall for browsing or playback). akwam.it is the network
 * portal, akoam.com redirects to old.akwam.ss, akwam.to is parked.
 *
 * - Cards: .entry-box with a[href=/(movie|series|shows)/<id>/<slug>],
 *   title h3.entry-title a, poster img[data-src] (src is a
 *   placeholder), year/genre badges. Sections verified with real
 *   cards: /recent (60), /movies (30), /movies?section=29|30|31|33,
 *   /series (24), /series?section=29|30|32, /shows (24),
 *   /shows?section=43. Pagination ?page=<n> (or &page=<n> when the
 *   section URL already has a query), verified page 2.
 * - Search: /search?q=<query> (form action, verified "Avatar" and
 *   Arabic "المصلحة"), same entry-box cards.
 * - Detail: h1 title, og:image poster, plot in the قصة widget
 *   (div.text-white.font-size-18), genres a[href*=category=],
 *   السنة/مدة in the info list. Series pages list episodes inline
 *   under #series-episodes: a[href=/episode/<id>/<slug>/الحلقة-<n>]
 *   (verified 84 episodes on تل الرياح مدبلج). Shows detail pages
 *   carry watch links directly, like movies.
 * - Playback (verified end to end with curl): detail/episode page
 *   quality tabs (#tab-3=480p, #tab-4=720p, #tab-5=1080p) hold
 *   a.link-show[href=/watch/<linkId>/<titleId>/<slug>]. ONE watch
 *   page contains every quality as direct mp4:
 *   video#player > source[src][size] on *.dl365s.com
 *   (المصلحة: 1080/720/480 sources; Snatchers: two 720 mirrors;
 *   episode 84: single 720). A 480p source answered a Range request
 *   with 206 + ftyp/isom, i.e. a real mp4. Up to 3 watch pages are
 *   fetched for mirror servers; sources are bucketed globally
 *   (360/480/720, real 240p keeps its label, >760 dropped, single
 *   labeled fallback only when nothing <=720 exists). If a watch
 *   page ever has no <source>, embeds are scraped (packed-JS
 *   unpack) before loadExtractor, and the embed page itself is
 *   never emitted as video.
 */
class AkwamProvider : MainAPI() {
    override var mainUrl = "https://akwam.ss"
    override var name = "akwam_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/recent" to "أضيف حديثًا",
        "$mainUrl/movies" to "كل الأفلام",
        "$mainUrl/movies?section=29" to "أفلام عربية",
        "$mainUrl/movies?section=30" to "أفلام أجنبية",
        "$mainUrl/movies?section=31" to "أفلام هندية",
        "$mainUrl/movies?section=33" to "أفلام آسيوية",
        "$mainUrl/series" to "كل المسلسلات",
        "$mainUrl/series?section=29" to "مسلسلات عربية",
        "$mainUrl/series?section=30" to "مسلسلات أجنبية",
        "$mainUrl/series?section=32" to "مسلسلات تركية",
        "$mainUrl/shows" to "برامج ومصارعة",
        "$mainUrl/shows?section=43" to "المصارعة الحرة",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data + (if (request.data.contains("?")) "&" else "?") + "page=$page"
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val items = document.parseCards()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search?q=" + URLEncoder.encode(query, "UTF-8")
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val results = document.parseCards()
        // Rank: full-phrase title match first, then per-token matches.
        val q = query.trim().lowercase()
        val tokens = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return results.sortedByDescending { item ->
            val title = item.name.lowercase()
            var score = 0
            if (q.isNotEmpty() && title.contains(q)) score += 100
            for (token in tokens) if (title.contains(token)) score += 10
            score
        }
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val out = mutableListOf<SearchResponse>()
        for (card: Element in select(".entry-box")) {
            val a: Element = card.selectFirst(
                "h3.entry-title a[href], .entry-image a[href]"
            ) ?: continue
            val href: String = fixUrlNull(a.attr("href")) ?: continue
            if (!href.startsWith(mainUrl)) continue
            val path = href.removePrefix(mainUrl)
            val type = when {
                path.startsWith("/series/") -> TvType.TvSeries
                path.startsWith("/movie/") || path.startsWith("/shows/") ->
                    TvType.Movie
                else -> continue
            }
            val img: Element? = card.selectFirst(".entry-image img, img")
            val rawTitle: String = card.selectFirst("h3.entry-title a")
                ?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: img?.attr("alt")?.trim().orEmpty()
            if (rawTitle.isBlank() || isAdult(rawTitle)) continue
            val poster: String? = img?.let { el: Element ->
                val ds: String = el.attr("data-src")
                val s: String = el.attr("src")
                fixUrlNull(
                    ds.takeIf { it.isNotBlank() && !it.contains("placeholder") }
                        ?: s.takeIf { it.isNotBlank() && !it.contains("placeholder") }
                )
            }
            val year: Int? = card.select(".badge")
                .map { el: Element -> el.text().trim() }
                .firstNotNullOfOrNull { it.toIntOrNull() }
                ?: YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            out += newMovieSearchResponse(cleanTitle(rawTitle), href, type) {
                this.posterUrl = poster
                this.year = year
            }
        }
        return out.distinctBy { it.url }
    }

    private fun isAdult(text: String): Boolean {
        val t = text.lowercase()
        return t.contains("+18") || t.contains("للكبار فقط") ||
            t.contains("adult only")
    }

    override suspend fun load(url: String): LoadResponse {
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val rawTitle: String = document.selectFirst("h1")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:title]")
                ?.attr("content")?.substringBefore("|")?.trim()
            ?: url.trimEnd('/').substringAfterLast('/')
        val poster: String? = document.selectFirst("meta[property=og:image]")
            ?.attr("content")?.takeIf { it.isNotBlank() }
            ?.let { fixUrlNull(it) }
        val plot: String? = document.select("div.text-white.font-size-18")
            .map { el: Element -> el.text().trim() }
            .maxByOrNull { it.length }?.takeIf { it.length > 40 }
            ?: document.selectFirst("meta[property=og:description]")
                ?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
        val bodyText: String = document.body()?.text().orEmpty()
        val year: Int? = YEAR_TEXT_REGEX.find(bodyText)?.groupValues?.get(1)
            ?.toIntOrNull()
            ?: YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        val duration: Int? = DURATION_REGEX.find(bodyText)?.groupValues?.get(1)
            ?.toIntOrNull()
        val tags: List<String> = document.select("a[href*=category=]")
            .map { el: Element -> el.text().trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .distinct()
            .take(6)
        val recommendations = document.parseCards().filter { it.url != url }

        // Series: episodes are listed inline under #series-episodes.
        val episodeMap = linkedMapOf<Int, Episode>()
        for (anchor: Element in document.select(
            "#series-episodes a[href*=/episode/]"
        )) {
            val href: String = fixUrlNull(anchor.attr("href")) ?: continue
            if (!href.startsWith(mainUrl)) continue
            val decoded = runCatching {
                java.net.URLDecoder.decode(href, "UTF-8")
            }.getOrDefault(href)
            val epNum: Int = EPISODE_NUM_REGEX.find(decoded)?.groupValues?.get(1)
                ?.toIntOrNull()
                ?: EPISODE_TEXT_REGEX.find(anchor.text())?.groupValues?.get(1)
                    ?.toIntOrNull()
                ?: continue
            if (episodeMap.containsKey(epNum)) continue
            val epPoster: String? = anchor.selectFirst("img")?.attr("src")
                ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) } ?: poster
            episodeMap[epNum] = newEpisode(href) {
                this.name = "الحلقة $epNum"
                this.season = 1
                this.episode = epNum
                this.posterUrl = epPoster
            }
        }

        val isSeries = episodeMap.isNotEmpty() ||
            url.removePrefix(mainUrl).startsWith("/series/")
        return if (isSeries) {
            val episodes = if (episodeMap.isNotEmpty()) {
                episodeMap.values.sortedBy { it.episode ?: Int.MAX_VALUE }
            } else {
                listOf(
                    newEpisode(url) {
                        this.name = cleanTitle(rawTitle)
                        this.episode = 1
                        this.posterUrl = poster
                    }
                )
            }
            newTvSeriesLoadResponse(
                cleanTitle(rawTitle), url, TvType.TvSeries, episodes
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.duration = duration
                this.tags = tags
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(cleanTitle(rawTitle), url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.duration = duration
                this.tags = tags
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
        val debug = StringBuilder("DEBUG")
        // 360/480/720-only: collect into the sink, flush ordered at
        // the end; the single fallback flushes only if nothing
        // bucketed (global title-level filter, never per server).
        val sink = LinkSink()
        val seen = linkedSetOf<String>()
        try {
            val detailResponse = app.get(data, referer = enc("$mainUrl/"))
            val document: Document = detailResponse.document
            debug.append(" detail=").append(detailResponse.code)

            // Watch links live in the quality tabs; one watch page
            // already carries every quality, extra watch ids are
            // mirror servers. Prefer <=720 tabs first so a 1080-only
            // tab is fetched last (its sources still get filtered).
            val watchLinks = mutableListOf<Pair<Int, String>>() // tab quality to url
            for (tabLink: Element in document.select("a[href^=#tab-]")) {
                val tabId: String = tabLink.attr("href").removePrefix("#")
                val tabQuality: Int = tabLink.text().trim()
                    .removeSuffix("p").toIntOrNull() ?: 0
                val tab: Element? = document.getElementById(tabId)
                val anchors: List<Element> = tab?.select("a[href*=/watch/]")
                    .orEmpty()
                for (anchor: Element in anchors) {
                    val href: String = fixUrlNull(anchor.attr("href")) ?: continue
                    watchLinks += tabQuality to href
                }
            }
            if (watchLinks.isEmpty()) {
                for (anchor: Element in document.select("a[href*=/watch/]")) {
                    val href: String = fixUrlNull(anchor.attr("href")) ?: continue
                    watchLinks += 0 to href
                }
            }
            val watchUrls: List<String> = watchLinks
                .sortedBy { if (it.first in 1..760) it.first else Int.MAX_VALUE }
                .map { it.second }
                .distinctBy {
                    it.substringAfter("/watch/").substringBefore("/")
                }
                .take(3)
            debug.append(" watch=").append(watchUrls.size)

            var serverIndex = 0
            for (watchUrl in watchUrls) {
                val watchResponse = runCatching {
                    app.get(watchUrl, referer = enc(data))
                }.getOrNull()
                debug.append(" w=").append(watchResponse?.code)
                if (watchResponse == null) continue
                val watchDoc: Document = watchResponse.document
                var found = 0
                for (source: Element in watchDoc.select(
                    "video#player source[src], video source[src]"
                )) {
                    val src: String = fixUrlNull(
                        source.attr("src").replace("&amp;", "&")
                    ) ?: continue
                    if (!src.startsWith("http")) continue
                    val size: Int = source.attr("size").toIntOrNull() ?: 0
                    serverIndex++
                    val label = "Akwam ${shortHost(src)}"
                    found += emitStream(label, src, watchUrl, sink, seen,
                        qualityHint = size)
                }
                debug.append("/src=").append(found)
                if (found == 0) {
                    // No direct sources: scrape embeds ourselves
                    // before built-in extractors (never emit the
                    // embed/watch page itself as video).
                    val iframes: List<String> = watchDoc.select("iframe[src]")
                        .mapNotNull { el: Element ->
                            fixUrlNull(el.attr("src").replace("&amp;", "&"))
                        }
                        .filter { it.startsWith("http") }
                    for (embed in iframes.take(4)) {
                        scrapeOrExtractor(
                            embed, watchUrl, "Akwam ${shortHost(embed)}",
                            subtitleCallback, sink, seen, debug
                        )
                    }
                    if (iframes.isEmpty()) {
                        val texts = mutableListOf(watchResponse.text)
                        unpackPacked(watchResponse.text)?.let { texts += it }
                        for (text in texts) {
                            for (m in STREAM_URL_REGEX.findAll(text)) {
                                var streamUrl: String = m.value
                                    .replace("\\/", "/")
                                    .trimEnd('\\', '"', '\'', ',', ')', '&')
                                if (streamUrl.startsWith("//")) {
                                    streamUrl = "https:$streamUrl"
                                }
                                if (streamUrl.contains("googleads") ||
                                    streamUrl.contains("doubleclick")
                                ) continue
                                emitStream(
                                    "Akwam ${shortHost(streamUrl)}", streamUrl,
                                    watchUrl, sink, seen
                                )
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            debug.append(" EXC ").append(e.javaClass.simpleName).append(": ")
                .append(e.message?.take(100))
        }
        val emitted = sink.flush(callback)
        debug.append(" links=").append(emitted)
        if (emitted == 0) {
            callback(
                newExtractorLink(name, debug.toString(), data, ExtractorLinkType.VIDEO) {
                    this.referer = enc(data)
                }
            )
        }
        return true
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

    /** 360/480/720-only rule: bucket an actual height, drop >760.
     *  Akwam serves exact sizes, so a real 240p keeps its own label
     *  (lighter than 360p, ordered first) instead of posing as 360p. */
    private fun bucketOf(height: Int): Int? = when {
        height <= 0 -> null
        height <= 300 -> 240
        height <= 420 -> 360
        height <= 600 -> 480
        height <= 760 -> 720
        else -> null
    }

    /**
     * Collects links instead of emitting immediately. Bucketed links are
     * flushed ordered 360/480/720, one per bucket per server. Unknown and
     * >760 candidates are buffered as fallbacks and, ONLY when no
     * bucketed link exists for the whole title, exactly one fallback is
     * flushed: the lowest known quality (unknown/Auto last), labeled
     * "(fallback)". The filter is global at title level, never per
     * server, so a 1080-only server cannot leak past other servers'
     * 360/480/720 links.
     */
    private class LinkSink {
        val bucketed = mutableListOf<Pair<Int, ExtractorLink>>()
        // quality (0 = unknown/Auto) to link
        val fallbacks = mutableListOf<Pair<Int, ExtractorLink>>()
        private val bucketKeys = mutableSetOf<Pair<String, Int>>()

        fun addBucketed(server: String, bucket: Int, link: ExtractorLink): Boolean {
            if (!bucketKeys.add(server to bucket)) return false
            bucketed += bucket to link
            return true
        }

        fun addFallback(quality: Int, link: ExtractorLink) {
            fallbacks += quality to link
        }

        fun flush(callback: (ExtractorLink) -> Unit): Int {
            val out: List<ExtractorLink> = if (bucketed.isNotEmpty()) {
                bucketed.sortedBy { it.first }.map { it.second }
            } else {
                val lowest: Pair<Int, ExtractorLink>? = fallbacks
                    .distinctBy { it.second.url }
                    .minByOrNull { if (it.first > 0) it.first else Int.MAX_VALUE }
                listOfNotNull(lowest?.second)
            }
            out.forEach(callback)
            return out.size
        }
    }

    /** Scrape the embed ourselves first; built-in extractors only as
     *  fallback, with their links collected and bucketed/filtered. */
    private suspend fun scrapeOrExtractor(
        embed: String,
        referer: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        sink: LinkSink,
        seen: MutableSet<String>,
        debug: StringBuilder
    ): Int {
        var count = scrapeEmbed(embed, referer, label, sink, seen, debug, 0)
        if (count == 0) {
            val collected = mutableListOf<ExtractorLink>()
            runCatching {
                loadExtractor(embed, enc(referer), subtitleCallback) { collected += it }
            }
            count += expandLinks(label, collected, referer, sink, seen)
        }
        return count
    }

    /**
     * Fetch an embed page and pull direct .m3u8/.mp4 URLs out of the raw
     * HTML and any Dean Edwards packed JS. Follows one nested iframe /
     * JS redirect when nothing is found. The embed page itself is never
     * emitted as a video link.
     */
    private suspend fun scrapeEmbed(
        embed: String,
        referer: String,
        label: String,
        sink: LinkSink,
        seen: MutableSet<String>,
        debug: StringBuilder,
        depth: Int
    ): Int {
        val resp = runCatching { app.get(embed, referer = enc(referer)) }.getOrNull()
            ?: return 0
        val html: String = resp.text
        var emitted = 0
        val texts = mutableListOf(html)
        unpackPacked(html)?.let { texts += it }
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                var url: String = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')', '&')
                if (url.startsWith("//")) url = "https:$url"
                if (url.contains("googleads") || url.contains("doubleclick")) continue
                emitted += emitStream(label, url, embed, sink, seen)
            }
        }
        if (emitted == 0 && depth < 2) {
            val redirect: String? = JS_REDIRECT_REGEX.find(html)?.groupValues?.get(1)
            val iframe: String? = resp.document.selectFirst("iframe[src]")
                ?.attr("src")?.let { fixUrlNull(it.replace("&amp;", "&")) }
            val next: String? = redirect?.let { fixUrlNull(it) } ?: iframe
            if (next != null && next != embed &&
                !next.contains("youtube.com") && !next.contains("google")
            ) {
                emitted += scrapeEmbed(
                    next, embed, label, sink, seen, debug, depth + 1
                )
            }
        }
        debug.append(" scrape:").append(shortHost(embed)).append("=")
            .append(resp.code).append("/").append(emitted)
        return emitted
    }

    private fun shortHost(url: String): String =
        url.substringAfter("://").substringBefore("/").substringBefore(":")
            .removePrefix("www.").substringBefore(".")
            .ifBlank { name }

    private fun unescapeJson(value: String): String =
        value.replace("\\/", "/")
            .replace("\\\"", "\"")
            .replace("\\n", "\n")
            .replace("\\t", "\t")
            .replace("\\r", "")
            .replace("\\\\", "\\")

    /**
     * Expand links collected from loadExtractor under the same rule:
     * HLS goes through [emitStream]; direct links are bucketed by their
     * known quality; >760 and unknown-quality links are buffered as
     * fallbacks only. Scrape-first order is unchanged: this runs only
     * when our own scrape found nothing.
     */
    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        sink: LinkSink,
        seen: MutableSet<String>
    ): Int {
        var handled = 0
        for (link in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                handled += emitStream(
                    label, link.url, link.referer.ifBlank { fallbackReferer },
                    sink, seen, link.headers,
                    if (link.quality > 0) link.quality else 0,
                    link.extractorData, link.audioTracks
                )
            } else if (seen.add(link.url)) {
                val known = link.quality
                val bucket = bucketOf(known)
                val safeHeaders = link.headers.mapValues { (k, v) ->
                    if (k.equals("Referer", ignoreCase = true)) enc(v) else v
                }
                suspend fun makeLink(linkName: String, quality: Int): ExtractorLink =
                    newExtractorLink(name, linkName, link.url, ExtractorLinkType.VIDEO) {
                        this.referer = enc(link.referer.ifBlank { fallbackReferer })
                        if (quality > 0) this.quality = quality
                        if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                        this.extractorData = link.extractorData
                        if (link.audioTracks.isNotEmpty()) {
                            this.audioTracks = link.audioTracks
                        }
                    }
                when {
                    bucket != null -> sink.addBucketed(
                        label, bucket, makeLink("$label ${bucket}p", bucket)
                    )
                    known > 760 -> sink.addFallback(
                        known, makeLink("$label ${known}p (fallback)", known)
                    )
                    else -> sink.addFallback(
                        0, makeLink("$label Auto (fallback)", 0)
                    )
                }
                handled++
            }
        }
        return handled
    }

    /**
     * Buffer a stream under the 360/480/720-only rule. HLS masters with
     * parseable variants emit NO Auto link: one link per bucket
     * (<=420->360, 421-600->480, 601-760->720, exact/closest height
     * wins, lighter wins ties), >760 variants dropped. A master with no
     * parseable variants is bucketed by [qualityHint] when known, else
     * buffered as "Auto (fallback)"; a master whose variants are all
     * >760 buffers its lowest variant as "(fallback)". Fallbacks flush
     * (single lowest only) if the title ends up with no bucketed link
     * (see [LinkSink]). Returns 1 when the stream was handled (bucketed
     * or buffered), so callers do not fall through to extractors for a
     * working stream.
     */
    private suspend fun emitStream(
        label: String,
        streamUrl: String,
        referer: String,
        sink: LinkSink,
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
        suspend fun makeLink(
            linkName: String, url: String, type: ExtractorLinkType, quality: Int
        ): ExtractorLink = newExtractorLink(name, linkName, url, type) {
            this.referer = enc(referer)
            if (quality > 0) this.quality = quality
            if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
            this.extractorData = extractorData
            if (audioTracks.isNotEmpty()) this.audioTracks = audioTracks
        }
        if (!isM3u8) {
            val bucket = bucketOf(qualityHint)
            when {
                bucket != null -> sink.addBucketed(
                    label, bucket,
                    makeLink("$label ${bucket}p", streamUrl, ExtractorLinkType.VIDEO, bucket)
                )
                qualityHint > 760 -> sink.addFallback(
                    qualityHint,
                    makeLink(
                        "$label ${qualityHint}p (fallback)", streamUrl,
                        ExtractorLinkType.VIDEO, qualityHint
                    )
                )
                else -> sink.addFallback(
                    0,
                    makeLink(
                        "$label Auto (fallback)", streamUrl,
                        ExtractorLinkType.VIDEO, 0
                    )
                )
            }
            return 1
        }
        val playlist: String? = runCatching {
            app.get(streamUrl, referer = enc(referer), headers = safeHeaders).text
        }.getOrNull()
        val variants = mutableListOf<Pair<Int, String>>()
        if (playlist != null && playlist.contains("#EXT-X-STREAM-INF")) {
            val lines = playlist.lines()
            for (i in lines.indices) {
                val line = lines[i].trim()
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
        }
        val distinctVariants = variants.distinctBy { it.second }
        distinctVariants.forEach { seen.add(it.second) }
        if (distinctVariants.isEmpty()) {
            // No parseable variants: bucket by known quality if we have
            // one, otherwise buffer the master as an Auto fallback.
            val bucket = bucketOf(qualityHint)
            when {
                bucket != null -> sink.addBucketed(
                    label, bucket,
                    makeLink("$label ${bucket}p", streamUrl, ExtractorLinkType.M3U8, bucket)
                )
                qualityHint > 760 -> sink.addFallback(
                    qualityHint,
                    makeLink(
                        "$label ${qualityHint}p (fallback)", streamUrl,
                        ExtractorLinkType.M3U8, qualityHint
                    )
                )
                else -> sink.addFallback(
                    0,
                    makeLink(
                        "$label Auto (fallback)", streamUrl,
                        ExtractorLinkType.M3U8, 0
                    )
                )
            }
            return 1
        }
        // Variants exist: no Auto master. One link per bucket; drop >760.
        val byBucket = distinctVariants
            .mapNotNull { (height, url) ->
                bucketOf(height)?.let { it to (height to url) }
            }
            .groupBy({ it.first }, { it.second })
        if (byBucket.isEmpty()) {
            val lowest = distinctVariants.minByOrNull { it.first }!!
            sink.addFallback(
                lowest.first,
                makeLink(
                    "$label ${lowest.first}p (fallback)", lowest.second,
                    ExtractorLinkType.M3U8, lowest.first
                )
            )
            return 1
        }
        for (bucket in byBucket.keys.sorted()) {
            val variantUrl: String = byBucket.getValue(bucket).minWithOrNull(
                compareBy<Pair<Int, String>>(
                    { if (it.first >= bucket) it.first - bucket else bucket - it.first },
                    { it.first }
                )
            )!!.second
            sink.addBucketed(
                label, bucket,
                makeLink("$label ${bucket}p", variantUrl, ExtractorLinkType.M3U8, bucket)
            )
        }
        return 1
    }

    /**
     * Dean Edwards packed-JS unpacking by index parsing (escaped quotes
     * break a single regex over the whole block). Handles every
     * eval(function(p,a,c,k,...) block on the page: an unrelated earlier
     * .split('|') (e.g. uqload's adblock check) must not hijack the
     * parse, so each block is located from its own eval marker.
     */
    private fun unpackPacked(html: String): String? {
        val out = StringBuilder()
        var searchFrom = 0
        while (true) {
            val evalIdx = html.indexOf("eval(function(p,a,c,k", searchFrom)
            if (evalIdx < 0) break
            searchFrom = evalIdx + 1
            val payloadStart = html.indexOf("}('", evalIdx)
            if (payloadStart < 0) continue
            val marker = Regex("""',(\d+),(\d+),'""")
                .find(html, payloadStart) ?: continue
            val radix = marker.groupValues[1].toIntOrNull() ?: continue
            val count = marker.groupValues[2].toIntOrNull() ?: continue
            val splitIdx = html.indexOf(".split('|')", marker.range.last)
            if (splitIdx < 0) continue
            val words = html.substring(marker.range.last + 1, splitIdx - 1).split('|')
            var payload = html.substring(payloadStart + 3, marker.range.first)
            fun encode(n: Int): String {
                val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
                return if (n < radix) chars[n].toString()
                else encode(n / radix) + chars[n % radix]
            }
            for (i in count - 1 downTo 0) {
                val word = words.getOrNull(i).orEmpty()
                if (word.isNotEmpty()) {
                    payload = payload.replace(
                        Regex("\\b" + Regex.escape(encode(i)) + "\\b"), word
                    )
                }
            }
            out.append(payload).append('\n')
        }
        return out.toString().takeIf { it.isNotBlank() }
    }

    private fun cleanTitle(raw: String): String {
        var title = raw.trim()
        title = title.replace(Regex("""^حصريا\s+شاهد\s+"""), "")
        title = title.replace(Regex("""^(فيلم|مسلسل|برنامج|عرض)\s+"""), "")
        title = title.replace(
            Regex("""\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل|HD|اون\s*لاين|أونلاين)(\s+.*)?$"""),
            ""
        )
        title = title.replace(Regex("""\s+\d{4}\s*$"""), "")
        title = title.replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
        return title.trim().ifEmpty { raw.trim() }
    }

    companion object {
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val JS_REDIRECT_REGEX =
            Regex("""window\.location\.href\s*=\s*'([^']+)'""")
        private val EPISODE_NUM_REGEX = Regex("""الحلقة-(\d+)""")
        private val EPISODE_TEXT_REGEX = Regex("""حلقة\s*(\d+)""")
        private val YEAR_TEXT_REGEX = Regex("""السنة\s*:\s*((?:19|20)\d{2})""")
        private val DURATION_REGEX = Regex("""مدة (?:الفيلم|الحلقة)\s*:\s*(\d+)""")
        private val STREAM_URL_REGEX =
            Regex("""(?:https?:)?//[^\s"'<>\\]+\.(?:m3u8|mp4|mkv)(?:\?[^\s"'<>\\]*)?""")
    }
}

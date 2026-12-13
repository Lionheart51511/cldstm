package com.aflaam

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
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
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URLEncoder

/**
 * Aflaam (aflaam.com) — inspected 2026-12-13 via raw HTML/curl, no login,
 * no paywall, no Cloudflare hard gate (all pages HTTP 200).
 *
 * - Home "/" is a landing/search page only (no cards). Catalogs:
 *   /movies and /series (40 cards/page, ?page=N, 75 movie pages),
 *   filters ?section=1 عربي / 2 أجنبي / 3 هندي, ?category=<id>
 *   (18 أكشن, 30 أنمي, ...). NOTE: /series?section=1 returns 0 cards,
 *   so it is not a section here. Search: /search?q=<query> (also
 *   paginated; Arabic queries match loosely, hence ranked re-sort).
 * - Cards: div.entry-box > a.box[href=/movie/<id>/<slug> or
 *   /series/<id>/<slug>] > h3.entry-title; poster img data-src
 *   (src is placeholder.png on listings, real URL on search).
 * - Detail: h1 title, a.movie-poster img, og:description plot,
 *   سنة الإنتاج / تقييم IMDb / مدة الفيلم meta, a.movie-category tags.
 *   Series are per-season entries (e.g. "Teen Wolf 6") with episodes
 *   div.entry-box-3 > a.box[href=/episode/<id>/<slug>/الحلقة-N],
 *   number in span.font-size-50, still img src.
 * - Playback: detail/episode pages list div.qualities blocks, one per
 *   quality (4K/1080p/720p/480p), each with a.link-show
 *   /watch/<fileId>/<id>/<slug> and a.link-download
 *   /download/<fileId>/<id>/<slug>. ANY watch page embeds ALL
 *   qualities as direct MP4s: <video id="player"><source
 *   src="https://afN.dl365s.com/download/.../file.mp4" size="720">.
 *   Verified: Avatar 720p MP4 HEAD 200, Accept-Ranges: bytes,
 *   1,487,867,135 bytes. The /download/ page itself is a generic
 *   landing page with no file link, and the watch MP4s already are
 *   the direct download files, so (تحميل) links reuse them.
 */
class AflaamProvider : MainAPI() {
    override var mainUrl = "https://aflaam.com"
    override var name = "aflaam_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/movies" to "أفلام",
        "$mainUrl/series" to "مسلسلات",
        "$mainUrl/movies?section=1" to "أفلام عربية",
        "$mainUrl/movies?section=2" to "أفلام أجنبية",
        "$mainUrl/movies?section=3" to "أفلام هندية",
        "$mainUrl/series?section=2" to "مسلسلات أجنبية",
        "$mainUrl/movies?category=18" to "أكشن",
        "$mainUrl/movies?category=30" to "أنمي",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = when {
            page <= 1 -> request.data
            request.data.contains("?") -> "${request.data}&page=$page"
            else -> "${request.data}?page=$page"
        }
        val document: Document = app.get(url, referer = "$mainUrl/").document
        val items = document.parseCards()
        return newHomePageResponse(request.name, items, hasNext = items.size >= 20)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search?q=" + URLEncoder.encode(query, "UTF-8")
        val document: Document = app.get(url, referer = "$mainUrl/").document
        val q = query.lowercase().trim()
        val words = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return document.parseCards().sortedByDescending { r ->
            val title = r.name.lowercase()
            (if (title == q) 200 else 0) + (if (title.contains(q)) 100 else 0) +
                words.count { title.contains(it) } * 10
        }
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val boxes: Elements = select("div.entry-box")
        return boxes.mapNotNull { box: Element -> box.toSearchResponse() }
            .distinctBy { it.url }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val link: Element = selectFirst("a.box[href]") ?: return null
        val href: String = fixUrlNull(link.attr("href")) ?: return null
        if (!href.contains("/movie/") && !href.contains("/series/")) return null
        val titleEl: Element? = selectFirst("h3.entry-title")
        val img: Element? = selectFirst("img")
        val title: String = titleEl?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val poster: String? = img?.let { el: Element ->
            val dataSrc: String = el.attr("data-src")
            val src: String = el.attr("src")
            val chosen: String = when {
                dataSrc.isNotBlank() -> dataSrc
                src.isNotBlank() && !src.contains("placeholder") -> src
                else -> ""
            }
            fixUrlNull(chosen.takeIf { it.isNotBlank() })
        }
        val rating: Double? = selectFirst("span.label.rating")?.text()
            ?.let { Regex("""\d+(?:\.\d+)?""").find(it)?.value?.toDoubleOrNull() }
        return if (href.contains("/series/")) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.score = rating?.let { Score.from10(it) }
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.score = rating?.let { Score.from10(it) }
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val document: Document = app.get(url, referer = "$mainUrl/").document
        val title: String = document.selectFirst("h1")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore("|")?.trim()?.takeIf { it.isNotEmpty() }
            ?: url.substringAfterLast('/')
        val posterImg: Element? = document.selectFirst("a.movie-poster img")
        val poster: String? = posterImg?.attr("src")?.takeIf { it.isNotBlank() }
            ?.let { fixUrlNull(it) }
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")
                ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
        val plot: String? = document.selectFirst("meta[property=og:description]")
            ?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
        val bodyText: String = document.body().text()
        val year: Int? = Regex("""سنة الإنتاج\s*:\s*(\d{4})""").find(bodyText)
            ?.groupValues?.get(1)?.toIntOrNull()
        val score: Double? = Regex("""تقييم IMDb\s*10\s*/\s*(\d+(?:\.\d+)?)""")
            .find(bodyText)?.groupValues?.get(1)?.toDoubleOrNull()
        val duration: Int? = Regex("""مدة الفيلم\s*:\s*(\d+)\s*دقيقة""")
            .find(bodyText)?.groupValues?.get(1)?.toIntOrNull()
        val tags: List<String> = document.select("a.movie-category")
            .map { el: Element -> el.text().trim() }
            .filter { it.isNotEmpty() }.distinct()
        val recommendations = document.parseCards().filter { it.url != url }

        return if (url.contains("/series/")) {
            // Series entries are per-season ("Teen Wolf 6"); use a trailing
            // number as the season when the title has other words too.
            val season: Int = title.trim().split(Regex("\\s+"))
                .takeIf { it.size > 1 }?.lastOrNull()?.toIntOrNull()
                ?.takeIf { it in 1..30 } ?: 1
            val episodeBoxes: Elements = document.select("div.entry-box-3")
            val episodes = episodeBoxes.mapNotNull { box: Element ->
                val link: Element = box.selectFirst("a.box[href]") ?: return@mapNotNull null
                val href: String = fixUrlNull(link.attr("href")) ?: return@mapNotNull null
                if (!href.contains("/episode/")) return@mapNotNull null
                val numText: String = box.selectFirst("span.font-size-50")
                    ?.text()?.trim().orEmpty()
                val epNum: Int? = numText.toIntOrNull()
                    ?: Regex("""الحلقة-(\d+)""").find(
                        java.net.URLDecoder.decode(href, "UTF-8")
                    )?.groupValues?.get(1)?.toIntOrNull()
                val heading: Element? = box.selectFirst("h3.entry-title")
                val epTitle: String = heading?.text()?.trim()
                    ?.removePrefix(numText)?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "الحلقة ${epNum ?: ""}".trim()
                val still: Element? = box.selectFirst("img")
                val stillUrl: String? = still?.let { el: Element ->
                    val dataSrc: String = el.attr("data-src")
                    val src: String = el.attr("src")
                    fixUrlNull(
                        (dataSrc.takeIf { it.isNotBlank() } ?: src)
                            .takeIf { it.isNotBlank() && !it.contains("placeholder") }
                    )
                }
                newEpisode(href) {
                    this.name = epTitle
                    this.season = season
                    this.episode = epNum
                    this.posterUrl = stillUrl ?: poster
                }
            }.distinctBy { it.data }
                .sortedBy { it.episode ?: Int.MAX_VALUE }
            newTvSeriesLoadResponse(
                title, url, TvType.TvSeries,
                episodes.ifEmpty {
                    listOf(newEpisode(url) {
                        this.name = title; this.season = season; this.episode = 1
                        this.posterUrl = poster
                    })
                }
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.score = score?.let { Score.from10(it) }
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.score = score?.let { Score.from10(it) }
                this.recommendations = recommendations
            }
        }
    }

    /** Percent-encode non-ASCII so any Arabic slug is legal in headers. */
    private fun enc(url: String): String {
        val sb = StringBuilder()
        for (b in url.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if (c < 128) sb.append(c.toChar())
            else sb.append('%').append(String.format("%02X", c))
        }
        return sb.toString()
    }

    /** 360/480/720-only rule: bucket an actual height, drop >760. */
    private fun bucketOf(height: Int): Int? = when {
        height <= 0 -> null
        height <= 420 -> 360
        height <= 600 -> 480
        height <= 760 -> 720
        else -> null
    }

    /**
     * Collects links instead of emitting immediately. Bucketed links are
     * flushed ordered 360/480/720, one per bucket per server. Unknown,
     * >760 and Auto-master candidates are buffered as fallbacks and
     * flushed ONLY when no bucketed link exists for the whole title, so
     * the quality filter never turns a working title into zero links.
     */
    private class LinkSink {
        val bucketed = mutableListOf<Pair<Int, ExtractorLink>>()
        val fallbacks = mutableListOf<ExtractorLink>()
        private val bucketKeys = mutableSetOf<Pair<String, Int>>()
        val hasBucketed: Boolean get() = bucketed.isNotEmpty()

        fun addBucketed(server: String, bucket: Int, link: ExtractorLink): Boolean {
            if (!bucketKeys.add(server to bucket)) return false
            bucketed += bucket to link
            return true
        }

        fun addFallback(link: ExtractorLink) {
            fallbacks += link
        }

        fun flush(callback: (ExtractorLink) -> Unit): Int {
            val out = if (bucketed.isNotEmpty()) {
                bucketed.sortedBy { it.first }.map { it.second }
            } else {
                fallbacks.distinctBy { it.url }
            }
            out.forEach(callback)
            return out.size
        }
    }

    private data class QualitySource(
        val label: String,
        val quality: Int,
        val url: String,
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val debug = mutableListOf<String>()
        // 360/480/720-only: collect into the sink, flush ordered at the
        // end; buffered fallbacks flush only if nothing bucketed exists.
        val sink = LinkSink()
        val seen = linkedSetOf<String>()
        try {
            // data is a movie detail URL or an episode URL; both carry
            // div.qualities blocks with /watch/ + /download/ links.
            val pageUrl = data.substringBefore("|")
            val resp = app.get(pageUrl, referer = "$mainUrl/")
            debug += "page=${resp.code}"
            val document: Document = resp.document

            val watchUrls = linkedSetOf<String>()
            if (pageUrl.contains("/watch/")) watchUrls += pageUrl
            val qualityBlocks: Elements = document.select("div.qualities")
            for (block: Element in qualityBlocks) {
                val show: Element? = block.selectFirst("a.link-show[href]")
                val href: String? = show?.attr("href")?.let { fixUrlNull(it) }
                if (href != null) watchUrls += href
            }
            if (watchUrls.isEmpty()) {
                val anyShow: Elements = document.select("a.link-show[href], a[href*=/watch/]")
                for (el: Element in anyShow) {
                    fixUrlNull(el.attr("href"))?.let { watchUrls += it }
                }
            }
            debug += "watch=${watchUrls.size}"

            // One watch page embeds every quality as a direct MP4 source.
            var sources: List<QualitySource> = emptyList()
            var usedWatch: String = pageUrl
            for (watchUrl in watchUrls) {
                val watchResp = runCatching {
                    app.get(watchUrl, referer = enc(pageUrl))
                }.getOrNull() ?: continue
                debug += "watchPage=${watchResp.code}"
                val watchDoc: Document = watchResp.document
                // Subtitles, if the player ever ships <track> elements.
                val tracks: Elements = watchDoc.select("track[src]")
                for (track: Element in tracks) {
                    val src: String? = fixUrlNull(track.attr("src"))
                    if (src != null) {
                        subtitleCallback(
                            SubtitleFile(
                                track.attr("label").ifBlank { "Arabic" }, src
                            )
                        )
                    }
                }
                sources = parseVideoSources(watchDoc)
                if (sources.isEmpty()) {
                    sources = scrapeStreams(watchResp.text)
                        .map { QualitySource("Auto", 0, it) }
                }
                if (sources.isNotEmpty()) {
                    usedWatch = watchUrl
                    break
                }
                // Last resort per watch page: non-YouTube iframe embeds,
                // scraped ourselves before built-in extractors.
                var handled = 0
                val iframes: Elements = watchDoc.select("iframe[src]")
                for (frame: Element in iframes) {
                    val embed: String = fixUrlNull(frame.attr("src")) ?: continue
                    if (embed.contains("youtube")) continue
                    handled += scrapeEmbed(embed, watchUrl, subtitleCallback, sink, seen)
                }
                if (handled > 0) break
            }
            debug += "sources=${sources.size}"

            if (sources.isNotEmpty()) {
                val distinct = sources.distinctBy { it.url }
                // 360/480/720-only: filter 4K/1080 (and any >760) MP4s,
                // bucket the rest (the site may have no 360; 480 is then
                // the lowest), one link per bucket preferring the
                // exact/closest height, ordered 360/480/720. No Auto
                // duplicate of a bucketed quality.
                val byBucket = distinct
                    .mapNotNull { source ->
                        bucketOf(source.quality)?.let { it to source }
                    }
                    .groupBy({ it.first }, { it.second })
                val chosen = byBucket.keys.sorted().map { bucket ->
                    bucket to byBucket.getValue(bucket).minWithOrNull(
                        compareBy<QualitySource>(
                            {
                                if (it.quality >= bucket) it.quality - bucket
                                else bucket - it.quality
                            },
                            { it.quality }
                        )
                    )!!
                }
                if (chosen.isNotEmpty()) {
                    for ((bucket, source) in chosen) {
                        sink.addBucketed(
                            "Aflaam", bucket,
                            newExtractorLink(
                                name, "Aflaam ${bucket}p", source.url,
                                ExtractorLinkType.VIDEO
                            ) {
                                this.referer = enc(usedWatch)
                                this.quality = bucket
                            }
                        )
                    }
                    // Download duplicates only for bucketed qualities:
                    // the watch MP4s are the direct download files
                    // (dl365s.com); /download/ itself is a landing page.
                    for ((bucket, source) in chosen) {
                        sink.addBucketed(
                            "Aflaam (تحميل)", bucket,
                            newExtractorLink(
                                name, "Aflaam ${bucket}p (تحميل)", source.url,
                                ExtractorLinkType.VIDEO
                            ) {
                                this.referer = enc(usedWatch)
                                this.quality = bucket
                            }
                        )
                    }
                } else {
                    // Only >760 (4K/1080) or unknown-quality sources:
                    // buffer the lowest known quality as a labeled
                    // fallback (unknown streams via emitStream, which
                    // can still bucket HLS variants) so the filter
                    // never turns a working title into zero links.
                    // No download duplicate for unbucketed qualities.
                    val known = distinct.filter { it.quality > 0 }
                    if (known.isNotEmpty()) {
                        val lowest = known.minByOrNull { it.quality }!!
                        sink.addFallback(
                            newExtractorLink(
                                name, "Aflaam ${lowest.label} (fallback)",
                                lowest.url, ExtractorLinkType.VIDEO
                            ) {
                                this.referer = enc(usedWatch)
                                this.quality = lowest.quality
                            }
                        )
                    }
                    for (source in distinct.filter { it.quality <= 0 }) {
                        emitStream("Aflaam", source.url, usedWatch, sink, seen)
                    }
                }
            }
        } catch (e: Exception) {
            debug += "EXC ${e.javaClass.simpleName}: ${e.message?.take(80)}"
        }
        if (sink.flush(callback) == 0) {
            callback(
                newExtractorLink(
                    name,
                    "DEBUG: ${data.substringAfter(mainUrl).take(120)} " +
                        debug.joinToString(" ").take(400),
                    data.substringBefore("|"), ExtractorLinkType.VIDEO
                ) { this.referer = enc("$mainUrl/") }
            )
        }
        return true
    }

    /** <video><source src="...mp4" size="720|1080|4K"> -> quality list. */
    private fun parseVideoSources(document: Document): List<QualitySource> {
        val sourceEls: Elements = document.select("video source[src]")
        return sourceEls.mapNotNull { el: Element ->
            val src: String = fixUrlNull(el.attr("src")) ?: return@mapNotNull null
            if (!src.contains(".mp4") && !src.contains(".m3u8")) return@mapNotNull null
            val size: String = el.attr("size").trim()
            val (label, quality) = when {
                size.equals("4K", ignoreCase = true) -> "4K" to 2160
                size.toIntOrNull() != null -> "${size}p" to size.toInt()
                else -> {
                    val fromName = Regex("""(\d{3,4})p""").find(src)
                        ?.groupValues?.get(1)?.toIntOrNull()
                    if (fromName != null) "${fromName}p" to fromName
                    else "Auto" to 0
                }
            }
            QualitySource(label, quality, src)
        }
    }

    /** Direct stream URLs in raw HTML / packed JS. */
    private fun scrapeStreams(html: String): List<String> {
        val texts = mutableListOf(html.replace("\\/", "/"))
        unpackPacked(html)?.let { texts += it }
        val out = linkedSetOf<String>()
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                out += m.value.trimEnd('\\', '"', '\'', ',', ')')
            }
        }
        return out.toList()
    }

    /** Scrape an embed page ourselves before built-in extractors;
     *  extractor links are collected and bucketed/filtered too. */
    private suspend fun scrapeEmbed(
        embed: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        sink: LinkSink,
        seen: MutableSet<String>
    ): Int {
        var handled = 0
        val resp = runCatching { app.get(embed, referer = enc(referer)) }.getOrNull()
        if (resp != null && resp.code in 200..299) {
            for (stream in scrapeStreams(resp.text)) {
                handled += emitStream("Aflaam", stream, embed, sink, seen)
            }
        }
        if (handled == 0) {
            val collected = mutableListOf<ExtractorLink>()
            runCatching {
                loadExtractor(embed, enc(referer), subtitleCallback) {
                    collected += it
                }
            }
            handled += expandLinks("Aflaam", collected, embed, sink, seen)
        }
        return handled
    }

    /**
     * Expand links collected from loadExtractor under the same rule:
     * HLS goes through [emitStream]; direct links are bucketed by their
     * known quality (or [qualityHint]); >760 and unknown-quality links
     * are buffered as fallbacks only. Scrape-first order is unchanged:
     * this runs only when our own scrape found nothing.
     */
    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        sink: LinkSink,
        seen: MutableSet<String>,
        qualityHint: Int = 0,
        download: Boolean = false
    ): Int {
        var handled = 0
        val suffix = if (download) " (تحميل)" else ""
        for (link in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                handled += emitStream(
                    label, link.url, link.referer.ifBlank { fallbackReferer },
                    sink, seen, link.headers,
                    if (link.quality > 0) link.quality else qualityHint,
                    link.extractorData, link.audioTracks, download
                )
            } else if (seen.add(link.url)) {
                val known = if (link.quality > 0) link.quality else qualityHint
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
                        label + suffix, bucket,
                        makeLink("$label ${bucket}p$suffix", bucket)
                    )
                    known > 760 -> sink.addFallback(
                        makeLink("$label ${known}p$suffix (fallback)", known)
                    )
                    else -> sink.addFallback(
                        makeLink("$label Auto$suffix (fallback)", 0)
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
     * only if the title ends up with no bucketed link (see [LinkSink]).
     * Returns 1 when the stream was handled (bucketed or buffered), so
     * callers do not fall through to extractors for a working stream.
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
        audioTracks: List<com.lagradost.cloudstream3.AudioFile> = emptyList(),
        download: Boolean = false
    ): Int {
        if (!seen.add(streamUrl)) return 0
        val safeHeaders = headers.mapValues { (k, v) ->
            if (k.equals("Referer", ignoreCase = true)) enc(v) else v
        }
        val isM3u8 = streamUrl.lowercase().contains(".m3u8")
        val suffix = if (download) " (تحميل)" else ""
        val serverKey = label + suffix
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
                    serverKey, bucket,
                    makeLink(
                        "$label ${bucket}p$suffix", streamUrl,
                        ExtractorLinkType.VIDEO, bucket
                    )
                )
                qualityHint > 760 -> sink.addFallback(
                    makeLink(
                        "$label ${qualityHint}p$suffix (fallback)", streamUrl,
                        ExtractorLinkType.VIDEO, qualityHint
                    )
                )
                else -> sink.addFallback(
                    makeLink(
                        "$label Auto$suffix (fallback)", streamUrl,
                        ExtractorLinkType.VIDEO, 0
                    )
                )
            }
            return 1
        }
        val playlist = runCatching {
            app.get(streamUrl, referer = enc(referer), headers = safeHeaders).text
        }.getOrNull()
        val variants = mutableListOf<Pair<Int, String>>()
        if (playlist != null && playlist.contains("#EXT-X-STREAM-INF")) {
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
        }
        val distinctVariants = variants.distinctBy { it.second }
        distinctVariants.forEach { seen.add(it.second) }
        if (distinctVariants.isEmpty()) {
            // No parseable variants: bucket by known quality if we have
            // one, otherwise buffer the master as an Auto fallback.
            val bucket = bucketOf(qualityHint)
            when {
                bucket != null -> sink.addBucketed(
                    serverKey, bucket,
                    makeLink(
                        "$label ${bucket}p$suffix", streamUrl,
                        ExtractorLinkType.M3U8, bucket
                    )
                )
                qualityHint > 760 -> sink.addFallback(
                    makeLink(
                        "$label ${qualityHint}p$suffix (fallback)", streamUrl,
                        ExtractorLinkType.M3U8, qualityHint
                    )
                )
                else -> sink.addFallback(
                    makeLink(
                        "$label Auto$suffix (fallback)", streamUrl,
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
                makeLink(
                    "$label ${lowest.first}p$suffix (fallback)", lowest.second,
                    ExtractorLinkType.M3U8, lowest.first
                )
            )
            return 1
        }
        for (bucket in byBucket.keys.sorted()) {
            val variantUrl = byBucket.getValue(bucket).minWithOrNull(
                compareBy<Pair<Int, String>>(
                    { if (it.first >= bucket) it.first - bucket else bucket - it.first },
                    { it.first }
                )
            )!!.second
            sink.addBucketed(
                serverKey, bucket,
                makeLink(
                    "$label ${bucket}p$suffix", variantUrl,
                    ExtractorLinkType.M3U8, bucket
                )
            )
        }
        return 1
    }

    /** Dean Edwards packed-JS unpacking by index parsing. */
    private fun unpackPacked(html: String): String? {
        var searchFrom = 0
        while (true) {
            val splitIdx = html.indexOf(".split('|')", searchFrom)
            if (splitIdx < 0) return null
            searchFrom = splitIdx + 1
            val result = unpackAt(html, splitIdx)
            if (result != null && STREAM_URL_REGEX.containsMatchIn(result)) return result
            if (result != null && html.indexOf(".split('|')", searchFrom) < 0) return result
        }
    }

    private fun unpackAt(html: String, splitIdx: Int): String? {
        val marker = Regex("""',(\d+),(\d+),'""").findAll(html.substring(0, splitIdx))
            .lastOrNull() ?: return null
        val radix = marker.groupValues[1].toIntOrNull() ?: return null
        val count = marker.groupValues[2].toIntOrNull() ?: return null
        val words = html.substring(marker.range.last + 1, splitIdx - 1).split('|')
        val payloadStart = html.lastIndexOf("}('", marker.range.first)
        if (payloadStart < 0) return null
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
        return payload
    }

    companion object {
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
    }
}

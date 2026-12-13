package com.qfilm

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * QFilm (a.qfilm.tv) — movies-only site, structure verified from raw HTML
 * 2026-12-13 (curl, no login, no gate):
 * - Cards: div.thumbnail > div.pm-video-thumb, span.pm-label-duration,
 *   poster a[href*=watch.php] > img (real poster in data-echo, src is an
 *   echo-lzld.png placeholder on listing/search; direct src on watch-page
 *   recommendations), title a > h3.caption.
 * - The "حصريات كيو فيلم" exclusives strip (a.header-featured-item) has no
 *   div.thumbnail/h3.caption, so card parsing excludes it naturally.
 * - Listings: category.php?cat=<slug>&page=N (40/page), newvideos.php?page=N
 *   (50/page). NOTE: header slugs arabic-movies/english-movies are dead and
 *   redirect home; the working Arabic slug is aflam-araby.
 * - Detail: watch.php?vid=X, h1[itemprop=name], meta[itemprop=image] poster,
 *   .StoryBoxText plot, .CatsDesc a genre chips, 20 recommendation cards.
 * - Playback: embed.php?vid=X has select#server-select whose option values
 *   are full embed URLs (liiivideo, vk.ru, vidspeeds, hlswish, uqload, voe
 *   on the inspected title). liiivideo/vidspeeds/uqload hide m3u8 in Dean
 *   Edwards packed JS; voe returned 404 and hlswish redirected to a
 *   homepage via curl, so those rely on extractor fallback / may be dead.
 */
class QFilmProvider : MainAPI() {
    override var mainUrl = "https://a.qfilm.tv"
    override var name = "qfilm_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/newvideos.php" to "جديد الموقع",
        "$mainUrl/category.php?cat=aflam-araby" to "أفلام عربي",
        "$mainUrl/category.php?cat=foreign-movies" to "أفلام أجنبية",
        "$mainUrl/category.php?cat=indian-movies" to "أفلام هندية",
        "$mainUrl/category.php?cat=turkish-movies" to "أفلام تركية",
        "$mainUrl/category.php?cat=anime-movies" to "أفلام أنمي",
        "$mainUrl/category.php?cat=dubbed-movies" to "أفلام مدبلجة"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data + (if (request.data.contains("?")) "&page=$page" else "?page=$page")
        val document = app.get(url, referer = "$mainUrl/").document
        return newHomePageResponse(request.name, document.parseCards(), hasNext = true)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search.php?keywords=" +
            URLEncoder.encode(query, "UTF-8") + "&video-id=&page=1"
        val results = app.get(url, referer = "$mainUrl/").document.parseCards()
        // Site search is word-OR matching; rank exact/phrase matches first.
        val q = query.trim().lowercase()
        val words = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        fun score(title: String): Int {
            val t = title.lowercase()
            var s = words.count { t.contains(it) } * 10
            if (q.isNotEmpty() && t.contains(q)) s += 100
            if (t.startsWith(q)) s += 50
            return s
        }
        val ranked = results.sortedByDescending { score(it.name) }
        val filtered = ranked.filter { score(it.name) > 0 }
        return filtered.ifEmpty { ranked }
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (card: Element in select("div.thumbnail")) {
            val link: Element = card.selectFirst("a[href*=watch.php]") ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            val vid = VID_REGEX.find(href)?.groupValues?.get(1) ?: href
            if (!seen.add(vid)) continue
            val titleEl: Element? = card.selectFirst("h3.caption")
            val rawTitle = titleEl?.text()?.trim().orEmpty()
                .ifBlank { link.attr("title").trim() }
            if (rawTitle.isEmpty()) continue
            val img: Element? = card.selectFirst("img")
            val posterRaw: String = img?.attr("data-echo")?.trim().orEmpty()
                .ifBlank { img?.attr("src")?.trim().orEmpty() }
            val poster: String? = if (posterRaw.isEmpty() || posterRaw.contains("echo-lzld")) {
                null
            } else {
                fixUrlNull(posterRaw)
            }
            val year = YEAR_REGEX.findAll(rawTitle).lastOrNull()?.value?.toIntOrNull()
            results += newMovieSearchResponse(cleanTitle(rawTitle), href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, referer = "$mainUrl/").document
        val rawTitle = document.selectFirst("h1")?.text()?.trim().orEmpty()
        val title = cleanTitle(rawTitle)
        val poster: String? = document.selectFirst("meta[itemprop=image]")
            ?.attr("content")?.trim()?.let { fixUrlNull(it) }
        val year = YEAR_REGEX.findAll(rawTitle).lastOrNull()?.value?.toIntOrNull()
        val plot = document.selectFirst(".StoryBoxText")?.text()?.trim()
            ?.ifBlank { null }
            ?: document.selectFirst(".MetaDesc")?.text()?.trim()?.ifBlank { null }
        val tags = document.select(".CatsDesc a")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() && !it.contains("+18") }
            .distinct()
        val duration = document.selectFirst("meta[itemprop=duration]")
            ?.attr("content")?.let { parseIsoDuration(it) }
        val vid = VID_REGEX.find(url)?.groupValues?.get(1)
        val recommendations = document.parseCards()
            .filter { VID_REGEX.find(it.url)?.groupValues?.get(1) != vid }
        val type = if (tags.any { it.contains("أنمي") || it.contains("انمي") }) {
            TvType.Anime
        } else {
            TvType.Movie
        }
        return newMovieLoadResponse(title, url, type, url) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            this.duration = duration
            this.recommendations = recommendations
        }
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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val report = StringBuilder("DEBUG")
        val vid = VID_REGEX.find(data)?.groupValues?.get(1)
        if (vid == null) {
            report.append(" noVid data=").append(data.take(80))
            emitDebug(report.toString(), data, callback)
            return true
        }
        val embedUrl = "$mainUrl/embed.php?vid=$vid"
        report.append(" embed=").append(embedUrl)

        val candidates = mutableListOf<Pair<String, String>>() // label to url
        try {
            val embedResponse = app.get(embedUrl, referer = enc(data))
            report.append(" embedCode=").append(embedResponse.code)
            val options: List<Element> =
                embedResponse.document.select("#server-select option[value]")
            for ((index, option) in options.withIndex()) {
                val serverUrl: String = fixUrlNull(option.attr("value")) ?: continue
                val label = option.text().trim().ifBlank { "سيرفر ${index + 1}" }
                candidates += label to serverUrl
            }
            if (candidates.isEmpty()) {
                val frame: Element? = embedResponse.document.selectFirst("iframe#video-frame[src]")
                frame?.attr("src")?.let { fixUrlNull(it) }
                    ?.let { candidates += "سيرفر 1" to it }
            }
        } catch (e: Exception) {
            report.append(" embedExc=").append(e.javaClass.simpleName)
                .append(":").append(e.message?.take(80))
        }
        report.append(" servers=").append(candidates.size)
            .append(" hosts=")
            .append(candidates.joinToString(",") { hostOf(it.second) })

        // 360/480/720-only: collect into the sink, flush ordered at the
        // end; buffered fallbacks flush only if nothing bucketed exists.
        val sink = LinkSink()
        val seenStreams = linkedSetOf<String>()
        val stats = Stats()
        val succeededHosts = mutableSetOf<String>()
        val watchFileIds = mutableSetOf<String>()
        for ((label, serverUrl) in candidates) {
            fileIdOf(serverUrl)?.let { watchFileIds += it }
            val hostLabel = shortHost(serverUrl)
            var emitted = scrapeEmbed(
                serverUrl, hostLabel, embedUrl,
                sink, seenStreams, report, depth = 0, stats = stats
            )
            if (emitted > 0) {
                succeededHosts += hostLabel
            } else {
                // Extractor links are collected and bucketed/filtered too,
                // never passed straight to the callback.
                val collected = mutableListOf<ExtractorLink>()
                runCatching {
                    loadExtractor(serverUrl, enc(embedUrl), subtitleCallback) {
                        collected += it
                    }
                }
                emitted = expandLinks(
                    hostLabel, collected, embedUrl, sink, seenStreams, stats = stats
                )
                if (emitted > 0) {
                    succeededHosts += hostLabel
                    report.append(" ").append(hostOf(serverUrl)).append(":extractor")
                }
            }
            if (emitted == 0) {
                report.append(" ").append(hostLabel).append(":none")
            }
        }

        // Download-page hosts as EXTRA sources after watch servers.
        // Verified 2026-12-13: download.php lists host links only
        // (liiivideo.com/d/<id>, vidspeeds.org/d/<id>, voe.sx/<id>/download),
        // no quality sections, so no known >720 entry can be skipped
        // before probing; quality comes from HLS variants and is bucketed
        // in emitStream. Probing is capped at 8 attempts total (each
        // embed-form scrape and each extractor call counts as one).
        try {
            val downloadUrl = "$mainUrl/download.php?vid=$vid"
            val download = app.get(downloadUrl, referer = enc(data))
            report.append(" dlCode=").append(download.code)
            val dlCandidates = linkedSetOf<String>()
            for (a: Element in download.document.select("a[href]")) {
                val href: String = fixUrlNull(a.attr("href")) ?: continue
                val host = hostOf(href)
                if (host.isEmpty() || href.contains("qfilm.tv")) continue
                if (DOWNLOAD_HOSTS.any { host.contains(it) }) dlCandidates += href
            }
            report.append(" dlHosts=")
                .append(dlCandidates.joinToString(",") { hostOf(it) })
            var dlAttempts = 0
            for (dlUrl in dlCandidates) {
                if (dlAttempts >= 8) break
                val hostLabel = shortHost(dlUrl)
                val fid = fileIdOf(dlUrl)
                // Same file as a watch server that already worked: skip dup
                // (checked before probing, does not consume an attempt).
                if (fid != null && fid in watchFileIds && hostLabel in succeededHosts) {
                    report.append(" ").append(hostLabel).append(":dlDupSkip")
                    continue
                }
                stats.downloadTried++
                var emitted = 0
                for (candidate in embedVariantsOf(dlUrl)) {
                    if (dlAttempts >= 8) break
                    dlAttempts++
                    emitted = scrapeEmbed(
                        candidate, hostLabel, downloadUrl,
                        sink, seenStreams, report, depth = 0,
                        stats = stats, download = true
                    )
                    if (emitted > 0) break
                }
                if (emitted > 0) {
                    stats.downloadFound++
                } else if (dlAttempts < 8) {
                    dlAttempts++
                    val collected = mutableListOf<ExtractorLink>()
                    runCatching {
                        loadExtractor(dlUrl, enc(downloadUrl), subtitleCallback) {
                            collected += it
                        }
                    }
                    emitted = expandLinks(
                        hostLabel, collected, downloadUrl, sink, seenStreams,
                        download = true, stats = stats
                    )
                    if (emitted > 0) {
                        stats.downloadFound++
                        report.append(" ").append(hostOf(dlUrl)).append(":dlExtractor")
                    }
                }
            }
            report.append(" dlAttempts=").append(dlAttempts)
        } catch (e: Exception) {
            report.append(" dlExc=").append(e.javaClass.simpleName)
                .append(":").append(e.message?.take(80))
        }
        report.append(" watchTried=").append(candidates.size)
            .append(" mastersSplit=").append(stats.masters)
            .append(" variants=").append(stats.variants)
            .append(" dlTried=").append(stats.downloadTried)
            .append(" dlFound=").append(stats.downloadFound)

        if (sink.flush(callback) == 0) {
            emitDebug(report.toString(), embedUrl, callback)
        }
        return true
    }

    private suspend fun emitDebug(report: String, url: String, callback: (ExtractorLink) -> Unit) {
        callback(
            newExtractorLink(name, report, url, ExtractorLinkType.VIDEO) {
                this.referer = enc(url)
            }
        )
    }

    private suspend fun scrapeEmbed(
        embed: String,
        label: String,
        referer: String,
        sink: LinkSink,
        seenStreams: MutableSet<String>,
        report: StringBuilder,
        depth: Int,
        stats: Stats,
        download: Boolean = false
    ): Int {
        val host = hostOf(embed)
        val response = try {
            app.get(embed, referer = enc(referer))
        } catch (e: Exception) {
            report.append(" ").append(host).append(":exc=")
                .append(e.javaClass.simpleName)
            return 0
        }
        report.append(" ").append(host).append(":").append(response.code)
        if (response.code !in 200..299) return 0
        val html = response.text
        val texts = mutableListOf(html)
        texts += unpackAll(html)
        var emitted = 0
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val streamUrl = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')')
                if (streamUrl in seenStreams) continue
                emitted += emitStream(
                    label, streamUrl, embed, sink, seenStreams,
                    download = download, stats = stats
                )
            }
        }
        report.append("/").append(emitted).append("streams")
        if (emitted == 0 && depth < 1) {
            val nested = IFRAME_REGEX.findAll(html)
                .map { it.groupValues[1].replace("\\/", "/") }
                .filter { it.startsWith("http") && !it.contains("qfilm.tv") }
                .distinct().toList()
            for (n in nested) {
                emitted += scrapeEmbed(
                    n, shortHost(n), embed,
                    sink, seenStreams, report, depth + 1,
                    stats, download
                )
            }
        }
        return emitted
    }

    private class Stats {
        var masters = 0
        var variants = 0
        var downloadTried = 0
        var downloadFound = 0
    }

    private fun shortHost(url: String): String =
        hostOf(url).removePrefix("www.").substringBefore(".")

    private fun fileIdOf(url: String): String? =
        Regex("""(?:embed[-/]|/d/|/e/|/f/)([A-Za-z0-9]{6,})""").find(url)?.groupValues?.get(1)
            ?: Regex("""voe\.[a-z]+/([A-Za-z0-9]{6,})/download""").find(url)?.groupValues?.get(1)

    /** Download file-page URL -> likely embed URL forms, original last. */
    private fun embedVariantsOf(url: String): List<String> {
        val out = linkedSetOf<String>()
        val id = fileIdOf(url)
        if (id != null) {
            val origin = url.substringBefore("/", url).let {
                val scheme = url.substringBefore("://")
                "$scheme://${hostOf(url)}"
            }
            out += "$origin/embed-$id.html"
            out += "$origin/e/$id"
            out += "$origin/embed/$id"
        }
        out += url
        return out.toList()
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
        download: Boolean = false,
        stats: Stats? = null
    ): Int {
        var handled = 0
        val suffix = if (download) " (تحميل)" else ""
        for (link in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                handled += emitStream(
                    label, link.url, link.referer.ifBlank { fallbackReferer },
                    sink, seen, link.headers,
                    if (link.quality > 0) link.quality else qualityHint,
                    link.extractorData, link.audioTracks, download, stats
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
        download: Boolean = false,
        stats: Stats? = null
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
        if (playlist?.contains("#EXT-X-STREAM-INF") == true) {
            stats?.let { it.masters++ }
        }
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
            stats?.let { it.variants++ }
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

    /**
     * Dean Edwards packed JS unpacking by index parsing. Tries EVERY
     * .split('|') occurrence: uqload pages contain an earlier unrelated
     * split('|') (adblock probe) before the real packed block, and the
     * payload starts at the last }(' before the marker.
     */
    private fun unpackAll(html: String): List<String> {
        val results = mutableListOf<String>()
        var searchFrom = 0
        while (true) {
            val splitIdx = html.indexOf(".split('|')", searchFrom)
            if (splitIdx < 0) break
            searchFrom = splitIdx + 1
            val marker = PACKED_MARKER_REGEX.findAll(html.substring(0, splitIdx))
                .lastOrNull() ?: continue
            val radix = marker.groupValues[1].toIntOrNull() ?: continue
            val count = marker.groupValues[2].toIntOrNull() ?: continue
            if (radix !in 2..62 || count <= 0) continue
            val words = html.substring(marker.range.last + 1, splitIdx - 1).split('|')
            val payloadStart = html.lastIndexOf("}('", marker.range.first)
            if (payloadStart < 0) continue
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
                        Regex("\\b" + Regex.escape(encode(i)) + "\\b")
                    ) { word }
                }
            }
            results += payload
        }
        return results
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

    private fun hostOf(url: String): String =
        url.substringAfter("://", "").substringBefore("/").substringBefore("?")

    private fun parseIsoDuration(iso: String): Int? {
        val m = ISO_DURATION_REGEX.find(iso) ?: return null
        val hours = m.groupValues[1].toIntOrNull() ?: 0
        val minutes = m.groupValues[2].toIntOrNull() ?: 0
        val seconds = m.groupValues[3].toIntOrNull() ?: 0
        val total = hours * 60 + minutes + if (seconds >= 30) 1 else 0
        return total.takeIf { it > 0 }
    }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("^(مشاهدة\\s+)?(فيلم|مسلسل|انمي|أنمي|برنامج)\\s+"), "")
        .replace(Regex("\\s+(HD|اون لاين|أون لاين)\\s*$", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل)\\s*$"), "")
        .replace(Regex("\\s*\\((19|20)\\d{2}\\)\\s*$"), "")
        .replace(Regex("\\s+(19|20)\\d{2}\\s*$"), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة)\\s*$"), "")
        .trim()
        .ifEmpty { raw.trim() }

    companion object {
        private val VID_REGEX = Regex("""vid=([A-Za-z0-9]+)""")
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val ISO_DURATION_REGEX = Regex("""PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
        private val DOWNLOAD_HOSTS =
            listOf("liiivideo", "vidspeeds", "voe", "uqload", "hlswish", "vk.")
    }
}

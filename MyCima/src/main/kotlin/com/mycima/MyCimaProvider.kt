package com.mycima

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class MyCimaProvider : MainAPI() {
    override var mainUrl = "https://vid.mycima.cc"
    override var name = "mycima_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/index.php" to "جديد الموقع",
        "$mainUrl/movies.php" to "أحدث الأفلام",
        "$mainUrl/episodes.php" to "أحدث الحلقات",
        "$mainUrl/all-series.php" to "أحدث المسلسلات",
        "$mainUrl/most.php" to "الأكثر مشاهدة",
        "$mainUrl/category.php?cat=arab-movies" to "أفلام عربي",
        "$mainUrl/category.php?cat=arab-series" to "مسلسلات عربية"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data + (if (request.data.contains("?")) "&page=$page" else "?&page=$page")
        val document = app.get(url, referer = "$mainUrl/").document
        return newHomePageResponse(request.name, document.parseCards(), hasNext = true)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search.php?keywords=" +
            URLEncoder.encode(query, "UTF-8") + "&video-id="
        return app.get(url, referer = "$mainUrl/").document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (link in select("h3 > a[href*=watch.php]")) {
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!seen.add(href)) continue
            val rawTitle = link.attr("title").ifBlank { link.text() }.trim()
            if (rawTitle.isEmpty()) continue
            val vid = VID_REGEX.find(href)?.groupValues?.get(1)
            val poster: String? = vid?.let { "$mainUrl/uploads/thumbs/$it-1.jpg" }
            val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            val type = typeOf(rawTitle)
            results += newMovieSearchResponse(cleanTitle(rawTitle), href, type) {
                this.posterUrl = poster
                this.year = year
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, referer = "$mainUrl/").document
        val rawTitle = document.selectFirst("h2")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim().orEmpty()
        val title = cleanTitle(rawTitle)
        val vid = VID_REGEX.find(url)?.groupValues?.get(1)
        val poster: String? = vid?.let { "$mainUrl/uploads/thumbs/$it-1.jpg" }
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        val plot = document.select("p").map { it.text().trim() }
            .filter { it.length > 60 }.maxByOrNull { it.length }
        val tags = document.select("a[href*=category.php]")
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
        val recommendations = document.parseCards().filter { it.url != url }

        val episodeLinks = document.select("a[href*=watch.php]")
            .mapNotNull { el ->
                val href: String = fixUrlNull(el.attr("href")) ?: return@mapNotNull null
                val text = el.text().trim()
                val epNum = EPISODE_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                if (href == url) return@mapNotNull null
                Triple(href, text, epNum)
            }
            .distinctBy { it.first }

        val isSeries = episodeLinks.isNotEmpty() ||
            rawTitle.contains("مسلسل") || rawTitle.contains("انمي")

        return if (isSeries) {
            val episodes = if (episodeLinks.isNotEmpty()) {
                episodeLinks.map { (href, text, epNum) ->
                    newEpisode(href) {
                        this.name = text
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                }.sortedBy { it.episode ?: Int.MAX_VALUE }
            } else {
                listOf(newEpisode(url) { this.name = title; this.posterUrl = poster })
            }
            val type = if (rawTitle.contains("انمي")) TvType.Anime else TvType.TvSeries
            newTvSeriesLoadResponse(title, url, type, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
        }
    }

    private val debugLog = mutableListOf<String>()

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        debugLog.clear()
        val vid = VID_REGEX.find(data)?.groupValues?.get(1)
        if (vid == null) {
            callback(
                newExtractorLink(
                    name, "DEBUG: no vid in data", data, ExtractorLinkType.VIDEO
                ) { this.referer = enc("$mainUrl/") }
            )
            return true
        }
        val embedUrl = "$mainUrl/embed.php?vid=$vid"
        val candidates = linkedSetOf(embedUrl)
        // Download links are kept apart: known >720 downloads are
        // skipped without probing (see below).
        val downloads = mutableListOf<Pair<String, Int>>()

        // Also collect iframes / server links from the watch page.
        runCatching {
            val watch = app.get(data, referer = "$mainUrl/").document
            watch.select("iframe[src]").forEach { el ->
                fixUrlNull(el.attr("src"))?.let { candidates += it }
            }
            watch.select("#servers a[href]").forEach { el ->
                fixUrlNull(el.attr("href"))?.let {
                    if (it.startsWith("http")) candidates += it
                }
            }
            watch.select("a[href*=download]").forEach { el ->
                val href: String = fixUrlNull(el.attr("href")) ?: return@forEach
                if (!href.startsWith("http") || href in candidates) return@forEach
                if (downloads.any { it.first == href }) return@forEach
                downloads += href to downloadQuality(el.text(), href)
            }
        }
        debugLog += "candidates=${candidates.size} downloads=${downloads.size}"

        // Buffer every link: playback is 360/480/720 only (bucketed in
        // emitStream, ordered 360,480,720 at the end). Fallback links
        // (>720 / Auto / unknown, labeled fallback) survive only when
        // no bucketed link exists, so filtering never yields zero.
        val collected = mutableListOf<ExtractorLink>()
        val collect: (ExtractorLink) -> Unit = { collected += it }
        val seen = linkedSetOf<String>()
        for (candidate in candidates) {
            val label = if (candidate.contains("mycima")) "mycima"
            else shortHost(candidate)
            resolveCandidate(
                label, candidate, data, 0, subtitleCallback, collect, seen
            )
        }

        // Downloads: probe known <=720 first (lowest first, cap 8).
        // Unknown/>720 downloads are fallback-only: probed, still
        // within the cap of 8, only if nothing bucketed was found yet.
        val sortedDownloads = downloads.sortedBy { (_, quality) ->
            if (quality > 0) quality else Int.MAX_VALUE
        }
        var downloadProbes = 0
        for ((href, quality) in sortedDownloads.filter { it.second in 1..720 }
            .take(8)) {
            downloadProbes++
            resolveCandidate(
                "${shortHost(href)} (تحميل)", href, data, quality,
                subtitleCallback, collect, seen
            )
        }
        if (collected.none { isBucketed(it) }) {
            for ((href, quality) in sortedDownloads
                .filter { it.second !in 1..720 }
                .take(8 - downloadProbes)) {
                downloadProbes++
                resolveCandidate(
                    "${shortHost(href)} (تحميل)", href, data, quality,
                    subtitleCallback, collect, seen
                )
            }
        }
        debugLog += "downloadProbes=$downloadProbes links=${collected.size}"

        val selected = selectLinks(collected)
        selected.forEach(callback)
        if (selected.isEmpty()) {
            callback(
                newExtractorLink(
                    name,
                    "DEBUG: vid=$vid " + debugLog.joinToString(" ").take(400),
                    embedUrl, ExtractorLinkType.VIDEO
                ) { this.referer = enc("$mainUrl/") }
            )
        }
        return true
    }

    /** Quality stated on a download link: "720p" in text/href, or a
     *  bare standard height in the link text. 0 = unknown. */
    private fun downloadQuality(text: String, href: String): Int {
        Regex("""(\d{3,4})\s*p""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
            .find(href)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return Regex("""\b(360|480|720|1080|2160)\b""")
            .find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    /** Scrape the embed ourselves first; only then built-in extractors. */
    private suspend fun resolveCandidate(
        label: String,
        candidate: String,
        referer: String,
        qualityHint: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        // A download/server href can be the stream itself.
        val lower = candidate.lowercase()
        if (lower.contains(".m3u8") || lower.contains(".mp4")) {
            return emitStream(
                label, candidate, referer, callback, seen,
                qualityHint = qualityHint
            )
        }
        val scraped = scrapeEmbed(label, candidate, referer, qualityHint, callback, seen)
        if (scraped > 0) return scraped
        val extracted = mutableListOf<ExtractorLink>()
        runCatching {
            loadExtractor(candidate, enc(referer), subtitleCallback) {
                extracted += it
            }
        }
        val emitted = expandLinks(
            label, extracted, referer, qualityHint, callback, seen
        )
        if (extracted.isNotEmpty() || emitted > 0) {
            debugLog += "$label extractor=${extracted.size} emitted=$emitted"
        }
        return emitted
    }

    private suspend fun scrapeEmbed(
        label: String,
        embed: String,
        referer: String,
        qualityHint: Int,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        val html = runCatching { app.get(embed, referer = enc(referer)).text }
            .getOrNull() ?: return 0
        val texts = mutableListOf(html)
        unpackPacked(html)?.let { texts += it }
        // Nested iframe embeds inside the embed page.
        val nested = IFRAME_REGEX.findAll(html)
            .map { it.groupValues[1] }
            .filter { it.startsWith("http") && !it.contains("mycima") }
            .distinct().toList()
        var emitted = 0
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val url = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')')
                if (url in seen) continue
                emitted += emitStream(
                    label, url, embed, callback, seen,
                    qualityHint = qualityHint
                )
            }
        }
        if (emitted == 0) {
            for (n in nested) {
                emitted += scrapeEmbed(
                    shortHost(n), n, embed, qualityHint, callback, seen
                )
            }
        }
        if (emitted > 0) debugLog += "$label streams=$emitted"
        return emitted
    }

    /** Playback buckets: <=420 -> 360, 421-600 -> 480, 601-760 -> 720.
     *  Anything taller (or unknown) has no bucket and is fallback-only. */
    private fun bucketOf(height: Int): Int? = when {
        height in 1..420 -> 360
        height in 421..600 -> 480
        height in 601..760 -> 720
        else -> null
    }

    private fun isBucketed(link: ExtractorLink): Boolean =
        link.quality in intArrayOf(360, 480, 720) &&
            !link.name.contains("(fallback)")

    private fun effectiveQuality(link: ExtractorLink): Int {
        if (link.quality > 0) return link.quality
        return Regex("""(\d{3,4})p""").find(link.name)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    /** Server part of a link name, for one-per-bucket-per-server dedupe. */
    private fun baseName(link: ExtractorLink): String =
        link.name.removeSuffix(" (fallback)")
            .removeSuffix(" Auto")
            .replace(Regex(""" \d{3,4}p$"""), "")

    /**
     * Final link selection. If any bucketed (360/480/720) link exists,
     * emit only those: one per bucket per server, ordered 360,480,720,
     * dropping Auto masters, >720 and unknown links. Otherwise emit
     * a single fallback (Auto ranked just above 720, then lowest
     * known height, unknown last)
     * so filtering alone never yields zero links.
     */
    private fun selectLinks(collected: List<ExtractorLink>): List<ExtractorLink> {
        val bucketed = collected.filter { isBucketed(it) }
        if (bucketed.isNotEmpty()) {
            val seenBuckets = mutableSetOf<String>()
            return bucketed
                .filter { seenBuckets.add("${baseName(it)}|${it.quality}") }
                .sortedBy { it.quality }
        }
        return collected
            .sortedBy {
                val q = effectiveQuality(it)
                when {
                    // Auto may still adapt down; rank it just above 720.
                    it.name.contains("Auto (fallback)") -> 761
                    q > 0 -> q
                    else -> Int.MAX_VALUE
                }
            }
            .take(1)
    }

    private fun shortHost(url: String): String =
        url.substringAfter("://").substringBefore("/").substringBefore(":")
            .removePrefix("www.").substringBefore(".")
            .ifBlank { name }

    /**
     * Emit one stream under the 360/480/720-only rule.
     * HLS master with variants: NO Auto link; one link per bucket
     * (360/480/720, variant closest to the bucket height), dropping
     * >760 variants. If every variant is >760, emit only the lowest
     * variant as a labeled fallback. No variants (single rendition,
     * mp4, or playlist fetch failed): bucket the known quality hint,
     * otherwise emit a labeled Auto/unknown fallback. Fallbacks are
     * dropped in selectLinks when any bucketed link exists, and are
     * the only links emitted when nothing bucketed exists.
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

        suspend fun emit(linkName: String, url: String, type: ExtractorLinkType, quality: Int) {
            callback(
                newExtractorLink(name, linkName, url, type) {
                    this.referer = enc(referer)
                    if (quality > 0) this.quality = quality
                    if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                    this.extractorData = extractorData
                    if (audioTracks.isNotEmpty()) this.audioTracks = audioTracks
                }
            )
        }

        val variants = mutableListOf<Pair<Int, String>>()
        if (isM3u8) {
            val playlist = runCatching {
                app.get(streamUrl, referer = enc(referer), headers = safeHeaders).text
            }.getOrNull()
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
        }

        if (variants.isNotEmpty()) {
            val byBucket: Map<Int, Pair<Int, String>> = variants
                .mapNotNull { (height, url) ->
                    bucketOf(height)?.let { bucket -> bucket to (height to url) }
                }
                .groupBy({ it.first }, { it.second })
                .mapValues { (bucket, options) ->
                    options.sortedWith(
                        compareBy<Pair<Int, String>> {
                            kotlin.math.abs(it.first - bucket)
                        }.thenBy { it.first }
                    ).first()
                }
            if (byBucket.isNotEmpty()) {
                var emitted = 0
                for (bucket in byBucket.keys.sorted()) {
                    val variantUrl = byBucket.getValue(bucket).second
                    if (!seen.add(variantUrl)) continue
                    emit("$label ${bucket}p", variantUrl, ExtractorLinkType.M3U8, bucket)
                    emitted++
                }
                return emitted
            }
            // Every variant is >760: lowest one only, fallback-labeled.
            val (height, variantUrl) = variants.minByOrNull { it.first } ?: return 0
            if (!seen.add(variantUrl)) return 0
            emit(
                "$label ${height}p (fallback)", variantUrl,
                ExtractorLinkType.M3U8, height
            )
            return 1
        }

        // No variants: trust a bucketable hint, else fallback-only.
        val bucket = bucketOf(qualityHint)
        val type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        when {
            bucket != null -> emit("$label ${bucket}p", streamUrl, type, bucket)
            qualityHint > 0 -> emit(
                "$label ${qualityHint}p (fallback)", streamUrl, type, qualityHint
            )
            isM3u8 -> emit("$label Auto (fallback)", streamUrl, type, 0)
            else -> emit("$label (fallback)", streamUrl, type, 0)
        }
        return 1
    }

    /**
     * Expand links collected from loadExtractor: HLS masters go through
     * emitStream (bucketed variants, headers preserved). Other links
     * are bucketed by their known quality; >720/unknown extractor
     * links become fallback-only (dropped in selectLinks when any
     * bucketed link exists).
     */
    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        qualityHint: Int,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        var emitted = 0
        suspend fun relabel(
            link: ExtractorLink, linkName: String, quality: Int
        ): ExtractorLink = newExtractorLink(
            name, linkName, link.url, ExtractorLinkType.VIDEO
        ) {
            this.referer = enc(link.referer.ifBlank { fallbackReferer })
            if (quality > 0) this.quality = quality
            val safeHeaders = link.headers.mapValues { (k, v) ->
                if (k.equals("Referer", ignoreCase = true)) enc(v) else v
            }
            if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
            this.extractorData = link.extractorData
            if (link.audioTracks.isNotEmpty()) this.audioTracks = link.audioTracks
        }
        for (link in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                emitted += emitStream(
                    label.ifBlank { link.name }, link.url,
                    link.referer.ifBlank { fallbackReferer }, callback, seen,
                    link.headers,
                    if (link.quality > 0) link.quality else qualityHint,
                    link.extractorData, link.audioTracks
                )
            } else if (seen.add(link.url)) {
                val knownQuality = if (link.quality > 0) link.quality else qualityHint
                val bucket = bucketOf(knownQuality)
                callback(
                    when {
                        bucket != null -> relabel(link, "$label ${bucket}p", bucket)
                        knownQuality > 0 -> relabel(
                            link, "$label ${knownQuality}p (fallback)", knownQuality
                        )
                        else -> relabel(link, "$label (fallback)", 0)
                    }
                )
                emitted++
            }
        }
        return emitted
    }

    private fun unpackPacked(html: String): String? {
        val splitIdx = html.indexOf(".split('|')")
        if (splitIdx < 0) return null
        val marker = Regex("""',(\d+),(\d+),'""")
            .findAll(html.substring(0, splitIdx)).lastOrNull() ?: return null
        val radix = marker.groupValues[1].toIntOrNull() ?: return null
        val count = marker.groupValues[2].toIntOrNull() ?: return null
        val words = html.substring(marker.range.last + 1, splitIdx - 1).split('|')
        val payloadStart = html.indexOf("}('")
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

    private fun typeOf(rawTitle: String): TvType = when {
        rawTitle.contains("انمي") -> TvType.Anime
        rawTitle.contains("مسلسل") || rawTitle.contains("الحلقة") -> TvType.TvSeries
        else -> TvType.Movie
    }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("^(مشاهدة\\s+)?(فيلم|مسلسل|انمي|برنامج)\\s+"), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل|اون لاين)\\s*$"), "")
        .replace(Regex("\\s+(19|20)\\d{2}\\s*$"), "")
        .trim()
        .ifEmpty { raw.trim() }

    companion object {
        private val VID_REGEX = Regex("""vid=([A-Za-z0-9]+)""")
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
    }
}

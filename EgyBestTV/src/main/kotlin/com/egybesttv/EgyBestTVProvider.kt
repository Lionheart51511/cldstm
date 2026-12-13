package com.egybesttv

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
import java.net.URLEncoder

/**
 * EgyBestTV (egybesttv.net) — WordPress site.
 *
 * Verified against the live site (Dec 2026):
 * - Cards (home / listings / search): a single <a> wrapping <img> poster + <h3>
 *   title, an optional bare rating text and a ribbon. Posters lazy-load, the
 *   real URL lives in a data-* attribute and points at wp-content/uploads.
 * - Listings: /last/, /movies/, /series/ (latest episodes),
 *   /category/series/, /category/anime/ — pagination is <listing>/page/<n>/.
 * - Search: WordPress style  /?s=<query>  (pagination uses &page=<n>).
 * - Detail: <h1> title, metadata <table> with Arabic label/value rows,
 *   plot under an <h2>القصة</h2>, cast under <h2>الابطال</h2>, a player box
 *   under المشاهدة, a download table (الجودة | اسم الملف | التحميل) and, for
 *   series/episodes, an episode list under الحلقات والموسم.
 */
class EgyBestTVProvider : MainAPI() {
    override var mainUrl = "https://egybesttv.net"
    override var name = "egybesttv_abdo"
    override var lang = "ar"

    // Must stay in sync with tvTypes in EgyBestTV/build.gradle.kts.
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val hasMainPage = true
    override val hasDownloadSupport = true

    override val mainPage = mainPageOf(
        "$mainUrl/last/" to "أحدث الإضافات",
        "$mainUrl/movies/" to "أفلام",
        "$mainUrl/category/series/" to "مسلسلات",
        "$mainUrl/series/" to "أحدث الحلقات",
        "$mainUrl/category/anime/" to "أنمي",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else "${request.data}page/$page/"
        val document = app.get(url, referer = "$mainUrl/").document
        val home = document.selectCards()
        return newHomePageResponse(request.name, home, hasNext = home.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val document = app.get("$mainUrl/?s=$encoded", referer = "$mainUrl/").document
        return document.selectCards()
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url, referer = "$mainUrl/").document

        val title = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val poster = document.select("img")
            .firstNotNullOfOrNull { it.posterUrl() }
        val plot = document.sectionText("القصة")
        val meta = document.metadata()
        val year = meta["سنة الإنتاج"]?.let { YEAR_REGEX.find(it)?.value?.toIntOrNull() }
            ?: YEAR_REGEX.find(title)?.value?.toIntOrNull()
        val score = meta["التقييم"]?.let { RATING_REGEX.find(it)?.value?.toDoubleOrNull() }
        val duration = meta["المدة"]?.let { parseDuration(it) }
        val tags = meta["النوع"]?.split("،", ",", "/")
            ?.map { it.trim() }?.filter { it.isNotEmpty() }
        val recommendations = document.selectCards()
            .filter { it.url != url }
            .distinctBy { it.url }
            .take(20)

        val episodes = document.episodes()
        val type = typeOf(title, url)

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
                this.score = score?.let { Score.from10(it) }
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, type, url) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.duration = duration
                this.score = score?.let { Score.from10(it) }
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
        val document = app.get(data, referer = "$mainUrl/").document
        var found = false

        val seen = linkedSetOf<String>()
        val gate = QualityGate()
        for (candidate in document.serverCandidates()) {
            val lower = candidate.lowercase()
            val label = shortHost(candidate)
            when {
                lower.contains(".m3u8") || lower.contains(".mp4") -> {
                    if (emitStream(label, candidate, data, callback, seen, gate,
                            qualityHint = qualityOf(candidate)) > 0) {
                        found = true
                    }
                }
                else -> {
                    val collected = mutableListOf<ExtractorLink>()
                    runCatching {
                        loadExtractor(candidate, enc(data), subtitleCallback) {
                            collected += it
                        }
                    }
                    if (expandLinks(label, collected, data, callback, seen, gate) > 0) {
                        found = true
                    }
                }
            }
        }
        // Only if no candidate produced a 360/480/720 link: one fallback.
        if (gate.flushFallback(callback)) found = true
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
     * 360/480/720-only gate for one loadLinks call. Bucketed links are
     * emitted immediately; anything unknown-quality or >760 is only
     * buffered here as a single lowest fallback and flushed at the end
     * if the whole title produced no bucketed link, so filtering alone
     * never turns a working title into zero links.
     */
    private class QualityGate {
        var bucketed = 0
        val emittedBuckets = mutableSetOf<String>()
        private var fallbackRank = Int.MAX_VALUE
        private var fallbackLink: ExtractorLink? = null
        val hasFallback: Boolean get() = fallbackLink != null

        /** rank: actual height if known; unknown/Auto ranks as 761 so a
         *  possibly-light unknown stream beats a known >760 one. */
        fun offerFallback(rank: Int, link: ExtractorLink) {
            if (fallbackLink == null || rank < fallbackRank) {
                fallbackRank = rank
                fallbackLink = link
            }
        }

        fun flushFallback(callback: (ExtractorLink) -> Unit): Boolean {
            val link = fallbackLink ?: return false
            if (bucketed > 0) return false
            callback(link)
            return true
        }
    }

    /** Actual height -> the only buckets we emit; null = drop/fallback. */
    private fun bucketOf(height: Int): Int? = when {
        height <= 0 -> null
        height <= 420 -> 360
        height <= 600 -> 480
        height <= 760 -> 720
        else -> null
    }

    private fun qualityFromText(text: String): Int =
        Regex("""(\d{3,4})p""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /**
     * Emit a stream link under the 360/480/720-only rule.
     * HLS master with parseable variants: no Auto; one link per bucket
     * (exact/closest height wins), ordered 360, 480, 720, at most one
     * per bucket per server label. Master with no parseable variants,
     * all variants >760, a known >760 direct stream, or an
     * unknown-quality stream: buffered in [gate] as fallback only.
     * Returns the number of bucketed links emitted (fallback = 0, so
     * callers still try the next server/extractor for a bucketed link).
     */
    private suspend fun emitStream(
        label: String,
        streamUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>,
        gate: QualityGate,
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
        val hint = if (qualityHint > 0) qualityHint else qualityFromText(streamUrl)

        suspend fun buildLink(linkName: String, url: String, quality: Int): ExtractorLink =
            newExtractorLink(
                name, linkName, url,
                if (url.lowercase().contains(".m3u8")) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                }
            ) {
                this.referer = enc(referer)
                if (quality > 0) this.quality = quality
                if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                this.extractorData = extractorData
                if (audioTracks.isNotEmpty()) this.audioTracks = audioTracks
            }

        if (isM3u8) {
            val playlist = runCatching {
                app.get(streamUrl, referer = enc(referer), headers = safeHeaders).text
            }.getOrNull()
            if (playlist != null && playlist.contains("#EXT-X-STREAM-INF")) {
                val variants = mutableListOf<Pair<Int, String>>()
                val lines = playlist.lines()
                for (i in lines.indices) {
                    val line = lines[i].trim()
                    if (!line.startsWith("#EXT-X-STREAM-INF")) continue
                    val uri = lines.drop(i + 1).firstOrNull {
                        it.isNotBlank() && !it.startsWith("#")
                    }?.trim() ?: continue
                    val height = Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                        ?.groupValues?.get(1)?.toIntOrNull()
                        ?: qualityFromText(uri).takeIf { it > 0 }
                        ?: continue
                    val resolved = runCatching {
                        java.net.URL(java.net.URL(streamUrl), uri).toString()
                    }.getOrNull() ?: continue
                    variants += height to resolved
                }
                val distinct = variants.distinctBy { it.second }
                if (distinct.isNotEmpty()) {
                    var emitted = 0
                    val byBucket = distinct
                        .mapNotNull { (height, url) ->
                            bucketOf(height)?.let { bucket -> Triple(bucket, height, url) }
                        }
                        .groupBy { it.first }
                    for (bucket in listOf(360, 480, 720)) {
                        val group = byBucket[bucket] ?: continue
                        // Exact height first, otherwise closest to the bucket.
                        val chosen = group.minWithOrNull(
                            compareBy<Triple<Int, Int, String>> {
                                kotlin.math.abs(it.second - bucket)
                            }.thenBy { it.second }
                        ) ?: continue
                        if (!gate.emittedBuckets.add("$label|$bucket")) continue
                        if (!seen.add(chosen.third)) continue
                        callback(buildLink("$label ${bucket}p", chosen.third, bucket))
                        gate.bucketed++
                        emitted++
                    }
                    if (emitted > 0) return emitted
                    if (byBucket.isEmpty()) {
                        // Every variant is >760: keep only the lowest as
                        // a clearly labeled fallback.
                        val lowest = distinct.minByOrNull { it.first }!!
                        if (seen.add(lowest.second)) {
                            gate.offerFallback(
                                lowest.first,
                                buildLink(
                                    "$label ${lowest.first}p (fallback)",
                                    lowest.second, lowest.first
                                )
                            )
                        }
                    }
                    // Bucketed variants existed but were already emitted
                    // for this server: not a zero-link situation.
                    return 0
                }
            }
        }

        // Single stream (direct file, media playlist, or unparseable
        // master): emit only if its known height buckets to 360/480/720.
        val bucket = bucketOf(hint)
        if (bucket != null) {
            if (!gate.emittedBuckets.add("$label|$bucket")) return 0
            callback(buildLink("$label ${bucket}p", streamUrl, bucket))
            gate.bucketed++
            return 1
        }
        if (hint > 760) {
            gate.offerFallback(
                hint, buildLink("$label ${hint}p (fallback)", streamUrl, hint)
            )
        } else {
            gate.offerFallback(
                761, buildLink("$label Auto (fallback)", streamUrl, hint)
            )
        }
        return 0
    }

    /**
     * Expand links collected from loadExtractor under the same rule:
     * HLS masters go through emitStream; direct links are bucketed by
     * their known quality (relabeled to the bucket), dropped to the
     * gate fallback if >760 or unknown. Bucketed links from this
     * server are collected and emitted ordered 360, 480, 720.
     */
    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>,
        gate: QualityGate
    ): Int {
        val collected = mutableListOf<ExtractorLink>()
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
            val effectiveLabel = label.ifBlank { link.name }
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                emitStream(
                    effectiveLabel, link.url,
                    link.referer.ifBlank { fallbackReferer },
                    { collected += it }, seen, gate,
                    link.headers, link.quality, link.extractorData, link.audioTracks
                )
            } else {
                val hint = if (link.quality > 0) link.quality
                    else qualityFromText(link.name + " " + link.url)
                val bucket = bucketOf(hint)
                if (!seen.add(link.url)) continue
                if (bucket != null) {
                    if (!gate.emittedBuckets.add("$effectiveLabel|$bucket")) continue
                    collected += relabel(link, "$effectiveLabel ${bucket}p", bucket)
                    gate.bucketed++
                } else if (hint > 760) {
                    gate.offerFallback(hint, relabel(link, "$effectiveLabel ${hint}p (fallback)", hint))
                } else {
                    gate.offerFallback(761, relabel(link, "$effectiveLabel Auto (fallback)", link.quality))
                }
            }
        }
        collected.sortedBy { it.quality }.forEach(callback)
        return collected.size
    }

    // ---------------------------------------------------------------- cards

    private fun Document.selectCards(): List<SearchResponse> {
        // Real card markup (verified in raw HTML): <a class="postBlockCol">
        // wrapping <div class="postBlockColImg"><img data-src=poster></div>
        // and <h3 class="title">. The img is NOT a direct child of the <a>.
        val cards = select("a.postBlockCol")
            .ifEmpty { select("a:has(img):has(h3)") }
        return cards.mapNotNull { it.toSearchResponse() }.distinctBy { it.url }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = fixUrlNull(attr("href"))?.takeIf { it.startsWith(mainUrl) } ?: return null
        val title = selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val poster = selectFirst("img")?.posterUrl()
        val year = YEAR_REGEX.find(title)?.value?.toIntOrNull()
        // Rating is a bare number inside the card link, next to the ribbon.
        val rating = ownText().let { RATING_REGEX.find(it)?.value?.toDoubleOrNull() }

        return when (typeOf(title, href)) {
            TvType.TvSeries -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
            TvType.Anime -> newMovieSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
            else -> newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
        }
    }

    /** Real poster URL, skipping the lazy-load placeholder. */
    private fun Element.posterUrl(): String? {
        val candidates = listOf(
            attr("data-src"), attr("data-lazy-src"), attr("data-original"),
            attr("srcset").substringBefore(" "), attr("src"),
        ).filter { it.isNotBlank() }
        val real = candidates.firstOrNull { it.contains("wp-content/uploads") }
            ?: candidates.firstOrNull { !it.contains("placeholder", ignoreCase = true) }
        return fixUrlNull(real)
    }

    private fun typeOf(title: String, url: String): TvType {
        val decoded = runCatching { java.net.URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)
        return when {
            title.startsWith("مسلسل") || title.startsWith("برنامج") ||
                decoded.contains("/series/") || decoded.contains("الحلقة") -> TvType.TvSeries
            title.startsWith("انمي") || title.startsWith("أنمي") ||
                decoded.contains("/category/anime") -> TvType.Anime
            else -> TvType.Movie
        }
    }

    // --------------------------------------------------------------- detail

    /** Arabic label -> value rows from the metadata table. */
    private fun Document.metadata(): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (row in select("table tr")) {
            val cells = row.select("td, th")
            if (cells.size >= 2) {
                val label = cells[0].text().trim()
                val value = cells[1].text().trim()
                if (label.isNotEmpty() && value.isNotEmpty() && label.length <= 30) {
                    map.putIfAbsent(label, value)
                }
            }
        }
        return map
    }

    /** Paragraph following the <h2> whose text contains [heading]. */
    private fun Document.sectionText(heading: String): String? {
        val h2 = select("h2").firstOrNull { it.text().contains(heading) } ?: return null
        var el = h2.nextElementSibling()
        while (el != null) {
            if (el.tagName() == "p" && el.text().isNotBlank()) return el.text().trim()
            if (el.tagName() == "h2") break
            el = el.nextElementSibling()
        }
        return h2.parent()?.selectFirst("p")?.text()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun Document.episodes() =
        select("a[href]")
            .filter { link ->
                val text = link.text()
                text.contains("الحلقة") && EPISODE_REGEX.containsMatchIn(text)
            }
            .mapNotNull { link ->
                val href = fixUrlNull(link.attr("href")) ?: return@mapNotNull null
                val number = EPISODE_REGEX.find(link.text())?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                newEpisode(href) {
                    this.name = "الحلقة $number"
                    this.episode = number
                    this.season = 1
                }
            }
            .distinctBy { it.episode }
            .sortedBy { it.episode }

    // -------------------------------------------------------------- servers

    /**
     * Candidate watch/embed/download URLs on a detail page: player iframes,
     * <video>/<source>, data-* / onclick attributes holding a URL, download
     * table links, and stream URLs embedded in scripts. The site gates some
     * content behind a subscription, so this can legitimately be empty for
     * guests — loadLinks then returns false instead of inventing links.
     */
    private fun Document.serverCandidates(): List<String> {
        val candidates = linkedSetOf<String>()

        // Real server markup (verified in raw HTML): each server is
        // <li onclick="loadIframe(this, 'https://egybesttv.net/watch/?url=<base64>')">
        // where the base64 decodes to the real embed URL on the host
        // (bysetayico, cybervynx, vidmoly, ...). Decode it so loadExtractor
        // receives the embed directly instead of the site's watch wrapper.
        for (li in select("#watch-servers-list li[onclick], .servList li[onclick]")) {
            val watchUrl = URL_REGEX.find(li.attr("onclick"))?.value ?: continue
            decodeWatchUrl(watchUrl)?.let { candidates += it }
        }

        select("iframe[src], embed[src], video[src], source[src]").forEach { el ->
            fixUrlNull(el.attr("src"))?.let { candidates += it }
        }

        // Any element carrying a URL in a data-* or onclick attribute
        // (player box, server buttons, download buttons with href="#").
        for (el in select("[data-src], [data-url], [data-link], [data-embed], [data-video], [onclick]")) {
            for (attr in el.attributes()) {
                URL_REGEX.findAll(attr.value).forEach { candidates += it.value }
            }
        }

        // Download table: real hrefs only (the site also renders href="#").
        select("table a[href]").forEach { el ->
            val href = el.attr("href")
            if (href.startsWith("http")) candidates += fixUrl(href)
        }

        // Stream / embed URLs inside inline scripts.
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

        return candidates.map { candidate ->
            // Any leftover watch-wrapper URL gets decoded to its embed too.
            if (candidate.contains("/watch/?url=")) decodeWatchUrl(candidate) ?: candidate
            else candidate
        }.filter { candidate ->
            val lower = candidate.lowercase()
            !lower.contains("wp-content/uploads") &&
                !lower.contains("egybesttv.net/watch") &&
                !lower.endsWith(".jpg") && !lower.endsWith(".png") &&
                !lower.contains("facebook.com") && !lower.contains("twitter.com") &&
                !lower.contains("t.me/") && !lower.contains("youtube.com")
        }
    }

    /** egybesttv.net/watch/?url=<url-encoded base64 embed> -> embed URL. */
    private fun decodeWatchUrl(watchUrl: String): String? = runCatching {
        val encoded = watchUrl.substringAfter("url=", "").substringBefore("&")
        val base64 = java.net.URLDecoder.decode(encoded, "UTF-8")
        val decoded = String(android.util.Base64.decode(base64, android.util.Base64.DEFAULT))
        decoded.takeIf { it.startsWith("http") }
    }.getOrNull()

    private fun qualityOf(url: String): Int =
        QUALITY_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun parseDuration(text: String): Int? {
        // Site formats seen: "1:42:52" and "1h 20m".
        Regex("""(\d+):(\d{2})(?::(\d{2}))?""").find(text)?.let { match ->
            val first = match.groupValues[1].toIntOrNull() ?: return null
            val second = match.groupValues[2].toIntOrNull() ?: return null
            return if (match.groupValues[3].isNotEmpty()) first * 60 + second else first
        }
        val hours = Regex("""(\d+)\s*h""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val minutes = Regex("""(\d+)\s*m""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val total = hours * 60 + minutes
        return total.takeIf { it > 0 }
    }

    companion object {
        private val YEAR_REGEX = Regex("""\b(19|20)\d{2}\b""")
        private val RATING_REGEX = Regex("""\b\d{1,2}(?:\.\d+)?\b""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        private val URL_REGEX = Regex("""https?://[^\s"'<>\\)]+""")
    }
}

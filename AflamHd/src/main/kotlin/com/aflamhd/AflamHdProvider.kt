package com.aflamhd

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder


/**
 * abdo_aflamhd — aflamhd.com, substitute for cimaflash.si
 * (Cloudflare 403; no live cimaflash mirror found: .tv/.com parked,
 * other TLDs dead). Verified 2026-12-19.
 * - Cards: article.fx-card a.fx-card-poster[href=/movie/<slug>],
 *   .fx-card-name, img poster, .fx-eps-badge for series.
 * - Sections: /, /movies, /genre/<slug>. Search: /search?q=
 *   (Arabic verified).
 * - Detail /movie/<slug>: h1/og, episode links
 *   /watch/<slug>?s=<season>&e=<episode>.
 * - Playback: /watch/<slug>[?s=&e=] carries server embeds as
 *   [data-server][data-url] (vidsrc player.aflamhd.com/embed/...,
 *   vidlux.site/.xyz) plus an iframe. Chain verified to the player
 *   API (vs_src.php JSON -> inner embed CFG); the final stream step
 *   answered 403 to curl, so streams are scraped first, then handed
 *   to built-in extractors, and need on-device confirmation.
 */
class AflamHdProvider : MainAPI() {
    override var mainUrl = "https://aflamhd.com"
    override var name = "abdo_aflamhd"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "جديد الموقع",
        "$mainUrl/movies" to "أفلام",
        "$mainUrl/genre/action" to "أكشن",
        "$mainUrl/genre/drama" to "دراما",
        "$mainUrl/genre/comedy" to "كوميدي",
        "$mainUrl/genre/animation" to "رسوم متحركة",
        "$mainUrl/genre/horror" to "رعب"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val document: Document = app.get(request.data, referer = enc("$mainUrl/")).document
        return newHomePageResponse(request.name, document.parseCards(), hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search?q=" + URLEncoder.encode(query, "UTF-8")
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        return document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val cards: List<Element> = select("article.fx-card a.fx-card-poster[href]")
        for (card in cards) {
            val href: String = fixUrlNull(card.attr("href")) ?: continue
            if (!href.contains("/movie/") || !seen.add(href)) continue
            val title = card.selectFirst(".fx-card-name")?.text()?.trim()
                ?: card.attr("title").trim()
            if (title.isEmpty() || isAdult(title)) continue
            val poster: String? = fixUrlNull(card.selectFirst("img")?.attr("src")?.ifBlank { null })
            val isSeries = card.selectFirst(".fx-eps-badge") != null
            val type = if (isSeries) TvType.TvSeries else TvType.Movie
            results += newMovieSearchResponse(cleanTitle(title), href, type) {
                this.posterUrl = poster
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val detailUrl = url.replace("/watch/", "/movie/").substringBefore('?')
        val document: Document = app.get(detailUrl, referer = enc("$mainUrl/")).document
        val rawTitle: String = document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore("|")?.trim().orEmpty()
        val poster: String? = fixUrlNull(
            document.selectFirst("meta[property=og:image]")?.attr("content"))
        val plot: String? = document.selectFirst("meta[property=og:description]")
            ?.attr("content")?.trim()?.ifBlank { null }
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        val episodes = mutableListOf<Episode>()
        val seenEp = mutableSetOf<String>()
        val anchors: List<Element> = document.select("a[href*=/watch/]")
        for (anchor in anchors) {
            val href: String = fixUrlNull(anchor.attr("href")) ?: continue
            val season = Regex("""[?&]s=(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
            val epNum = Regex("""[?&]e=(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
            if (season == null || epNum == null) continue
            if (!seenEp.add("$season|$epNum")) continue
            episodes += newEpisode(href) {
                this.name = "الحلقة $epNum"; this.season = season; this.episode = epNum
                this.posterUrl = poster
            }
        }
        val recommendations = document.parseCards().filter { it.url != detailUrl }.take(20)
        val watchUrl = detailUrl.replace("/movie/", "/watch/")
        return if (episodes.isNotEmpty()) {
            newTvSeriesLoadResponse(cleanTitle(rawTitle), detailUrl, TvType.TvSeries,
                episodes.sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))) {
                this.posterUrl = poster; this.plot = plot; this.year = year
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(cleanTitle(rawTitle), detailUrl, TvType.Movie, watchUrl) {
                this.posterUrl = poster; this.plot = plot; this.year = year
                this.recommendations = recommendations
            }
        }
    }

    private val debugLog = mutableListOf<String>()

    override suspend fun loadLinks(
        data: String, isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        debugLog.clear()
        val watchUrl = if (data.contains("/watch/")) data
            else data.replace("/movie/", "/watch/")
        val collected = mutableListOf<ExtractorLink>()
        val collect: (ExtractorLink) -> Unit = { collected += it }
        val seen = linkedSetOf<String>()
        val candidates = mutableListOf<Pair<String, String>>()
        runCatching {
            val document: Document = app.get(watchUrl, referer = enc("$mainUrl/")).document
            val servers: List<Element> = document.select("[data-server][data-url]")
            for (server in servers) {
                val embed: String = fixUrlNull(server.attr("data-url")) ?: continue
                if (!embed.startsWith("http")) continue
                val label = server.attr("data-server").ifBlank { shortHost(embed) }
                if (candidates.none { it.second == embed }) candidates += label to embed
            }
            val frames: List<Element> = document.select("iframe[src]")
            for (frame in frames) {
                val src: String = fixUrlNull(frame.attr("src")) ?: continue
                if (src.startsWith("http") && candidates.none { it.second == src }) {
                    candidates += shortHost(src) to src
                }
            }
        }.onFailure { debugLog += "watchFetch=${it.javaClass.simpleName}" }
        debugLog += "servers=${candidates.size}"
        for ((label, embed) in candidates.take(8)) {
            resolveCandidate(label, embed, watchUrl, 0, subtitleCallback, collect, seen)
        }
        debugLog += "links=${collected.size}"
        val selected = selectLinks(collected)
        selected.forEach(callback)
        if (selected.isEmpty()) emitDebug(callback, debugLog)
        return true
    }


    /** Two inert DEBUG links, only when zero real links were found. */
    private suspend fun emitDebug(callback: (ExtractorLink) -> Unit, log: List<String>) {
        val text = log.joinToString(" ")
        callback(newExtractorLink(name, "DEBUG: " + text.take(350),
            "https://debug.invalid/1", ExtractorLinkType.VIDEO) { this.referer = enc("$mainUrl/") })
        callback(newExtractorLink(name, "DEBUG2: " + text.drop(350).take(350).ifBlank { "no-links" },
            "https://debug.invalid/2", ExtractorLinkType.VIDEO) { this.referer = enc("$mainUrl/") })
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
        val resp = runCatching { app.get(embed, referer = enc(referer)) }.getOrNull()
            ?: run { debugLog += "$label embedFetch=fail"; return 0 }
        debugLog += "$label embed=${resp.code}"
        val html = resp.text
        var emitted = scrapeHtml(label, html, embed, qualityHint, callback, seen)
        if (emitted == 0) emitted += followVsSrc(label, html, embed, qualityHint, callback, seen)
        if (emitted == 0 && embed.lowercase().contains("streamtape")) {
            // The real get_video URL is built by the robotlink
            // innerHTML assignment: prefix + ('x....').substring(n)...
            val match = STREAMTAPE_REGEX.find(html)
            if (match != null) {
                var tail = match.groupValues[2]
                for (sub in SUBSTRING_REGEX.findAll(match.groupValues[3])) {
                    val n = sub.groupValues[1].toIntOrNull() ?: 0
                    if (n in 0..tail.length) tail = tail.substring(n)
                }
                var videoUrl = match.groupValues[1] + tail
                if (videoUrl.startsWith("//")) videoUrl = "https:$videoUrl"
                if (videoUrl.contains("get_video")) {
                    emitted += emitStream(
                        label, videoUrl, embed, callback, seen,
                        qualityHint = qualityHint
                    )
                }
            }
        }
        if (emitted == 0) {
            val nested = IFRAME_REGEX.findAll(html)
                .map { it.groupValues[1] }
                .filter { it.startsWith("http") && !it.contains(mainUrl.substringAfter("://")) }
                .distinct().toList()
            for (n in nested) {
                emitted += scrapeEmbed(
                    shortHost(n), n, embed, qualityHint, callback, seen
                )
            }
        }
        if (emitted > 0) debugLog += "$label streams=$emitted"
        return emitted
    }


    /** vidsrc-style chain (player.aflamhd.com): embed page carries
     *  data-api="/vs_src.php?..." -> JSON {"src": inner embed} ->
     *  inner CFG.playerUrl/metaApi -> player page. Verified by curl
     *  2026-12-19 to the player step, which answered 403 "Session
     *  expired" to non-browser requests; each step is logged to
     *  DEBUG so the device test names exactly where it stops. */
    private suspend fun followVsSrc(
        label: String, html: String, embed: String, qualityHint: Int,
        callback: (ExtractorLink) -> Unit, seen: MutableSet<String>
    ): Int {
        val api = Regex("""data-api="([^"]+)"""").find(html)?.groupValues?.get(1)
            ?.replace("&amp;", "&") ?: return 0
        val origin = Regex("""^(https?://[^/]+)""").find(embed)?.groupValues?.get(1) ?: return 0
        val apiUrl = if (api.startsWith("http")) api else origin + api
        val srcResp = runCatching { app.get(apiUrl, referer = enc(embed)) }.getOrNull()
            ?: run { debugLog += "$label vsSrc=fail"; return 0 }
        debugLog += "$label vsSrc=${srcResp.code}"
        val inner = Regex(""""src"\s*:\s*"([^"]+)"""").find(srcResp.text)
            ?.groupValues?.get(1)?.replace("\\/", "/") ?: return 0
        val innerResp = runCatching { app.get(inner, referer = enc(embed)) }.getOrNull()
            ?: run { debugLog += "$label inner=fail"; return 0 }
        debugLog += "$label inner=${innerResp.code}"
        var emitted = scrapeHtml(label, innerResp.text, inner, qualityHint, callback, seen)
        val playerPath = Regex(""""playerUrl"\s*:\s*"([^"]+)"""").find(innerResp.text)
            ?.groupValues?.get(1)?.replace("\\u0026", "&")?.replace("\\/", "/")
        if (emitted == 0 && playerPath != null) {
            val innerOrigin = Regex("""^(https?://[^/]+)""").find(inner)?.groupValues?.get(1).orEmpty()
            val playerUrl = if (playerPath.startsWith("http")) playerPath else innerOrigin + playerPath
            val playerResp = runCatching { app.get(playerUrl, referer = enc(inner)) }.getOrNull()
            if (playerResp == null) {
                debugLog += "$label player=fail"
            } else {
                debugLog += "$label player=${playerResp.code}" +
                    if (playerResp.text.contains("Session expired")) "(expired)" else ""
                emitted += scrapeHtml(label, playerResp.text, playerUrl, qualityHint, callback, seen)
            }
        }
        return emitted
    }

    private suspend fun scrapeHtml(
        label: String,
        html: String,
        referer: String,
        qualityHint: Int,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        var emitted = 0
        val texts = mutableListOf(html)
        texts += unpackAll(html)
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val url = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')')
                if (url in seen) continue
                emitted += emitStream(
                    label, url, referer, callback, seen,
                    qualityHint = qualityHint
                )
            }
        }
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
     * Final link selection, applied once over the whole title. If any
     * bucketed (360/480/720) link exists, emit only those: one per
     * bucket per server, ordered 360,480,720, dropping Auto masters,
     * >720 and unknown links. Otherwise emit a single labeled
     * fallback (Auto ranked just above 720, then lowest known
     * height, unknown last) so filtering alone never yields zero.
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
     * otherwise emit a labeled Auto/unknown fallback.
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
        if (!streamUrl.lowercase().contains(".m3u8")) {
            val code = runCatching { app.head(streamUrl, referer = enc(referer)).code }.getOrNull()
            if (code == 404 || code == 410) { debugLog += "$label probe=$code"; return 0 }
        }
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
            val (height, variantUrl) = variants.minByOrNull { it.first } ?: return 0
            if (!seen.add(variantUrl)) return 0
            emit(
                "$label ${height}p (fallback)", variantUrl,
                ExtractorLinkType.M3U8, height
            )
            return 1
        }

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
     * Expand links collected from loadExtractor: HLS masters go
     * through emitStream (bucketed variants, headers preserved).
     * Other links are bucketed by their known quality; >720/unknown
     * extractor links become fallback-only.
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

    /**
     * Dean Edwards packed JS unpacking by index parsing. Tries EVERY
     * .split('|') occurrence; the payload starts at the last }('
     * before the radix/count marker.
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

    private fun isAdult(text: String): Boolean =
        text.contains("+18") || text.contains("للكبار فقط") ||
            text.contains("18+", ignoreCase = true)

    private fun typeOf(rawTitle: String, path: String): TvType = when {
        rawTitle.contains("انمي") || rawTitle.contains("أنمي") -> TvType.Anime
        rawTitle.contains("مسلسل") || rawTitle.contains("الحلقة") ||
            path.startsWith("/series/") -> TvType.TvSeries
        else -> TvType.Movie
    }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("^(مشاهدة\\s+)?(فيلم|مسلسل|انمي|أنمي|برنامج)\\s+"), "")
        .replace(Regex("\\s+(اون لاين|أون لاين)\\s*$"), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل)\\s*$"), "")
        .replace(Regex("\\s*\\((19|20)\\d{2}\\)\\s*$"), "")
        .replace(Regex("\\s+(19|20)\\d{2}\\s*$"), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة)\\s*$"), "")
        .trim()
        .ifEmpty { raw.trim() }

    /** Series title: drop season/episode suffixes, keep the show name. */
    private fun cleanSeriesTitle(raw: String): String {
        var title = raw
            .replace(Regex("\\s+الحلقة\\s+\\d+.*$"), "")
            .replace(
                Regex(
                    "\\s+الموسم\\s+(الاول|الأول|الثاني عشر|الثاني|الثالث|الرابع|" +
                        "الخامس|السادس|السابع|الثامن|التاسع|العاشر|" +
                        "الحادي عشر|\\d+)\\s*$"
                ), ""
            )
        title = cleanTitle(title)
        return title.ifEmpty { cleanTitle(raw) }
    }

    companion object {
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
        private val STREAMTAPE_REGEX = Regex(
            """getElementById\('robotlink'\)\.innerHTML\s*=\s*'([^']+)'\s*\+\s*\('([^']+)'\)((?:\.substring\(\d+\))+)"""
        )
        private val SUBSTRING_REGEX = Regex("""\.substring\((\d+)\)""")
    }
}

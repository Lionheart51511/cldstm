package com.shooflive

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder


/**
 * abdo_shooflive — shooflive.watch (Arabic/Turkish/Asian series+movies).
 * Verified 2026-12-19: cards .block-post a[href] (.title, img[data-src]),
 * sections /arabic-series/ /turkish-series/ /foreign-series/
 * /asian-series/ /dubbed-series/ /ramadan-series-2026/ /arabic-movies/
 * /foreign-movies/ /animation-movies/ with /page/N/, search /?s=
 * (Arabic). Series page lists /episode/ cards (الحلقة N), movie/episode
 * detail embeds shooof.online/albaplayer/<slug> with ?serv=1..6 servers
 * (Cdnplus/Voe/AnaFast/MP4Plus/Vidspeeds/Vk); cdnplus embed unpacks to
 * a master m3u8 answering 200, mp4plus to mp4 answering 206.
 */
class ShoofLiveProvider : MainAPI() {
    override var mainUrl = "https://shooflive.watch"
    override var name = "abdo_shooflive"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/turkish-series/" to "مسلسلات تركية",
        "$mainUrl/arabic-series/" to "مسلسلات عربية",
        "$mainUrl/ramadan-series-2026/" to "رمضان 2026",
        "$mainUrl/asian-series/" to "مسلسلات آسيوية",
        "$mainUrl/foreign-series/" to "مسلسلات أجنبية",
        "$mainUrl/dubbed-series/" to "مسلسلات مدبلجة",
        "$mainUrl/arabic-movies/" to "أفلام عربية",
        "$mainUrl/foreign-movies/" to "أفلام أجنبية",
        "$mainUrl/animation-movies/" to "أفلام أنيميشن"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page > 1) request.data.trimEnd('/') + "/page/$page/"
            else request.data
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val cards = document.parseCards()
        return newHomePageResponse(request.name, cards,
            hasNext = cards.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=" + URLEncoder.encode(query, "UTF-8")
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        return document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val cards: List<Element> = select(".block-post")
        for (card in cards) {
            val link: Element = card.selectFirst(
                "a[href*=/series/], a[href*=/movies/], a[href*=/episode/]")
                ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!seen.add(href)) continue
            var title = card.selectFirst(".title")?.text()?.trim().orEmpty()
            if (title.isEmpty()) title = link.attr("title").trim()
            if (title.isEmpty() || isAdult(title)) continue
            val img: Element? = card.selectFirst("img")
            var poster: String? = img?.attr("data-src")?.ifBlank { null }
                ?: img?.attr("src")?.ifBlank { null }
            if (poster?.contains("data:image") == true) poster = null
            poster = poster?.let { fixUrlNull(it) }
            val type = when {
                title.contains("انمي") || title.contains("أنمي") -> TvType.Anime
                href.contains("/movies/") -> TvType.Movie
                else -> TvType.TvSeries
            }
            results += newMovieSearchResponse(cleanTitle(title), href, type) {
                this.posterUrl = poster
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val rawTitle: String = document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("title")?.text()
                ?.substringBefore(" - شوف لايف")?.trim().orEmpty()
        val poster: String? = fixUrlNull(
            document.selectFirst("meta[property=og:image]")?.attr("content")
                ?: document.select("img[src*=/wp-content/uploads/]")
                    .firstOrNull { !it.attr("src").contains("logo") }
                    ?.attr("src"))
        val plot: String? = document.selectFirst("meta[name=description]")
            ?.attr("content")?.trim()?.ifBlank { null }
        val episodes = mutableListOf<Episode>()
        val seen = mutableSetOf<String>()
        val cards: List<Element> = document.select(".block-post")
        for (card in cards) {
            val link: Element = card.selectFirst("a[href*=/episode/]")
                ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!seen.add(href)) continue
            val title = card.selectFirst(".title")?.text()?.trim()
                ?: link.attr("title").trim()
            val epNum = EPISODE_REGEX.find(title)?.groupValues?.get(1)
                ?.toIntOrNull() ?: continue
            val season = Regex("""الموسم\s*(\d+)""").find(title)
                ?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val epPoster = fixUrlNull(
                card.selectFirst("img")?.attr("data-src")?.ifBlank { null })
            episodes += newEpisode(href) {
                this.name = "الحلقة $epNum"
                this.season = season
                this.episode = epNum
                this.posterUrl = epPoster ?: poster
            }
        }
        val recommendations = document.parseCards()
            .filter { it.url != url && !it.url.contains("/episode/") }.take(20)
        val isSeries = url.contains("/series/") || url.contains("/episode/") ||
            rawTitle.contains("مسلسل")
        if (isSeries && episodes.isEmpty() && url.contains("/episode/")) {
            val epNum = EPISODE_REGEX.find(rawTitle)?.groupValues?.get(1)
                ?.toIntOrNull() ?: 1
            episodes += newEpisode(url) {
                this.name = "الحلقة $epNum"
                this.season = 1
                this.episode = epNum
                this.posterUrl = poster
            }
        }
        return if (isSeries && episodes.isNotEmpty()) {
            newTvSeriesLoadResponse(cleanSeriesTitle(rawTitle), url,
                TvType.TvSeries,
                episodes.distinctBy { (it.season ?: 1) to it.episode }
                    .sortedWith(compareBy({ it.season ?: 1 },
                        { it.episode ?: 0 }))) {
                this.posterUrl = poster; this.plot = plot
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(cleanTitle(rawTitle), url, TvType.Movie, url) {
                this.posterUrl = poster; this.plot = plot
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
        val collected = mutableListOf<ExtractorLink>()
        val collect: (ExtractorLink) -> Unit = { collected += it }
        val seen = linkedSetOf<String>()
        runCatching {
            val html = app.get(data, referer = enc("$mainUrl/")).text
            val player = Regex("""https?://[^"'\s]+/albaplayer/[^"'\s]+""")
                .find(html)?.value?.trim()
            debugLog += "player=${player != null}"
            if (player != null) {
                for (serv in 1..8) {
                    val servUrl = player.substringBefore('?') + "?serv=$serv"
                    val servHtml = runCatching {
                        app.get(servUrl, referer = enc(data)).text
                    }.getOrNull() ?: continue
                    val label = Regex(
                        """<a class="aplr-link[^"]*" href="[^"]*serv=$serv"[^>]*>([^<]+)</a>""")
                        .find(servHtml)?.groupValues?.get(1)?.trim()
                        ?: "Server $serv"
                    val embed = Regex("""<iframe[^>]+src="([^"]+)"""", RegexOption.DOT_MATCHES_ALL)
                        .find(servHtml)?.groupValues?.get(1)?.trim()
                    if (embed.isNullOrBlank() || !embed.startsWith("http")) continue
                    debugLog += "$label embed"
                    resolveCandidate(label, embed, servUrl, 0,
                        subtitleCallback, collect, seen)
                }
            }
            if (collected.isEmpty()) {
                val iframes = IFRAME_REGEX.findAll(html)
                    .map { it.groupValues[1].trim() }
                    .filter { it.startsWith("http") && !it.contains("shooflive") }
                    .distinct().toList()
                for (frame in iframes) {
                    resolveCandidate(shortHost(frame), frame, data, 0,
                        subtitleCallback, collect, seen)
                }
            }
        }.onFailure { debugLog += "fetch=${it.javaClass.simpleName}" }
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
        val html = runCatching { app.get(embed, referer = enc(referer)).text }
            .getOrNull() ?: return 0
        var emitted = scrapeHtml(label, html, embed, qualityHint, callback, seen)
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

package com.moviztime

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
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * MovizTime / وقت الأفلام (moviztime.cloud; moviztime.shop now returns
 * Cloudflare 403 to automated checks, verified 2026-12-18) — inspected live Dec 2026, raw
 * HTML accessible. WordPress "pinthis" theme.
 *
 * - Cards: article.pinbox, poster img src, title h2.title-2 a,
 *   span._quality_tag (e.g. "تم اضافة الحلقة 9").
 * - Detail: /<arabic-slug>/ movies, /series/<slug>/, /anime/<slug>/.
 *   Categories: /category/<Arabic slug>/ (verified أفلام-أجنبية,
 *   مسلسلات-أجنبية-مترجمة-e, قائمة-الأنمي-b, أفلام-هندية, أفلام-تركية,
 *   مسلسلات-كورية, أفلام-2026, movies_collections). Search: /?s=<query>.
 *   Pagination: page/<n>/.
 * - Movie playback: #servers_tabs .single_tab iframe[data-src] ->
 *   vidhls.com/player/index.php?data=<hash>. Series episodes:
 *   button.ep-item onclick sets iframe_area to a vidhls player URL.
 * - vidhls page (needs the site referer, else 404) holds
 *   FirePlayer JSON: "videoUrl":"/cdn/hls/<hash>/master.txt",
 *   "videoServer":"17", title "[720]-...". The player script builds
 *   https://<player-host><videoUrl>?s=<videoServer>; verified with curl
 *   to a real HLS master playlist (single 1080p variant on the sampled
 *   title, so the quality gate emits it only as the labeled fallback
 *   when no 360/480/720 exists anywhere for the title).
 */
class MovizTimeProvider : MainAPI() {
    override var mainUrl = "https://moviztime.cloud"
    override var name = "moviztime_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "الأحدث",
        "$mainUrl/category/أفلام-أجنبية/" to "أفلام أجنبية",
        "$mainUrl/category/مسلسلات-أجنبية-مترجمة-e/" to "مسلسلات أجنبية",
        "$mainUrl/category/قائمة-الأنمي-b/" to "قائمة الأنمي",
        "$mainUrl/category/أفلام-2026/" to "أفلام 2026",
        "$mainUrl/category/أفلام-هندية/" to "أفلام هندية",
        "$mainUrl/category/أفلام-تركية/" to "أفلام تركية",
        "$mainUrl/category/مسلسلات-كورية/" to "مسلسلات كورية",
        "$mainUrl/category/movies_collections/" to "سلاسل الأفلام",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = if (request.data.endsWith("/")) request.data else request.data + "/"
        val url = if (page <= 1) request.data else base + "page/$page/"
        val document = app.get(url, referer = "$mainUrl/").document
        val items = document.parseCards()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=" + URLEncoder.encode(query, "UTF-8")
        val document = app.get(url, referer = "$mainUrl/").document
        return document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val cards = select("article.pinbox").mapNotNull { it.toSearchResponse() }
        if (cards.isNotEmpty()) return cards.distinctBy { it.url }
        // Related-posts style fallback (detail pages).
        return select("div.relatedpost").mapNotNull { el ->
            val link = el.selectFirst("a[href][title]") ?: return@mapNotNull null
            val href = fixUrlNull(link.attr("href")) ?: return@mapNotNull null
            if (!href.startsWith(mainUrl)) return@mapNotNull null
            val rawTitle = link.attr("title").trim().ifEmpty { link.text().trim() }
            if (rawTitle.isEmpty()) return@mapNotNull null
            val poster = el.selectFirst("img")?.attr("src")?.let { fixUrlNull(it) }
            makeSearchResponse(rawTitle, href, poster)
        }.distinctBy { it.url }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val link = selectFirst("h2.title-2 a[href]") ?: selectFirst("p.thumb a[href]")
            ?: return null
        val href = fixUrlNull(link.attr("href"))?.takeIf { it.startsWith(mainUrl) }
            ?: return null
        val rawTitle = link.text().trim()
            .ifEmpty { link.attr("title").trim() }
            .ifEmpty { selectFirst("img")?.attr("alt")?.trim().orEmpty() }
            .takeIf { it.isNotEmpty() } ?: return null
        val poster: String? = selectFirst("img")?.let { el: Element ->
            val ds: String = el.attr("data-src")
            val s: String = el.attr("src")
            fixUrlNull(ds.takeIf { it.isNotBlank() } ?: s)
        }
        return makeSearchResponse(rawTitle, href, poster)
    }

    private fun makeSearchResponse(
        rawTitle: String, href: String, poster: String?
    ): SearchResponse {
        val title = cleanTitle(rawTitle)
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        return when (typeOf(rawTitle, href, "")) {
            TvType.Anime -> newTvSeriesSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
                this.year = year
            }
            TvType.TvSeries -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
            else -> newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, referer = "$mainUrl/").document
        val rawTitle = document.selectFirst("h1.title-3")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore(" - ")?.trim()
            ?: url.substringAfterLast('/')
        val title = cleanTitle(rawTitle)
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
            ?: document.selectFirst("img.post__thumb")?.attr("src")?.let { fixUrlNull(it) }
        val details = document.select("p.movie_details_section").mapNotNull { el ->
            val key = el.selectFirst("span.ttl")?.text()?.trim()?.trimEnd(':')?.trim()
            val value = el.selectFirst("span.cntt")?.text()?.trim()
            if (key.isNullOrEmpty() || value.isNullOrEmpty()) null else key to value
        }.toMap()
        val plot = details.entries.firstOrNull { it.key.startsWith("قصة") }?.value
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")
                ?.trim()?.takeIf { it.isNotEmpty() }
        val year = details["سنة الإنتاج"]?.let { YEAR_REGEX.find(it)?.value?.toIntOrNull() }
            ?: YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        val tags = details.entries.firstOrNull { it.key.startsWith("نوع") }?.value
            ?.split("-", "،", ",")?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: emptyList()
        val recommendations = document.parseCards().filter { it.url != url }

        // Series/anime episodes: button.ep-item onclick -> vidhls player.
        val episodeNums = document.select("button.ep-item")
            .mapNotNull { btn ->
                EPISODE_REGEX.find(btn.text())?.groupValues?.get(1)?.toIntOrNull()
            }.distinct().sorted()
        val isSeries = url.contains("/series/") || url.contains("/anime/") ||
            episodeNums.isNotEmpty()

        return if (isSeries) {
            val episodes = if (episodeNums.isNotEmpty()) {
                episodeNums.map { epNum ->
                    newEpisode("$url#ep=$epNum") {
                        this.name = "الحلقة $epNum"
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                }
            } else {
                listOf(newEpisode(url) { this.name = title; this.posterUrl = poster })
            }
            val type = if (url.contains("/anime/") || rawTitle.contains("أنمي") ||
                rawTitle.contains("انمي")
            ) TvType.Anime else TvType.TvSeries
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

    /** vidhls embed URLs for a detail page (movie tabs, or one episode). */
    private fun Document.vidhlsEmbeds(episode: Int?): List<String> {
        val embeds = linkedSetOf<String>()
        select("#servers_tabs .single_tab iframe").forEach { frame ->
            val src = frame.attr("data-src").ifBlank { frame.attr("src") }
            if (src.contains("vidhls")) fixUrlNull(src)?.let { embeds += it }
        }
        select("button.ep-item").forEach { btn ->
            val epNum = EPISODE_REGEX.find(btn.text())?.groupValues?.get(1)?.toIntOrNull()
            if (episode != null && epNum != episode) return@forEach
            VIDHLS_REGEX.find(btn.attr("onclick"))?.value?.let { embeds += it }
        }
        // Any other vidhls iframe on the page.
        select("iframe").forEach { frame ->
            val src = frame.attr("data-src").ifBlank { frame.attr("src") }
            if (src.contains("vidhls")) fixUrlNull(src)?.let { embeds += it }
        }
        return embeds.toList()
    }

    /**
     * Resolve a vidhls player page to its HLS master URL. The page needs
     * the site referer (404 without it) and holds FirePlayer JSON with
     * videoUrl + videoServer; the player script requests
     * https://<player-host><videoUrl>?s=<videoServer>.
     */
    private suspend fun resolveVidhls(embed: String, referer: String): String? {
        val resp = runCatching { app.get(embed, referer = enc(referer)) }.getOrNull()
            ?: return null
        debugLog += "vidhls code=${resp.code} len=${resp.text.length}"
        val videoUrl = VIDEO_URL_REGEX.find(resp.text)?.groupValues?.get(1)
            ?.replace("\\/", "/") ?: return null
        val server = VIDEO_SERVER_REGEX.find(resp.text)?.groupValues?.get(1)
        val host = embed.substringAfter("://").substringBefore("/")
        val stream = if (videoUrl.startsWith("http")) videoUrl
            else "https://$host" + if (videoUrl.startsWith("/")) videoUrl else "/$videoUrl"
        return if (server.isNullOrBlank() || stream.contains("?")) stream
            else "$stream?s=$server"
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        debugLog.clear()
        val episode = EP_FRAGMENT_REGEX.find(data)?.groupValues?.get(1)?.toIntOrNull()
        val detailUrl = data.substringBefore("#")
        val detail = app.get(detailUrl, referer = "$mainUrl/").document
        val embeds = detail.vidhlsEmbeds(episode)
        debugLog += "embeds=${embeds.size} ep=$episode"

        val seen = linkedSetOf<String>()
        val gate = QualityGate()
        for ((index, embed) in embeds.withIndex()) {
            val label = if (embeds.size > 1) "سيرفر ${index + 1}" else "وقت الأفلام"
            val stream = resolveVidhls(embed, detailUrl)
            if (stream != null) {
                if (emitStream(label, stream, embed, callback, seen, gate) > 0) {
                    found = true
                }
                continue
            }
            // Fallback: scrape the embed, then built-in extractors.
            if (scrapeEmbed(embed, detailUrl, label, callback, seen, gate)) {
                found = true
            } else {
                val collected = mutableListOf<ExtractorLink>()
                runCatching {
                    loadExtractor(embed, enc(detailUrl), subtitleCallback) {
                        collected += it
                    }
                }
                if (expandLinks(label, collected, detailUrl, callback, seen, gate) > 0) {
                    found = true
                }
            }
        }
        if (gate.flushFallback(callback)) found = true
        if (!found) {
            val report = "DEBUG: no links; embeds=${embeds.size} ep=$episode " +
                debugLog.joinToString(" | ")
            callback(
                newExtractorLink(name, report.take(220), detailUrl, ExtractorLinkType.VIDEO) {
                    this.referer = enc("$mainUrl/")
                }
            )
            found = true
        }
        return found
    }

    /** Fetch an embed page and pull direct m3u8/mp4 URLs out of its scripts,
     *  including Dean Edwards packed JS used by earnvids/fastvid-style hosts. */
    private suspend fun scrapeEmbed(
        embed: String,
        referer: String,
        label: String,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>,
        gate: QualityGate
    ): Boolean {
        val resp = runCatching { app.get(embed, referer = enc(referer)) }.getOrNull()
        if (resp == null) {
            debugLog += "scrape ${embed.substringAfter("://").substringBefore("/")} ERR"
            return false
        }
        val html = resp.text
        debugLog += "scrape ${embed.substringAfter("://").substringBefore("/")} " +
            "code=${resp.code} len=${html.length} packed=${html.contains(".split('|')")}"
        val texts = mutableListOf(html)
        unpackPacked(html)?.let { texts += it }
        // Collect this server's bucketed links so they can be emitted
        // ordered 360, 480, 720 even across several scraped streams.
        val collected = mutableListOf<ExtractorLink>()
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val url = m.value.replace("\\/", "/").trimEnd('\\', '"', '\'', ',', ')')
                if (url in seen) continue
                emitStream(label, url, embed, { collected += it }, seen, gate)
            }
        }
        collected.sortedBy { it.quality }.forEach(callback)
        debugLog += "streams=${collected.size}"
        return collected.isNotEmpty()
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
        private val extraLinks = mutableListOf<Pair<Int, ExtractorLink>>()
        val hasFallback: Boolean get() = extraLinks.isNotEmpty()

        /** Quality rule 2026-12-26: delete no quality. 360/480/720 are
         *  emitted first; higher and unknown/Auto links are buffered here
         *  and flushed after them, higher ascending, unknown last. */
        fun offerFallback(rank: Int, link: ExtractorLink) {
            val effectiveRank = if (rank == 761) 10000 else rank
            if (extraLinks.any { it.second.url == link.url }) return
            if (extraLinks.any { it.second.name == link.name }) return
            extraLinks += effectiveRank to link
        }

        fun flushFallback(callback: (ExtractorLink) -> Unit): Boolean {
            if (extraLinks.isEmpty()) return false
            extraLinks.sortedBy { it.first }.forEach { callback(it.second) }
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
        val isM3u8 = streamUrl.lowercase().contains(".m3u8") ||
            streamUrl.lowercase().contains("/cdn/hls/") ||
            streamUrl.lowercase().contains("master.txt")
        val hint = if (qualityHint > 0) qualityHint else qualityFromText(streamUrl)

        suspend fun buildLink(linkName: String, url: String, quality: Int): ExtractorLink =
            newExtractorLink(
                name, linkName, url,
                if (url.lowercase().contains(".m3u8") || url.lowercase().contains("/cdn/hls/") ||
                    url.lowercase().contains("master.txt")) {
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
                    // Keep higher qualities too (2026-12-26 rule):
                    // buffer every >760 variant, flushed after 360/480/720.
                    for ((height, variantUrl) in distinct.filter { it.first > 760 }
                        .sortedBy { it.first }) {
                        if (seen.add(variantUrl)) {
                            gate.offerFallback(
                                height,
                                buildLink(
                                    "$label ${height}p (fallback)",
                                    variantUrl, height
                                )
                            )
                        }
                    }
                    if (emitted > 0) return emitted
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
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8 ||
                link.url.lowercase().contains("/cdn/hls/") ||
                link.url.lowercase().contains("master.txt")) {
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

    private fun unpackPacked(html: String): String? {
        val splitIdx = html.indexOf(".split('|')")
        if (splitIdx < 0) return null
        val wordsStart = html.lastIndexOf("','", splitIdx)
        // locate ",<radix>,<count>,'" right before the word list
        val marker = Regex("""',(\d+),(\d+),'""").findAll(html.substring(0, splitIdx)).lastOrNull()
            ?: return null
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

    private fun typeOf(rawTitle: String, href: String, categ: String): TvType {
        val text = rawTitle + " " + categ
        return when {
            text.contains("انمي") -> TvType.Anime
            href.contains("/series/") || href.contains("/anime/") || text.contains("مسلسل") ||
                text.contains("برنامج") -> TvType.TvSeries
            else -> TvType.Movie
        }
    }

    private fun cleanTitle(raw: String): String {
        var title = raw.trim()
        title = title.replace(Regex("""^(فيلم|مسلسل|برنامج|انمي|عرض)\s+"""), "")
        title = title.replace(Regex("""\s+الموسم\s+\S+.*$"""), "")
        title = title.replace(Regex("""\s+الحلقة\s+\d+.*$"""), "")
        title = title.replace(Regex("""\s+(مترجم|مترجمة|مدبلج|مدبلجة)(\s+اون\s+لاين)?\s*$"""), "")
        title = title.replace(Regex("""\s+اون\s+لاين\s*$"""), "")
        title = title.replace(Regex("""\s+\d{4}\s*$"""), "")
        return title.trim().ifEmpty { raw.trim() }
    }

    companion object {
        private val debugLog = mutableListOf<String>()
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val EP_FRAGMENT_REGEX = Regex("""#ep=(\d+)""")
        private val VIDHLS_REGEX =
            Regex("""https?://[^\s"'<>]+vidhls[^\s"'<>]*""")
        private val VIDEO_URL_REGEX = Regex(""""videoUrl"\s*:\s*"([^"]+)"""")
        private val VIDEO_SERVER_REGEX = Regex(""""videoServer"\s*:\s*"([^"]+)"""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
    }
}

package com.qissateshq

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
 * QissatEshq / قصة عشق (qeseh.net, reached via esheeq.net redirect) —
 * substitute for dead Dardarkom, inspected live Dec 2026, raw HTML
 * accessible. (The k.3chk.net mirror gates playback behind a camalk.net
 * wait-page loop for non-browser requests, so this mirror is used.)
 *
 * - Cards: .block-post > a[href][title], .title text, poster in
 *   .imgBg style background-image, .episodeNum for episodes.
 * - Detail: /clarus/<slug>-episode-<n>/ episodes, /yeni-show/<slug>/
 *   series, /movies/<slug>/ movies. Sections: /, /son-bolumler/ (آخر
 *   الحلقات), /category/yeni-filmler/ (أفلام), /category/alarshif/
 *   (مسلسلات كاملة). Search: /?s=<query> (redirects to /search/<q>/,
 *   returns show cards). Pagination: page/<n>/.
 * - Playback: detail page a.fullscreen-clickable href carries a base64
 *   JSON "post" param (possibly nested in an ad-interstitial url=)
 *   with servers[{name,id}]. Server embed mapping verified from the
 *   player page script: Arab HD -> arabhd.onl/embed-<id>.html,
 *   estream -> arabveturk.com/embed-<id>.html, ok -> ok.ru/videoembed/<id>,
 *   box -> youdboox.com/embed-<id>.html, now -> extreamnow.org/embed-<id>.html,
 *   Red HD -> iplayerhls.com/e/<id>, Pro HD -> w.larhu.website/play.php?id=<id>,
 *   pro -> mdna.upns.online/#<id>, facebook -> app.videas.fr/embed/media/<id>,
 *   youtube_in -> youtube.com/embed/<id>, express -> direct cloud.mail.ru
 *   public link (extractor only). Arab HD embed verified end-to-end with
 *   curl: Dean Edwards packed JS unpacks to a master.m3u8 with real
 *   360/480/720 variants.
 */
class QissatEshqProvider : MainAPI() {
    override var mainUrl = "https://qeseh.net"
    override var name = "qissateshq_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "الأحدث",
        "$mainUrl/son-bolumler/" to "آخر الحلقات",
        "$mainUrl/category/yeni-filmler/" to "أفلام تركية",
        "$mainUrl/category/alarshif/" to "مسلسلات كاملة",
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
        return select("div.block-post").mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val link = selectFirst("a[href]") ?: return null
        val href = fixUrlNull(link.attr("href"))?.takeIf { it.startsWith(mainUrl) }
            ?: return null
        val rawTitle = selectFirst("div.title")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: link.attr("title").substringBefore(" - قصة عشق").trim()
                .takeIf { it.isNotEmpty() }
            ?: return null
        val style = selectFirst("div.imgBg")?.attr("style").orEmpty()
        val poster = BG_IMAGE_REGEX.find(style)?.groupValues?.get(1)
            ?.let { fixUrlNull(it) }
            ?: selectFirst("img")?.attr("src")?.let { fixUrlNull(it) }
        val title = cleanTitle(rawTitle)
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        return if (href.contains("/movies/")) {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, referer = "$mainUrl/").document
        val rawTitle = document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore(" - قصة عشق")?.trim()
            ?: url.substringAfterLast('/')
        val title = cleanTitle(rawTitle)
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
            ?: document.selectFirst("div.modern-player-container")?.attr("style")
                ?.let { BG_IMAGE_REGEX.find(it)?.groupValues?.get(1) }
                ?.let { fixUrlNull(it) }
        val plot = document.selectFirst("meta[property=og:description]")?.attr("content")
            ?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[name=description]")?.attr("content")
                ?.trim()?.takeIf { it.isNotEmpty() }
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        val recommendations = document.parseCards()
            .filter { it.url != url && !it.url.contains("/clarus/") }

        // Episode cards on show/episode pages.
        val episodeLinks = document.select("div.block-post a[href*=/clarus/]")
            .mapNotNull { link ->
                val href = fixUrlNull(link.attr("href")) ?: return@mapNotNull null
                val text = link.selectFirst("div.title")?.text()?.trim()
                    ?: link.attr("title").trim()
                val epNum = EPISODE_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
                    ?: EPISODE_SLUG_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull()
                Triple(href, text, epNum)
            }.distinctBy { it.first }

        val isSeries = !url.contains("/movies/") &&
            (url.contains("/clarus/") || url.contains("/yeni-show/") ||
                episodeLinks.isNotEmpty())

        return if (isSeries) {
            val episodes = if (episodeLinks.isNotEmpty()) {
                episodeLinks.map { (href, _, epNum) ->
                    newEpisode(href) {
                        this.name = epNum?.let { "الحلقة $it" } ?: title
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                }.sortedBy { it.episode ?: Int.MAX_VALUE }
            } else {
                listOf(newEpisode(url) { this.name = title; this.posterUrl = poster })
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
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

    /** Server (name, id) pairs from the base64 JSON in the player link. */
    private fun Document.servers(): List<Pair<String, String>> {
        val href = selectFirst("a.fullscreen-clickable[href]")?.attr("href")
            ?: select("a[href*=post=]").firstOrNull()?.attr("href")
            ?: return emptyList()
        val post = POST_PARAM_REGEX.find(href)?.groupValues?.get(1) ?: return emptyList()
        val json = runCatching {
            String(
                android.util.Base64.decode(
                    java.net.URLDecoder.decode(post, "UTF-8"),
                    android.util.Base64.DEFAULT
                ), Charsets.UTF_8
            )
        }.getOrNull() ?: return emptyList()
        debugLog += "serversJson=${json.length}"
        return SERVER_REGEX.findAll(json).map {
            it.groupValues[1] to it.groupValues[2].replace("\\/", "/")
        }.toList()
    }

    private fun embedUrl(serverName: String, id: String): String? = when (serverName) {
        "Arab HD" -> "https://arabhd.onl/embed-$id.html"
        "estream" -> "https://arabveturk.com/embed-$id.html"
        "ok" -> "https://ok.ru/videoembed/$id"
        "box" -> "https://youdboox.com/embed-$id.html"
        "now" -> "https://extreamnow.org/embed-$id.html"
        "Red HD" -> "https://iplayerhls.com/e/$id"
        "Pro HD" -> "https://w.larhu.website/play.php?id=$id"
        "pro" -> "https://mdna.upns.online/#$id"
        "facebook" -> "https://app.videas.fr/embed/media/$id"
        "youtube_in" -> "https://www.youtube.com/embed/$id"
        "express" -> id.takeIf { it.startsWith("http") }
        "dailymotion" -> "https://www.dailymotion.com/embed/video/$id"
        else -> id.takeIf { it.startsWith("http") }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        debugLog.clear()
        val detail = app.get(data, referer = "$mainUrl/").document
        val servers = detail.servers()
        debugLog += "servers=${servers.map { it.first }}"

        val seen = linkedSetOf<String>()
        val gate = QualityGate()
        for ((serverName, id) in servers) {
            val embed = embedUrl(serverName, id) ?: continue
            val label = serverName.ifBlank { shortHost(embed) }
            if (embed.lowercase().contains(".m3u8") ||
                embed.lowercase().contains(".mp4")
            ) {
                if (emitStream(label, embed, data, callback, seen, gate) > 0) {
                    found = true
                }
                continue
            }
            // Scrape first (Arab HD/estream packed JS), then extractors.
            if (scrapeEmbed(embed, data, label, callback, seen, gate)) {
                found = true
            } else {
                val collected = mutableListOf<ExtractorLink>()
                runCatching {
                    loadExtractor(embed, enc(data), subtitleCallback) {
                        collected += it
                    }
                }
                if (expandLinks(label, collected, data, callback, seen, gate) > 0) {
                    found = true
                }
            }
        }
        if (gate.flushFallback(callback)) found = true
        if (!found) {
            val report = "DEBUG: no links; servers=${servers.size} " +
                debugLog.joinToString(" | ")
            callback(
                newExtractorLink(name, report.take(220), data, ExtractorLinkType.VIDEO) {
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
            href.contains("/clarus/") || href.contains("/yeni-show/") || text.contains("مسلسل") ||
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
        private val EPISODE_SLUG_REGEX = Regex("""episode-(\d+)""")
        private val BG_IMAGE_REGEX = Regex("""background-image:\s*url\(['"]?([^'")]+)['"]?\)""")
        private val POST_PARAM_REGEX = Regex("""[?&]post=([A-Za-z0-9+/=_%\-]+)""")
        private val SERVER_REGEX =
            Regex(""""name"\s*:\s*"([^"]+)"\s*,\s*"id"\s*:\s*"([^"]+)"""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
    }
}

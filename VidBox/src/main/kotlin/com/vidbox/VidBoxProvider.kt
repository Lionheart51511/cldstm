package com.vidbox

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
 * VidBox (vidbox.cx) — inspected 2026-12-13 (browser + raw HTML/curl).
 *
 * - Catalog /browse; listings /all-movies, /series (50/page, ?page=N,
 *   ?sort=trending|most-watched); genre /all-movies/browse/<g>,
 *   /series/browse/<g>. Search /search?q= (English titles only).
 * - Cards: article.vb-tile > a.vb-tile__link[title] > img (poster src).
 *   Detail: /film/{code}-{slug}-{year}, /show/{code}-{slug}-{year}.
 * - Movie player sources in .vb-player__frame[data-sources] JSON:
 *   Flux /boxed/wzr9x/<hash>, Crate /boxed/vb/<hash>. The /boxed/ URLs
 *   only resolve with iframe fetch headers (Sec-Fetch-Dest: iframe etc.);
 *   plain requests 302 back to the detail page. Flux page iframes
 *   embedo.cc/embed/movie/<tmdbId>; Crate page lists 8 servers
 *   (Shader/Voxel/Raster/Texel/Pixel Cube/Mesh/Polygon/Sprite) whose
 *   embed URLs are TMDB-id aggregators (vsembed, vidup, vidfast, vidy,
 *   vidcore, vidnext, vidrock, vidnest).
 * - Series: all episodes in detail HTML (button.vb-epc[data-season]
 *   [data-episode][data-episode-url=/tv/{code}/episode/{s}/{e}]); that
 *   endpoint returns JSON with playerSources (Flux/Crate boxed URLs).
 */
class VidBoxProvider : MainAPI() {
    override var mainUrl = "https://vidbox.cx"
    override var name = "vidbox_abdo"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/all-movies?sort=trending" to "Trending Movies",
        "$mainUrl/series?sort=trending" to "Trending TV Shows",
        "$mainUrl/browse" to "Recently Added",
        "$mainUrl/all-movies" to "Latest Movies",
        "$mainUrl/series" to "Latest Episodes",
        "$mainUrl/series/browse/animation" to "Animation",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = when {
            page <= 1 -> request.data
            request.data.contains("?") -> "${request.data}&page=$page"
            else -> "${request.data}?page=$page"
        }
        val document = app.get(url, referer = "$mainUrl/").document
        val items = document.parseCards()
        return newHomePageResponse(request.name, items, hasNext = items.size >= 40)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search?q=" + URLEncoder.encode(query, "UTF-8")
        val document = app.get(url, referer = "$mainUrl/").document
        val q = query.lowercase().trim()
        val words = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return document.parseCards().sortedByDescending { r ->
            val name = r.name.lowercase()
            (if (name == q) 200 else 0) + (if (name.contains(q)) 100 else 0) +
                words.count { name.contains(it) } * 10
        }
    }

    private fun Document.parseCards(): List<SearchResponse> {
        return select("a.vb-tile__link[href]").mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = fixUrlNull(attr("href")) ?: return null
        // Only coded detail URLs; hero/TOP sliders carry code-less dead slugs.
        if (!DETAIL_REGEX.containsMatchIn(href)) return null
        val img = selectFirst("img")
        val title = attr("title").trim().takeIf { it.isNotEmpty() }
            ?: img?.attr("alt")?.trim()?.removeSuffix(" poster")?.takeIf { it.isNotEmpty() }
            ?: return null
        val poster: String? = img?.let { el: Element ->
            val ds: String = el.attr("data-src")
            val s: String = el.attr("src")
            fixUrlNull(ds.takeIf { it.isNotBlank() } ?: s)
        }
        val year = YEAR_REGEX.find(href)?.value?.toIntOrNull()
        return if (href.contains("/show/")) {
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

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, referer = "$mainUrl/").document
        val title = document.selectFirst("h1.vb-mv__title")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: url.substringAfterLast('/')
        val poster = document.selectFirst(".vb-mv__poster img")?.attr("src")
            ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
        val plot = document.selectFirst("p.vb-mv__desc")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
        val year = document.selectFirst(".vb-mv__year")?.text()
            ?.let { YEAR_REGEX.find(it)?.value?.toIntOrNull() }
            ?: YEAR_REGEX.find(url)?.value?.toIntOrNull()
        val score = document.selectFirst(".vb-mv__rate")?.text()
            ?.let { Regex("""\d+(?:\.\d+)?""").find(it)?.value?.toDoubleOrNull() }
        val duration = document.selectFirst(".vb-mv__runtime")?.text()?.let { t ->
            val h = Regex("""(\d+)\s*h""").find(t)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val m = Regex("""(\d+)\s*m""").find(t)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            (h * 60 + m).takeIf { it > 0 }
        }
        val tags = document.select("a.vb-mv__genre")
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
        val recommendations = document.parseCards().filter { it.url != url }
        val code = CODE_REGEX.find(url)?.groupValues?.get(1)

        return if (url.contains("/show/")) {
            val episodes = document.select("button.vb-epc[data-season][data-episode]")
                .mapNotNull { el ->
                    val season = el.attr("data-season").toIntOrNull() ?: return@mapNotNull null
                    val ep = el.attr("data-episode").toIntOrNull() ?: return@mapNotNull null
                    newEpisode("$url|s=$season|e=$ep|code=${code.orEmpty()}") {
                        this.name = "Episode $ep"
                        this.season = season
                        this.episode = ep
                        this.posterUrl = poster
                    }
                }
                .distinctBy { it.data }
                .sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE }))
            newTvSeriesLoadResponse(
                title, url, TvType.TvSeries,
                episodes.ifEmpty {
                    listOf(newEpisode("$url|s=1|e=1|code=${code.orEmpty()}") {
                        this.name = title; this.episode = 1; this.season = 1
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

    /** Percent-encode non-ASCII so any slug is legal in headers. */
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

    private val debugLog = mutableListOf<String>()

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        debugLog.clear()
        val detailUrl = data.substringBefore("|")
        // 360/480/720-only: collect into the sink, flush ordered at the
        // end; buffered fallbacks flush only if nothing bucketed exists.
        val sink = LinkSink()
        val seen = linkedSetOf<String>()
        try {
            val sources = playerSources(data, detailUrl)
            debugLog += "sources=${sources.size}"
            for ((playerName, boxedUrl) in sources) {
                val embeds = boxedEmbeds(playerName, boxedUrl, detailUrl)
                debugLog += "$playerName embeds=${embeds.size}"
                for ((label, embed) in embeds) {
                    var emitted = scrapeEmbed(label, embed, detailUrl, sink, seen)
                    if (emitted == 0) {
                        val collected = mutableListOf<ExtractorLink>()
                        runCatching {
                            loadExtractor(embed, enc(detailUrl), subtitleCallback) {
                                collected += it
                            }
                        }
                        emitted = expandLinks(label, collected, detailUrl, sink, seen)
                        debugLog += "$label extractor=${collected.size} emitted=$emitted"
                    }
                }
            }
        } catch (e: Exception) {
            debugLog += "EXC ${e.javaClass.simpleName}: ${e.message?.take(80)}"
        }
        if (sink.flush(callback) == 0) {
            callback(
                newExtractorLink(
                    name,
                    "DEBUG: ${detailUrl.substringAfter(mainUrl)} " +
                        debugLog.joinToString(" ").take(400),
                    detailUrl, ExtractorLinkType.VIDEO
                ) { this.referer = enc("$mainUrl/") }
            )
        }
        return true
    }

    /** Flux/Crate boxed URLs for a movie (detail HTML) or episode (JSON). */
    private suspend fun playerSources(
        data: String,
        detailUrl: String
    ): List<Pair<String, String>> {
        val season = Regex("""\|s=(\d+)""").find(data)?.groupValues?.get(1)
        val episode = Regex("""\|e=(\d+)""").find(data)?.groupValues?.get(1)
        val code = Regex("""\|code=([A-Za-z0-9]+)""").find(data)?.groupValues?.get(1)
        if (season != null && episode != null && !code.isNullOrEmpty()) {
            val resp = app.get(
                "$mainUrl/tv/$code/episode/$season/$episode",
                referer = enc(detailUrl),
                headers = mapOf("X-Requested-With" to "XMLHttpRequest")
            )
            debugLog += "epJson=${resp.code}"
            return SOURCE_REGEX.findAll(resp.text.replace("\\/", "/"))
                .map { it.groupValues[1] to fixUrl(it.groupValues[2]) }.toList()
        }
        val resp = app.get(detailUrl, referer = "$mainUrl/")
        debugLog += "detail=${resp.code}"
        val sourcesJson = resp.document.selectFirst(".vb-player__frame")
            ?.attr("data-sources").orEmpty()
        val fromAttr = SOURCE_REGEX.findAll(sourcesJson)
            .map { it.groupValues[1] to fixUrl(it.groupValues[2]) }.toList()
        if (fromAttr.isNotEmpty()) return fromAttr
        return resp.document.select("button.vb-srv[data-url]").mapNotNull { el ->
            val u: String = el.attr("data-url")
            if (u.isBlank()) null else el.attr("data-name").ifBlank { "Server" } to fixUrl(u)
        }
    }

    /** Fetch a /boxed/ player page (needs iframe fetch headers) and pull
     *  the real embed URLs + server names out of its inline config. */
    private suspend fun boxedEmbeds(
        playerName: String,
        boxedUrl: String,
        detailUrl: String
    ): List<Pair<String, String>> {
        val resp = runCatching {
            app.get(
                boxedUrl,
                referer = enc(detailUrl),
                headers = mapOf(
                    "Sec-Fetch-Dest" to "iframe",
                    "Sec-Fetch-Mode" to "navigate",
                    "Sec-Fetch-Site" to "same-origin",
                    "Upgrade-Insecure-Requests" to "1"
                )
            )
        }.getOrNull()
        if (resp == null) {
            debugLog += "$playerName boxed ERR"
            return emptyList()
        }
        debugLog += "$playerName boxed=${resp.code} len=${resp.text.length}"
        val html = resp.text.replace("\\u0026", "&").replace("\\/", "/")
        val names = Regex("""<button[^>]*class="vb-item"[^>]*>\s*<b>([^<]+)</b>""")
            .findAll(html).map { it.groupValues[1].trim() }.toList()
        val arrayUrls = Regex(""""u"\s*:\s*\[([^\]]+)\]""").find(html)
            ?.groupValues?.get(1)
            ?.let { arr -> Regex(""""(https?://[^"]+)"""").findAll(arr)
                .map { it.groupValues[1] }.toList() }
            .orEmpty()
        if (arrayUrls.isNotEmpty()) {
            return arrayUrls.mapIndexed { i, u ->
                (names.getOrNull(i) ?: "$playerName ${i + 1}") to u
            }
        }
        val single = Regex(""""u"\s*:\s*"(https?://[^"]+)"""").find(html)
            ?.groupValues?.get(1)
        return if (single != null) listOf(playerName to single) else emptyList()
    }

    /** Fetch an embed page and pull direct m3u8/mp4 URLs from its scripts,
     *  including Dean Edwards packed JS. Scrape-first: extractors run only
     *  when this finds nothing. */
    private suspend fun scrapeEmbed(
        label: String,
        embed: String,
        referer: String,
        sink: LinkSink,
        seen: MutableSet<String>
    ): Int {
        val resp = runCatching { app.get(embed, referer = enc(referer)) }.getOrNull()
            ?: return 0
        if (resp.code !in 200..299) {
            debugLog += "$label scrape=${resp.code}"
            return 0
        }
        val texts = mutableListOf(resp.text)
        unpackPacked(resp.text)?.let { texts += it }
        var emitted = 0
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val url = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')')
                emitted += emitStream(label, url, embed, sink, seen)
            }
        }
        if (emitted > 0) debugLog += "$label streams=$emitted"
        return emitted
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
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val DETAIL_REGEX = Regex("""/(?:film|show)/[A-Za-z0-9]{6}-""")
        private val CODE_REGEX = Regex("""/(?:film|show)/([A-Za-z0-9]{6})-""")
        private val SOURCE_REGEX =
            Regex(""""name"\s*:\s*"([^"]+)"\s*,\s*"url"\s*:\s*"([^"]+)"""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
    }
}

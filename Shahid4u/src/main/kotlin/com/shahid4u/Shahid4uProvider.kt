package com.shahid4u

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
 * Shahid4u (shahee4u.name) — substitute for dead Aflamco, inspected live
 * Dec 2026, raw HTML accessible (shaeed4u.net redirects here).
 * Same template as EgyDead, provider logic reused.
 *
 * - Cards: a.show-card > img (poster src) + p.title + span.categ + span.ep.
 * - Detail URLs: /film/<slug> movies, /post/<slug>, /episode/<slug>,
 *   /season/<slug>, /series/<slug>. Watch -> /watch/<slug>.
 * - Categories: /category/<Arabic slug>. Search: /search?s=<query>.
 *   Pagination: ?page=<n>.
 * - Watch page: button.btn-server[data-token] servers (earnvids, vinovo,
 *   uqload, content, savefiles, voe, doodstream...), JS holds
 *   watchResolveKey + csrfToken. POST /watch/resolve
 *   {key, token, human_signal:null} with X-CSRF-TOKEN returns
 *   {"ok":true,"url":"/m/<hash>"}; that page iframes the real embed
 *   (e.g. fastvid.cam/embed/...). Verified end-to-end with curl to a
 *   real master.m3u8 (packed-JS unpack) before writing this.
 */
class Shahid4uProvider : MainAPI() {
    override var mainUrl = "https://shahee4u.name"
    override var name = "shahid4u_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "الأحدث",
        "$mainUrl/category/افلام-اجنبي" to "أفلام أجنبي",
        "$mainUrl/category/افلام-عربي" to "أفلام عربي",
        "$mainUrl/category/مسلسلات-اجنبي" to "مسلسلات أجنبي",
        "$mainUrl/category/مسلسلات-عربي" to "مسلسلات عربي",
        "$mainUrl/category/افلام-انمي" to "أفلام أنمي",
        "$mainUrl/category/مسلسلات-انمي" to "مسلسلات أنمي",
        "$mainUrl/category/مسلسلات-تركية" to "مسلسلات تركية",
        "$mainUrl/category/افلام-هندي" to "أفلام هندي",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else "${request.data}?page=$page"
        val document = app.get(url, referer = "$mainUrl/").document
        val items = document.parseCards()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search?s=" + URLEncoder.encode(query, "UTF-8")
        val document = app.get(url, referer = "$mainUrl/").document
        return document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        return select("a.show-card[href]").mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = fixUrlNull(attr("href"))?.takeIf { it.startsWith(mainUrl) } ?: return null
        val img = selectFirst("img")
        val rawTitle = selectFirst("p.title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val poster: String? = img?.let { el: Element ->
            val ds: String = el.attr("data-src")
            val s: String = el.attr("src")
            fixUrlNull(ds.takeIf { it.isNotBlank() } ?: s)
        }
        val categ = selectFirst("span.categ")?.text().orEmpty()
        val title = cleanTitle(rawTitle)
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()

        return when (typeOf(rawTitle, href, categ)) {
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
        val rawTitle = document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: url.substringAfterLast('/')
        val title = cleanTitle(rawTitle)
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
        val plot = document.selectFirst("meta[name=description]")?.attr("content")
            ?.substringAfter(": ", "")?.trim()?.takeIf { it.length > 20 }
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")
                ?.trim()?.takeIf { it.isNotEmpty() }
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            ?: document.selectFirst("a[href*=/release-year/]")?.text()
                ?.let { YEAR_REGEX.find(it)?.value?.toIntOrNull() }
        val tags = document.select("a[href*=/genre/], a[href*=/category/]")
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
        val recommendations = document.parseCards().filter { it.url != url }
        val plotWithDebug = plot

        // Episode links on season/series/episode pages.
        val episodeLinks = document.select("a[href*=/episode/]")
            .mapNotNull { el ->
                val href: String = fixUrlNull(el.attr("href")) ?: return@mapNotNull null
                val text = el.text().trim()
                val epNum = EPISODE_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
                    ?: EPISODE_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull()
                Triple(href, text, epNum)
            }
            .distinctBy { it.first }
            .filter { it.first != url || url.contains("/episode/") }

        // Series pages list seasons, not episodes: walk season pages.
        val seasonEpisodeLinks = if (episodeLinks.isEmpty() && url.contains("/series/")) {
            val seasonUrls = document.select("a[href*=/season/]")
                .mapNotNull { fixUrlNull(it.attr("href")) }.distinct()
            val collected = mutableListOf<Triple<String, String, Int?>>()
            for ((seasonIndex, seasonUrl) in seasonUrls.withIndex()) {
                val seasonDoc = runCatching {
                    app.get(seasonUrl, referer = enc(url)).document
                }.getOrNull() ?: continue
                seasonDoc.select("a[href*=/episode/]").forEach { el ->
                    val href: String = fixUrlNull(el.attr("href")) ?: return@forEach
                    val text = el.text().trim()
                    val epNum = EPISODE_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
                        ?: EPISODE_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull()
                    collected += Triple(
                        href,
                        "موسم ${seasonIndex + 1}" + (epNum?.let { " - الحلقة $it" } ?: ""),
                        (seasonIndex + 1) * 1000 + (epNum ?: 0)
                    )
                }
            }
            collected.distinctBy { it.first }
        } else {
            emptyList()
        }
        val allEpisodeLinks = episodeLinks.ifEmpty { seasonEpisodeLinks }

        val isSeries = url.contains("/episode/") || url.contains("/season/") ||
            url.contains("/series/") || allEpisodeLinks.size > 1

        return if (isSeries) {
            val episodes = if (allEpisodeLinks.isNotEmpty()) {
                allEpisodeLinks.map { (href, text, epNum) ->
                    newEpisode(href) {
                        this.name = text.takeIf { it.isNotEmpty() } ?: epNum?.let { "الحلقة $it" }
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                }.sortedBy { it.episode ?: Int.MAX_VALUE }
            } else {
                listOf(newEpisode(url) { this.name = title; this.posterUrl = poster })
            }
            val type = if (rawTitle.contains("انمي") || url.contains("انمي")) {
                TvType.Anime
            } else {
                TvType.TvSeries
            }
            newTvSeriesLoadResponse(title, url, type, episodes) {
                this.posterUrl = poster
                this.plot = plotWithDebug
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plotWithDebug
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

    private suspend fun debugReport(data: String): String {
        val sb = StringBuilder("DEBUG: ")
        try {
            val detail = app.get(data, referer = "$mainUrl/").document
            val watchUrl = detail.selectFirst("a[href*=/watch/]")?.attr("href")
                ?.let { fixUrlNull(it) }
                ?: data.replace("/episode/", "/watch/").replace("/film/", "/watch/").replace("/post/", "/watch/")
            sb.append("watch=").append(watchUrl.substringAfter(mainUrl)).append(" ")
            val watchResponse = app.get(watchUrl, referer = enc(data))
            val html = watchResponse.text
            val resolveKey = RESOLVE_KEY_REGEX.find(html)?.groupValues?.get(1)
            val csrf = CSRF_REGEX.find(html)?.groupValues?.get(1)
            val tokens = watchResponse.document
                .select("button.btn-server[data-token]")
                .map { it.attr("data-token") }.filter { it.isNotBlank() }
            sb.append("code=").append(watchResponse.code)
                .append(" key=").append(resolveKey != null)
                .append(" csrf=").append(csrf != null)
                .append(" tokens=").append(tokens.size).append(" ")
            if (resolveKey != null && csrf != null && tokens.isNotEmpty()) {
                val resolved = app.post(
                    "$mainUrl/watch/resolve",
                    referer = enc(watchUrl),
                    cookies = watchResponse.cookies,
                    headers = mapOf(
                        "Accept" to "application/json",
                        "X-CSRF-TOKEN" to csrf,
                        "X-Requested-With" to "XMLHttpRequest"
                    ),
                    json = mapOf(
                        "key" to resolveKey,
                        "token" to tokens.first(),
                        "human_signal" to null
                    )
                )
                sb.append("resolveCode=").append(resolved.code)
                    .append(" resp=").append(resolved.text.take(80)).append(" ")
                val path = RESOLVED_URL_REGEX.find(resolved.text)?.groupValues?.get(1)
                if (path != null) {
                    val mirror = app.get(
                        fixUrl(path), referer = enc(watchUrl),
                        cookies = watchResponse.cookies
                    )
                    val embed = mirror.document.selectFirst("iframe[src]")
                        ?.attr("src")?.let { fixUrlNull(it) }
                    sb.append("embed=").append(embed).append(" ")
                    if (embed != null) {
                        val page = app.get(embed, referer = enc(watchUrl))
                        sb.append("embedCode=").append(page.code)
                            .append(" len=").append(page.text.length)
                            .append(" packed=").append(page.text.contains(".split('|')"))
                            .append(" ")
                        val unpacked = unpackPacked(page.text)
                        sb.append("unpacked=").append(unpacked?.length ?: -1).append(" ")
                        val streams = STREAM_URL_REGEX.findAll(
                            (unpacked ?: "") + page.text
                        ).map { it.value }.distinct().toList()
                        sb.append("streams=").append(streams.size)
                            .append(" first=").append(streams.firstOrNull()?.take(90))
                    }
                }
            }
        } catch (e: Exception) {
            sb.append("EXC ").append(e.javaClass.simpleName).append(": ")
                .append(e.message?.take(100))
        }
        return sb.toString()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val detail = app.get(data, referer = "$mainUrl/").document
        val watchUrl = detail.selectFirst("a[href*=/watch/]")?.attr("href")
            ?.let { fixUrlNull(it) }
            ?: data.replace("/episode/", "/watch/").replace("/film/", "/watch/").replace("/post/", "/watch/")

        val watchResponse = app.get(watchUrl, referer = enc(data))
        val watch = watchResponse.document
        val html = watch.html()
        val resolveKey = RESOLVE_KEY_REGEX.find(html)?.groupValues?.get(1)
        val csrf = CSRF_REGEX.find(html)?.groupValues?.get(1)
        val servers = watch.select("button.btn-server[data-token]")
            .map { btn: org.jsoup.nodes.Element ->
                btn.text().trim().ifBlank { "سيرفر" } to btn.attr("data-token")
            }
            .filter { it.second.isNotBlank() }
            .distinctBy { it.second }

        // embed URL -> server label (earnvids, vinovo, ...)
        val embeds = linkedMapOf<String, String>()
        debugLog.clear()
        var debugResponse: String? = null
        if (resolveKey != null && csrf != null) {
            for ((serverName, token) in servers) {
                // Try several request shapes; the site JS sends JSON with a
                // human_signal snapshot, but null worked in manual testing.
                val bodies: List<suspend () -> String?> = listOf(
                    {
                        runCatching {
                            app.post(
                                "$mainUrl/watch/resolve",
                                headers = mapOf(
                                    "Accept" to "application/json",
                                    "Content-Type" to "application/json",
                                    "X-CSRF-TOKEN" to csrf,
                                    "X-Requested-With" to "XMLHttpRequest",
                                ),
                                cookies = watchResponse.cookies,
                                referer = enc(watchUrl),
                                json = mapOf<String, Any?>(
                                    "key" to resolveKey,
                                    "token" to token,
                                    "human_signal" to mapOf(
                                        "pointer" to 5, "click" to 2, "touch" to 1,
                                        "scroll" to 3, "key" to 0,
                                    ),
                                ),
                            ).text
                        }.getOrNull()
                    },
                    {
                        runCatching {
                            app.post(
                                "$mainUrl/watch/resolve",
                                headers = mapOf(
                                    "Accept" to "application/json",
                                    "X-CSRF-TOKEN" to csrf,
                                    "X-Requested-With" to "XMLHttpRequest",
                                ),
                                referer = enc(watchUrl),
                                data = mapOf(
                                    "key" to resolveKey,
                                    "token" to token,
                                    "_token" to csrf,
                                ),
                            ).text
                        }.getOrNull()
                    },
                )
                var path: String? = null
                for (body in bodies) {
                    val resolved = body() ?: continue
                    if (debugResponse == null) debugResponse = resolved.take(120)
                    path = RESOLVED_URL_REGEX.find(resolved)?.groupValues?.get(1)
                        ?.replace("\\/", "/")
                    if (path != null) break
                }
                if (path == null) continue
                val mirror = runCatching {
                    app.get(fixUrl(path), referer = enc(watchUrl), cookies = watchResponse.cookies)
                        .document
                }.getOrNull() ?: continue
                mirror.select("iframe[src]").forEach { frame ->
                    fixUrlNull(frame.attr("src"))?.let {
                        if (it !in embeds) embeds[it] = serverName
                    }
                }
            }
        }

        val seen = linkedSetOf<String>()
        val gate = QualityGate()
        for ((embed, serverName) in embeds) {
            val lower = embed.lowercase()
            val label = serverName.ifBlank { shortHost(embed) }
            when {
                lower.contains(".m3u8") || lower.contains(".mp4") -> {
                    if (emitStream(label, embed, watchUrl, callback, seen, gate) > 0) {
                        found = true
                    }
                }
                else -> {
                    // Scrape first: some built-in extractors claim these
                    // hosts but emit unplayable links.
                    if (scrapeEmbed(embed, watchUrl, label, callback, seen, gate)) {
                        found = true
                    } else {
                        val collected = mutableListOf<ExtractorLink>()
                        runCatching {
                            loadExtractor(embed, enc(watchUrl), subtitleCallback) {
                                collected += it
                            }
                        }
                        if (expandLinks(label, collected, watchUrl, callback, seen, gate) > 0) {
                            found = true
                        }
                    }
                }
            }
        }
        // Only if no server produced a 360/480/720 link: one fallback.
        if (gate.flushFallback(callback)) found = true
        if (!found) {
            val report = runCatching { debugReport(data) }.getOrNull()
                ?: "DEBUG: no links; servers=${servers.size} embeds=${embeds.size} " +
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
            href.contains("/episode/") || href.contains("/season/") ||
                href.contains("/series/") || text.contains("مسلسل") ||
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
        private val RESOLVE_KEY_REGEX = Regex("""watchResolveKey\s*=\s*"([^"]+)"""")
        private val CSRF_REGEX = Regex("""csrfToken\s*=\s*"([^"]+)"""")
        private val RESOLVED_URL_REGEX = Regex(""""url"\s*:\s*"([^"]+)"""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val PACKED_REGEX =
            Regex("""eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\(.*?\)\)""", RegexOption.DOT_MATCHES_ALL)
        private val PACKED_PARTS_REGEX =
            Regex("""\}\('(.*)',(\d+),(\d+),'([^']*)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL)
    }
}

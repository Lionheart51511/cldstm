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
        var found = 0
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
                val iframes: Elements = watchDoc.select("iframe[src]")
                for (frame: Element in iframes) {
                    val embed: String = fixUrlNull(frame.attr("src")) ?: continue
                    if (embed.contains("youtube")) continue
                    found += scrapeEmbed(embed, watchUrl, subtitleCallback, callback)
                }
                if (found > 0) break
            }
            debug += "sources=${sources.size}"

            if (sources.isNotEmpty()) {
                val sorted = sources.distinctBy { it.url }
                    .sortedByDescending { it.quality }
                // Auto first: prefer 720p (fast start), else the best.
                val auto = sorted.firstOrNull { it.quality == 720 } ?: sorted.first()
                callback(
                    newExtractorLink(
                        name, "Aflaam Auto (${auto.label})", auto.url,
                        ExtractorLinkType.VIDEO
                    ) {
                        this.referer = enc(usedWatch)
                        if (auto.quality > 0) this.quality = auto.quality
                    }
                )
                found++
                // Separately selectable quality links.
                for (source in sorted) {
                    callback(
                        newExtractorLink(
                            name, "Aflaam ${source.label}", source.url,
                            ExtractorLinkType.VIDEO
                        ) {
                            this.referer = enc(usedWatch)
                            if (source.quality > 0) this.quality = source.quality
                        }
                    )
                    found++
                }
                // Download sources: the watch MP4s are the direct download
                // files (dl365s.com); /download/ itself is a landing page.
                for (source in sorted) {
                    callback(
                        newExtractorLink(
                            name, "Aflaam ${source.label} (تحميل)", source.url,
                            ExtractorLinkType.VIDEO
                        ) {
                            this.referer = enc(usedWatch)
                            if (source.quality > 0) this.quality = source.quality
                        }
                    )
                    found++
                }
            }
        } catch (e: Exception) {
            debug += "EXC ${e.javaClass.simpleName}: ${e.message?.take(80)}"
        }
        if (found == 0) {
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

    /** Scrape an embed page ourselves before built-in extractors. */
    private suspend fun scrapeEmbed(
        embed: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        var emitted = 0
        val resp = runCatching { app.get(embed, referer = enc(referer)) }.getOrNull()
        if (resp != null && resp.code in 200..299) {
            for (stream in scrapeStreams(resp.text)) {
                val isM3u8 = stream.lowercase().contains(".m3u8")
                callback(
                    newExtractorLink(
                        name, "Aflaam Auto", stream,
                        if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) { this.referer = enc(embed) }
                )
                emitted++
                if (isM3u8) emitted += emitVariants(stream, embed, callback)
            }
        }
        if (emitted == 0) {
            runCatching {
                loadExtractor(embed, enc(referer), subtitleCallback) { link ->
                    link.referer = enc(link.referer.ifBlank { embed })
                    callback(link)
                    emitted++
                }
            }
        }
        return emitted
    }

    /** Per-variant quality links from a master m3u8 (max 6). */
    private suspend fun emitVariants(
        masterUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val playlist = runCatching {
            app.get(masterUrl, referer = enc(referer)).text
        }.getOrNull() ?: return 0
        if (!playlist.contains("#EXT-X-STREAM-INF")) return 0
        val variants = mutableListOf<Pair<Int, String>>()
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
                java.net.URL(java.net.URL(masterUrl), uri).toString()
            }.getOrNull() ?: continue
            variants += height to resolved
        }
        var emitted = 0
        for ((height, variantUrl) in variants
            .distinctBy { it.second }
            .sortedByDescending { it.first }
            .take(6)
        ) {
            callback(
                newExtractorLink(
                    name, "Aflaam ${height}p", variantUrl, ExtractorLinkType.M3U8
                ) {
                    this.referer = enc(referer)
                    this.quality = height
                }
            )
            emitted++
        }
        return emitted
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

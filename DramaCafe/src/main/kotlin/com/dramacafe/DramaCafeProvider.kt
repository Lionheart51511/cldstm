package com.dramacafe

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * DramaCafe (dramacafe.co) — verified raw HTML 2026-12-19:
 * PHPMelody-like custom site. Cards .thumbnail a[href*=/watch/]
 * (title attr, img src) and .block-series a.inner[href*=/series/]
 * (.title, poster in .imgBg style). Sections /, /movies, /moslslat,
 * search /search?q=. Series page /series/<slug> lists
 * .series-episode-card a[href=/watch/<slug>-eN]. Playback:
 * /play/<slug> contains server iframes (abyss/anafast/vidspeeds/
 * vidoba/forafile/byselapuix/savefiles/uqload/hanerix; anafast,
 * vidspeeds, vidoba masters probed 360+480, uqload 532).
 */
class DramaCafeProvider : MainAPI() {
    override var mainUrl = "https://dramacafe.co"
    override var name = "abdo_dramacafe"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "الرئيسية",
        "$mainUrl/movies" to "افلام",
        "$mainUrl/moslslat" to "مسلسلات"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data + (if (request.data.contains("?")) "&page=$page" else "?page=$page")
        val document = app.get(url, referer = "$mainUrl/").document
        val cards = document.parseCards()
        return newHomePageResponse(request.name, cards, hasNext = cards.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search?q=" + URLEncoder.encode(query, "UTF-8")
        return app.get(url, referer = "$mainUrl/").document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (card: Element in select(".block-series")) {
            val link: Element = card.selectFirst("a.inner[href]")
                ?: card.selectFirst("a[href]") ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!seen.add(href)) continue
            val rawTitle = card.selectFirst(".title")?.text()?.trim().orEmpty()
                .ifBlank { link.attr("title").trim() }
            if (rawTitle.isEmpty()) continue
            val style = card.selectFirst(".imgBg")?.attr("style").orEmpty()
            val poster: String? = Regex("""url\(['"]?([^'")]+)['"]?\)""").find(style)
                ?.groupValues?.get(1)?.let { fixUrlNull(it) }
            results += newTvSeriesSearchResponse(cleanTitle(rawTitle), href, TvType.TvSeries) {
                this.posterUrl = poster
            }
        }
        for (card: Element in select(".thumbnail")) {
            val link: Element = card.selectFirst("a[href*=/watch/]") ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!seen.add(href)) continue
            val rawTitle = link.attr("title").trim()
                .ifBlank { card.selectFirst("h3")?.text()?.trim().orEmpty() }
            if (rawTitle.isEmpty()) continue
            val poster: String? = card.selectFirst("img")?.attr("src")
                ?.trim()?.let { fixUrlNull(it) }
            val isEpisode = EPISODE_SLUG_REGEX.containsMatchIn(href) ||
                rawTitle.contains("مسلسل")
            results += if (isEpisode) {
                newTvSeriesSearchResponse(cleanTitle(rawTitle), href, TvType.TvSeries) {
                    this.posterUrl = poster
                }
            } else {
                newMovieSearchResponse(cleanTitle(rawTitle), href, TvType.Movie) {
                    this.posterUrl = poster
                }
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, referer = "$mainUrl/").document
        val rawTitle = document.selectFirst("h1")?.text()?.trim().orEmpty()
            .ifBlank { document.title() }
        val title = cleanTitle(rawTitle)
        val poster: String? = document.selectFirst("meta[property=og:image]")
            ?.attr("content")?.trim()?.let { fixUrlNull(it) }
            ?: document.select("img[src*=uploads/posters]").firstOrNull()
                ?.attr("src")?.trim()?.let { fixUrlNull(it) }
        val plot = document.selectFirst("meta[name=description]")
            ?.attr("content")?.trim()?.ifBlank { null }
        val recommendations = document.parseCards().filter { it.url != url }
        if (url.contains("/series/")) {
            val episodeLinks = linkedMapOf<String, Int>()
            for (a: Element in document.select(".series-episode-card a[href*=/watch/]")) {
                val href: String = fixUrlNull(a.attr("href")) ?: continue
                val num = EPISODE_SLUG_REGEX.find(href)?.let {
                    it.groupValues[2].toIntOrNull() ?: it.groupValues[1].toIntOrNull()
                } ?: (episodeLinks.size + 1)
                episodeLinks[href] = num
            }
            val episodes = episodeLinks.entries.map { (href, num) ->
                newEpisode(href) {
                    this.name = "الحلقة $num"; this.episode = num; this.posterUrl = poster
                }
            }.sortedBy { it.episode ?: Int.MAX_VALUE }
            if (episodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                    this.posterUrl = poster; this.plot = plot
                    this.recommendations = recommendations
                }
            }
        }
        val epMatch = EPISODE_SLUG_REGEX.find(url)
        return if (epMatch != null || rawTitle.contains("الحلقة")) {
            val num = epMatch?.let {
                it.groupValues[2].toIntOrNull() ?: it.groupValues[1].toIntOrNull()
            } ?: Regex("""الحلقة\s*(\d+)""").find(rawTitle)?.groupValues?.get(1)
                ?.toIntOrNull() ?: 1
            val season = Regex("""-s(\d+)-e\d+""").find(url)?.groupValues?.get(1)
                ?.toIntOrNull()
            val episodes = listOf(newEpisode(url) {
                this.name = "الحلقة $num"; this.episode = num
                this.season = season; this.posterUrl = poster
            })
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster; this.plot = plot
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster; this.plot = plot
                this.recommendations = recommendations
            }
        }
    }

    private suspend fun serverCandidates(
        data: String, report: StringBuilder
    ): List<Pair<String, String>> {
        val slug = data.substringAfter("/watch/", "").substringBefore("?")
            .substringBefore("/")
        val playUrl = if (slug.isNotEmpty()) "$mainUrl/play/$slug" else data
        report.append(" play=").append(playUrl)
        val document = app.get(playUrl, referer = enc(data)).document
        val out = mutableListOf<Pair<String, String>>()
        for (frame: Element in document.select("iframe[src]")) {
            val serverUrl: String = fixUrlNull(frame.attr("src")) ?: continue
            if (!serverUrl.startsWith("http")) continue
            out += shortHost(serverUrl) to serverUrl
        }
        return out.distinctBy { it.second }
    }


// ---- shared engine (adapted from qfilm_abdo, verified template) ----
    private fun bucketOf(height: Int): Int? = when {
        height <= 0 -> null
        height <= 420 -> 360
        height <= 600 -> 480
        height <= 760 -> 720
        else -> null
    }

    private class LinkSink {
        val bucketed = mutableListOf<Pair<Int, ExtractorLink>>()
        val fallbacks = mutableListOf<Pair<Int, ExtractorLink>>()
        private val bucketKeys = mutableSetOf<Pair<String, Int>>()
        fun addBucketed(server: String, bucket: Int, link: ExtractorLink) {
            if (bucketKeys.add(server to bucket)) bucketed += bucket to link
        }
        fun addFallback(quality: Int, link: ExtractorLink) { fallbacks += quality to link }
        fun flush(callback: (ExtractorLink) -> Unit): Int {
            if (bucketed.isNotEmpty()) {
                val out = bucketed.sortedBy { it.first }.map { it.second }
                out.forEach(callback); return out.size
            }
            if (fallbacks.isNotEmpty()) {
                // Exactly one labeled fallback: lowest known quality.
                val best = fallbacks.filter { it.first > 0 }.minByOrNull { it.first }
                    ?: fallbacks.first()
                callback(best.second); return 1
            }
            return 0
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val report = StringBuilder("DEBUG")
        val candidates = try {
            serverCandidates(data, report)
        } catch (e: Exception) {
            report.append(" candExc=").append(e.javaClass.simpleName)
                .append(":").append(e.message?.take(60))
            emptyList()
        }
        report.append(" servers=").append(candidates.size)
            .append(" hosts=").append(candidates.joinToString(",") { hostOf(it.second) })
        val sink = LinkSink()
        val seen = linkedSetOf<String>()
        for ((label, serverUrl) in candidates.take(12)) {
            var emitted = scrapeEmbed(serverUrl, label, data, sink, seen, report, 0)
            if (emitted == 0) {
                val collected = mutableListOf<ExtractorLink>()
                runCatching {
                    loadExtractor(serverUrl, enc(data), subtitleCallback) { collected += it }
                }
                emitted = expandLinks(label, collected, data, sink, seen)
                if (emitted > 0) report.append(" ").append(hostOf(serverUrl)).append(":extractor")
            }
            if (emitted == 0) report.append(" ").append(hostOf(serverUrl)).append(":none")
        }
        if (sink.flush(callback) == 0) emitDebug(callback, report.toString() + " data=" + data)
        return true
    }

    // DEBUG as TWO inert links only when zero playable links: one link
    // auto-plays (3003 toast hides reason); two open the picker.
    private suspend fun emitDebug(callback: (ExtractorLink) -> Unit, text: String) {
        val clean = text.replace(Regex("\\s+"), " ").take(700)
        val half = (clean.length + 1) / 2
        callback(newExtractorLink(name, "DEBUG 1/2 " + clean.take(half),
            "https://debug.invalid/no-links-1.m3u8", ExtractorLinkType.M3U8) {
            this.quality = Qualities.Unknown.value
        })
        callback(newExtractorLink(name, "DEBUG 2/2 " + clean.drop(half),
            "https://debug.invalid/no-links-2.m3u8", ExtractorLinkType.M3U8) {
            this.quality = Qualities.Unknown.value
        })
    }

    private suspend fun scrapeEmbed(
        embed: String, label: String, referer: String,
        sink: LinkSink, seen: MutableSet<String>,
        report: StringBuilder, depth: Int
    ): Int {
        val host = hostOf(embed)
        val response = try {
            app.get(embed, referer = enc(referer))
        } catch (e: Exception) {
            report.append(" ").append(host).append(":exc=").append(e.javaClass.simpleName)
            return 0
        }
        report.append(" ").append(host).append(":").append(response.code)
        if (response.code !in 200..299) return 0
        val html = response.text
        var emitted = 0
        val texts = mutableListOf(html.replace("\\/", "/"))
        texts += unpackAll(html)
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val streamUrl = m.value.replace("\\/", "/").trimEnd('\\', '"', '\'', ',', ')', ']')
                val path = runCatching { java.net.URL(streamUrl).path.lowercase() }.getOrNull()
                    ?: continue
                if (!path.endsWith(".m3u8") && !path.endsWith(".mp4")) continue
                if (streamUrl in seen) continue
                emitted += emitStream(label, streamUrl, embed, sink, seen)
            }
            // streamtape: get_video URL assembled in JS
            for (m in STREAMTAPE_REGEX.findAll(text)) {
                val u = "https://" + host + "/get_video?id=" + m.groupValues[1] +
                    "&expires=" + m.groupValues[2] + "&ip=" + m.groupValues[3] +
                    "&token=" + m.groupValues[4] + "&stream=1"
                if (u !in seen) emitted += emitStream(label, u, embed, sink, seen, forceVideo = true)
            }
        }
        report.append("/").append(emitted).append("streams")
        if (emitted == 0 && depth < 1) {
            val nested = IFRAME_REGEX.findAll(html)
                .map { it.groupValues[1].replace("\\/", "/").replace("&amp;", "&") }
                .filter { it.startsWith("http") }
                .distinct().toList()
            for (n in nested) {
                emitted += scrapeEmbed(n, shortHost(n), embed, sink, seen, report, depth + 1)
            }
        }
        return emitted
    }

    private suspend fun expandLinks(
        label: String, links: List<ExtractorLink>, fallbackReferer: String,
        sink: LinkSink, seen: MutableSet<String>
    ): Int {
        var handled = 0
        for (link in links) {
            val path = runCatching { java.net.URL(link.url).path.lowercase() }.getOrNull() ?: ""
            if (!path.endsWith(".m3u8") && !path.endsWith(".mp4") &&
                link.type != ExtractorLinkType.M3U8) continue
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                handled += emitStream(label, link.url,
                    link.referer.ifBlank { fallbackReferer }, sink, seen,
                    link.headers, link.quality, link.extractorData, link.audioTracks)
            } else if (seen.add(link.url)) {
                if (!probeMp4(link.url, link.referer.ifBlank { fallbackReferer }, link.headers)) continue
                val bucket = bucketOf(link.quality)
                val safeHeaders = link.headers.mapValues { (k, v) ->
                    if (k.equals("Referer", ignoreCase = true)) enc(v) else v
                }
                suspend fun makeLink(linkName: String, quality: Int): ExtractorLink =
                    newExtractorLink(name, linkName, link.url, ExtractorLinkType.VIDEO) {
                        this.referer = enc(link.referer.ifBlank { fallbackReferer })
                        if (quality > 0) this.quality = quality
                        if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                        this.extractorData = link.extractorData
                        if (link.audioTracks.isNotEmpty()) this.audioTracks = link.audioTracks
                    }
                when {
                    bucket != null -> sink.addBucketed(label, bucket,
                        makeLink("$label ${bucket}p", bucket))
                    link.quality > 760 -> sink.addFallback(link.quality,
                        makeLink("$label ${link.quality}p (fallback)", link.quality))
                    else -> sink.addFallback(0, makeLink("$label Auto (fallback)", 0))
                }
                handled++
            }
        }
        return handled
    }

    /** Bounded range probe for mp4/get_video; drops HTML error pages. */
    private suspend fun probeMp4(
        url: String, referer: String, headers: Map<String, String> = emptyMap()
    ): Boolean {
        return try {
            val probeHeaders = headers.toMutableMap()
            probeHeaders["Range"] = "bytes=0-2047"
            val resp = app.get(url, referer = enc(referer), headers = probeHeaders)
            if (resp.code !in 200..299) return false
            val ctype = (resp.headers["Content-Type"] ?: "").lowercase()
            val head = resp.body.byteStream().use { input ->
                val buf = ByteArray(2048)
                var read = 0
                while (read < buf.size) {
                    val n = input.read(buf, read, buf.size - read)
                    if (n < 0) break
                    read += n
                }
                buf.copyOf(read)
            }
            val isFtyp = head.size > 8 &&
                String(head, 4, 4, Charsets.US_ASCII) == "ftyp"
            isFtyp || ctype.contains("video") || ctype.contains("octet-stream")
        } catch (e: Exception) {
            false
        }
    }

    private suspend fun emitStream(
        label: String, streamUrl: String, referer: String,
        sink: LinkSink, seen: MutableSet<String>,
        headers: Map<String, String> = emptyMap(),
        qualityHint: Int = 0,
        extractorData: String? = null,
        audioTracks: List<AudioFile> = emptyList(),
        forceVideo: Boolean = false
    ): Int {
        if (!seen.add(streamUrl)) return 0
        val safeHeaders = headers.mapValues { (k, v) ->
            if (k.equals("Referer", ignoreCase = true)) enc(v) else v
        }
        val isM3u8 = !forceVideo && streamUrl.lowercase().contains(".m3u8")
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
            if (!probeMp4(streamUrl, referer, safeHeaders)) return 0
            val hint = if (qualityHint > 0) qualityHint else qualityOfUrl(streamUrl)
            val bucket = bucketOf(hint)
            when {
                bucket != null -> sink.addBucketed(label, bucket,
                    makeLink("$label ${bucket}p", streamUrl, ExtractorLinkType.VIDEO, bucket))
                hint > 760 -> sink.addFallback(hint,
                    makeLink("$label ${hint}p (fallback)", streamUrl, ExtractorLinkType.VIDEO, hint))
                else -> sink.addFallback(0,
                    makeLink("$label Auto (fallback)", streamUrl, ExtractorLinkType.VIDEO, 0))
            }
            return 1
        }
        // Probe the playlist before delivering; expand master variants.
        val playlist = runCatching {
            val resp = app.get(streamUrl, referer = enc(referer), headers = safeHeaders)
            if (resp.code in 200..299) resp.text else null
        }.getOrNull()
        if (playlist == null || !playlist.contains("#EXTM3U")) return 0
        val variants = mutableListOf<Pair<Int, String>>()
        if (playlist.contains("#EXT-X-STREAM-INF")) {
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
            val bucket = bucketOf(qualityHint)
            when {
                bucket != null -> sink.addBucketed(label, bucket,
                    makeLink("$label ${bucket}p", streamUrl, ExtractorLinkType.M3U8, bucket))
                qualityHint > 760 -> sink.addFallback(qualityHint,
                    makeLink("$label ${qualityHint}p (fallback)", streamUrl,
                        ExtractorLinkType.M3U8, qualityHint))
                else -> sink.addFallback(0,
                    makeLink("$label Auto (fallback)", streamUrl, ExtractorLinkType.M3U8, 0))
            }
            return 1
        }
        val byBucket = distinctVariants
            .mapNotNull { (height, url) -> bucketOf(height)?.let { it to (height to url) } }
            .groupBy({ it.first }, { it.second })
        if (byBucket.isEmpty()) {
            val lowest = distinctVariants.minByOrNull { it.first }!!
            sink.addFallback(lowest.first,
                makeLink("$label ${lowest.first}p (fallback)", lowest.second,
                    ExtractorLinkType.M3U8, lowest.first))
            return 1
        }
        for (bucket in byBucket.keys.sorted()) {
            val variantUrl = byBucket.getValue(bucket).minWithOrNull(
                compareBy<Pair<Int, String>>(
                    { if (it.first >= bucket) it.first - bucket else bucket - it.first },
                    { it.first }
                )
            )!!.second
            sink.addBucketed(label, bucket,
                makeLink("$label ${bucket}p", variantUrl, ExtractorLinkType.M3U8, bucket))
        }
        return 1
    }

    private fun qualityOfUrl(url: String): Int =
        Regex("""(?<!\d)(360|480|720|1080|2160)p?(?!\d)""").find(url.lowercase())
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /** Dean Edwards packed JS unpacking by index parsing (every split). */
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

    private fun shortHost(url: String): String =
        hostOf(url).removePrefix("www.").substringBefore(".")

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("^(مشاهدة\\s+)?(فيلم|مسلسل|انمي|أنمي|برنامج|كرتون)\\s+"), "")
        .replace(Regex("\\s*\\|.*$"), "")
        .replace(Regex("\\s+(HD|FHD|اون لاين|أون لاين)\\s*$", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل)\\s*$"), "")
        .replace(Regex("\\s*\\((19|20)\\d{2}\\)\\s*$"), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة)\\s*$"), "")
        .trim()
        .ifEmpty { raw.trim() }

    companion object {
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+/[^\s"'<>\\]*\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
        private val STREAMTAPE_REGEX =
            Regex("""get_video\?id=([A-Za-z0-9_-]+)&expires=([0-9]+)&ip=([A-Za-z0-9_.]+)&token=([A-Za-z0-9_-]+)""")
        private val EPISODE_SLUG_REGEX = Regex("""(?:-s\d+-e(\d+)|-e(\d+))(?:-\d+)?(?:[/?#]|$)""")
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
    }
}

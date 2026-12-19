package com.aradramatv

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
 * AradramaTv (aradramatv.cc) — Korean/Asian drama, verified 2026-12-19:
 * WP site, cards a.first_A (img + h3), categories /category/episodes/new/,
 * /category/serie/{korea,japanese,chinese-taiwan}/, /category/ongoing/
 * (page/N/), search ?s=. Info post has "مشاهدة حلقات المسلسل" button to
 * an episodes category listing episode posts. Episode post servers:
 * li.server[data-url] (ok/vidmoly/filemoon/vk/dood/wish/lulu/streamtape/
 * mixdrop; vidmoly master probed 480+1080), other episodes in #Epis.
 */
class AradramaTvProvider : MainAPI() {
    override var mainUrl = "https://aradramatv.cc"
    override var name = "abdo_aradramatv"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie, TvType.AsianDrama)

    override val mainPage = mainPageOf(
        "$mainUrl/category/episodes/new/" to "الحلقات الجديدة",
        "$mainUrl/category/serie/korea/" to "الدراما الكورية",
        "$mainUrl/category/serie/japanese/" to "الدراما اليابانية",
        "$mainUrl/category/serie/chinese-taiwan/" to "الصينية والتايوانية",
        "$mainUrl/category/ongoing/" to "الدراما التي تبث حاليا"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else request.data + "page/$page/"
        val document = app.get(url, referer = "$mainUrl/").document
        return newHomePageResponse(request.name, document.parseCards(), hasNext = true)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=" + URLEncoder.encode(query, "UTF-8")
        return app.get(url, referer = "$mainUrl/").document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (link: Element in select("a.first_A[href]")) {
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!seen.add(href)) continue
            val rawTitle = link.selectFirst("h3")?.text()?.trim().orEmpty()
                .ifBlank { link.attr("title").trim() }
            if (rawTitle.isEmpty()) continue
            val poster: String? = link.selectFirst("img")?.attr("src")
                ?.trim()?.let { fixUrlNull(it) }
            val isMovie = rawTitle.contains("فيلم")
            results += if (isMovie) {
                newMovieSearchResponse(cleanTitle(rawTitle), href, TvType.Movie) {
                    this.posterUrl = poster
                }
            } else {
                newTvSeriesSearchResponse(cleanTitle(rawTitle), href, TvType.AsianDrama) {
                    this.posterUrl = poster
                }
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, referer = "$mainUrl/").document
        val poster: String? = document.selectFirst("meta[property=og:image]")
            ?.attr("content")?.trim()?.let { fixUrlNull(it) }
            ?: document.selectFirst(".ep_container")?.attr("style")
                ?.let { Regex("""url\((https?://[^)]+)\)""").find(it)?.groupValues?.get(1) }
                ?.let { fixUrlNull(it) }
        val plot = document.selectFirst("meta[property=og:description]")
            ?.attr("content")?.trim()?.ifBlank { null }
        val recommendations = document.parseCards().filter { it.url != url }
        val servers = document.select("li.server[data-url]")
        if (servers.isNotEmpty()) {
            // Episode post: series title in .ep-tabs h2, siblings in #Epis.
            val seriesTitle = document.selectFirst(".ep-tabs h2")?.text()?.trim()
                .orEmpty().ifBlank { cleanTitle(document.title()) }
            val selfNum = Regex("""الحلقة\s*0*(\d+)""").find(document.title())
                ?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val episodeLinks = linkedMapOf<String, Int>()
            episodeLinks[url] = selfNum
            for (a: Element in document.select("#Epis a[href]")) {
                val m = Regex("""الحلقة\s*0*(\d+)""").find(a.text()) ?: continue
                val href: String = fixUrlNull(a.attr("href")) ?: continue
                episodeLinks[href] = m.groupValues[1].toInt()
            }
            val episodes = episodeLinks.entries.map { (href, num) ->
                newEpisode(href) {
                    this.name = "الحلقة $num"; this.episode = num; this.posterUrl = poster
                }
            }.sortedBy { it.episode ?: Int.MAX_VALUE }
            return newTvSeriesLoadResponse(seriesTitle, url, TvType.AsianDrama, episodes) {
                this.posterUrl = poster; this.plot = plot
                this.recommendations = recommendations
            }
        }
        // Info post: follow the episodes button to the episode listing.
        val rawTitle = document.select("h1").map { it.text().trim() }
            .firstOrNull { it.isNotEmpty() && !it.contains("AradramaTv") }
            ?: document.title()
        val title = cleanTitle(rawTitle)
        val epsUrl = document.select("a[href]")
            .firstOrNull { it.text().contains("مشاهدة حلقات") }
            ?.attr("href")?.let { fixUrlNull(it) }
        val episodeLinks = linkedMapOf<String, Int>()
        if (epsUrl != null) {
            runCatching {
                val epsDoc = app.get(epsUrl, referer = enc(url)).document
                for (link: Element in epsDoc.select("a.first_A[href]")) {
                    val t = link.attr("title").ifBlank { link.text() }
                    val m = Regex("""الحلقة\s*0*(\d+)""").find(t) ?: continue
                    val href: String = fixUrlNull(link.attr("href")) ?: continue
                    episodeLinks[href] = m.groupValues[1].toInt()
                }
            }
        }
        return if (episodeLinks.isNotEmpty()) {
            val episodes = episodeLinks.entries.map { (href, num) ->
                newEpisode(href) {
                    this.name = "الحلقة $num"; this.episode = num; this.posterUrl = poster
                }
            }.sortedBy { it.episode ?: Int.MAX_VALUE }
            newTvSeriesLoadResponse(title, url, TvType.AsianDrama, episodes) {
                this.posterUrl = poster; this.plot = plot
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, TvType.AsianDrama, url) {
                this.posterUrl = poster; this.plot = plot
                this.recommendations = recommendations
            }
        }
    }

    private suspend fun serverCandidates(
        data: String, report: StringBuilder
    ): List<Pair<String, String>> {
        val document = app.get(data, referer = "$mainUrl/").document
        val out = mutableListOf<Pair<String, String>>()
        for (li: Element in document.select("li.server[data-url]")) {
            val serverUrl: String = fixUrlNull(li.attr("data-url")) ?: continue
            val label = li.text().trim().ifBlank { shortHost(serverUrl) }
            out += label to serverUrl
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
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
    }
}

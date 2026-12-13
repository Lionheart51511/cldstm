package com.qfilm

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * QFilm (a.qfilm.tv) — movies-only site, structure verified from raw HTML
 * 2026-12-13 (curl, no login, no gate):
 * - Cards: div.thumbnail > div.pm-video-thumb, span.pm-label-duration,
 *   poster a[href*=watch.php] > img (real poster in data-echo, src is an
 *   echo-lzld.png placeholder on listing/search; direct src on watch-page
 *   recommendations), title a > h3.caption.
 * - The "حصريات كيو فيلم" exclusives strip (a.header-featured-item) has no
 *   div.thumbnail/h3.caption, so card parsing excludes it naturally.
 * - Listings: category.php?cat=<slug>&page=N (40/page), newvideos.php?page=N
 *   (50/page). NOTE: header slugs arabic-movies/english-movies are dead and
 *   redirect home; the working Arabic slug is aflam-araby.
 * - Detail: watch.php?vid=X, h1[itemprop=name], meta[itemprop=image] poster,
 *   .StoryBoxText plot, .CatsDesc a genre chips, 20 recommendation cards.
 * - Playback: embed.php?vid=X has select#server-select whose option values
 *   are full embed URLs (liiivideo, vk.ru, vidspeeds, hlswish, uqload, voe
 *   on the inspected title). liiivideo/vidspeeds/uqload hide m3u8 in Dean
 *   Edwards packed JS; voe returned 404 and hlswish redirected to a
 *   homepage via curl, so those rely on extractor fallback / may be dead.
 */
class QFilmProvider : MainAPI() {
    override var mainUrl = "https://a.qfilm.tv"
    override var name = "qfilm_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/newvideos.php" to "جديد الموقع",
        "$mainUrl/category.php?cat=aflam-araby" to "أفلام عربي",
        "$mainUrl/category.php?cat=foreign-movies" to "أفلام أجنبية",
        "$mainUrl/category.php?cat=indian-movies" to "أفلام هندية",
        "$mainUrl/category.php?cat=turkish-movies" to "أفلام تركية",
        "$mainUrl/category.php?cat=anime-movies" to "أفلام أنمي",
        "$mainUrl/category.php?cat=dubbed-movies" to "أفلام مدبلجة"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data + (if (request.data.contains("?")) "&page=$page" else "?page=$page")
        val document = app.get(url, referer = "$mainUrl/").document
        return newHomePageResponse(request.name, document.parseCards(), hasNext = true)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search.php?keywords=" +
            URLEncoder.encode(query, "UTF-8") + "&video-id=&page=1"
        val results = app.get(url, referer = "$mainUrl/").document.parseCards()
        // Site search is word-OR matching; rank exact/phrase matches first.
        val q = query.trim().lowercase()
        val words = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        fun score(title: String): Int {
            val t = title.lowercase()
            var s = words.count { t.contains(it) } * 10
            if (q.isNotEmpty() && t.contains(q)) s += 100
            if (t.startsWith(q)) s += 50
            return s
        }
        val ranked = results.sortedByDescending { score(it.name) }
        val filtered = ranked.filter { score(it.name) > 0 }
        return filtered.ifEmpty { ranked }
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (card: Element in select("div.thumbnail")) {
            val link: Element = card.selectFirst("a[href*=watch.php]") ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            val vid = VID_REGEX.find(href)?.groupValues?.get(1) ?: href
            if (!seen.add(vid)) continue
            val titleEl: Element? = card.selectFirst("h3.caption")
            val rawTitle = titleEl?.text()?.trim().orEmpty()
                .ifBlank { link.attr("title").trim() }
            if (rawTitle.isEmpty()) continue
            val img: Element? = card.selectFirst("img")
            val posterRaw: String = img?.attr("data-echo")?.trim().orEmpty()
                .ifBlank { img?.attr("src")?.trim().orEmpty() }
            val poster: String? = if (posterRaw.isEmpty() || posterRaw.contains("echo-lzld")) {
                null
            } else {
                fixUrlNull(posterRaw)
            }
            val year = YEAR_REGEX.findAll(rawTitle).lastOrNull()?.value?.toIntOrNull()
            results += newMovieSearchResponse(cleanTitle(rawTitle), href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, referer = "$mainUrl/").document
        val rawTitle = document.selectFirst("h1")?.text()?.trim().orEmpty()
        val title = cleanTitle(rawTitle)
        val poster: String? = document.selectFirst("meta[itemprop=image]")
            ?.attr("content")?.trim()?.let { fixUrlNull(it) }
        val year = YEAR_REGEX.findAll(rawTitle).lastOrNull()?.value?.toIntOrNull()
        val plot = document.selectFirst(".StoryBoxText")?.text()?.trim()
            ?.ifBlank { null }
            ?: document.selectFirst(".MetaDesc")?.text()?.trim()?.ifBlank { null }
        val tags = document.select(".CatsDesc a")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() && !it.contains("+18") }
            .distinct()
        val duration = document.selectFirst("meta[itemprop=duration]")
            ?.attr("content")?.let { parseIsoDuration(it) }
        val vid = VID_REGEX.find(url)?.groupValues?.get(1)
        val recommendations = document.parseCards()
            .filter { VID_REGEX.find(it.url)?.groupValues?.get(1) != vid }
        val type = if (tags.any { it.contains("أنمي") || it.contains("انمي") }) {
            TvType.Anime
        } else {
            TvType.Movie
        }
        return newMovieLoadResponse(title, url, type, url) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            this.duration = duration
            this.recommendations = recommendations
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val report = StringBuilder("DEBUG")
        val vid = VID_REGEX.find(data)?.groupValues?.get(1)
        if (vid == null) {
            report.append(" noVid data=").append(data.take(80))
            emitDebug(report.toString(), data, callback)
            return true
        }
        val embedUrl = "$mainUrl/embed.php?vid=$vid"
        report.append(" embed=").append(embedUrl)

        val candidates = mutableListOf<Pair<String, String>>() // label to url
        try {
            val embedResponse = app.get(embedUrl, referer = enc(data))
            report.append(" embedCode=").append(embedResponse.code)
            val options: List<Element> =
                embedResponse.document.select("#server-select option[value]")
            for ((index, option) in options.withIndex()) {
                val serverUrl: String = fixUrlNull(option.attr("value")) ?: continue
                val label = option.text().trim().ifBlank { "سيرفر ${index + 1}" }
                candidates += label to serverUrl
            }
            if (candidates.isEmpty()) {
                val frame: Element? = embedResponse.document.selectFirst("iframe#video-frame[src]")
                frame?.attr("src")?.let { fixUrlNull(it) }
                    ?.let { candidates += "سيرفر 1" to it }
            }
        } catch (e: Exception) {
            report.append(" embedExc=").append(e.javaClass.simpleName)
                .append(":").append(e.message?.take(80))
        }
        report.append(" servers=").append(candidates.size)
            .append(" hosts=")
            .append(candidates.joinToString(",") { hostOf(it.second) })

        val seenStreams = linkedSetOf<String>()
        val stats = Stats()
        var found = false
        val succeededHosts = mutableSetOf<String>()
        val watchFileIds = mutableSetOf<String>()
        for ((label, serverUrl) in candidates) {
            fileIdOf(serverUrl)?.let { watchFileIds += it }
            val hostLabel = shortHost(serverUrl)
            val before = seenStreams.size
            val emitted = scrapeEmbed(
                serverUrl, hostLabel, embedUrl,
                callback, seenStreams, report, depth = 0, stats = stats
            )
            if (emitted > 0) {
                found = true
                succeededHosts += hostLabel
            } else if (runCatching {
                    loadExtractor(serverUrl, enc(embedUrl), subtitleCallback, callback)
                }.getOrDefault(false)
            ) {
                found = true
                succeededHosts += hostLabel
                report.append(" ").append(hostOf(serverUrl)).append(":extractor")
            }
            if (seenStreams.size == before && emitted == 0) {
                report.append(" ").append(hostLabel).append(":none")
            }
        }

        // Download-page hosts as EXTRA sources after watch servers.
        // Verified 2026-12-13: download.php lists host links only
        // (liiivideo.com/d/<id>, vidspeeds.org/d/<id>, voe.sx/<id>/download),
        // no quality sections; quality comes from HLS variants.
        try {
            val downloadUrl = "$mainUrl/download.php?vid=$vid"
            val download = app.get(downloadUrl, referer = enc(data))
            report.append(" dlCode=").append(download.code)
            val dlCandidates = linkedSetOf<String>()
            for (a: Element in download.document.select("a[href]")) {
                val href: String = fixUrlNull(a.attr("href")) ?: continue
                val host = hostOf(href)
                if (host.isEmpty() || href.contains("qfilm.tv")) continue
                if (DOWNLOAD_HOSTS.any { host.contains(it) }) dlCandidates += href
            }
            report.append(" dlHosts=")
                .append(dlCandidates.joinToString(",") { hostOf(it) })
            for (dlUrl in dlCandidates.take(6)) {
                val hostLabel = shortHost(dlUrl)
                val fid = fileIdOf(dlUrl)
                // Same file as a watch server that already worked: skip dup.
                if (fid != null && fid in watchFileIds && hostLabel in succeededHosts) {
                    report.append(" ").append(hostLabel).append(":dlDupSkip")
                    continue
                }
                stats.downloadTried++
                var emitted = 0
                for (candidate in embedVariantsOf(dlUrl)) {
                    emitted = scrapeEmbed(
                        candidate, hostLabel, downloadUrl,
                        callback, seenStreams, report, depth = 0,
                        stats = stats, downloadQuality = -1
                    )
                    if (emitted > 0) break
                }
                if (emitted > 0) {
                    found = true
                    stats.downloadFound++
                } else if (runCatching {
                        loadExtractor(dlUrl, enc(downloadUrl), subtitleCallback, callback)
                    }.getOrDefault(false)
                ) {
                    found = true
                    stats.downloadFound++
                    report.append(" ").append(hostOf(dlUrl)).append(":dlExtractor")
                }
            }
        } catch (e: Exception) {
            report.append(" dlExc=").append(e.javaClass.simpleName)
                .append(":").append(e.message?.take(80))
        }
        report.append(" watchTried=").append(candidates.size)
            .append(" mastersSplit=").append(stats.masters)
            .append(" variants=").append(stats.variants)
            .append(" dlTried=").append(stats.downloadTried)
            .append(" dlFound=").append(stats.downloadFound)

        if (!found) {
            emitDebug(report.toString(), embedUrl, callback)
        }
        return true
    }

    private suspend fun emitDebug(report: String, url: String, callback: (ExtractorLink) -> Unit) {
        callback(
            newExtractorLink(name, report, url, ExtractorLinkType.VIDEO) {
                this.referer = enc(url)
            }
        )
    }

    private suspend fun scrapeEmbed(
        embed: String,
        label: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        seenStreams: MutableSet<String>,
        report: StringBuilder,
        depth: Int,
        stats: Stats,
        downloadQuality: Int? = null
    ): Int {
        val host = hostOf(embed)
        val response = try {
            app.get(embed, referer = enc(referer))
        } catch (e: Exception) {
            report.append(" ").append(host).append(":exc=")
                .append(e.javaClass.simpleName)
            return 0
        }
        report.append(" ").append(host).append(":").append(response.code)
        if (response.code !in 200..299) return 0
        val html = response.text
        val texts = mutableListOf(html)
        texts += unpackAll(html)
        var emitted = 0
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val streamUrl = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')')
                if (!seenStreams.add(streamUrl)) continue
                emitted += emitStream(
                    label, streamUrl, embed, callback, seenStreams,
                    stats, downloadQuality
                )
            }
        }
        report.append("/").append(emitted).append("streams")
        if (emitted == 0 && depth < 1) {
            val nested = IFRAME_REGEX.findAll(html)
                .map { it.groupValues[1].replace("\\/", "/") }
                .filter { it.startsWith("http") && !it.contains("qfilm.tv") }
                .distinct().toList()
            for (n in nested) {
                emitted += scrapeEmbed(
                    n, shortHost(n), embed,
                    callback, seenStreams, report, depth + 1,
                    stats, downloadQuality
                )
            }
        }
        return emitted
    }


    private class Stats {
        var masters = 0
        var variants = 0
        var downloadTried = 0
        var downloadFound = 0
    }

    private fun shortHost(url: String): String =
        hostOf(url).removePrefix("www.").substringBefore(".")

    private fun fileIdOf(url: String): String? =
        Regex("""(?:embed[-/]|/d/|/e/|/f/)([A-Za-z0-9]{6,})""").find(url)?.groupValues?.get(1)
            ?: Regex("""voe\.[a-z]+/([A-Za-z0-9]{6,})/download""").find(url)?.groupValues?.get(1)

    /** Download file-page URL -> likely embed URL forms, original last. */
    private fun embedVariantsOf(url: String): List<String> {
        val out = linkedSetOf<String>()
        val id = fileIdOf(url)
        if (id != null) {
            val origin = url.substringBefore("/", url).let {
                val scheme = url.substringBefore("://")
                "$scheme://${hostOf(url)}"
            }
            out += "$origin/embed-$id.html"
            out += "$origin/e/$id"
            out += "$origin/embed/$id"
        }
        out += url
        return out.toList()
    }

    /**
     * Emit a stream link. For HLS masters: original as "Auto" first
     * (the v1 working link), then one link per #EXT-X-STREAM-INF variant
     * labeled with its height, highest first, max 6.
     * downloadQuality: null = watch server; -1 = download, unknown quality;
     * >0 = download section quality.
     */
    private suspend fun emitStream(
        label: String,
        streamUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        seenStreams: MutableSet<String>,
        stats: Stats,
        downloadQuality: Int?
    ): Int {
        val isM3u8 = streamUrl.lowercase().contains(".m3u8")
        val autoName = when {
            downloadQuality == null -> "$label Auto"
            downloadQuality > 0 -> "$label ${downloadQuality}p (تحميل) Auto"
            else -> "$label (تحميل) Auto"
        }
        callback(
            newExtractorLink(
                name, autoName, streamUrl,
                if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = enc(referer)
                if (downloadQuality != null && downloadQuality > 0) {
                    this.quality = downloadQuality
                }
            }
        )
        if (!isM3u8) return 1
        var emitted = 1
        val playlist = runCatching {
            app.get(streamUrl, referer = enc(referer)).text
        }.getOrNull() ?: return emitted
        if (!playlist.contains("#EXT-X-STREAM-INF")) return emitted
        stats.masters++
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
                java.net.URL(java.net.URL(streamUrl), uri).toString()
            }.getOrNull() ?: continue
            variants += height to resolved
        }
        for ((height, variantUrl) in variants
            .distinctBy { it.second }
            .sortedByDescending { it.first }
            .take(6)
        ) {
            if (!seenStreams.add(variantUrl)) continue
            val variantName = if (downloadQuality != null) {
                "$label ${height}p (تحميل)"
            } else {
                "$label ${height}p"
            }
            callback(
                newExtractorLink(
                    name, variantName, variantUrl, ExtractorLinkType.M3U8
                ) {
                    this.referer = enc(referer)
                    this.quality = height
                }
            )
            stats.variants++
            emitted++
        }
        return emitted
    }

    /**
     * Dean Edwards packed JS unpacking by index parsing. Tries EVERY
     * .split('|') occurrence: uqload pages contain an earlier unrelated
     * split('|') (adblock probe) before the real packed block, and the
     * payload starts at the last }(' before the marker.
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

    private fun hostOf(url: String): String =
        url.substringAfter("://", "").substringBefore("/").substringBefore("?")

    private fun parseIsoDuration(iso: String): Int? {
        val m = ISO_DURATION_REGEX.find(iso) ?: return null
        val hours = m.groupValues[1].toIntOrNull() ?: 0
        val minutes = m.groupValues[2].toIntOrNull() ?: 0
        val seconds = m.groupValues[3].toIntOrNull() ?: 0
        val total = hours * 60 + minutes + if (seconds >= 30) 1 else 0
        return total.takeIf { it > 0 }
    }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("^(مشاهدة\\s+)?(فيلم|مسلسل|انمي|أنمي|برنامج)\\s+"), "")
        .replace(Regex("\\s+(HD|اون لاين|أون لاين)\\s*$", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل)\\s*$"), "")
        .replace(Regex("\\s*\\((19|20)\\d{2}\\)\\s*$"), "")
        .replace(Regex("\\s+(19|20)\\d{2}\\s*$"), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة)\\s*$"), "")
        .trim()
        .ifEmpty { raw.trim() }

    companion object {
        private val VID_REGEX = Regex("""vid=([A-Za-z0-9]+)""")
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val ISO_DURATION_REGEX = Regex("""PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
        private val DOWNLOAD_HOSTS =
            listOf("liiivideo", "vidspeeds", "voe", "uqload", "hlswish", "vk.")
    }
}

package com.mycima

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class MyCimaProvider : MainAPI() {
    override var mainUrl = "https://vid.mycima.cc"
    override var name = "mycima_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/index.php" to "جديد الموقع",
        "$mainUrl/movies.php" to "أحدث الأفلام",
        "$mainUrl/episodes.php" to "أحدث الحلقات",
        "$mainUrl/all-series.php" to "أحدث المسلسلات",
        "$mainUrl/most.php" to "الأكثر مشاهدة",
        "$mainUrl/category.php?cat=arab-movies" to "أفلام عربي",
        "$mainUrl/category.php?cat=arab-series" to "مسلسلات عربية"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data + (if (request.data.contains("?")) "&page=$page" else "?&page=$page")
        val document = app.get(url, referer = "$mainUrl/").document
        return newHomePageResponse(request.name, document.parseCards(), hasNext = true)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search.php?keywords=" +
            URLEncoder.encode(query, "UTF-8") + "&video-id="
        return app.get(url, referer = "$mainUrl/").document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (link in select("h3 > a[href*=watch.php]")) {
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!seen.add(href)) continue
            val rawTitle = link.attr("title").ifBlank { link.text() }.trim()
            if (rawTitle.isEmpty()) continue
            val vid = VID_REGEX.find(href)?.groupValues?.get(1)
            val poster: String? = vid?.let { "$mainUrl/uploads/thumbs/$it-1.jpg" }
            val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            val type = typeOf(rawTitle)
            results += newMovieSearchResponse(cleanTitle(rawTitle), href, type) {
                this.posterUrl = poster
                this.year = year
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, referer = "$mainUrl/").document
        val rawTitle = document.selectFirst("h2")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim().orEmpty()
        val title = cleanTitle(rawTitle)
        val vid = VID_REGEX.find(url)?.groupValues?.get(1)
        val poster: String? = vid?.let { "$mainUrl/uploads/thumbs/$it-1.jpg" }
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        val plot = document.select("p").map { it.text().trim() }
            .filter { it.length > 60 }.maxByOrNull { it.length }
        val tags = document.select("a[href*=category.php]")
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
        val recommendations = document.parseCards().filter { it.url != url }

        val episodeLinks = document.select("a[href*=watch.php]")
            .mapNotNull { el ->
                val href: String = fixUrlNull(el.attr("href")) ?: return@mapNotNull null
                val text = el.text().trim()
                val epNum = EPISODE_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                if (href == url) return@mapNotNull null
                Triple(href, text, epNum)
            }
            .distinctBy { it.first }

        val isSeries = episodeLinks.isNotEmpty() ||
            rawTitle.contains("مسلسل") || rawTitle.contains("انمي")

        return if (isSeries) {
            val episodes = if (episodeLinks.isNotEmpty()) {
                episodeLinks.map { (href, text, epNum) ->
                    newEpisode(href) {
                        this.name = text
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                }.sortedBy { it.episode ?: Int.MAX_VALUE }
            } else {
                listOf(newEpisode(url) { this.name = title; this.posterUrl = poster })
            }
            val type = if (rawTitle.contains("انمي")) TvType.Anime else TvType.TvSeries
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

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val vid = VID_REGEX.find(data)?.groupValues?.get(1) ?: return false
        val embedUrl = "$mainUrl/embed.php?vid=$vid"
        val candidates = linkedSetOf(embedUrl)

        // Also collect iframes / download-server links from the watch page.
        runCatching {
            val watch = app.get(data, referer = "$mainUrl/").document
            watch.select("iframe[src]").forEach { el ->
                fixUrlNull(el.attr("src"))?.let { candidates += it }
            }
            watch.select("#servers a[href], a[href*=download]").forEach { el ->
                fixUrlNull(el.attr("href"))?.let {
                    if (it.startsWith("http")) candidates += it
                }
            }
        }

        val seen = linkedSetOf<String>()
        for (candidate in candidates) {
            val label = if (candidate.contains("mycima")) "mycima" else shortHost(candidate)
            if (scrapeEmbed(candidate, data, label, callback, seen)) {
                found = true
            } else {
                val collected = mutableListOf<ExtractorLink>()
                val ok = runCatching {
                    loadExtractor(candidate, enc(data), subtitleCallback) {
                        collected += it
                    }
                }.getOrDefault(false)
                if (expandLinks(label, collected, data, callback, seen) > 0 || ok) {
                    found = true
                }
            }
        }
        return found
    }

    private suspend fun scrapeEmbed(
        embed: String,
        referer: String,
        label: String,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Boolean {
        val html = runCatching { app.get(embed, referer = enc(referer)).text }
            .getOrNull() ?: return false
        val texts = mutableListOf(html)
        unpackPacked(html)?.let { texts += it }
        // Nested iframe embeds inside the embed page.
        val nested = IFRAME_REGEX.findAll(html)
            .map { it.groupValues[1] }
            .filter { it.startsWith("http") && !it.contains("mycima") }
            .distinct().toList()
        var any = false
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val url = m.value.replace("\\/", "/").trimEnd('\\', '"', '\'', ',', ')')
                if (url in seen) continue
                if (emitStream(label, url, embed, callback, seen) > 0) any = true
            }
        }
        if (!any) {
            for (n in nested) {
                if (scrapeEmbed(n, embed, shortHost(n), callback, seen)) any = true
            }
        }
        return any
    }


    private fun shortHost(url: String): String =
        url.substringAfter("://").substringBefore("/").substringBefore(":")
            .removePrefix("www.").substringBefore(".")
            .ifBlank { name }

    /**
     * Emit a stream link. For HLS masters: original as "Auto" first
     * (the previously working link), then one link per #EXT-X-STREAM-INF
     * variant labeled with its height, highest first, max 6.
     * Same implementation as qfilm_abdo / egybest_2_abdo v2.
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
        val safeHeaders = headers.mapValues { (k, v) ->
            if (k.equals("Referer", ignoreCase = true)) enc(v) else v
        }
        val isM3u8 = streamUrl.lowercase().contains(".m3u8")
        callback(
            newExtractorLink(
                name, "$label Auto", streamUrl,
                if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = enc(referer)
                if (qualityHint > 0) this.quality = qualityHint
                if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                this.extractorData = extractorData
                if (audioTracks.isNotEmpty()) this.audioTracks = audioTracks
            }
        )
        if (!isM3u8) return 1
        var emitted = 1
        val playlist = runCatching {
            app.get(streamUrl, referer = enc(referer), headers = safeHeaders).text
        }.getOrNull() ?: return emitted
        if (!playlist.contains("#EXT-X-STREAM-INF")) return emitted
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
            if (!seen.add(variantUrl)) continue
            callback(
                newExtractorLink(
                    name, "$label ${height}p", variantUrl, ExtractorLinkType.M3U8
                ) {
                    this.referer = enc(referer)
                    this.quality = height
                    if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                    this.extractorData = extractorData
                    if (audioTracks.isNotEmpty()) this.audioTracks = audioTracks
                }
            )
            emitted++
        }
        return emitted
    }

    /**
     * Expand links collected from loadExtractor: HLS masters go through
     * emitStream (Auto + quality variants, headers preserved), other
     * links pass through unchanged apart from an encoded referer.
     */
    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        var emitted = 0
        for (link in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                emitted += emitStream(
                    label.ifBlank { link.name }, link.url,
                    link.referer.ifBlank { fallbackReferer }, callback, seen,
                    link.headers, link.quality, link.extractorData, link.audioTracks
                )
            } else if (seen.add(link.url)) {
                link.referer = enc(link.referer.ifBlank { fallbackReferer })
                callback(link)
                emitted++
            }
        }
        return emitted
    }

    private fun unpackPacked(html: String): String? {
        val splitIdx = html.indexOf(".split('|')")
        if (splitIdx < 0) return null
        val marker = Regex("""',(\d+),(\d+),'""")
            .findAll(html.substring(0, splitIdx)).lastOrNull() ?: return null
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

    private fun typeOf(rawTitle: String): TvType = when {
        rawTitle.contains("انمي") -> TvType.Anime
        rawTitle.contains("مسلسل") || rawTitle.contains("الحلقة") -> TvType.TvSeries
        else -> TvType.Movie
    }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("^(مشاهدة\\s+)?(فيلم|مسلسل|انمي|برنامج)\\s+"), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل|اون لاين)\\s*$"), "")
        .replace(Regex("\\s+(19|20)\\d{2}\\s*$"), "")
        .trim()
        .ifEmpty { raw.trim() }

    companion object {
        private val VID_REGEX = Regex("""vid=([A-Za-z0-9]+)""")
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
    }
}

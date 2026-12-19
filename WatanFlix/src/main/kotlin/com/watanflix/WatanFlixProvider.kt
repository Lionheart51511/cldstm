package com.watanflix

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder


/**
 * abdo_watanflix — watanflix.com (verified 2026-12-19). Arabic
 * series catalog; cards a.v-link[href*=/series/] with .title /
 * .video-grid1, poster img (play-icon excluded). Sections
 * /ar/type/<genre>?page=N. Search JSON /ar/search?q=<q> (data[]
 * title/url). Detail /series/<slug>: h1, og:image, episodes are
 * YouTube links (.item a.linkPlay, "الحلقة N" in item text).
 * Playback via built-in YouTube extractor; probed with yt-dlp:
 * episode video formats incl. m3u8 renditions exist.
 */
class WatanFlixProvider : MainAPI() {
    override var mainUrl = "https://watanflix.com"
    override var name = "abdo_watanflix"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    override val mainPage = mainPageOf(
        "$mainUrl/ar/type/%D8%AF%D8%B1%D8%A7%D9%85%D8%A7" to "دراما",
        "$mainUrl/ar/type/%D9%83%D9%88%D9%85%D9%8A%D8%AF%D9%8A" to "كوميدي",
        "$mainUrl/ar/type/%D8%B1%D9%88%D9%85%D9%86%D8%B3%D9%8A" to "رومنسي",
        "$mainUrl/ar/type/%D8%A3%D9%83%D8%B4%D9%86" to "أكشن",
        "$mainUrl/ar/type/%D8%B1%D8%B9%D8%A8" to "رعب",
        "$mainUrl/ar/type/%D8%AA%D8%A7%D8%B1%D9%8A%D8%AE%D9%8A-%D8%B3%D9%8A%D8%B1%D8%A9-%D8%B0%D8%A7%D8%AA%D9%8A%D9%87-%D9%88%D8%AB%D8%A7%D8%A6%D9%82%D9%8A" to "تاريخي ووثائقي"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else request.data + "?page=$page"
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val cards = document.parseCards()
        return newHomePageResponse(request.name, cards, hasNext = cards.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/ar/search?q=" + URLEncoder.encode(query, "UTF-8")
        val text = runCatching {
            app.get(url, referer = enc("$mainUrl/")).text
        }.getOrNull().orEmpty()
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (m in SEARCH_ITEM_REGEX.findAll(text)) {
            val title = unescapeJson(m.groupValues[1]).trim()
            val href = unescapeJson(m.groupValues[2])
            if (title.isEmpty() || isAdult(title) || !seen.add(href)) continue
            results += newTvSeriesSearchResponse(cleanTitle(title), href, TvType.TvSeries)
        }
        return results
    }

    private fun unescapeJson(s: String): String =
        Regex("""\\u([0-9a-fA-F]{4})""").replace(s.replace("\\/", "/")) {
            it.groupValues[1].toInt(16).toChar().toString()
        }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val links: List<Element> = select("a.v-link[href*=/series/]")
        for (link in links) {
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!seen.add(href)) continue
            val container: Element? = link.parents().firstOrNull {
                it.hasClass("item") || it.hasClass("video-grid1")
            } ?: link.parent()
            val rawTitle = container?.selectFirst(".title")?.text()?.trim()
                ?.ifBlank { null }
                ?: container?.selectFirst("h3, h4, h5")?.text()?.trim()?.ifBlank { null }
                ?: link.attr("title").trim().ifBlank { null }
                ?: continue
            if (isAdult(rawTitle)) continue
            val poster: String? = fixUrlNull(
                link.select("img").firstOrNull {
                    !it.attr("src").contains("play-icon")
                }?.attr("src")?.ifBlank { null }
            )
            results += newTvSeriesSearchResponse(
                cleanTitle(rawTitle), href, TvType.TvSeries
            ) { this.posterUrl = poster }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val rawTitle: String = document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.trim().orEmpty()
        val poster: String? = fixUrlNull(
            document.selectFirst("meta[property=og:image]")?.attr("content")
        )
        val plot: String? = document.selectFirst("meta[name=description]")
            ?.attr("content")?.trim()?.ifBlank { null }
        val year = YEAR_REGEX.findAll(
            document.selectFirst("title")?.text().orEmpty()
        ).lastOrNull()?.value?.toIntOrNull()
        val recommendations = document.parseCards().filter { it.url != url }.take(20)

        val episodeMap = linkedMapOf<String, Episode>()
        val items: List<Element> = document.select(".item")
        for (item in items) {
            val link: Element = item.selectFirst("a.linkPlay[href*=youtube]")
                ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            val epNum = EPISODE_REGEX.find(item.text())
                ?.groupValues?.get(1)?.toIntOrNull()
            val key = epNum?.toString() ?: href
            if (episodeMap.containsKey(key)) continue
            episodeMap[key] = newEpisode(href) {
                this.name = epNum?.let { "الحلقة $it" } ?: cleanTitle(rawTitle)
                this.season = 1
                this.episode = epNum
                this.posterUrl = fixUrlNull(
                    item.selectFirst("img")?.attr("src")?.ifBlank { null }
                ) ?: poster
            }
        }
        val episodes = episodeMap.values
            .sortedBy { it.episode ?: Int.MAX_VALUE }
        if (episodes.size <= 1 && episodes.firstOrNull()?.episode == null) {
            val data = episodes.firstOrNull()?.data ?: url
            return newMovieLoadResponse(cleanTitle(rawTitle), url, TvType.Movie, data) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        }
        return newTvSeriesLoadResponse(
            cleanSeriesTitle(rawTitle), url, TvType.TvSeries, episodes
        ) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.recommendations = recommendations
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        debugLog.clear()
        val candidates = if (data.contains("youtube")) {
            listOf("youtube" to data)
        } else {
            debugLog += "noYoutube data=${data.take(80)}"
            emptyList()
        }
        return finishLinks(candidates, "$mainUrl/", subtitleCallback, callback)
    }

    private val SEARCH_ITEM_REGEX = Regex(
        """"title"\s*:\s*"([^"]+)"[^}]*?"url"\s*:\s*"([^"]+)""""
    )

    // ---------- shared playback engine ----------
    protected val debugLog = mutableListOf<String>()

    /** Collect candidates from every server, filter once at title level. */
    protected suspend fun finishLinks(
        candidates: List<Pair<String, String>>,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        debugLog += "servers=${candidates.size} hosts=" +
            candidates.joinToString(",") { shortHost(it.second) }
        val collected = mutableListOf<ExtractorLink>()
        val collect: (ExtractorLink) -> Unit = { collected += it }
        val seen = linkedSetOf<String>()
        for ((label, embed) in candidates.take(8)) {
            runCatching {
                resolveCandidate(label, embed, referer, subtitleCallback, collect, seen)
            }.onFailure { debugLog += "$label err=${it.javaClass.simpleName}" }
        }
        val selected = selectLinks(collected)
        selected.forEach(callback)
        if (selected.isEmpty()) emitDebug(callback)
        return true
    }

    /** DEBUG only on zero links: two inert debug.invalid links naming the step. */
    private suspend fun emitDebug(callback: (ExtractorLink) -> Unit) {
        val msg = debugLog.joinToString(" ").take(380)
        callback(
            newExtractorLink(
                name, "DEBUG no-links step=loadLinks $msg",
                "https://debug.invalid/1", ExtractorLinkType.VIDEO
            ) { this.referer = enc("$mainUrl/") }
        )
        callback(
            newExtractorLink(
                name, "DEBUG retry-other-title step=servers $msg",
                "https://debug.invalid/2", ExtractorLinkType.VIDEO
            ) { this.referer = enc("$mainUrl/") }
        )
    }

    /** Scrape the embed ourselves first; only then built-in extractors. */
    private suspend fun resolveCandidate(
        label: String,
        candidate: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        val lower = candidate.lowercase()
        if (lower.contains(".m3u8") || lower.contains(".mp4")) {
            return emitStream(label, candidate, referer, callback, seen)
        }
        val scraped = scrapeEmbed(label, candidate, referer, callback, seen, depth = 0)
        if (scraped > 0) return scraped
        val extracted = mutableListOf<ExtractorLink>()
        runCatching {
            loadExtractor(candidate, enc(referer), subtitleCallback) { extracted += it }
        }.onFailure { debugLog += "$label extractorErr=${it.javaClass.simpleName}" }
        val emitted = expandLinks(label, extracted, referer, callback, seen)
        debugLog += "$label extractor=${extracted.size} emitted=$emitted"
        return emitted
    }

    private suspend fun scrapeEmbed(
        label: String,
        embed: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>,
        depth: Int
    ): Int {
        val response = runCatching { app.get(embed, referer = enc(referer)) }
            .getOrNull() ?: run { debugLog += "$label fetchErr"; return 0 }
        debugLog += "$label:${response.code}"
        if (response.code !in 200..299) return 0
        val html = response.text
        var emitted = 0
        val texts = mutableListOf(html)
        texts += unpackAll(html)
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val url = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')')
                if (url in seen) continue
                emitted += emitStream(label, url, embed, callback, seen)
            }
        }
        if (emitted == 0 && depth < 1) {
            val nested = IFRAME_REGEX.findAll(html)
                .map { it.groupValues[1].replace("\\/", "/") }
                .filter { it.startsWith("http") }
                .distinct().toList()
            for (n in nested) {
                emitted += scrapeEmbed(shortHost(n), n, embed, callback, seen, depth + 1)
            }
        }
        if (emitted > 0) debugLog += "$label streams=$emitted"
        return emitted
    }

    private fun bucketOf(height: Int): Int? = when {
        height in 1..420 -> 360
        height in 421..600 -> 480
        height in 601..760 -> 720
        else -> null
    }

    private fun isBucketed(link: ExtractorLink): Boolean =
        link.quality in intArrayOf(360, 480, 720) && !link.name.contains("(fallback)")

    private fun effectiveQuality(link: ExtractorLink): Int {
        if (link.quality > 0) return link.quality
        return Regex("""(\d{3,4})p""").find(link.name)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun baseName(link: ExtractorLink): String =
        link.name.removeSuffix(" (fallback)").removeSuffix(" Auto")
            .replace(Regex(""" \d{3,4}p"""), "")

    /** Title-level selection: bucketed 360,480,720 only; else single lowest fallback. */
    private fun selectLinks(collected: List<ExtractorLink>): List<ExtractorLink> {
        val bucketed = collected.filter { isBucketed(it) }
        if (bucketed.isNotEmpty()) {
            val seenBuckets = mutableSetOf<String>()
            return bucketed
                .filter { seenBuckets.add("${baseName(it)}|${it.quality}") }
                .sortedBy { it.quality }
        }
        return collected.sortedBy {
            val q = effectiveQuality(it)
            when {
                it.name.contains("Auto (fallback)") -> 761
                q > 0 -> q
                else -> Int.MAX_VALUE
            }
        }.take(1)
    }

    protected fun hostOf(url: String): String =
        url.substringAfter("://", "").substringBefore("/").substringBefore("?")

    protected fun shortHost(url: String): String =
        hostOf(url).removePrefix("www.").substringBefore(".").ifBlank { name }

    /** Emit one stream under 360/480/720-only; master expanded to real variants. */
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
                        compareBy<Pair<Int, String>> { kotlin.math.abs(it.first - bucket) }
                            .thenBy { it.first }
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
            emit("$label ${height}p (fallback)", variantUrl, ExtractorLinkType.M3U8, height)
            return 1
        }
        val bucket = bucketOf(qualityHint)
        val type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        when {
            bucket != null -> emit("$label ${bucket}p", streamUrl, type, bucket)
            qualityHint > 0 -> emit("$label ${qualityHint}p (fallback)", streamUrl, type, qualityHint)
            isM3u8 -> emit("$label Auto (fallback)", streamUrl, type, 0)
            else -> emit("$label (fallback)", streamUrl, type, 0)
        }
        return 1
    }

    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        var emitted = 0
        suspend fun relabel(link: ExtractorLink, linkName: String, quality: Int): ExtractorLink =
            newExtractorLink(name, linkName, link.url, ExtractorLinkType.VIDEO) {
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
                    link.headers, link.quality, link.extractorData, link.audioTracks
                )
            } else if (seen.add(link.url)) {
                val bucket = bucketOf(link.quality)
                callback(
                    when {
                        bucket != null -> relabel(link, "$label ${bucket}p", bucket)
                        link.quality > 0 -> relabel(link, "$label ${link.quality}p (fallback)", link.quality)
                        else -> relabel(link, "$label (fallback)", 0)
                    }
                )
                emitted++
            }
        }
        return emitted
    }

    /** Dean Edwards packed JS unpacking by index parsing (every split marker). */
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
    protected fun enc(url: String): String {
        val sb = StringBuilder()
        for (b in url.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if (c < 128) sb.append(c.toChar())
            else sb.append('%').append(String.format("%02X", c))
        }
        return sb.toString()
    }

    protected fun isAdult(text: String): Boolean =
        text.contains("+18") || text.contains("للكبار فقط") ||
            text.contains("18+", ignoreCase = true) || text.contains("adult", ignoreCase = true)

    protected fun typeOf(rawTitle: String): TvType = when {
        rawTitle.contains("كرتون") || rawTitle.contains("انمي") ||
            rawTitle.contains("أنمي") -> TvType.Anime
        rawTitle.contains("مسلسل") || rawTitle.contains("الحلقة") -> TvType.TvSeries
        else -> TvType.Movie
    }

    protected fun cleanTitle(raw: String): String = raw
        .replace(Regex("^(مشاهدة\\s+)?(فيلم|مسلسل|انمي|أنمي|برنامج)\\s+"), "")
        .replace(Regex("\\s+(HD|اون لاين|أون لاين)\\s*$", RegexOption.IGNORE_CASE), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل)\\s*$"), "")
        .replace(Regex("\\s*\\((19|20)\\d{2}\\)\\s*$"), "")
        .replace(Regex("\\s+(19|20)\\d{2}\\s*$"), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة)\\s*$"), "")
        .trim().ifEmpty { raw.trim() }

    protected fun cleanSeriesTitle(raw: String): String {
        var title = raw
            .replace(Regex("\\s+الحلقة\\s+\\d+.*$"), "")
            .replace(
                Regex(
                    "\\s+الموسم\\s+(الاول|الأول|الثاني عشر|الثاني|الثالث|الرابع|" +
                        "الخامس|السادس|السابع|الثامن|التاسع|العاشر|الحادي عشر|\\d+)\\s*$"
                ), ""
            )
        title = cleanTitle(title)
        return title.ifEmpty { cleanTitle(raw) }
    }

    companion object {
        protected val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        protected val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        protected val SEASON_REGEX = Regex("""الموسم\s*(\d+)""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
    }

}

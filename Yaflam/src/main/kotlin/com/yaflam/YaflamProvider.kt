package com.yaflam

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder


/**
 * abdo_yaflam — yaflam.com redirects to m.yaflam.com (verified
 * 2026-12-19). Cards .video-card a.card-link[title] + img, and
 * .exclusive-item. Sections category.php?cat=<slug>&page=N
 * (adult-movies deliberately excluded). Search
 * search.php?keywords=<q>. Detail watch.php?vid=X (h1, og:image);
 * series-view.php?id=X lists episode watch.php links whose text
 * contains الحلقة (related cards filtered out that way).
 * Playback: embed.php?vid=X server chips button.server-chip-btn
 * [data-url] (direct mp4 + okstream embed). Probed: direct mp4
 * HEAD 200 video/mp4.
 */
class YaflamProvider : MainAPI() {
    override var mainUrl = "https://m.yaflam.com"
    override var name = "abdo_yaflam"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/category.php?cat=2026-movies" to "أفلام 2026",
        "$mainUrl/category.php?cat=arabic-movies" to "أفلام عربي",
        "$mainUrl/category.php?cat=foreign-movies" to "أفلام أجنبي",
        "$mainUrl/category.php?cat=indian-movies" to "أفلام هندي",
        "$mainUrl/category.php?cat=turkish-movies" to "أفلام تركي",
        "$mainUrl/category.php?cat=anime-movies" to "أفلام أنمي"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = request.data + "&page=$page"
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val cards = document.parseCards()
        return newHomePageResponse(request.name, cards, hasNext = cards.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search.php?keywords=" + URLEncoder.encode(query, "UTF-8")
        return app.get(url, referer = enc("$mainUrl/")).document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val cards: List<Element> = select(".video-card, .exclusive-item")
        for (card in cards) {
            val link: Element = if (card.hasClass("exclusive-item")) card
            else card.selectFirst("a.card-link[href]")
                ?: card.selectFirst("a[href*=watch.php], a[href*=series-view.php]")
                ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!href.contains("watch.php") && !href.contains("series-view.php")) continue
            if (!seen.add(href)) continue
            val rawTitle = link.attr("title").trim()
                .removePrefix("مشاهدة ").ifBlank { null }
                ?: card.selectFirst(".card-title-overlay, .exclusive-title, h3")
                    ?.text()?.trim()?.ifBlank { null }
                ?: continue
            if (isAdult(rawTitle)) continue
            val poster: String? = fixUrlNull(
                card.selectFirst("img")?.attr("src")?.ifBlank { null }
            )
            val year = YEAR_REGEX.findAll(rawTitle).lastOrNull()?.value?.toIntOrNull()
            val type = if (href.contains("series-view")) TvType.TvSeries
            else typeOf(rawTitle)
            results += newMovieSearchResponse(cleanTitle(rawTitle), href, type) {
                this.posterUrl = poster
                this.year = year
            }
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
        val year = YEAR_REGEX.findAll(rawTitle).lastOrNull()?.value?.toIntOrNull()
        val recommendations = document.parseCards().filter { it.url != url }.take(20)

        if (url.contains("series-view")) {
            val episodeMap = linkedMapOf<String, Episode>()
            val links: List<Element> = document.select("a[href*=watch.php]")
            for (link in links) {
                val href: String = fixUrlNull(link.attr("href")) ?: continue
                val text = link.text().trim() + " " + link.attr("title")
                val epNum = EPISODE_REGEX.find(text)?.groupValues?.get(1)
                    ?.toIntOrNull() ?: continue
                val key = epNum.toString()
                if (episodeMap.containsKey(key)) continue
                episodeMap[key] = newEpisode(href) {
                    this.name = "الحلقة $epNum"
                    this.season = 1
                    this.episode = epNum
                    this.posterUrl = poster
                }
            }
            val episodes = episodeMap.values
                .sortedBy { it.episode ?: Int.MAX_VALUE }
            if (episodes.isNotEmpty()) {
                return newTvSeriesLoadResponse(
                    cleanSeriesTitle(rawTitle), url, TvType.TvSeries, episodes
                ) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                    this.recommendations = recommendations
                }
            }
        }
        if (EPISODE_REGEX.containsMatchIn(rawTitle) || rawTitle.contains("مسلسل")) {
            return newTvSeriesLoadResponse(
                cleanSeriesTitle(rawTitle), url, TvType.TvSeries,
                listOf(
                    newEpisode(url) {
                        this.name = cleanTitle(rawTitle)
                        this.season = 1
                        this.episode = EPISODE_REGEX.find(rawTitle)
                            ?.groupValues?.get(1)?.toIntOrNull()
                        this.posterUrl = poster
                    }
                )
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        }
        return newMovieLoadResponse(cleanTitle(rawTitle), url, typeOf(rawTitle), url) {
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
        val vid = Regex("""vid=([A-Za-z0-9]+)""").find(data)?.groupValues?.get(1)
        if (vid == null) {
            debugLog += "noVid data=${data.take(80)}"
            return finishLinks(emptyList(), data, subtitleCallback, callback)
        }
        val embedUrl = "$mainUrl/embed.php?vid=$vid"
        val candidates = mutableListOf<Pair<String, String>>()
        runCatching {
            val doc: Document = app.get(embedUrl, referer = enc(data)).document
            val chips: List<Element> = doc.select("button.server-chip-btn[data-url]")
            for (chip in chips) {
                val src: String = fixUrlNull(chip.attr("data-url")) ?: continue
                if (src.startsWith("http") && candidates.none { it.second == src }) {
                    val label = chip.text().trim().ifBlank { shortHost(src) }
                    candidates += label to src
                }
            }
            if (candidates.isEmpty()) {
                val els: List<Element> = doc.select("[data-url]")
                for (el in els) {
                    val src: String = fixUrlNull(el.attr("data-url")) ?: continue
                    if (src.startsWith("http") && !src.contains("yaflam.com") &&
                        candidates.none { it.second == src }
                    ) candidates += shortHost(src) to src
                }
            }
        }.onFailure { debugLog += "embedFetch=${it.javaClass.simpleName}" }
        return finishLinks(candidates, embedUrl, subtitleCallback, callback)
    }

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

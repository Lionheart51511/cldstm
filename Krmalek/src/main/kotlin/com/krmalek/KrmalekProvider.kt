package com.krmalek

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Krmalek (كرمالك), verified live 2026-12-15 via curl raw HTML.
 * NOTE: substitute for HalaTube (hala-tube.site is a parked/for-sale
 * page, hala.tube is for sale, halatube.com does not answer).
 * Live domain: maz.kirmalk.com (krmalek.fit 301-redirects there, verified 2026-12-18), title
 * "موقع كرمالك", PHPMelody core with a custom kr-* front end.
 * - Cards by section: article.kr-vcard (movies02), .kr-series-tile
 *   (series02, links to series-profile.php?id=), .kr-latest-card
 *   (newvideos.php), .video-card (episodes.php + search). Poster
 *   img[src] (catalog-thumb.php proxy or uploads/thumbs), title in
 *   a[title] / headings.
 * - Sections verified 200 with cards and &page=N pagination:
 *   newvideos.php, movies02, episodes.php, series02,
 *   series02?type=egyptian, series02?type=turkish.
 * - Search: search.php?keywords=<q>&video-id=&page=1 (Arabic
 *   verified, "الجواهرجي" returned the movie card).
 * - Detail: watch.php?vid=X (h1.modern-video-title, og:image,
 *   plot .watch-story-section .description-text); episode pages
 *   link their series via a.breadcrumb-item[href*=series-profile].
 *   Series: series-profile.php?id=X (h1#series-title,
 *   img.kr-hero-poster, .kr-season-tabs a per season,
 *   article.kr-episode a[href*=watch.php] with "الحلقة N" in h4).
 * - Playback: watch page carries server buttons
 *   button.server-btn[data-embed] (verified 3-5 servers: hdup20 /
 *   hdup400, hd-vk, ok.ru, film77, vidoba). embed.php?vid=X prints
 *   the first host URL as bare text (no iframe). hdup embeds hide
 *   master.m3u8 in Dean Edwards packed JS (unpacked + verified via
 *   curl; the master itself 403s to curl like smoothpre, so it is
 *   emitted as Auto (fallback) unless variants are readable).
 *   ok.ru goes through loadExtractor after our own scrape.
 *   download.php returns 404, not used.
 */
class KrmalekProvider : MainAPI() {
    override var mainUrl = "https://maz.kirmalk.com"
    override var name = "krmalek_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/newvideos.php" to "أحدث الإضافات",
        "$mainUrl/movies02" to "الأفلام",
        "$mainUrl/episodes.php" to "أحدث الحلقات",
        "$mainUrl/series02" to "المسلسلات",
        "$mainUrl/series02?type=egyptian" to "مسلسلات مصرية",
        "$mainUrl/series02?type=turkish" to "مسلسلات تركية"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data + (if (request.data.contains("?")) "&page=$page" else "?page=$page")
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val cards = document.parseCards()
        return newHomePageResponse(request.name, cards, hasNext = cards.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search.php?keywords=" +
            URLEncoder.encode(query, "UTF-8") + "&video-id=&page=1"
        val results = app.get(url, referer = enc("$mainUrl/")).document.parseCards()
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
        val cards: List<Element> = select(
            "article.kr-vcard, .kr-series-tile, .kr-latest-card, .video-card"
        )
        for (card in cards) {
            val link: Element = card.selectFirst(
                "a[href*=watch.php], a[href*=series-profile.php]"
            ) ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!seen.add(href)) continue
            val rawTitle = link.attr("title").trim().ifBlank {
                card.selectFirst(
                    "h2, h3, h4, .video-title, .kr-latest-caption, .kr-vcard-info, .kr-series-copy"
                )?.text()?.trim().orEmpty()
            }.ifBlank {
                card.selectFirst("img")?.attr("alt")?.trim().orEmpty()
            }
            if (rawTitle.isEmpty() || isAdult(rawTitle)) continue
            val poster: String? = fixUrlNull(
                card.selectFirst("img")?.attr("src")?.ifBlank { null }
            )
            val year = YEAR_REGEX.findAll(rawTitle).lastOrNull()?.value?.toIntOrNull()
            val isProfile = href.contains("series-profile")
            val type = if (isProfile) TvType.TvSeries else typeOf(rawTitle)
            results += newMovieSearchResponse(cleanTitle(rawTitle), href, type) {
                this.posterUrl = poster
                this.year = year
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        if (url.contains("series-profile")) return loadProfile(url)
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val rawTitle: String = document.selectFirst("h1.modern-video-title")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim().orEmpty()
        // Episode pages breadcrumb-link their series profile: load
        // the full episode list from there.
        val profileHref: String? = fixUrlNull(
            document.selectFirst("a.breadcrumb-item[href*=series-profile.php]")
                ?.attr("href")
        )
        if (profileHref != null && EPISODE_REGEX.containsMatchIn(rawTitle)) {
            return loadProfile(profileHref)
        }
        val poster: String? = fixUrlNull(
            document.selectFirst("meta[property=og:image]")?.attr("content")
                ?: document.selectFirst("img[src*=uploads/thumbs]")?.attr("src")
        )
        val plot: String? = document
            .selectFirst(".watch-story-section .description-text")
            ?.text()?.trim()?.ifBlank { null }
            ?: document.selectFirst("meta[name=description]")?.attr("content")
                ?.trim()?.ifBlank { null }
        val year = YEAR_REGEX.findAll(rawTitle).lastOrNull()?.value?.toIntOrNull()
        val vid = VID_REGEX.find(url)?.groupValues?.get(1)
        val recommendations = document.parseCards()
            .filter { VID_REGEX.find(it.url)?.groupValues?.get(1) != vid }
            .take(20)
        val isSeries = rawTitle.contains("مسلسل") ||
            EPISODE_REGEX.containsMatchIn(rawTitle)
        val isAnime = rawTitle.contains("كرتون") || rawTitle.contains("انمي") ||
            rawTitle.contains("أنمي")
        return if (isSeries) {
            newTvSeriesLoadResponse(
                cleanSeriesTitle(rawTitle), url,
                if (isAnime) TvType.Anime else TvType.TvSeries,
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
        } else {
            newMovieLoadResponse(
                cleanTitle(rawTitle), url,
                if (isAnime) TvType.Anime else TvType.Movie, url
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        }
    }

    private suspend fun loadProfile(url: String): LoadResponse {
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val rawTitle: String = document.selectFirst("h1#series-title")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim().orEmpty()
        val poster: String? = fixUrlNull(
            document.selectFirst("img.kr-hero-poster")?.attr("src")?.ifBlank { null }
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        )
        val plot: String? = document.selectFirst(".kr-story")?.text()?.trim()
            ?.ifBlank { null }
            ?: document.selectFirst("meta[name=description]")?.attr("content")
                ?.trim()?.ifBlank { null }
        val year = YEAR_REGEX.findAll(rawTitle).lastOrNull()?.value?.toIntOrNull()

        // One tab link per season; fetch the other seasons too.
        val seasonDocs = mutableListOf(document)
        val seasonLinks: List<String> = document
            .select(".kr-season-tabs a[href]")
            .mapNotNull { fixUrlNull(it.attr("href")) }
            .map { it.substringBefore("#") }
            .distinct()
            .filter { it != url.substringBefore("#") }
            .take(9)
        for (link in seasonLinks) {
            runCatching {
                seasonDocs += app.get(link, referer = enc(url)).document
            }
        }
        val episodeMap = linkedMapOf<String, Episode>()
        for (doc in seasonDocs) {
            val season = doc.selectFirst(".kr-season-tabs a.active")?.text()
                ?.let { Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                ?: doc.selectFirst(".kr-episode-heading h3")?.text()
                    ?.let { Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                ?: 1
            val articles: List<Element> = doc.select("article.kr-episode")
            for (article in articles) {
                val anchor: Element =
                    article.selectFirst("a[href*=watch.php]") ?: continue
                val href: String = fixUrlNull(anchor.attr("href")) ?: continue
                val epTitle = article.selectFirst("h4")?.text()?.trim().orEmpty()
                    .ifBlank {
                        article.selectFirst("img")?.attr("alt")?.trim().orEmpty()
                    }
                val epNum = EPISODE_REGEX.find(epTitle)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val key = "$season|$epNum"
                if (episodeMap.containsKey(key)) continue
                episodeMap[key] = newEpisode(href) {
                    this.name = "الحلقة $epNum"
                    this.season = season
                    this.episode = epNum
                    this.posterUrl = fixUrlNull(
                        article.selectFirst("img")?.attr("src")?.ifBlank { null }
                    ) ?: poster
                }
            }
        }
        val episodes = episodeMap.values.sortedWith(
            compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE })
        )
        val isAnime = rawTitle.contains("كرتون") || rawTitle.contains("انمي") ||
            rawTitle.contains("أنمي")
        return newTvSeriesLoadResponse(
            cleanSeriesTitle(rawTitle), url,
            if (isAnime) TvType.Anime else TvType.TvSeries, episodes
        ) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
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
        val vid = VID_REGEX.find(data)?.groupValues?.get(1)
        if (vid == null) {
            debugLog += "noVid data=${data.take(80)}"
            emitDebug(data, callback)
            return true
        }
        val embedUrl = "$mainUrl/embed.php?vid=$vid"
        val candidates = mutableListOf<Pair<String, String>>()
        // Servers live on the watch page as button.server-btn[data-embed].
        runCatching {
            val watchDoc: Document = app.get(data, referer = enc("$mainUrl/")).document
            val buttons: List<Element> =
                watchDoc.select("button.server-btn[data-embed]")
            for (button in buttons) {
                val serverUrl: String =
                    fixUrlNull(button.attr("data-embed")) ?: continue
                if (serverUrl.startsWith("http") &&
                    candidates.none { it.second == serverUrl }
                ) {
                    candidates += shortHost(serverUrl) to serverUrl
                }
            }
            if (candidates.isEmpty()) {
                val frames: List<Element> = watchDoc.select("iframe[src]")
                for (frame in frames) {
                    val src: String = fixUrlNull(frame.attr("src")) ?: continue
                    if (src.startsWith("http") && !src.contains("kirmalk.com")) {
                        candidates += shortHost(src) to src
                    }
                }
            }
        }.onFailure { debugLog += "watchFetch=${it.javaClass.simpleName}" }
        if (candidates.isEmpty()) {
            // Fallback: embed.php prints the host URL as bare text.
            runCatching {
                val embedDoc: Document =
                    app.get(embedUrl, referer = enc(data)).document
                val bare = Regex("""https?://[^\\s"'<>]+""")
                    .findAll(embedDoc.body()?.text().orEmpty())
                    .map { it.value }
                    .filter { !it.contains("kirmalk.com") }
                    .distinct().toList()
                for (src in bare) candidates += shortHost(src) to src
            }.onFailure { debugLog += "embedFetch=${it.javaClass.simpleName}" }
        }
        debugLog += "servers=${candidates.size} hosts=" +
            candidates.joinToString(",") { shortHost(it.second) }

        // Buffer every link: playback is 360/480/720 only (bucketed in
        // emitStream, ordered 360,480,720 at the end). Fallback links
        // (>720 / Auto / unknown, labeled fallback) survive only as a
        // single lowest link when no bucketed link exists.
        val collected = mutableListOf<ExtractorLink>()
        val collect: (ExtractorLink) -> Unit = { collected += it }
        val seen = linkedSetOf<String>()
        val watchFileIds = mutableSetOf<String>()
        for ((label, embed) in candidates.take(8)) {
            fileIdOf(embed)?.let { watchFileIds += it }
            resolveCandidate(label, embed, data, subtitleCallback, collect, seen)
        }

        val selected = selectLinks(collected)
        selected.forEach(callback)
        if (selected.isEmpty()) emitDebug(embedUrl, callback)
        return true
    }

    private suspend fun emitDebug(url: String, callback: (ExtractorLink) -> Unit) {
        callback(
            newExtractorLink(
                name,
                "DEBUG: " + debugLog.joinToString(" ").take(400),
                url, ExtractorLinkType.VIDEO
            ) { this.referer = enc("$mainUrl/") }
        )
    }

    /** /d/<id>, /f/<id> download URLs -> embed form per host. */
    private fun downloadToEmbed(href: String): String? {
        val lower = href.lowercase()
        if (lower.contains("/embed") || lower.contains("/e/") ||
            lower.contains("/v/")
        ) return href
        val id = fileIdOf(href) ?: return null
        val origin = "https://${hostOf(href)}"
        return when {
            lower.contains("smoothpre") || lower.contains("vidhide") ->
                "$origin/v/$id"
            lower.contains("uqload") -> "$origin/embed-$id.html"
            else -> "$origin/e/$id"
        }
    }

    private fun fileIdOf(url: String): String? =
        Regex("""(?:embed[-/]|/d/|/e/|/f/|/v/)([A-Za-z0-9]{6,})""")
            .find(url)?.groupValues?.get(1)?.removeSuffix(".html")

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
            loadExtractor(candidate, enc(referer), subtitleCallback) {
                extracted += it
            }
        }
        val emitted = expandLinks(label, extracted, referer, callback, seen)
        if (extracted.isNotEmpty() || emitted > 0) {
            debugLog += "$label extractor=${extracted.size} emitted=$emitted"
        }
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
            .getOrNull() ?: return 0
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
                .filter { it.startsWith("http") && !it.contains("kirmalk.com") }
                .distinct().toList()
            for (n in nested) {
                emitted += scrapeEmbed(
                    shortHost(n), n, embed, callback, seen, depth + 1
                )
            }
        }
        if (emitted > 0) debugLog += "$label streams=$emitted"
        return emitted
    }

    /** Playback buckets: <=420 -> 360, 421-600 -> 480, 601-760 -> 720. */
    private fun bucketOf(height: Int): Int? = when {
        height in 1..420 -> 360
        height in 421..600 -> 480
        height in 601..760 -> 720
        else -> null
    }

    private fun isBucketed(link: ExtractorLink): Boolean =
        link.quality in intArrayOf(360, 480, 720) &&
            !link.name.contains("(fallback)")

    private fun effectiveQuality(link: ExtractorLink): Int {
        if (link.quality > 0) return link.quality
        return Regex("""(\d{3,4})p""").find(link.name)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun baseName(link: ExtractorLink): String =
        link.name.removeSuffix(" (fallback)")
            .removeSuffix(" Auto")
            .replace(Regex(""" \d{3,4}p"""), "")

    /**
     * Final selection once over the whole title. Bucketed links only
     * (one per bucket per server, ordered 360,480,720) when any exist;
     * otherwise a single labeled fallback (Auto ranked just above
     * 720, then lowest known height, unknown last).
     */
    private fun selectLinks(collected: List<ExtractorLink>): List<ExtractorLink> {
        val bucketed = collected.filter { isBucketed(it) }
        if (bucketed.isNotEmpty()) {
            val seenBuckets = mutableSetOf<String>()
            return bucketed
                .filter { seenBuckets.add("${baseName(it)}|${it.quality}") }
                .sortedBy { it.quality }
        }
        return collected
            .sortedBy {
                val q = effectiveQuality(it)
                when {
                    it.name.contains("Auto (fallback)") -> 761
                    q > 0 -> q
                    else -> Int.MAX_VALUE
                }
            }
            .take(1)
    }

    private fun hostOf(url: String): String =
        url.substringAfter("://", "").substringBefore("/").substringBefore("?")

    private fun shortHost(url: String): String =
        hostOf(url).removePrefix("www.").substringBefore(".")
            .ifBlank { name }

    /**
     * Emit one stream under the 360/480/720-only rule. HLS master
     * with variants: NO Auto link; one link per bucket, >760 dropped;
     * all variants >760 -> lowest as labeled fallback. No variants:
     * bucket the known hint, else labeled Auto/unknown fallback.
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
                        compareBy<Pair<Int, String>> {
                            kotlin.math.abs(it.first - bucket)
                        }.thenBy { it.first }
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
            emit(
                "$label ${height}p (fallback)", variantUrl,
                ExtractorLinkType.M3U8, height
            )
            return 1
        }

        val bucket = bucketOf(qualityHint)
        val type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        when {
            bucket != null -> emit("$label ${bucket}p", streamUrl, type, bucket)
            qualityHint > 0 -> emit(
                "$label ${qualityHint}p (fallback)", streamUrl, type, qualityHint
            )
            isM3u8 -> emit("$label Auto (fallback)", streamUrl, type, 0)
            else -> emit("$label (fallback)", streamUrl, type, 0)
        }
        return 1
    }

    /** Expand loadExtractor links under the same quality rule. */
    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        var emitted = 0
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
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                emitted += emitStream(
                    label.ifBlank { link.name }, link.url,
                    link.referer.ifBlank { fallbackReferer }, callback, seen,
                    link.headers, link.quality,
                    link.extractorData, link.audioTracks
                )
            } else if (seen.add(link.url)) {
                val bucket = bucketOf(link.quality)
                callback(
                    when {
                        bucket != null -> relabel(link, "$label ${bucket}p", bucket)
                        link.quality > 0 -> relabel(
                            link, "$label ${link.quality}p (fallback)", link.quality
                        )
                        else -> relabel(link, "$label (fallback)", 0)
                    }
                )
                emitted++
            }
        }
        return emitted
    }

    /**
     * Dean Edwards packed JS unpacking by index parsing. Tries EVERY
     * .split('|') occurrence; payload starts at the last }(' before
     * the radix/count marker.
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

    private fun isAdult(text: String): Boolean =
        text.contains("+18") || text.contains("للكبار فقط") ||
            text.contains("18+", ignoreCase = true)

    private fun typeOf(rawTitle: String): TvType = when {
        rawTitle.contains("كرتون") || rawTitle.contains("انمي") ||
            rawTitle.contains("أنمي") -> TvType.Anime
        rawTitle.contains("مسلسل") || rawTitle.contains("الحلقة") -> TvType.TvSeries
        else -> TvType.Movie
    }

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

    /** Series title: drop season/episode suffixes, keep the show name. */
    private fun cleanSeriesTitle(raw: String): String {
        var title = raw
            .replace(Regex("\\s+الحلقة\\s+\\d+.*$"), "")
            .replace(
                Regex(
                    "\\s+الموسم\\s+(الاول|الأول|الثاني عشر|الثاني|الثالث|الرابع|" +
                        "الخامس|السادس|السابع|الثامن|التاسع|العاشر|" +
                        "الحادي عشر|\\d+)\\s*$"
                ), ""
            )
        title = cleanTitle(title)
        return title.ifEmpty { cleanTitle(raw) }
    }

    companion object {
        private val VID_REGEX = Regex("""vid=([A-Za-z0-9]+)""")
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val ISO_DURATION_REGEX = Regex("""PT(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
        private val STREAM_HOSTS = listOf(
            "smoothpre", "vidhide", "callistanise", "uqload", "dood",
            "my3cloud", "mixdrop", "mxdrop", "mixloads", "dsvplay",
            "cybervynx", "1vid", "voe", "streamtape", "filemoon",
            "lulustream", "earnvids", "fastvid", "streamwish", "hlswish"
        )
    }
}

package com.topcinema

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * TopCinema (توب سينما), substitute for HalaCima (halacima.media
 * returns Cloudflare 530, halacima.watch does not answer, the other
 * halacima.* domains are parked/for sale). Verified live 2026-12-15:
 * topcinema.cam/.ink 301 -> https://topcineema.cc/ (WordPress,
 * theme movies2023).
 * - Cards: div.Small--Box > a[href][title], poster img[data-src]
 *   (src is a cover.jpg placeholder), h3.title. Home slider cards
 *   are div.Block--Item > a. Season boxes on detail pages are
 *   div.Small--Box.Season and are not recommendations.
 * - Sections (all verified 200 with cards): /category/<arabic-slug>/
 *   for افلام اجنبي-8 / افلام انمي-2 / افلام اسيوي / مسلسلات اجنبي /
 *   مسلسلات اسيوية, /category/anime-series/, plus latest-episodes
 *   variants ?key=episodes. Pagination: /page/<n>/ before the query.
 * - Search: /search/?query=<q>&type=all (form action /search/,
 *   input name=query; Arabic query verified).
 * - Detail: h1.post-title a, poster .MainSingle .left .image img
 *   (or og:image), plot .story p, genres a[href*=/genre/], category
 *   a[href*=/category/]. Episodes: section.allepcont a[href] with
 *   .epnum = episode number and title carrying the season. Other
 *   seasons: div.Small--Box.Season > a[href=/series/...] with
 *   .epnum = season number; each season page carries its own
 *   allepcont list (verified).
 * - Playback: detail + watch/ -> li.server--item[data-id][data-server]
 *   (VideoTube, OkStream, UpDown, Doodstream, Byse, Firestream,
 *   Streamtape) and .player--iframe iframe = first server. Other
 *   servers: POST wp-content/themes/movies2023/Ajaxat/Single/
 *   Server.php {id, i} -> iframe HTML (all 7 verified via curl).
 *   Verified to stream: OkStream embed -> Dean Edwards packed JS ->
 *   master.m3u8, single 1280x692 variant (playlist 200 via curl,
 *   buckets to 720p). Streamtape embed carries the real get_video
 *   URL in the robotlink innerHTML assignment (substring chain).
 *   VideoTube/UpDown/Doodstream embeds are Cloudflare 403 to curl,
 *   Byse is a JS SPA and Firestream hides its signed URL behind an
 *   obfuscated API call (its file is 1080p anyway): those rely on
 *   the built-in extractors / may work on-device.
 * - Downloads: detail + download/ -> a.downloadsLink with span =
 *   host name and p = quality label(s); only stream hosts are
 *   probed, converted from /d/<code> to embed form, deduped against
 *   the watch servers by file code.
 */
class TopCinemaProvider : MainAPI() {
    override var mainUrl = "https://topcineema.cc"
    override var name = "topcinema_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "جديد الموقع",
        "$mainUrl/category/%D8%A7%D9%81%D9%84%D8%A7%D9%85-%D8%A7%D8%AC%D9%86%D8%A8%D9%8A-8/" to "أفلام أجنبي",
        "$mainUrl/category/%D8%A7%D9%81%D9%84%D8%A7%D9%85-%D8%A7%D9%86%D9%85%D9%8A-2/" to "أفلام أنمي",
        "$mainUrl/category/%D8%A7%D9%81%D9%84%D8%A7%D9%85-%D8%A7%D8%B3%D9%8A%D9%88%D9%8A/" to "أفلام آسيوي",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A7%D8%AC%D9%86%D8%A8%D9%8A/" to "مسلسلات أجنبي",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A7%D8%AC%D9%86%D8%A8%D9%8A/?key=episodes" to "أحدث حلقات المسلسلات",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A7%D8%B3%D9%8A%D9%88%D9%8A%D8%A9/" to "مسلسلات آسيوية",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A7%D8%B3%D9%8A%D9%88%D9%8A%D8%A9/?key=episodes" to "أحدث حلقات الآسيوي",
        "$mainUrl/category/anime-series/" to "مسلسلات أنمي",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A7%D9%86%D9%85%D9%8A/?key=episodes" to "أحدث حلقات الأنمي"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else {
            val base = request.data.substringBefore('?').trimEnd('/')
            val query = request.data.substringAfter('?', "")
            base + "/page/$page/" + if (query.isNotEmpty()) "?$query" else ""
        }
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val cards = document.parseCards()
        return newHomePageResponse(request.name, cards, hasNext = cards.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search/?query=" +
            URLEncoder.encode(query, "UTF-8") + "&type=all"
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        return document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val cards: List<Element> =
            select("div.Small--Box > a[href], div.Block--Item > a[href]")
        for (link in cards) {
            // Season boxes on detail pages are not recommendations.
            if (link.parent()?.hasClass("Season") == true) continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!href.startsWith(mainUrl)) continue
            val path = href.removePrefix(mainUrl)
            if (path.startsWith("/category/") || path.startsWith("/genre/") ||
                path.startsWith("/actor/") || path.startsWith("/Quality/") ||
                path.endsWith("/watch/") || path.endsWith("/download/")
            ) continue
            if (!seen.add(href)) continue
            val rawTitle = link.attr("title").trim()
                .ifBlank { link.selectFirst("h3.title, h3")?.text()?.trim().orEmpty() }
            if (rawTitle.isEmpty() || isAdult(rawTitle)) continue
            val img: Element? = link.selectFirst("img")
            var poster: String? = img?.attr("data-src")?.ifBlank { null }
                ?: img?.attr("src")?.ifBlank { null }
            if (poster?.contains("cover.jpg") == true) poster = null
            poster = poster?.let { fixUrlNull(it) }
            val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            results += newMovieSearchResponse(cleanTitle(rawTitle), href, typeOf(rawTitle, path)) {
                this.posterUrl = poster
                this.year = year
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val rawTitle: String = document.selectFirst("h1.post-title")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore("- توب سينما")?.trim().orEmpty()
        val poster: String? = fixUrlNull(
            document.selectFirst(".MainSingle .left .image img")?.attr("src")
                ?.ifBlank { null }
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        )
        val plot: String? = document.selectFirst(".story p")?.text()?.trim()
            ?.ifBlank { null }
        val tags: List<String> = document.select("a[href*=/genre/]")
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
        val category: String = document
            .selectFirst(".RightTaxContent a[href*=/category/]")?.text()?.trim().orEmpty()
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        val recommendations = document.parseCards()
            .filter { it.url != url }.take(20)

        // Episodes of the current season are inline in allepcont;
        // other seasons are /series/ pages linked from season boxes.
        val episodeMap = linkedMapOf<String, Episode>()
        collectEpisodes(document, poster, episodeMap)
        val seasonBoxes: List<Element> =
            document.select("div.Small--Box.Season > a[href]")
        var fetchedSeasons = 0
        for (box in seasonBoxes) {
            if (fetchedSeasons >= 10) break
            val seasonUrl: String = fixUrlNull(box.attr("href")) ?: continue
            if (seasonUrl == url) continue
            fetchedSeasons++
            runCatching {
                val seasonDoc: Document =
                    app.get(seasonUrl, referer = enc(url)).document
                collectEpisodes(seasonDoc, poster, episodeMap)
            }
        }

        val isSeries = episodeMap.isNotEmpty() || url.contains("/series/") ||
            rawTitle.contains("مسلسل") || EPISODE_REGEX.containsMatchIn(rawTitle)

        return if (isSeries) {
            val episodes = if (episodeMap.isNotEmpty()) {
                episodeMap.values.sortedWith(
                    compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE })
                )
            } else {
                listOf(
                    newEpisode(url) {
                        this.name = cleanTitle(rawTitle)
                        this.season = seasonNumberOf(rawTitle)
                        this.episode = EPISODE_REGEX.find(rawTitle)
                            ?.groupValues?.get(1)?.toIntOrNull()
                        this.posterUrl = poster
                    }
                )
            }
            val type = if (rawTitle.contains("انمي") || rawTitle.contains("أنمي") ||
                category.contains("انمي")
            ) TvType.Anime else TvType.TvSeries
            newTvSeriesLoadResponse(cleanSeriesTitle(rawTitle), url, type, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(cleanTitle(rawTitle), url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
        }
    }

    private fun collectEpisodes(
        document: Document,
        poster: String?,
        into: MutableMap<String, Episode>
    ) {
        val anchors: List<Element> = document.select("section.allepcont a[href]")
        for (anchor in anchors) {
            val href: String = fixUrlNull(anchor.attr("href")) ?: continue
            if (!href.startsWith(mainUrl) ||
                href.endsWith("/watch/") || href.endsWith("/download/")
            ) continue
            val title = anchor.attr("title").trim()
                .ifBlank { anchor.selectFirst(".ep-info h2")?.text()?.trim().orEmpty() }
            val epNum = anchor.selectFirst(".epnum")?.text()
                ?.let { Regex("""(\d+)""").find(it)?.groupValues?.get(1)?.toIntOrNull() }
                ?: EPISODE_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            val season = seasonNumberOf(title) ?: 1
            val key = "$season|$epNum"
            if (into.containsKey(key)) continue
            val epPoster: String? = fixUrlNull(
                anchor.selectFirst("img")?.attr("data-src")?.ifBlank { null }
            ) ?: poster
            into[key] = newEpisode(href) {
                this.name = "الحلقة $epNum"
                this.season = season
                this.episode = epNum
                this.posterUrl = epPoster
            }
        }
    }

    private fun seasonNumberOf(text: String): Int? {
        Regex("""الموسم\s*(\d+)""").find(text)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { return it }
        val ordinals = listOf(
            "الاول" to 1, "الأول" to 1, "الثاني" to 2, "الثالث" to 3,
            "الرابع" to 4, "الخامس" to 5, "السادس" to 6, "السابع" to 7,
            "الثامن" to 8, "التاسع" to 9, "العاشر" to 10,
            "الحادي عشر" to 11, "الثاني عشر" to 12
        )
        // Longest first so "الثاني عشر" wins over "الثاني".
        return ordinals.sortedByDescending { it.first.length }
            .firstOrNull { text.contains("الموسم ${it.first}") }?.second
    }

    private val debugLog = mutableListOf<String>()

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        debugLog.clear()
        val base = data.substringBefore('?').trimEnd('/')
            .removeSuffix("/watch").removeSuffix("/download")
        val watchUrl = "$base/watch/"
        val downloadUrl = "$base/download/"
        val candidates = mutableListOf<Pair<String, String>>()
        runCatching {
            val watch: Document = app.get(watchUrl, referer = enc(base)).document
            val servers: List<Element> =
                watch.select("li.server--item[data-id][data-server]")
            val inlineIframe: String? =
                watch.selectFirst(".player--iframe iframe[src]")?.attr("src")
                    ?.ifBlank { null }
            for (server in servers.take(8)) {
                val label = server.selectFirst("span")?.text()?.trim()
                    .orEmpty().ifBlank { "Server" }
                val index = server.attr("data-server")
                val embed: String? = if (index == "0" && inlineIframe != null) {
                    fixUrlNull(inlineIframe)
                } else {
                    val html = runCatching {
                        app.post(
                            "$mainUrl/wp-content/themes/movies2023/Ajaxat/Single/Server.php",
                            referer = enc(watchUrl),
                            headers = mapOf("X-Requested-With" to "XMLHttpRequest"),
                            data = mapOf(
                                "id" to server.attr("data-id"),
                                "i" to index
                            )
                        ).text
                    }.getOrNull()
                    html?.let {
                        IFRAME_REGEX.find(it)?.groupValues?.get(1)
                    }?.let { fixUrlNull(it) }
                }
                if (embed != null && embed.startsWith("http") &&
                    candidates.none { it.second == embed }
                ) {
                    candidates += label to embed
                }
            }
            if (candidates.isEmpty() && inlineIframe != null) {
                fixUrlNull(inlineIframe)?.let { src ->
                    if (src.startsWith("http")) {
                        candidates += shortHost(src) to src
                    }
                }
            }
        }.onFailure { debugLog += "watchFetch=${it.javaClass.simpleName}" }
        debugLog += "servers=${candidates.size}"

        // Download page: only stream hosts, converted to embed form
        // and deduped against watch servers by file code. The label
        // states the quality ("1080p", or a range for VideoTube).
        val downloads = mutableListOf<Triple<String, String, Int>>()
        runCatching {
            val page: Document = app.get(downloadUrl, referer = enc(base)).document
            val anchors: List<Element> = page.select("a.downloadsLink[href]")
            for (anchor in anchors) {
                val href: String = fixUrlNull(anchor.attr("href")) ?: continue
                if (!href.startsWith("http")) continue
                val lower = href.lowercase()
                if (STREAM_HOSTS.none { lower.contains(it) }) continue
                val embed = downloadToEmbed(href) ?: continue
                val code = fileCodeOf(embed)
                if (code != null &&
                    candidates.any { fileCodeOf(it.second) == code }
                ) continue
                if (downloads.any { it.second == embed }) continue
                val label = anchor.selectFirst("span")?.text()?.trim()
                    .orEmpty().ifBlank { shortHost(embed) }
                val qualityText = anchor.selectFirst("p")?.text()?.trim().orEmpty()
                downloads += Triple(
                    "$label (تحميل)", embed, downloadQuality(qualityText)
                )
            }
        }.onFailure { debugLog += "downloadFetch=${it.javaClass.simpleName}" }
        debugLog += "downloads=${downloads.size}"

        // Buffer every link: playback is 360/480/720 only (bucketed in
        // emitStream, ordered 360,480,720 at the end). Fallback links
        // (>720 / Auto / unknown, labeled fallback) survive only when
        // no bucketed link exists, so filtering never yields zero.
        val collected = mutableListOf<ExtractorLink>()
        val collect: (ExtractorLink) -> Unit = { collected += it }
        val seen = linkedSetOf<String>()
        // OkStream is the verified chain; try scrapable hosts before
        // Cloudflare-gated / SPA ones.
        val ordered = candidates.sortedBy { hostPriority(it.second) }.take(8)
        for ((label, embed) in ordered) {
            resolveCandidate(
                label, embed, watchUrl, 0, subtitleCallback, collect, seen
            )
        }

        // Downloads: probe known <=720 first (lowest first, cap 8).
        // Unknown/>720 downloads are fallback-only, probed only if
        // nothing bucketed was found yet.
        val sortedDownloads = downloads.sortedBy { (_, _, quality) ->
            if (quality > 0) quality else Int.MAX_VALUE
        }
        var downloadProbes = 0
        for ((label, href, quality) in sortedDownloads
            .filter { it.third in 1..720 }.take(8)) {
            downloadProbes++
            resolveCandidate(
                label, href, downloadUrl, quality,
                subtitleCallback, collect, seen
            )
        }
        // Quality rule 2026-12-26: delete no quality; probe the
        // >720/unknown downloads too, ordered after 360/480/720.
        run {
            for ((label, href, quality) in sortedDownloads
                .filter { it.third !in 1..720 }) {
                downloadProbes++
                resolveCandidate(
                    label, href, downloadUrl, quality,
                    subtitleCallback, collect, seen
                )
            }
        }
        debugLog += "downloadProbes=$downloadProbes links=${collected.size}"

        val selected = selectLinks(collected)
        selected.forEach(callback)
        if (selected.isEmpty()) {
            callback(
                newExtractorLink(
                    name,
                    "DEBUG: " + debugLog.joinToString(" ").take(400),
                    watchUrl, ExtractorLinkType.VIDEO
                ) { this.referer = enc("$mainUrl/") }
            )
        }
        return true
    }

    private fun hostPriority(url: String): Int {
        val host = shortHost(url)
        return when {
            host.contains("okstream") -> 0
            host.contains("streamtape") -> 1
            host.contains("vidtube") || host.contains("updown") ||
                host.contains("dood") || host.contains("playmogo") ||
                host.contains("d0o0d") -> 2
            host.contains("byse") || host.contains("firestream") -> 3
            else -> 4
        }
    }

    /** File code of an embed/download URL, for dedupe. Falls back to
     *  the last path segment (updown downloads are /<code>, okstream
     *  downloads are /d//<code>.html). */
    private fun fileCodeOf(url: String): String? {
        FILE_CODE_REGEX.find(url)?.groupValues?.get(1)?.let { return it }
        val segment = url.substringBefore('?').trimEnd('/')
            .substringAfterLast('/').removeSuffix(".html")
        return segment.ifBlank { null }
    }

    /** /d/<code>.html and /<code> download URLs -> embed form. */
    private fun downloadToEmbed(href: String): String? {
        val lower = href.lowercase()
        if (lower.contains("/embed") || lower.contains("/e/")) return href
        val code = fileCodeOf(href) ?: return null
        val hostStart = href.indexOf("://") + 3
        val hostEnd = href.indexOf('/', hostStart)
        val schemeHost = if (hostEnd > 0) href.substring(0, hostEnd) else href
        return when {
            lower.contains("okstream") || lower.contains("vidtube") ||
                lower.contains("updown") ->
                "$schemeHost/embed-$code.html"
            lower.contains("streamtape") -> "$schemeHost/e/$code"
            else -> href
        }
    }

    /** Quality stated on a download link. A range like
     *  "1080p - 720p - 480p - 240p" is unknown (0): the embed
     *  itself decides. */
    private fun downloadQuality(text: String): Int {
        val matches = Regex("""(\d{3,4})\s*p""", RegexOption.IGNORE_CASE)
            .findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }
            .toList()
        return if (matches.size == 1) matches[0] else 0
    }

    /** Scrape the embed ourselves first; only then built-in extractors. */
    private suspend fun resolveCandidate(
        label: String,
        candidate: String,
        referer: String,
        qualityHint: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        val lower = candidate.lowercase()
        if (lower.contains(".m3u8") || lower.contains(".mp4")) {
            return emitStream(
                label, candidate, referer, callback, seen,
                qualityHint = qualityHint
            )
        }
        val scraped = scrapeEmbed(label, candidate, referer, qualityHint, callback, seen)
        if (scraped > 0) return scraped
        val extracted = mutableListOf<ExtractorLink>()
        runCatching {
            loadExtractor(candidate, enc(referer), subtitleCallback) {
                extracted += it
            }
        }
        val emitted = expandLinks(
            label, extracted, referer, qualityHint, callback, seen
        )
        if (extracted.isNotEmpty() || emitted > 0) {
            debugLog += "$label extractor=${extracted.size} emitted=$emitted"
        }
        return emitted
    }

    private suspend fun scrapeEmbed(
        label: String,
        embed: String,
        referer: String,
        qualityHint: Int,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        val html = runCatching { app.get(embed, referer = enc(referer)).text }
            .getOrNull() ?: return 0
        var emitted = scrapeHtml(label, html, embed, qualityHint, callback, seen)
        if (emitted == 0 && embed.lowercase().contains("streamtape")) {
            // The real get_video URL is built by the robotlink
            // innerHTML assignment: prefix + ('x....').substring(n)...
            val match = STREAMTAPE_REGEX.find(html)
            if (match != null) {
                var tail = match.groupValues[2]
                for (sub in SUBSTRING_REGEX.findAll(match.groupValues[3])) {
                    val n = sub.groupValues[1].toIntOrNull() ?: 0
                    if (n in 0..tail.length) tail = tail.substring(n)
                }
                var videoUrl = match.groupValues[1] + tail
                if (videoUrl.startsWith("//")) videoUrl = "https:$videoUrl"
                if (videoUrl.contains("get_video")) {
                    emitted += emitStream(
                        label, videoUrl, embed, callback, seen,
                        qualityHint = qualityHint
                    )
                }
            }
        }
        if (emitted == 0) {
            val nested = IFRAME_REGEX.findAll(html)
                .map { it.groupValues[1] }
                .filter { it.startsWith("http") && !it.contains("topcineema.cc") }
                .distinct().toList()
            for (n in nested) {
                emitted += scrapeEmbed(
                    shortHost(n), n, embed, qualityHint, callback, seen
                )
            }
        }
        if (emitted > 0) debugLog += "$label streams=$emitted"
        return emitted
    }

    private suspend fun scrapeHtml(
        label: String,
        html: String,
        referer: String,
        qualityHint: Int,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        var emitted = 0
        val texts = mutableListOf(html)
        texts += unpackAll(html)
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val url = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')')
                if (url in seen) continue
                emitted += emitStream(
                    label, url, referer, callback, seen,
                    qualityHint = qualityHint
                )
            }
        }
        return emitted
    }

    /** Playback buckets: <=420 -> 360, 421-600 -> 480, 601-760 -> 720.
     *  Anything taller (or unknown) has no bucket and is fallback-only. */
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

    /** Server part of a link name, for one-per-bucket-per-server dedupe. */
    private fun baseName(link: ExtractorLink): String =
        link.name.removeSuffix(" (fallback)")
            .removeSuffix(" Auto")
            .replace(Regex(""" \d{3,4}p$"""), "")

    /**
     * Final link selection, applied once over the whole title. If any
     * bucketed (360/480/720) link exists, emit only those: one per
     * bucket per server, ordered 360,480,720, dropping Auto masters,
     * >720 and unknown links. Otherwise emit a single labeled
     * fallback (Auto ranked just above 720, then lowest known
     * height, unknown last) so filtering alone never yields zero.
     */
    private fun selectLinks(collected: List<ExtractorLink>): List<ExtractorLink> {
        // Quality rule 2026-12-26: delete no quality. 360, then 480,
        // then 720 first; higher qualities after them ascending;
        // Auto/unknown last. One per quality per server.
        val seenBuckets = mutableSetOf<String>()
        return collected
            .filter { seenBuckets.add("${baseName(it)}|${effectiveQuality(it)}|${it.name.contains("Auto")}") }
            .sortedWith(
                compareBy<ExtractorLink> {
                    val q = effectiveQuality(it)
                    when {
                        isBucketed(it) -> q
                        q > 720 -> q
                        else -> 10000
                    }
                }.thenBy { it.name }
            )
    }

    private fun shortHost(url: String): String =
        url.substringAfter("://").substringBefore("/").substringBefore(":")
            .removePrefix("www.").substringBefore(".")
            .ifBlank { name }

    /**
     * Emit one stream under the 360/480/720-only rule.
     * HLS master with variants: NO Auto link; one link per bucket
     * (360/480/720, variant closest to the bucket height), dropping
     * >760 variants. If every variant is >760, emit only the lowest
     * variant as a labeled fallback. No variants (single rendition,
     * mp4, or playlist fetch failed): bucket the known quality hint,
     * otherwise emit a labeled Auto/unknown fallback.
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
            var emitted = 0
            for (bucket in byBucket.keys.sorted()) {
                val variantUrl = byBucket.getValue(bucket).second
                if (!seen.add(variantUrl)) continue
                emit("$label ${bucket}p", variantUrl, ExtractorLinkType.M3U8, bucket)
                emitted++
            }
            // Keep higher qualities too, ordered after 360/480/720
            // by selectLinks.
            for ((height, variantUrl) in variants.filter { it.first > 760 }
                .distinctBy { it.first }.sortedBy { it.first }) {
                if (!seen.add(variantUrl)) continue
                emit(
                    "$label ${height}p (fallback)", variantUrl,
                    ExtractorLinkType.M3U8, height
                )
                emitted++
            }
            return emitted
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

    /**
     * Expand links collected from loadExtractor: HLS masters go
     * through emitStream (bucketed variants, headers preserved).
     * Other links are bucketed by their known quality; >720/unknown
     * extractor links become fallback-only.
     */
    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        qualityHint: Int,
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
                    link.headers,
                    if (link.quality > 0) link.quality else qualityHint,
                    link.extractorData, link.audioTracks
                )
            } else if (seen.add(link.url)) {
                val knownQuality = if (link.quality > 0) link.quality else qualityHint
                val bucket = bucketOf(knownQuality)
                callback(
                    when {
                        bucket != null -> relabel(link, "$label ${bucket}p", bucket)
                        knownQuality > 0 -> relabel(
                            link, "$label ${knownQuality}p (fallback)", knownQuality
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
     * .split('|') occurrence; the payload starts at the last }('
     * before the radix/count marker.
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

    private fun typeOf(rawTitle: String, path: String): TvType = when {
        rawTitle.contains("انمي") || rawTitle.contains("أنمي") -> TvType.Anime
        rawTitle.contains("مسلسل") || rawTitle.contains("الحلقة") ||
            path.startsWith("/series/") -> TvType.TvSeries
        else -> TvType.Movie
    }

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("^(مشاهدة\\s+)?(فيلم|مسلسل|انمي|أنمي|برنامج)\\s+"), "")
        .replace(Regex("\\s+(اون لاين|أون لاين)\\s*$"), "")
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
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val FILE_CODE_REGEX =
            Regex("""(?:embed-|/e/|/d/)([A-Za-z0-9]+)""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
        private val STREAMTAPE_REGEX = Regex(
            """getElementById\('robotlink'\)\.innerHTML\s*=\s*'([^']+)'\s*\+\s*\('([^']+)'\)((?:\.substring\(\d+\))+)"""
        )
        private val SUBSTRING_REGEX = Regex("""\.substring\((\d+)\)""")
        private val STREAM_HOSTS = listOf(
            "vidtube", "okstream", "updown", "streamtape", "dood",
            "playmogo", "d0o0d", "byse", "firestream", "uqload",
            "lulustream"
        )
    }
}

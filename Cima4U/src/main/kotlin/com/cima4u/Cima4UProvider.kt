package com.cima4u

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Cima4U (سيما فور يو), verified live 2026-12-15 via cima4u.info
 * 301 -> https://c4u.top/ (WordPress). Most cima4u.* variants are
 * dead/parked/suspended/Cloudflare-gated; cima4u.info is the live one.
 * - Cards: li.MovieBlock > a[href]; title = .BoxTitle own text
 *   (.BoxTitleInfo holds views + category); poster = img[data-image]
 *   or .Half1 background-image (search/related cards).
 * - Sections: /category/<arabic-slug>/, /الأكثر-مشاهدة/,
 *   /الأعلى-تقييما/; pagination /page/<n>/ appended to the section.
 * - Search: /?s=<query> (form.Searchform input name=s).
 * - Detail: .SingleContent h1, .SinglePoster img, .Story p plot,
 *   .InformationList a[href*=/type/] genres. Episodes:
 *   .EpisodesList a[href] > em = episode number; other seasons via
 *   POST /wp-admin/admin-ajax.php {action=get_season_episodes,
 *   season_id, current_post} from a.season-tab[data-season]
 *   (verified: Fringe S1 returned success + episode anchors).
 * - Playback: detail + ?wat=1 -> a.sever_link[data-embed] servers
 *   (hglink, dood.li/playmogo, minochinos, uqload, vidtube,
 *   okstream, updown, streamtape, lulustream, byse...).
 *   Verified to stream: uqload embed -> POST https://uqload.vc/dl
 *   {op=embed, file_code, auto=1, referer} -> Dean Edwards packed
 *   JS -> master.m3u8 (480p variant, playlist 200 via curl).
 *   dood/playmogo + vidtube are Cloudflare 403 to curl, okstream/
 *   lulustream answer "embed restricted for this domain", some
 *   minochinos/uqload files are expired: those rely on the built-in
 *   extractors / may be dead per title.
 */
class Cima4UProvider : MainAPI() {
    override var mainUrl = "https://c4u.top"
    override var name = "cima4u_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "جديد الموقع",
        "$mainUrl/category/%D8%A7%D9%81%D9%84%D8%A7%D9%85-%D8%A7%D8%AC%D9%86%D8%A8%D9%8A/" to "أفلام أجنبي",
        "$mainUrl/category/%D8%A3%D9%81%D9%84%D8%A7%D9%85-%D9%85%D8%B5%D8%B1%D9%8A/" to "أفلام مصري",
        "$mainUrl/category/%D8%A7%D9%81%D9%84%D8%A7%D9%85-%D8%A7%D8%B3%D9%8A%D9%88%D9%8A/" to "أفلام آسيوي",
        "$mainUrl/category/%D8%A7%D9%81%D9%84%D8%A7%D9%85-%D8%A7%D9%86%D9%85%D9%8A/" to "أفلام أنمي",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A7%D8%AC%D9%86%D8%A8%D9%8A/" to "مسلسلات أجنبي",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84-%D8%B9%D8%B1%D8%A8%D9%8A/" to "مسلسلات عربي",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A7%D8%B3%D9%8A%D9%88%D9%8A%D8%A9/" to "مسلسلات آسيوية",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A7%D9%86%D9%85%D9%8A/" to "مسلسلات أنمي",
        "$mainUrl/%D8%A7%D9%84%D8%A3%D9%83%D8%AB%D8%B1-%D9%85%D8%B4%D8%A7%D9%87%D8%AF%D8%A9/" to "الأكثر مشاهدة",
        "$mainUrl/%D8%A7%D9%84%D8%A3%D8%B9%D9%84%D9%89-%D8%AA%D9%82%D9%8A%D9%8A%D9%85%D8%A7/" to "الأعلى تقييماً"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data.trimEnd('/') + "/page/$page/"
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val cards = document.parseCards()
        return newHomePageResponse(request.name, cards, hasNext = cards.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=" + URLEncoder.encode(query, "UTF-8")
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        return document.parseCards()
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val cards: List<Element> = select("li.MovieBlock > a[href]")
        for (link in cards) {
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!href.startsWith(mainUrl)) continue
            val path = href.removePrefix(mainUrl)
            if (path.startsWith("/category/") || path.startsWith("/type/") ||
                path.startsWith("/quality/") || path.startsWith("/year/") ||
                path.contains("?wat=")
            ) continue
            if (!seen.add(href)) continue
            val titleEl: Element? = link.selectFirst(".BoxTitle")
            val rawTitle = (titleEl?.ownText()?.trim().orEmpty())
                .ifBlank { link.attr("title").trim() }
            if (rawTitle.isEmpty() || isAdult(rawTitle)) continue
            val category: String = link.selectFirst(".BoxTitleInfo .Category")
                ?.text()?.trim().orEmpty()
            if (isAdult(category)) continue
            val img: Element? = link.selectFirst("img")
            var poster: String? = img?.attr("data-image")?.ifBlank { null }
                ?: img?.attr("data-src")?.ifBlank { null }
                ?: img?.attr("src")?.ifBlank { null }
            if (poster == null) {
                val style: String = link.selectFirst(".Half1")?.attr("style").orEmpty()
                poster = Regex("""url\(([^)]+)\)""").find(style)
                    ?.groupValues?.get(1)?.trim('"', '\'')
            }
            poster = poster?.let { fixUrlNull(it) }
            val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            val type = typeOf(rawTitle, category)
            results += newMovieSearchResponse(cleanTitle(rawTitle), href, type) {
                this.posterUrl = poster
                this.year = year
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val rawTitle: String = document.selectFirst(".SingleContent h1")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")
                ?.substringBefore("|")?.trim().orEmpty()
        val poster: String? = fixUrlNull(
            document.selectFirst(".SinglePoster img")?.attr("src")?.ifBlank { null }
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")
        )
        val plot: String? = document.selectFirst(".Story p")?.text()?.trim()
            ?.ifBlank { null }
        val tags: List<String> = document.select(".InformationList a[href*=/type/]")
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
        val category: String = document
            .selectFirst(".InformationList a[href*=/category/]")?.text()?.trim().orEmpty()
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            ?: document.selectFirst(".InformationList a[href*=/year/]")
                ?.text()?.trim()?.toIntOrNull()
        val recommendations = document.parseCards()
            .filter { it.url != url }.take(20)

        // Episodes of the current season are inline; other seasons
        // come from the season-tab AJAX endpoint.
        val episodeMap = linkedMapOf<String, Episode>()
        val tabs: List<Element> = document.select("a.season-tab[data-season]")
        val activeTab: Element? = tabs.firstOrNull {
            it.parent()?.hasClass("active") == true
        }
        val currentSeason = seasonNumberOf(activeTab?.text().orEmpty())
        collectEpisodes(document, currentSeason, poster, episodeMap)
        for (tab in tabs) {
            if (tab == activeTab) continue
            val seasonId: String = tab.attr("data-season")
            val currentPost: String = tab.attr("data-current")
            if (seasonId.isBlank() || currentPost.isBlank()) continue
            val season = seasonNumberOf(tab.text())
            runCatching {
                val response = app.post(
                    "$mainUrl/wp-admin/admin-ajax.php",
                    referer = enc(url),
                    headers = mapOf("X-Requested-With" to "XMLHttpRequest"),
                    data = mapOf(
                        "action" to "get_season_episodes",
                        "season_id" to seasonId,
                        "current_post" to currentPost
                    )
                ).text
                val html = decodeJsonHtml(response)
                if (html.isNotBlank()) {
                    collectEpisodes(Jsoup.parse(html, mainUrl), season, poster, episodeMap)
                }
            }
        }

        val isSeries = episodeMap.isNotEmpty() ||
            rawTitle.contains("مسلسل") || rawTitle.contains("انمي") ||
            rawTitle.contains("أنمي") || EPISODE_REGEX.containsMatchIn(rawTitle)

        return if (isSeries) {
            val episodes = if (episodeMap.isNotEmpty()) {
                episodeMap.values.sortedWith(
                    compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE })
                )
            } else {
                listOf(
                    newEpisode(url) {
                        this.name = cleanTitle(rawTitle)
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
        season: Int?,
        poster: String?,
        into: MutableMap<String, Episode>
    ) {
        val anchors: List<Element> = document.select(".EpisodesList a[href], a[href] > em")
            .mapNotNull { el: Element ->
                if (el.tagName() == "em") el.parent() else el
            }.distinct()
        for (anchor in anchors) {
            val href: String = fixUrlNull(anchor.attr("href")) ?: continue
            if (!href.startsWith(mainUrl) || href.contains("?wat=")) continue
            val epNum = anchor.selectFirst("em")?.text()?.trim()?.toIntOrNull()
                ?: EPISODE_REGEX.find(anchor.text())?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            // The site lists some episodes twice (duplicate posts);
            // keep the first post per season+episode.
            val key = "${season ?: 1}|$epNum"
            if (into.containsKey(key)) continue
            into[key] = newEpisode(href) {
                this.name = "الحلقة $epNum"
                this.season = season
                this.episode = epNum
                this.posterUrl = poster
            }
        }
    }

    /** admin-ajax returns {"success":true,"data":"<html>"}; pull the
     *  HTML out without a JSON dependency. */
    private fun decodeJsonHtml(json: String): String {
        val start = json.indexOf("\"data\"")
        if (start < 0) return ""
        val quote = json.indexOf('"', json.indexOf(':', start))
        if (quote < 0) return ""
        val sb = StringBuilder()
        var i = quote + 1
        while (i < json.length) {
            val c = json[i]
            when {
                c == '"' -> return sb.toString()
                c == '\\' && i + 1 < json.length -> {
                    when (val n = json[i + 1]) {
                        'n' -> { sb.append('\n'); i += 2 }
                        't' -> { sb.append('\t'); i += 2 }
                        'r' -> { sb.append('\r'); i += 2 }
                        'u' -> {
                            val hex = json.substring(
                                i + 2, minOf(i + 6, json.length)
                            )
                            hex.toIntOrNull(16)?.let { sb.append(it.toChar()) }
                            i += 6
                        }
                        else -> { sb.append(n); i += 2 }
                    }
                }
                else -> { sb.append(c); i++ }
            }
        }
        return sb.toString()
    }

    private fun seasonNumberOf(text: String): Int? {
        Regex("""الموسم\s*(\d+)""").find(text)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { return it }
        val ordinals = listOf(
            "الاول" to 1, "الأول" to 1, "الثاني" to 2, "الثالث" to 3,
            "الرابع" to 4, "الخامس" to 5, "السادس" to 6, "السابع" to 7,
            "الثامن" to 8, "التاسع" to 9, "العاشر" to 10
        )
        return ordinals.firstOrNull { text.contains(it.first) }?.second
    }

    private val debugLog = mutableListOf<String>()

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        debugLog.clear()
        val watchUrl = when {
            data.contains("wat=") -> data
            data.contains("?") -> "$data&wat=1"
            else -> data.trimEnd('/') + "/?wat=1"
        }
        val candidates = mutableListOf<Pair<String, String>>()
        val downloads = mutableListOf<Pair<String, Int>>()
        runCatching {
            val watch: Document = app.get(watchUrl, referer = enc(data)).document
            val servers: List<Element> = watch.select("a.sever_link[data-embed]")
            for (server in servers) {
                val embed: String = fixUrlNull(server.attr("data-embed")) ?: continue
                if (!embed.startsWith("http")) continue
                val label = server.text().trim().ifBlank { shortHost(embed) }
                if (candidates.none { it.second == embed }) {
                    candidates += label to embed
                }
            }
            val iframe: Element? = watch.selectFirst("iframe#contentHolder[src]")
            val iframeSrc: String? = iframe?.attr("src")?.ifBlank { null }
            if (iframeSrc != null) {
                fixUrlNull(iframeSrc)?.let { src ->
                    if (src.startsWith("http") &&
                        candidates.none { it.second == src }
                    ) candidates += shortHost(src) to src
                }
            }
            // Download servers are mostly file hosts (nitroflare,
            // rapidgator...) plus an ad link; only probe ones that
            // look like streams or known embed hosts.
            val downloadAnchors: List<Element> =
                watch.select(".DownloadServers a[href]")
            for (anchor in downloadAnchors) {
                val href: String = fixUrlNull(anchor.attr("href")) ?: continue
                if (!href.startsWith("http")) continue
                val lower = href.lowercase()
                val streamLike = lower.contains(".m3u8") || lower.contains(".mp4") ||
                    STREAM_HOSTS.any { lower.contains(it) }
                if (!streamLike) continue
                if (downloads.any { it.first == href }) continue
                downloads += href to downloadQuality(anchor.text(), href)
            }
        }.onFailure { debugLog += "watchFetch=${it.javaClass.simpleName}" }
        debugLog += "servers=${candidates.size} downloads=${downloads.size}"

        // Buffer every link: playback is 360/480/720 only (bucketed in
        // emitStream, ordered 360,480,720 at the end). Fallback links
        // (>720 / Auto / unknown, labeled fallback) survive only when
        // no bucketed link exists, so filtering never yields zero.
        val collected = mutableListOf<ExtractorLink>()
        val collect: (ExtractorLink) -> Unit = { collected += it }
        val seen = linkedSetOf<String>()
        // uqload is the verified chain; try it and other scrapable
        // hosts before Cloudflare-gated ones, cap the server count.
        val ordered = candidates.sortedBy { hostPriority(it.second) }.take(8)
        for ((label, embed) in ordered) {
            resolveCandidate(
                label, embed, watchUrl, 0, subtitleCallback, collect, seen
            )
        }

        // Downloads: probe known <=720 first (lowest first, cap 8).
        // Unknown/>720 downloads are fallback-only, probed only if
        // nothing bucketed was found yet.
        val sortedDownloads = downloads.sortedBy { (_, quality) ->
            if (quality > 0) quality else Int.MAX_VALUE
        }
        var downloadProbes = 0
        for ((href, quality) in sortedDownloads.filter { it.second in 1..720 }
            .take(8)) {
            downloadProbes++
            resolveCandidate(
                "${shortHost(href)} (تحميل)", href, watchUrl, quality,
                subtitleCallback, collect, seen
            )
        }
        if (collected.none { isBucketed(it) }) {
            for ((href, quality) in sortedDownloads
                .filter { it.second !in 1..720 }
                .take(8 - downloadProbes)) {
                downloadProbes++
                resolveCandidate(
                    "${shortHost(href)} (تحميل)", href, watchUrl, quality,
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
            host.contains("uqload") -> 0
            host.contains("streamtape") -> 1
            host.contains("dood") || host.contains("playmogo") -> 2
            host.contains("vidtube") || host.contains("okstream") ||
                host.contains("lulu") || host.contains("updown") -> 3
            host.contains("hglink") || host.contains("minochinos") -> 5
            else -> 4
        }
    }

    /** Quality stated on a download link: "720p" in text/href, or a
     *  bare standard height in the link text. 0 = unknown. */
    private fun downloadQuality(text: String, href: String): Int {
        Regex("""(\d{3,4})\s*p""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        Regex("""(\d{3,4})p""", RegexOption.IGNORE_CASE)
            .find(href)?.groupValues?.get(1)?.toIntOrNull()?.let { return it }
        return Regex("""\b(360|480|720|1080|2160)\b""")
            .find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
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
        // uqload: the embed page is just a play-button form; POSTing
        // it to /dl returns the packed player page (verified chain).
        if (lower.contains("uqload")) {
            val code = UQLOAD_CODE_REGEX.find(candidate)?.groupValues?.get(1)
            if (code != null) {
                val html = runCatching {
                    app.post(
                        "https://uqload.vc/dl",
                        referer = enc(candidate),
                        data = mapOf(
                            "op" to "embed",
                            "file_code" to code,
                            "auto" to "1",
                            "referer" to enc(referer)
                        )
                    ).text
                }.getOrNull()
                if (html != null) {
                    val emitted = scrapeHtml(
                        label, html, candidate, qualityHint, callback, seen
                    )
                    if (emitted > 0) {
                        debugLog += "$label uqloadPost streams=$emitted"
                        return emitted
                    }
                }
            }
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
        if (emitted == 0) {
            val nested = IFRAME_REGEX.findAll(html)
                .map { it.groupValues[1] }
                .filter { it.startsWith("http") && !it.contains("c4u.top") }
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
     * .split('|') occurrence: uqload pages contain an earlier
     * unrelated split('|') before the real packed block, and the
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

    private fun isAdult(text: String): Boolean =
        text.contains("+18") || text.contains("للكبار فقط") ||
            text.contains("18+", ignoreCase = true)

    private fun typeOf(rawTitle: String, category: String): TvType = when {
        rawTitle.contains("انمي") || rawTitle.contains("أنمي") ||
            category.contains("انمي") -> TvType.Anime
        rawTitle.contains("مسلسل") || rawTitle.contains("الحلقة") ||
            category.contains("مسلسلات") -> TvType.TvSeries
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
                    "\\s+الموسم\\s+(الاول|الأول|الثاني|الثالث|الرابع|الخامس|" +
                        "السادس|السابع|الثامن|التاسع|العاشر|\\d+)\\s*$"
                ), ""
            )
        title = cleanTitle(title)
        return title.ifEmpty { cleanTitle(raw) }
    }

    companion object {
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val UQLOAD_CODE_REGEX =
            Regex("""(?:embed-|/e/)([A-Za-z0-9]+)""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
        private val STREAM_HOSTS = listOf(
            "uqload", "streamtape", "dood", "playmogo", "vidtube",
            "okstream", "lulustream", "updown", "hglink", "minochinos"
        )
    }
}

package com.lodynet

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URLEncoder

/**
 * LodyNet (lodynet.top) — inspected 2026-12-14 via raw HTML/curl (mobile
 * UA, no login). WordPress + custom Lodynet2020 theme; Indian / Turkish /
 * Korean / Pakistani / Chinese series (subbed + dubbed) and movies.
 *
 * - Home "/" embeds `const ListNewlyFree = [...]` JSON (Slug/Title/Cover/
 *   Number/Encrypted) with the latest FREE episodes; ListNewly mixes in
 *   paid "Plus" items (Encrypted=true). /page/N/ has the same JSON.
 * - Sections are WP categories, 20 cards/page, pagination
 *   /category/<slug>/page/N/. Every section slug below was curl-verified
 *   (200 + 20 cards). Notes: the nav aliases korean-series-b/ and
 *   dubbed-turkish-series-g/ ignore /page/N/ (same page 1), so the
 *   canonical category slugs مشاهدة-مسلسلات-كورية /
 *   مشاهدة-مسلسلات-تركية-مدبلجة are used instead. افلام-اجنبية and
 *   انيمي categories hold ~1 card, so they are not sections.
 * - Cards: div.ItemNewly > a[title][href], poster div.NewlyCover
 *   data-src (style background-image fallback), title div.NewlyTitle,
 *   episode badge div.NewlyEpNumber. Series cards link to
 *   /category/<series-slug>, movie/episode cards to the post slug.
 *   Category cards do NOT mark paid series.
 * - Search: GET /wp-content/themes/Lodynet2020/Api/RequestSearch.php
 *   ?value=<q> returns [query, [{Title,Url,Category,Cover,score}]]
 *   (Url is a slug, sometimes category/<slug>; Cover may be on
 *   lodynet.watch). Verified with Arabic and English queries.
 * - Series category page lists episode cards (20/page, newest first,
 *   /page/N/). An episode post page lists ALL episodes ascending as
 *   a.ItemEpisodeMobile[href] (id Ep<N>, title "الحلقة N"), so load()
 *   of a category delegates to its newest episode post for the full
 *   episode list. Movie posts have no episode list.
 * - Detail: h1 title, og:image poster, #ContentDetailsMobile plot.
 * - Playback (free posts, EncryptionStatus=false): inline
 *   `PostData = { ServersWatch: [{Name,Embed,Id,Encrypted}], ... }`
 *   where Embed is base64 of the embed URL; the site JS atob()s it and
 *   appends window.PageData.TokenVidlo for server Id 116413 (ViD LO)
 *   and TokenPlus1 for Id 73. Paid "Plus" posts have
 *   EncryptionStatus=true and only Encrypted servers with empty Embed
 *   (Lody Plus 1 / VIP) — those are skipped, never bypassed, and end
 *   in the DEBUG link. Verified free chain (Sacred Jewel ep4, 16
 *   servers): Listeamed/vidmoly embed -> master.m3u8 (single 900p
 *   variant); ok.ru embed -> HLS master with 144/240/360/480/720/1080
 *   variants; Ninjastm/mixdrop packed JS -> protocol-relative mp4
 *   (MDCore.wurl); Vinovo/Megamax/Larhu/VidHide/Strmtap/playtube/
 *   watchvideo/Doodws embeds are JS/API players with no stream in raw
 *   HTML (extractor fallback); ViD LO embed returned 404 via curl even
 *   with its token; VidHide (morencius) said embed restricted for
 *   lodynet.top via curl.
 * - Download servers: POST Api/RequestServersDownload.php (form
 *   Encryption/PostID/UserID/UserPlan/PostTitle/PostPath) returns
 *   {Serv:[{Name,Url,Id}]} including "Quality - 360/480" file-host
 *   entries; only <=720 labeled entries are probed (extractor only).
 */
class LodyNetProvider : MainAPI() {
    override var mainUrl = "https://lodynet.top"
    override var name = "lodynet_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "جديد الموقع (مجاني)",
        "$mainUrl/category/%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d9%87%d9%86%d8%af%d9%8a%d9%87/" to "مسلسلات هندية",
        "$mainUrl/category/1dubbed-indian-series/" to "مسلسلات هندية مدبلجة",
        "$mainUrl/category/%d9%85%d8%b4%d8%a7%d9%87%d8%af%d8%a9-%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d9%83%d9%88%d8%b1%d9%8a%d8%a9/" to "مسلسلات كورية",
        "$mainUrl/category/%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%aa%d8%b1%d9%83%d9%8a/" to "مسلسلات تركية",
        "$mainUrl/category/%d9%85%d8%b4%d8%a7%d9%87%d8%af%d8%a9-%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%aa%d8%b1%d9%83%d9%8a%d8%a9-%d9%85%d8%af%d8%a8%d9%84%d8%ac%d8%a9/" to "مسلسلات تركية مدبلجة",
        "$mainUrl/category/%d8%a7%d9%84%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%a8%d8%a7%d9%83%d8%b3%d8%aa%d8%a7%d9%86%d9%8a%d8%a9/" to "مسلسلات باكستانية",
        "$mainUrl/category/%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%b5%d9%8a%d9%86%d9%8a%d8%a9-%d9%85%d8%aa%d8%b1%d8%ac%d9%85%d8%a9/" to "مسلسلات صينية",
        "$mainUrl/category/%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%a7%d8%ac%d9%86%d8%a8%d9%8a%d8%a9/" to "مسلسلات أجنبية",
        "$mainUrl/category/%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d9%87%d9%86%d8%af%d9%8a%d8%a9/" to "أفلام هندية",
        "$mainUrl/category/%d8%a3%d9%81%d9%84%d8%a7%d9%85-%d9%87%d9%86%d8%af%d9%8a%d8%a9-%d9%85%d8%af%d8%a8%d9%84%d8%ac%d8%a9/" to "أفلام هندية مدبلجة",
        "$mainUrl/category/%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d8%a7%d8%b3%d9%8a%d9%88%d9%8a%d8%a9-a/" to "أفلام آسيوية"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base: String = request.data
        val url: String = when {
            page <= 1 -> base
            base == "$mainUrl/" -> "$mainUrl/page/$page/"
            else -> base.trimEnd('/') + "/page/$page/"
        }
        val response = app.get(url, referer = "$mainUrl/")
        val items: List<SearchResponse> = if (base == "$mainUrl/") {
            parseNewlyFree(response.text).ifEmpty {
                response.document.parseCards().take(30)
            }
        } else {
            response.document.parseCards()
        }
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    /** Latest-free JSON embedded in the home page script. */
    private fun parseNewlyFree(html: String): List<SearchResponse> {
        val start: Int = html.indexOf("const ListNewlyFree")
        if (start < 0) return emptyList()
        val end: Int = html.indexOf("];", start)
        if (end < 0) return emptyList()
        val block: String = html.substring(start, end)
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (m in NEWLY_ITEM_REGEX.findAll(block)) {
            val slug: String = m.groupValues[1]
            val title: String = unescapeJson(m.groupValues[2]).trim()
            val cover: String = unescapeJson(m.groupValues[3]).trim()
            val encrypted: Boolean = m.groupValues[4] == "true"
            if (encrypted || title.isEmpty() || !seen.add(slug)) continue
            val href: String = "$mainUrl/$slug"
            results += makeSearchResponse(title, href, fixUrlNull(cover))
        }
        return results
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url: String = "$mainUrl/wp-content/themes/Lodynet2020/Api/" +
            "RequestSearch.php?value=" + URLEncoder.encode(query, "UTF-8")
        val text: String = app.get(url, referer = "$mainUrl/").text
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (m in SEARCH_ITEM_REGEX.findAll(text)) {
            val title: String = unescapeJson(m.groupValues[1]).trim()
            val slug: String = unescapeJson(m.groupValues[2]).trim().trim('/')
            val cover: String = unescapeJson(m.groupValues[3]).trim()
            if (title.isEmpty() || slug.isEmpty() || !seen.add(slug)) continue
            results += makeSearchResponse(title, "$mainUrl/$slug", fixUrlNull(cover))
        }
        return results
    }

    private fun makeSearchResponse(
        rawTitle: String,
        href: String,
        poster: String?
    ): SearchResponse {
        val title: String = cleanTitle(rawTitle)
        val year: Int? = YEAR_REGEX.findAll(rawTitle).lastOrNull()?.value?.toIntOrNull()
        val isSeries: Boolean = href.contains("/category/") ||
            rawTitle.contains("مسلسل") || rawTitle.contains("حلقة")
        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        val cards: Elements = select("div.ItemNewly")
        for (card: Element in cards) {
            val link: Element = card.selectFirst("a[href]") ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!href.contains("lodynet.top") || href.contains("/page/")) continue
            if (!seen.add(href)) continue
            val titleEl: Element? = card.selectFirst("div.NewlyTitle")
            val rawTitle: String = titleEl?.text()?.trim().orEmpty()
                .ifBlank { link.attr("title").trim() }
            if (rawTitle.isEmpty()) continue
            val coverEl: Element? = card.selectFirst("div.NewlyCover")
            var posterRaw: String = coverEl?.attr("data-src")?.trim().orEmpty()
            if (posterRaw.isEmpty()) {
                val style: String = coverEl?.attr("style").orEmpty()
                posterRaw = BG_URL_REGEX.find(style)?.groupValues?.get(1)?.trim()
                    .orEmpty()
            }
            results += makeSearchResponse(rawTitle, href, fixUrlNull(posterRaw))
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        return if (url.contains("/category/")) loadCategory(url) else loadPost(url, null)
    }

    private suspend fun loadCategory(url: String): LoadResponse {
        val document: Document = app.get(url, referer = "$mainUrl/").document
        val rawTitle: String = document.title()
            .substringBefore(" - لودي نت").trim()
        val title: String = cleanTitle(rawTitle)
        val plot: String? = document.selectFirst("meta[property=og:description]")
            ?.attr("content")?.trim()?.ifBlank { null }
        val cards: List<SearchResponse> = document.parseCards()
            .filter { !it.url.contains("/category/") }
        val poster: String? = cards.firstOrNull()?.posterUrl
        val newestEpisode: String? = cards.firstOrNull()?.url
        if (newestEpisode != null) {
            // The episode post lists every episode; prefer that over
            // paging through 20-episode category pages.
            val fromPost: LoadResponse? = runCatching {
                loadPost(newestEpisode, title)
            }.getOrNull()
            if (fromPost is TvSeriesLoadResponse && fromPost.episodes.size > 1) {
                return fromPost
            }
            if (fromPost != null && cards.size <= 1) return fromPost
        }
        // Fallback: episode cards from the first category pages
        // (newest first), capped so huge soaps stay one quick load.
        val episodeCards = cards.toMutableList()
        var pageNum = 2
        while (episodeCards.size < 100 && pageNum <= 5) {
            val pageUrl: String = url.trimEnd('/') + "/page/$pageNum/"
            val pageCards: List<SearchResponse> = runCatching {
                app.get(pageUrl, referer = enc(url)).document.parseCards()
                    .filter { !it.url.contains("/category/") }
            }.getOrDefault(emptyList())
            if (pageCards.isEmpty()) break
            val known: Set<String> = episodeCards.map { it.url }.toSet()
            episodeCards += pageCards.filter { it.url !in known }
            pageNum++
        }
        val season: Int = seasonOf(rawTitle)
        val episodes = episodeCards.map { card: SearchResponse ->
            val epNum: Int? = episodeNumberOf(card.name)
            newEpisode(card.url) {
                this.name = epNum?.let { "الحلقة $it" } ?: card.name
                this.season = season
                this.episode = epNum
                this.posterUrl = card.posterUrl ?: poster
            }
        }.sortedBy { it.episode ?: Int.MAX_VALUE }
        return newTvSeriesLoadResponse(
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
            this.year = YEAR_REGEX.findAll(rawTitle).lastOrNull()?.value?.toIntOrNull()
        }
    }

    private suspend fun loadPost(url: String, seriesTitleOverride: String?): LoadResponse {
        val document: Document = app.get(url, referer = "$mainUrl/").document
        val h1: String = document.selectFirst("h1")?.text()?.trim().orEmpty()
            .ifBlank { document.title().substringBefore(" - لودي نت").trim() }
        val poster: String? = document.selectFirst("meta[property=og:image]")
            ?.attr("content")?.trim()?.let { fixUrlNull(it) }
        val plot: String? = document.selectFirst("#ContentDetailsMobile")
            ?.text()?.replace("✖", " ")?.replace(Regex("\\s+"), " ")?.trim()
            ?.ifBlank { null }
            ?: document.selectFirst("meta[property=og:description]")
                ?.attr("content")?.trim()?.ifBlank { null }
        val year: Int? = YEAR_REGEX.findAll(h1).lastOrNull()?.value?.toIntOrNull()
        val recommendations: List<SearchResponse> = document.parseCards()
            .filter { it.url.trimEnd('/') != url.trimEnd('/') }
            .take(20)
        val episodeLinks: Elements = document.select("a.ItemEpisodeMobile[href]")
        if (episodeLinks.isEmpty()) {
            return newMovieLoadResponse(cleanTitle(h1), url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        }
        val season: Int = seasonOf(h1)
        val episodes = episodeLinks.mapNotNull { link: Element ->
            val href: String = fixUrlNull(link.attr("href")) ?: return@mapNotNull null
            val epNum: Int? = link.id().removePrefix("Ep").toIntOrNull()
                ?: episodeNumberOf(link.attr("title"))
                ?: episodeNumberOf(link.text())
            newEpisode(href) {
                this.name = epNum?.let { "الحلقة $it" }
                    ?: link.text().trim().ifBlank { "حلقة" }
                this.season = season
                this.episode = epNum
                this.posterUrl = poster
            }
        }.distinctBy { it.data }
            .sortedBy { it.episode ?: Int.MAX_VALUE }
        val seriesTitle: String = seriesTitleOverride ?: cleanTitle(
            h1.replace(Regex("\\s+(الحلقة|حلقة)\\s+\\d+\\s*$"), "")
        )
        return newTvSeriesLoadResponse(seriesTitle, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.recommendations = recommendations
        }
    }

    private fun episodeNumberOf(text: String): Int? =
        Regex("""(?:الحلقة|حلقة)\s*(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()

    private fun seasonOf(title: String): Int {
        Regex("""الموسم\s+(\d+)""").find(title)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { return it }
        val ordinals = listOf(
            "الأول" to 1, "الاول" to 1, "الثاني" to 2, "الثالث" to 3,
            "الرابع" to 4, "الخامس" to 5, "السادس" to 6, "السابع" to 7,
            "الثامن" to 8, "التاسع" to 9, "العاشر" to 10
        )
        for ((word, num) in ordinals) {
            if (title.contains("الموسم $word") || title.contains("الجزء $word")) {
                return num
            }
        }
        return 1
    }

    /** 360/480/720-only rule: bucket an actual height, drop >760. */
    private fun bucketOf(height: Int): Int? = when {
        height <= 0 -> null
        height <= 420 -> 360
        height <= 600 -> 480
        height <= 760 -> 720
        else -> null
    }

    /**
     * Collects links instead of emitting immediately. Bucketed links are
     * flushed ordered 360/480/720, one per bucket per server. Unknown,
     * >760 and Auto-master candidates are buffered as fallbacks and
     * flushed ONLY when no bucketed link exists for the whole title, so
     * the quality filter never turns a working title into zero links.
     */
    private class LinkSink {
        val bucketed = mutableListOf<Pair<Int, ExtractorLink>>()
        val fallbacks = mutableListOf<ExtractorLink>()
        private val bucketKeys = mutableSetOf<Pair<String, Int>>()
        val hasBucketed: Boolean get() = bucketed.isNotEmpty()

        fun addBucketed(server: String, bucket: Int, link: ExtractorLink): Boolean {
            if (!bucketKeys.add(server to bucket)) return false
            bucketed += bucket to link
            return true
        }

        fun addFallback(link: ExtractorLink) {
            fallbacks += link
        }

        fun flush(callback: (ExtractorLink) -> Unit): Int {
            val out = if (bucketed.isNotEmpty()) {
                bucketed.sortedBy { it.first }.map { it.second }
            } else {
                // Single lowest-quality fallback only (rule exception).
                fallbacks.distinctBy { it.url }
                    .sortedBy { if (it.quality > 0) it.quality else Int.MAX_VALUE }
                    .take(1)
            }
            out.forEach(callback)
            return out.size
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val report = StringBuilder("DEBUG")
        val html: String = try {
            val response = app.get(data, referer = "$mainUrl/")
            report.append(" pageCode=").append(response.code)
            response.text
        } catch (e: Exception) {
            report.append(" pageExc=").append(e.javaClass.simpleName)
                .append(":").append(e.message?.take(80))
            emitDebug(report.toString(), data, callback)
            return true
        }
        val encryptedPost: Boolean =
            html.contains("EncryptionStatus = true")
        val tokenVidlo: String = TOKEN_VIDLO_REGEX.find(html)
            ?.groupValues?.get(1).orEmpty()
        val tokenPlus1: String = TOKEN_PLUS1_REGEX.find(html)
            ?.groupValues?.get(1).orEmpty()
        val postId: String = PAGE_ID_REGEX.find(html)?.groupValues?.get(1)
            ?: SEO_ID_REGEX.find(html)?.groupValues?.get(1).orEmpty()
        val postPath: String = PAGE_PATH_REGEX.find(html)?.groupValues?.get(1)
            ?: data.trimEnd('/').substringAfterLast('/')

        val candidates = mutableListOf<Pair<String, String>>() // label to embed url
        var skippedEncrypted = 0
        for (m in SERVER_REGEX.findAll(html)) {
            val serverName: String = unescapeJson(m.groupValues[1]).trim()
            val embedB64: String = m.groupValues[2]
            val serverId: Int = m.groupValues[3].toIntOrNull() ?: 0
            val encrypted: Boolean = m.groupValues[4] == "true"
            if (encrypted || embedB64.isBlank()) {
                skippedEncrypted++
                continue
            }
            val decoded: String = runCatching {
                String(
                    android.util.Base64.decode(embedB64, android.util.Base64.DEFAULT),
                    Charsets.UTF_8
                )
            }.getOrNull()?.replace("&amp;", "&")?.trim().orEmpty()
            if (!decoded.startsWith("http")) continue
            val embedUrl: String = when (serverId) {
                116413 -> decoded + tokenVidlo
                73 -> decoded + tokenPlus1
                else -> decoded
            }
            candidates += serverName.ifBlank { hostOf(embedUrl) } to embedUrl
        }
        report.append(" encryptedPost=").append(encryptedPost)
            .append(" servers=").append(candidates.size)
            .append(" skippedEncrypted=").append(skippedEncrypted)
            .append(" hosts=")
            .append(candidates.joinToString(",") { hostOf(it.second) })

        val sink = LinkSink()
        val seenStreams = linkedSetOf<String>()
        val stats = Stats()
        for ((label, embedUrl) in candidates) {
            var emitted = scrapeEmbed(
                label, embedUrl, data, sink, seenStreams, report,
                depth = 0, stats = stats
            )
            if (emitted == 0) {
                val collected = mutableListOf<ExtractorLink>()
                runCatching {
                    loadExtractor(embedUrl, enc(data), subtitleCallback) {
                        collected += it
                    }
                }
                emitted = expandLinks(
                    label, collected, data, sink, seenStreams, stats = stats
                )
                if (emitted > 0) {
                    report.append(" ").append(hostOf(embedUrl)).append(":extractor")
                }
            }
            if (emitted == 0) {
                report.append(" ").append(label).append(":none")
            }
        }

        // Download-page sources labeled <=720 only (e.g. "Quality - 480"),
        // probed via extractors, capped. HD/1080 entries are never probed.
        if (!encryptedPost && postId.isNotEmpty()) {
            try {
                val dlText: String = app.post(
                    "$mainUrl/wp-content/themes/Lodynet2020/Api/RequestServersDownload.php",
                    referer = enc(data),
                    data = mapOf(
                        "Encryption" to "false",
                        "PostID" to postId,
                        "UserID" to "false",
                        "UserPlan" to "false",
                        "PostTitle" to "",
                        "PostPath" to postPath
                    )
                ).text
                var dlAttempts = 0
                for (m in DOWNLOAD_REGEX.findAll(dlText)) {
                    if (dlAttempts >= 4) break
                    val dlName: String = unescapeJson(m.groupValues[1]).trim()
                    val dlUrl: String = unescapeJson(m.groupValues[2]).trim()
                    val quality: Int = Regex("""(360|480|720)""")
                        .find(dlName)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                    if (!dlUrl.startsWith("http")) continue
                    dlAttempts++
                    stats.downloadTried++
                    val collected = mutableListOf<ExtractorLink>()
                    runCatching {
                        loadExtractor(dlUrl, enc(data), subtitleCallback) {
                            collected += it
                        }
                    }
                    val emitted = expandLinks(
                        dlName, collected, data, sink, seenStreams,
                        qualityHint = quality, download = true, stats = stats
                    )
                    if (emitted > 0) stats.downloadFound++
                }
                report.append(" dlAttempts=").append(dlAttempts)
            } catch (e: Exception) {
                report.append(" dlExc=").append(e.javaClass.simpleName)
            }
        }
        report.append(" mastersSplit=").append(stats.masters)
            .append(" variants=").append(stats.variants)
            .append(" dlTried=").append(stats.downloadTried)
            .append(" dlFound=").append(stats.downloadFound)
        if (encryptedPost && candidates.isEmpty()) {
            report.append(" PAID-PLUS-ONLY")
        }

        if (sink.flush(callback) == 0) {
            emitDebug(report.toString(), data, callback)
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
        label: String,
        embed: String,
        referer: String,
        sink: LinkSink,
        seenStreams: MutableSet<String>,
        report: StringBuilder,
        depth: Int,
        stats: Stats,
        download: Boolean = false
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
        val texts = mutableListOf(normalizeEscapes(html))
        texts += unpackAll(html).map { normalizeEscapes(it) }
        var emitted = 0
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                var streamUrl = m.value
                    .trimEnd('\\', '"', '\'', ',', ')', '&')
                if (streamUrl.startsWith("//")) streamUrl = "https:$streamUrl"
                if (streamUrl in seenStreams) continue
                emitted += emitStream(
                    label, streamUrl, embed, sink, seenStreams,
                    qualityHint = qualityHintOf(streamUrl),
                    download = download, stats = stats
                )
            }
        }
        report.append("/").append(emitted).append("streams")
        if (emitted == 0 && depth < 1) {
            val nested = IFRAME_REGEX.findAll(html)
                .map { normalizeEscapes(it.groupValues[1]) }
                .filter { it.startsWith("http") && !it.contains("lodynet.top") }
                .distinct().toList()
            for (n in nested) {
                emitted += scrapeEmbed(
                    shortHost(n), n, embed,
                    sink, seenStreams, report, depth + 1,
                    stats, download
                )
            }
        }
        return emitted
    }

    /** Undo JSON/JS escaping so stream URLs match plainly. */
    private fun normalizeEscapes(text: String): String = text
        .replace("\\u002F", "/")
        .replace("\\u002f", "/")
        .replace("\\/", "/")
        .replace("&quot;", "\"")
        .replace("&amp;", "&")

    private fun qualityHintOf(url: String): Int =
        Regex("""(2160|1440|1080|720|480|360|240)p?\b""")
            .find(url.substringAfterLast('/'))
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private class Stats {
        var masters = 0
        var variants = 0
        var downloadTried = 0
        var downloadFound = 0
    }

    private fun shortHost(url: String): String =
        hostOf(url).removePrefix("www.").substringBefore(".")

    /**
     * Expand links collected from loadExtractor under the same rule:
     * HLS goes through [emitStream]; direct links are bucketed by their
     * known quality (or [qualityHint]); >760 and unknown-quality links
     * are buffered as fallbacks only.
     */
    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        sink: LinkSink,
        seen: MutableSet<String>,
        qualityHint: Int = 0,
        download: Boolean = false,
        stats: Stats? = null
    ): Int {
        var handled = 0
        val suffix = if (download) " (تحميل)" else ""
        for (link in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                handled += emitStream(
                    label, link.url, link.referer.ifBlank { fallbackReferer },
                    sink, seen, link.headers,
                    if (link.quality > 0) link.quality else qualityHint,
                    link.extractorData, link.audioTracks, download, stats
                )
            } else if (seen.add(link.url)) {
                val known = if (link.quality > 0) link.quality else qualityHint
                val bucket = bucketOf(known)
                val safeHeaders = link.headers.mapValues { (k, v) ->
                    if (k.equals("Referer", ignoreCase = true)) enc(v) else v
                }
                suspend fun makeLink(linkName: String, quality: Int): ExtractorLink =
                    newExtractorLink(name, linkName, link.url, ExtractorLinkType.VIDEO) {
                        this.referer = enc(link.referer.ifBlank { fallbackReferer })
                        if (quality > 0) this.quality = quality
                        if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                        this.extractorData = link.extractorData
                        if (link.audioTracks.isNotEmpty()) {
                            this.audioTracks = link.audioTracks
                        }
                    }
                when {
                    bucket != null -> sink.addBucketed(
                        label + suffix, bucket,
                        makeLink("$label ${bucket}p$suffix", bucket)
                    )
                    known > 760 -> sink.addFallback(
                        makeLink("$label ${known}p$suffix (fallback)", known)
                    )
                    else -> sink.addFallback(
                        makeLink("$label Auto$suffix (fallback)", 0)
                    )
                }
                handled++
            }
        }
        return handled
    }

    /**
     * Buffer a stream under the 360/480/720-only rule. HLS masters with
     * parseable variants emit NO Auto link: one link per bucket
     * (<=420->360, 421-600->480, 601-760->720, closest height wins,
     * lighter wins ties), >760 variants dropped. A master with no
     * parseable variants is bucketed by [qualityHint] when known, else
     * buffered as "Auto (fallback)"; a master whose variants are all
     * >760 buffers its lowest variant as "(fallback)". Fallbacks flush
     * only if the title ends up with no bucketed link (see [LinkSink]).
     */
    private suspend fun emitStream(
        label: String,
        streamUrl: String,
        referer: String,
        sink: LinkSink,
        seen: MutableSet<String>,
        headers: Map<String, String> = emptyMap(),
        qualityHint: Int = 0,
        extractorData: String? = null,
        audioTracks: List<AudioFile> = emptyList(),
        download: Boolean = false,
        stats: Stats? = null
    ): Int {
        if (!seen.add(streamUrl)) return 0
        val safeHeaders = headers.mapValues { (k, v) ->
            if (k.equals("Referer", ignoreCase = true)) enc(v) else v
        }
        val isM3u8 = streamUrl.lowercase().contains(".m3u8")
        val suffix = if (download) " (تحميل)" else ""
        val serverKey = label + suffix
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
            val bucket = bucketOf(qualityHint)
            when {
                bucket != null -> sink.addBucketed(
                    serverKey, bucket,
                    makeLink(
                        "$label ${bucket}p$suffix", streamUrl,
                        ExtractorLinkType.VIDEO, bucket
                    )
                )
                qualityHint > 760 -> sink.addFallback(
                    makeLink(
                        "$label ${qualityHint}p$suffix (fallback)", streamUrl,
                        ExtractorLinkType.VIDEO, qualityHint
                    )
                )
                else -> sink.addFallback(
                    makeLink(
                        "$label Auto$suffix (fallback)", streamUrl,
                        ExtractorLinkType.VIDEO, 0
                    )
                )
            }
            return 1
        }
        val playlist = runCatching {
            app.get(streamUrl, referer = enc(referer), headers = safeHeaders).text
        }.getOrNull()
        val variants = mutableListOf<Pair<Int, String>>()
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
        val distinctVariants = variants.distinctBy { it.second }
        if (playlist?.contains("#EXT-X-STREAM-INF") == true) {
            stats?.let { it.masters++ }
        }
        distinctVariants.forEach { seen.add(it.second) }
        if (distinctVariants.isEmpty()) {
            val bucket = bucketOf(qualityHint)
            when {
                bucket != null -> sink.addBucketed(
                    serverKey, bucket,
                    makeLink(
                        "$label ${bucket}p$suffix", streamUrl,
                        ExtractorLinkType.M3U8, bucket
                    )
                )
                qualityHint > 760 -> sink.addFallback(
                    makeLink(
                        "$label ${qualityHint}p$suffix (fallback)", streamUrl,
                        ExtractorLinkType.M3U8, qualityHint
                    )
                )
                else -> sink.addFallback(
                    makeLink(
                        "$label Auto$suffix (fallback)", streamUrl,
                        ExtractorLinkType.M3U8, 0
                    )
                )
            }
            return 1
        }
        val byBucket = distinctVariants
            .mapNotNull { (height, url) ->
                bucketOf(height)?.let { it to (height to url) }
            }
            .groupBy({ it.first }, { it.second })
        if (byBucket.isEmpty()) {
            val lowest = distinctVariants.minByOrNull { it.first }!!
            sink.addFallback(
                makeLink(
                    "$label ${lowest.first}p$suffix (fallback)", lowest.second,
                    ExtractorLinkType.M3U8, lowest.first
                )
            )
            return 1
        }
        for (bucket in byBucket.keys.sorted()) {
            val variantUrl = byBucket.getValue(bucket).minWithOrNull(
                compareBy<Pair<Int, String>>(
                    { if (it.first >= bucket) it.first - bucket else bucket - it.first },
                    { it.first }
                )
            )!!.second
            stats?.let { it.variants++ }
            sink.addBucketed(
                serverKey, bucket,
                makeLink(
                    "$label ${bucket}p$suffix", variantUrl,
                    ExtractorLinkType.M3U8, bucket
                )
            )
        }
        return 1
    }

    /**
     * Dean Edwards packed JS unpacking by index parsing. Tries EVERY
     * .split('|') occurrence; the payload starts at the last }(' before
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

    private fun hostOf(url: String): String =
        url.substringAfter("://", "").substringBefore("/").substringBefore("?")

    /** Minimal JSON string unescape (\uXXXX, \/, \", \\). */
    private fun unescapeJson(text: String): String {
        if (!text.contains('\\')) return text
        val sb = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) {
                when (val n = text[i + 1]) {
                    'u' -> {
                        val hex = text.substring(i + 2, minOf(i + 6, text.length))
                        val code = hex.toIntOrNull(16)
                        if (code != null && hex.length == 4) {
                            sb.append(code.toChar())
                            i += 6
                        } else {
                            sb.append(n)
                            i += 2
                        }
                    }
                    'n' -> { sb.append('\n'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    else -> { sb.append(n); i += 2 }
                }
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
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
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val BG_URL_REGEX = Regex("""background-image:\s*url\(['"]?([^'")]+)['"]?\)""")
        // ListNewlyFree item: Slug, Title, Cover, ..., Encrypted.
        private val NEWLY_ITEM_REGEX = Regex(
            """"Slug":"([^"]+)","Title":"((?:[^"\\]|\\.)*)","Ribbon":"(?:[^"\\]|\\.)*","Cover":"((?:[^"\\]|\\.)*)".*?"Encrypted":(true|false)"""
        )
        // Search API item: Title, Url, Category, Cover.
        private val SEARCH_ITEM_REGEX = Regex(
            """"Title":\s*"((?:[^"\\]|\\.)*)",\s*"Url":\s*"((?:[^"\\]|\\.)*)",\s*"Category":\s*"(?:[^"\\]|\\.)*",\s*"Cover":\s*"((?:[^"\\]|\\.)*)""""
        )
        // ServersWatch entry: Name, Embed (base64), Id, Encrypted.
        private val SERVER_REGEX = Regex(
            """\{"Name":"((?:[^"\\]|\\.)*)","Embed":"([^"]*)","Id":(\d+),"Encrypted":(true|false)\}"""
        )
        private val DOWNLOAD_REGEX = Regex(
            """"Name":"((?:[^"\\]|\\.)*)","Url":"((?:[^"\\]|\\.)*)","Id":\d+"""
        )
        private val TOKEN_VIDLO_REGEX = Regex(""""TokenVidlo":"([^"]*)"""")
        private val TOKEN_PLUS1_REGEX = Regex(""""TokenPlus1":"([^"]*)"""")
        private val PAGE_ID_REGEX = Regex("""window\.PageData = \{"ID":(\d+)""")
        private val SEO_ID_REGEX = Regex("""SeoData\.Id = (\d+)""")
        private val PAGE_PATH_REGEX = Regex(""""Path":"([^"]*)"""")
        private val STREAM_URL_REGEX =
            Regex("""(?:https?:)?//[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
    }
}

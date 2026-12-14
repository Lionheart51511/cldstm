package com.arablionz

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * ArabLionz (arablionz.cam) — verified from raw HTML 2026-12-14 (curl,
 * mobile UA, no login/gate, HTTP 200):
 * - Home is hero only. Catalogs (20/page): /all-content, /films,
 *   /seriestv, /episodestv paginate /page/N; /category/<Arabic slug>
 *   paginates ?page=N. All section slugs fetched, 20 cards each
 *   (افلام-تركي: 12). Search /search?q= (Avatar: 13 cards).
 * - Cards: article.tt-card > a.tt-card-link, .tt-thumb img (poster in
 *   src, sometimes .tt-thumb-empty), span.tt-badge.tt-genre, h3 title,
 *   .tt-card-foot span type (فيلم/مسلسل/الحلقة N). Series -> /series/<slug>;
 *   films and episodes -> /<slug>/. Series/anime categories mostly hold
 *   episode cards.
 * - Film/episode detail: h1, og:image, .myseed-single-story-content,
 *   .myseed-single-info-item, .myseed-detail-row genre ems, related
 *   cards, /watch/<slug>/servers, /download/<slug>.
 * - Series detail: section.tt-season (.tt-season-head h2 الموسم N) >
 *   a.tt-episode-card (img, small الحلقة N).
 * - Playback: button.tt-watch-server[data-src=embed URL] (Bad Day: 9
 *   doodstream; Avatar ep10: 21, many hosts). Some new titles have 0
 *   watch servers but download links, so download page is probed too.
 *   Verified to stream: vidmoly master.m3u8 720p 200; uqload/vidspeed/
 *   1vid packed JS -> master.m3u8 (uqload 360+720, 200); mp4plus mp4
 *   HEAD 200. doodstream 403 / voe 404 / playmogo 403 via curl.
 */
class ArabLionzProvider : MainAPI() {
    override var mainUrl = "https://arablionz.cam"
    override var name = "arablionz_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/all-content" to "جديد الموقع",
        "$mainUrl/films" to "أفلام",
        "$mainUrl/seriestv" to "مسلسلات",
        "$mainUrl/episodestv" to "أحدث الحلقات",
        "$mainUrl/category/افلام-اجنبي" to "أفلام أجنبي",
        "$mainUrl/category/افلام-عربي" to "أفلام عربي",
        "$mainUrl/category/افلام-هندي" to "أفلام هندي",
        "$mainUrl/category/افلام-انمي" to "أفلام أنمي",
        "$mainUrl/category/مسلسلات-عربية" to "مسلسلات عربية",
        "$mainUrl/category/مسلسلات-تركي" to "مسلسلات تركي",
        "$mainUrl/category/انمي" to "أنمي"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = when {
            page <= 1 -> request.data
            request.data.contains("/category/") -> "${request.data}?page=$page"
            else -> "${request.data}/page/$page"
        }
        val document: Document = app.get(enc(url), referer = "$mainUrl/").document
        val items = document.parseCards()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search?q=" + URLEncoder.encode(query, "UTF-8")
        val results = app.get(url, referer = "$mainUrl/").document.parseCards()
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
        for (card: Element in select("article.tt-card")) {
            val link: Element = card.selectFirst("a.tt-card-link[href]") ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!seen.add(href)) continue
            val titleEl: Element? = card.selectFirst(".tt-card-body h3")
                ?: card.selectFirst("h3")
            val img: Element? = card.selectFirst(".tt-thumb img")
                ?: card.selectFirst("img")
            val rawTitle = titleEl?.text()?.trim().orEmpty()
                .ifBlank { img?.attr("alt")?.trim().orEmpty() }
            if (rawTitle.isEmpty()) continue
            val posterRaw: String = img?.attr("data-src")?.trim().orEmpty()
                .ifBlank { img?.attr("src")?.trim().orEmpty() }
            val poster: String? = fixUrlNull(posterRaw.takeIf { it.isNotEmpty() })
            val badge: String = card.selectFirst("span.tt-badge.tt-genre")
                ?.text()?.trim().orEmpty()
            val year = YEAR_REGEX.findAll(rawTitle).lastOrNull()?.value?.toIntOrNull()
            val title = cleanTitle(rawTitle)
            val isAnime = badge.contains("انمي") || badge.contains("أنمي") ||
                rawTitle.trimStart().startsWith("انمي") ||
                rawTitle.trimStart().startsWith("أنمي")
            results += if (href.contains("/series/")) {
                newTvSeriesSearchResponse(
                    title, href, if (isAnime) TvType.Anime else TvType.TvSeries
                ) {
                    this.posterUrl = poster
                    this.year = year
                }
            } else {
                newMovieSearchResponse(
                    title, href, if (isAnime) TvType.Anime else TvType.Movie
                ) {
                    this.posterUrl = poster
                    this.year = year
                }
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document: Document = app.get(enc(url), referer = "$mainUrl/").document
        val rawTitle = document.selectFirst("h1")?.text()?.trim().orEmpty()
            .ifBlank {
                document.selectFirst("meta[property=og:title]")
                    ?.attr("content")?.substringBefore(" - ")?.trim().orEmpty()
            }
        val title = cleanTitle(rawTitle)
        val poster: String? = document.selectFirst("meta[property=og:image]")
            ?.attr("content")?.trim()?.let { fixUrlNull(it) }
        val yearFromTitle = YEAR_REGEX.findAll(rawTitle).lastOrNull()
            ?.value?.toIntOrNull()
        val episodeCards: List<Element> = document.select("a.tt-episode-card[href]")
        if (url.contains("/series/") || episodeCards.isNotEmpty()) {
            val episodes = mutableListOf<Episode>()
            val seenEp = mutableSetOf<String>()
            for (seasonEl: Element in document.select("section.tt-season")) {
                val seasonHead: String = seasonEl.selectFirst(".tt-season-head h2")
                    ?.text()?.trim().orEmpty()
                val season: Int = parseSeasonNumber(seasonHead) ?: 1
                for (card: Element in seasonEl.select("a.tt-episode-card[href]")) {
                    val href: String = fixUrlNull(card.attr("href")) ?: continue
                    if (!seenEp.add(href)) continue
                    val small: String = card.selectFirst("small")
                        ?.text()?.trim().orEmpty()
                    val strong: String = card.selectFirst("strong")
                        ?.text()?.trim().orEmpty()
                    val epNum: Int? = Regex("""(\d+)""").find(small)
                        ?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""الحلقة\s*(\d+)""").find(strong)
                            ?.groupValues?.get(1)?.toIntOrNull()
                        ?: Regex("""-n(\d+)/?$""").find(href)
                            ?.groupValues?.get(1)?.toIntOrNull()
                    val img: Element? = card.selectFirst("img")
                    val epPoster: String? = img?.attr("src")?.trim()
                        ?.takeIf { it.isNotEmpty() }?.let { fixUrlNull(it) }
                    episodes += newEpisode(href) {
                        this.name = if (epNum != null) "الحلقة $epNum"
                        else cleanTitle(strong).ifBlank { title }
                        this.season = season
                        this.episode = epNum
                        this.posterUrl = epPoster ?: poster
                    }
                }
            }
            if (episodes.isEmpty()) {
                for (card: Element in episodeCards) {
                    val href: String = fixUrlNull(card.attr("href")) ?: continue
                    if (!seenEp.add(href)) continue
                    val small: String = card.selectFirst("small")
                        ?.text()?.trim().orEmpty()
                    val epNum: Int? = Regex("""(\d+)""").find(small)
                        ?.groupValues?.get(1)?.toIntOrNull()
                    episodes += newEpisode(href) {
                        this.name = if (epNum != null) "الحلقة $epNum" else title
                        this.season = 1
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                }
            }
            episodes.sortWith(
                compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE })
            )
            val plot: String? = document
                .selectFirst("meta[property=og:description]")
                ?.attr("content")?.trim()
                ?.takeIf { it.isNotEmpty() && !it.contains("مشاهدة الحلقات اون لاين") }
            val isAnime = rawTitle.contains("انمي") || rawTitle.contains("أنمي")
            return newTvSeriesLoadResponse(
                title, url, if (isAnime) TvType.Anime else TvType.TvSeries,
                episodes.ifEmpty {
                    listOf(newEpisode(url) {
                        this.name = title
                        this.season = 1
                        this.episode = 1
                        this.posterUrl = poster
                    })
                }
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = yearFromTitle
            }
        }
        val plot: String? = document.selectFirst(".myseed-single-story-content")
            ?.text()?.trim()?.ifBlank { null }
            ?: document.selectFirst(".myseed-single-hero-story")
                ?.text()?.trim()?.ifBlank { null }
        val infoItems: Map<String, String> = document
            .select(".myseed-single-info-item").mapNotNull { item: Element ->
                val label: String = item.selectFirst("small")
                    ?.text()?.trim().orEmpty()
                val value: String = item.selectFirst("strong")
                    ?.text()?.trim().orEmpty()
                if (label.isEmpty() || value.isEmpty() || value == "—") null
                else label to value
            }.toMap()
        val detailRows: Map<String, List<String>> = document
            .select(".myseed-detail-row").mapNotNull { row: Element ->
                val label: String = row.selectFirst("label")
                    ?.text()?.trim()?.removeSuffix(":")?.trim().orEmpty()
                val values: List<String> = row.select("em")
                    .map { em: Element -> em.text().trim() }
                    .filter { it.isNotEmpty() && it != "—" }
                if (label.isEmpty() || values.isEmpty()) null else label to values
            }.toMap()
        val tags: List<String> = (
            (detailRows["تصنيف العرض"] ?: emptyList()) +
                listOfNotNull(infoItems["التصنيف"])
            ).filter { !it.contains("+18") }.distinct()
        val year: Int? = detailRows["سنة العرض"]?.firstOrNull()
            ?.let { YEAR_REGEX.find(it)?.value?.toIntOrNull() }
            ?: infoItems["السنة"]?.let { YEAR_REGEX.find(it)?.value?.toIntOrNull() }
            ?: yearFromTitle
        val duration: Int? = parseDuration(
            detailRows["مدة العرض"]?.firstOrNull() ?: infoItems["المدة"]
        )
        val recommendations = document.parseCards().filter { it.url != url }
        val isAnime = tags.any { it.contains("انمي") || it.contains("أنمي") } ||
            rawTitle.trimStart().startsWith("انمي") ||
            rawTitle.trimStart().startsWith("أنمي")
        return newMovieLoadResponse(
            title, url, if (isAnime) TvType.Anime else TvType.Movie, url
        ) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            this.duration = duration
            this.recommendations = recommendations
        }
    }

    private fun parseSeasonNumber(head: String): Int? {
        Regex("""(\d+)""").find(head)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { return it }
        val ordinals = listOf(
            "الأول" to 1, "الاول" to 1, "الثاني" to 2, "الثالث" to 3,
            "الرابع" to 4, "الخامس" to 5, "السادس" to 6, "السابع" to 7,
            "الثامن" to 8, "التاسع" to 9, "العاشر" to 10
        )
        return ordinals.firstOrNull { head.contains(it.first) }?.second
    }

    private fun parseDuration(raw: String?): Int? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        Regex("""(\d+)\s*:\s*(\d{1,2})(?:\s*:\s*(\d{1,2}))?""").find(text)?.let { m ->
            val a = m.groupValues[1].toIntOrNull() ?: return null
            val b = m.groupValues[2].toIntOrNull() ?: return null
            val c = m.groupValues[3].toIntOrNull()
            val total = if (c != null) a * 60 + b else a
            return total.takeIf { it > 0 }
        }
        return Regex("""(\d+)""").find(text)?.groupValues?.get(1)
            ?.toIntOrNull()?.takeIf { it in 1..600 }
    }

    private fun bucketOf(height: Int): Int? = when {
        height <= 0 -> null
        height <= 420 -> 360
        height <= 600 -> 480
        height <= 760 -> 720
        else -> null
    }

    /**
     * Bucketed links flush ordered 360/480/720, one per bucket per
     * server. Fallbacks (unknown/>760/Auto) flush ONLY when nothing
     * bucketed exists, and then only ONE fallback link (unknown first,
     * else lowest known quality).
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
                val distinct = fallbacks.distinctBy { it.url }
                val best = distinct.firstOrNull { it.quality <= 0 }
                    ?: distinct.minByOrNull { it.quality }
                listOfNotNull(best)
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
        val slug = data.trim().removeSuffix("/").substringAfterLast("/")
            .substringBefore("?").substringBefore("#")
        if (slug.isEmpty() || data.contains("/series/")) {
            report.append(" badData=").append(data.take(80))
            emitDebug(report.toString(), data, callback)
            return true
        }
        val watchUrl = "$mainUrl/watch/${enc(slug)}/servers"
        report.append(" watch=").append(watchUrl)
        val candidates = mutableListOf<Pair<String, String>>()
        try {
            val watchResponse = app.get(watchUrl, referer = enc(data))
            report.append(" watchCode=").append(watchResponse.code)
            val buttons: List<Element> = watchResponse.document
                .select("button.tt-watch-server[data-src]")
            // Cap repeats of one host (9 doodstream on a title): first
            // few cover its qualities; sink keeps one per bucket/host.
            val perHost = mutableMapOf<String, Int>()
            for ((index, button) in buttons.withIndex()) {
                val serverUrl: String = fixUrlNull(
                    button.attr("data-src").replace("&amp;", "&")
                ) ?: continue
                val hostLabel = shortHost(serverUrl)
                val count = (perHost[hostLabel] ?: 0) + 1
                perHost[hostLabel] = count
                if (count > 4) continue
                val label = button.selectFirst("b")?.text()?.trim()
                    ?.ifBlank { null } ?: "سيرفر ${index + 1}"
                candidates += "$hostLabel $label" to serverUrl
            }
        } catch (e: Exception) {
            report.append(" watchExc=").append(e.javaClass.simpleName)
                .append(":").append(e.message?.take(80))
        }
        report.append(" servers=").append(candidates.size)
            .append(" hosts=")
            .append(candidates.joinToString(",") { hostOf(it.second) })
        val sink = LinkSink()
        val seenStreams = linkedSetOf<String>()
        val stats = Stats()
        val succeededHosts = mutableSetOf<String>()
        val watchFileIds = mutableSetOf<String>()
        for ((label, serverUrl) in candidates) {
            fileIdOf(serverUrl)?.let { watchFileIds += it }
            val hostLabel = shortHost(serverUrl)
            var emitted = scrapeEmbed(
                serverUrl, label, watchUrl,
                sink, seenStreams, report, depth = 0, stats = stats
            )
            if (emitted > 0) {
                succeededHosts += hostLabel
            } else {
                val collected = mutableListOf<ExtractorLink>()
                runCatching {
                    loadExtractor(serverUrl, enc(watchUrl), subtitleCallback) {
                        collected += it
                    }
                }
                emitted = expandLinks(
                    label, collected, watchUrl, sink, seenStreams, stats = stats
                )
                if (emitted > 0) {
                    succeededHosts += hostLabel
                    report.append(" ").append(hostOf(serverUrl)).append(":extractor")
                }
            }
            if (emitted == 0) {
                report.append(" ").append(hostLabel).append(":none")
            }
        }
        // Download hosts: extra sources, and primary when 0 watch
        // servers. Pure file hosts skipped; probing capped.
        try {
            val downloadUrl = "$mainUrl/download/${enc(slug)}"
            val download = app.get(downloadUrl, referer = enc(data))
            report.append(" dlCode=").append(download.code)
            val dlCandidates = linkedSetOf<String>()
            for (a: Element in download.document
                .select(".tt-download-list a[href]")) {
                val href: String = fixUrlNull(a.attr("href")) ?: continue
                val host = hostOf(href)
                if (host.isEmpty() || href.contains("arablionz.cam")) continue
                if (FILE_HOSTS.any { host.contains(it) }) continue
                dlCandidates += href
            }
            report.append(" dlHosts=")
                .append(dlCandidates.joinToString(",") { hostOf(it) })
            val maxAttempts = if (candidates.isEmpty()) 10 else 6
            var dlAttempts = 0
            for (dlUrl in dlCandidates) {
                if (dlAttempts >= maxAttempts) break
                val hostLabel = shortHost(dlUrl)
                val fid = fileIdOf(dlUrl)
                if (fid != null && fid in watchFileIds &&
                    hostLabel in succeededHosts
                ) {
                    report.append(" ").append(hostLabel).append(":dlDupSkip")
                    continue
                }
                stats.downloadTried++
                var emitted = 0
                for (candidate in embedVariantsOf(dlUrl)) {
                    if (dlAttempts >= maxAttempts) break
                    dlAttempts++
                    emitted = scrapeEmbed(
                        candidate, hostLabel, downloadUrl,
                        sink, seenStreams, report, depth = 0,
                        stats = stats, download = true
                    )
                    if (emitted > 0) break
                }
                if (emitted > 0) {
                    stats.downloadFound++
                } else if (dlAttempts < maxAttempts) {
                    dlAttempts++
                    val collected = mutableListOf<ExtractorLink>()
                    runCatching {
                        loadExtractor(dlUrl, enc(downloadUrl), subtitleCallback) {
                            collected += it
                        }
                    }
                    emitted = expandLinks(
                        hostLabel, collected, downloadUrl, sink, seenStreams,
                        download = true, stats = stats
                    )
                    if (emitted > 0) {
                        stats.downloadFound++
                        report.append(" ").append(hostOf(dlUrl))
                            .append(":dlExtractor")
                    }
                }
            }
            report.append(" dlAttempts=").append(dlAttempts)
        } catch (e: Exception) {
            report.append(" dlExc=").append(e.javaClass.simpleName)
                .append(":").append(e.message?.take(80))
        }
        report.append(" watchTried=").append(candidates.size)
            .append(" mastersSplit=").append(stats.masters)
            .append(" variants=").append(stats.variants)
            .append(" dlTried=").append(stats.downloadTried)
            .append(" dlFound=").append(stats.downloadFound)
        if (sink.flush(callback) == 0) {
            emitDebug(report.toString(), watchUrl, callback)
        }
        return true
    }

    private suspend fun emitDebug(
        report: String, url: String, callback: (ExtractorLink) -> Unit
    ) {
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
        val texts = mutableListOf(html)
        texts += unpackAll(html)
        var emitted = 0
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val streamUrl = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')')
                if (streamUrl in seenStreams) continue
                emitted += emitStream(
                    label, streamUrl, embed, sink, seenStreams,
                    download = download, stats = stats
                )
            }
        }
        report.append("/").append(emitted).append("streams")
        if (emitted == 0 && depth < 1) {
            val nested = IFRAME_REGEX.findAll(html)
                .map { it.groupValues[1].replace("\\/", "/") }
                .filter { it.startsWith("http") && !it.contains("arablionz.cam") }
                .distinct().toList()
            for (n in nested) {
                emitted += scrapeEmbed(
                    n, shortHost(n), embed,
                    sink, seenStreams, report, depth + 1,
                    stats, download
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
        Regex("""(?:embed[-/]|/d/|/e/|/f/)([A-Za-z0-9]{6,})""")
            .find(url)?.groupValues?.get(1)
            ?: Regex("""voe\.[a-z]+/([A-Za-z0-9]{6,})/download""")
                .find(url)?.groupValues?.get(1)

    private fun embedVariantsOf(url: String): List<String> {
        val out = linkedSetOf<String>()
        val id = fileIdOf(url)
        if (id != null) {
            val scheme = url.substringBefore("://")
            val origin = "$scheme://${hostOf(url)}"
            out += "$origin/e/$id"
            out += "$origin/embed-$id.html"
            out += "$origin/embed/$id"
        }
        out += url
        return out.toList()
    }

    /** Extractor links under the same 360/480/720-only rule. */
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
     * HLS masters: no Auto, one link per bucket (<=420->360,
     * 421-600->480, 601-760->720), >760 dropped; all->760 buffers the
     * lowest variant as fallback. No variants: bucket by hint or Auto
     * fallback. Returns 1 when handled.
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
        audioTracks: List<com.lagradost.cloudstream3.AudioFile> = emptyList(),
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
                    makeLink("$label ${bucket}p$suffix", streamUrl,
                        ExtractorLinkType.VIDEO, bucket)
                )
                qualityHint > 760 -> sink.addFallback(
                    makeLink("$label ${qualityHint}p$suffix (fallback)",
                        streamUrl, ExtractorLinkType.VIDEO, qualityHint)
                )
                else -> sink.addFallback(
                    makeLink("$label Auto$suffix (fallback)", streamUrl,
                        ExtractorLinkType.VIDEO, 0)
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
                    makeLink("$label ${bucket}p$suffix", streamUrl,
                        ExtractorLinkType.M3U8, bucket)
                )
                qualityHint > 760 -> sink.addFallback(
                    makeLink("$label ${qualityHint}p$suffix (fallback)",
                        streamUrl, ExtractorLinkType.M3U8, qualityHint)
                )
                else -> sink.addFallback(
                    makeLink("$label Auto$suffix (fallback)", streamUrl,
                        ExtractorLinkType.M3U8, 0)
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
                makeLink("$label ${lowest.first}p$suffix (fallback)",
                    lowest.second, ExtractorLinkType.M3U8, lowest.first)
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
                makeLink("$label ${bucket}p$suffix", variantUrl,
                    ExtractorLinkType.M3U8, bucket)
            )
        }
        return 1
    }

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
            val words = html.substring(marker.range.last + 1, splitIdx - 1)
                .split('|')
            val payloadStart = html.lastIndexOf("}('", marker.range.first)
            if (payloadStart < 0) continue
            var payload = html.substring(payloadStart + 3, marker.range.first)
            fun encode(n: Int): String {
                val chars =
                    "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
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

    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("^(مشاهدة\\s+)?(فيلم|مسلسل|انمي|أنمي|برنامج)\\s+"), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل)\\s*$"), "")
        .replace(Regex("\\s+(اون لاين|أون لاين|اونلاين|أونلاين)\\s*$"), "")
        .replace(Regex("\\s*\\((19|20)\\d{2}\\)\\s*$"), "")
        .replace(Regex("\\s+(19|20)\\d{2}\\s*$"), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة)\\s*$"), "")
        .trim()
        .ifEmpty { raw.trim() }

    companion object {
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
        private val FILE_HOSTS = listOf(
            "vikingfile", "nitroflare", "rapidgator", "uploaded",
            "1fichier", "mediafire", "send.cm", "file-upload"
        )
    }
}

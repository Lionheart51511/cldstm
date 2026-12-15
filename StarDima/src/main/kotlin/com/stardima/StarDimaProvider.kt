package com.stardima

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * StarDima ستارديما (www.stardima.com) — substitute for OkAnime
 * (okanime.online now redirects to ad-click parking and okanime.tv is
 * Cloudflare-403 to non-browser requests; verified 2026-12-15).
 * Arabic dubbed/subbed cartoon & anime catalog. Structure verified
 * from raw HTML/JSON via curl (mobile UA, no login):
 * - Sections: مسلسلات /mosalsalat and أفلام /aflam render cards in
 *   #video-grid (img poster, overlay a[href=/tvshow/<id>|/movie/<id>]
 *   with h3 title, data-last-page); page N>1 with header
 *   X-Requested-With: XMLHttpRequest returns JSON
 *   {"videos":[{title,url,poster_url,is_series,...}],"pagination":...}
 *   (verified /aflam?page=2, /mosalsalat?page=2). آخر التحديثات
 *   /newrelases lists episode cards linking /tvshow/<id>/play/<epId>
 *   (first page only here). Search page /search?query=<q> renders the
 *   same #video-grid cards.
 * - Show page /tvshow/<id>: og:title/poster/description, tag links
 *   /search/<slug>, play button a[href=/tvshow/<id>/play/<epId>].
 *   The play page lists seasons as .season-item[data-season-id]
 *   [data-season-number]; GET /series/season/<seasonId>
 *   ?X-Requested-With=XMLHttpRequest returns JSON episodes
 *   [{id,episode_number,title,is_exclusive,watch_url}] (verified for
 *   Detective Conan season 57). Exclusive (VIP/login) episodes are
 *   skipped entirely — no paid-content bypass; free episodes carry a
 *   v2.hyperwatching.com/watch/<hash> embed URL.
 * - Movie page /movie/<id> plays via /play/<id>, whose iframe is the
 *   same hyperwatching embed (verified free without an account).
 * - Hyperwatching embed page embeds a data-page JSON with
 *   video.servers [{id,name,is_vip}] (Lulustream/Uqload/Mixdrop/
 *   Savefiles/Streamhg, all is_vip=false on the inspected title);
 *   GET /embed/<hash>/server/<linkId>/url (watch-page cookies,
 *   X-Requested-With) returns {"watch_url":"<host embed>"} (verified
 *   for all five servers). Uqload embed hides a packed-JS mp4;
 *   Mixdrop/Lulustream/Savefiles/Streamhg rely on extractors after
 *   our own scrape. VIP servers (is_vip=true) are skipped.
 */
class StarDimaProvider : MainAPI() {
    override var mainUrl = "https://www.stardima.com"
    override var name = "stardima_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "$mainUrl/newrelases" to "آخر التحديثات",
        "$mainUrl/mosalsalat" to "مسلسلات",
        "$mainUrl/aflam" to "أفلام"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page <= 1) {
            val document = app.get(request.data, referer = "$mainUrl/").document
            val cards = document.parseCards()
            val lastPage = document.selectFirst("#video-grid[data-last-page]")
                ?.attr("data-last-page")?.toIntOrNull() ?: 1
            return newHomePageResponse(
                request.name, cards, hasNext = lastPage > 1 && cards.isNotEmpty()
            )
        }
        val response = app.get(
            request.data + "?page=$page",
            referer = enc(request.data),
            headers = mapOf("X-Requested-With" to "XMLHttpRequest")
        )
        val cards = parseJsonCards(response.text)
        return newHomePageResponse(request.name, cards, hasNext = cards.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search?query=" + URLEncoder.encode(query, "UTF-8")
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

    /** Cards from #video-grid, plus /newrelases episode cards. */
    private fun Document.parseCards(): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        fun add(title: String, href: String, poster: String?) {
            val cleanTitle = title.trim()
            if (cleanTitle.isEmpty() || cleanTitle.contains("+18")) return
            // Episode cards link /tvshow/<id>/play/<epId>; open the show.
            val showUrl = href.replace(PLAY_SUFFIX_REGEX, "")
            if (!seen.add(showUrl + "|" + cleanTitle)) return
            val type = if (showUrl.contains("/movie/")) TvType.AnimeMovie else TvType.Anime
            results += newMovieSearchResponse(cleanTitle, showUrl, type) {
                this.posterUrl = poster?.let { fixUrlNull(it) }
            }
        }
        for (card: Element in select("#video-grid > div")) {
            val link: Element = card.selectFirst("a[href]") ?: continue
            val href: String = fixUrlNull(link.attr("href")) ?: continue
            if (!href.contains("/tvshow/") && !href.contains("/movie/")) continue
            val title = card.selectFirst("h3")?.text().orEmpty()
            val poster = card.selectFirst("img")?.attr("src")?.trim()
            add(title, href, poster)
        }
        if (results.isEmpty()) {
            // /newrelases: anchor wraps title text and poster img.
            for (a: Element in select("a[href*=/play/]")) {
                val href: String = fixUrlNull(a.attr("href")) ?: continue
                if (!href.contains("/tvshow/")) continue
                val title = a.selectFirst("h3")?.text()?.trim().orEmpty()
                    .ifBlank { a.text().trim() }
                val poster = a.selectFirst("img")?.attr("src")?.trim()
                add(title, href, poster)
            }
        }
        return results
    }

    /** Page N>1 JSON: {"videos":[{title,url,poster_url,...}]}. */
    private fun parseJsonCards(json: String): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (m in JSON_VIDEO_REGEX.findAll(json)) {
            val title = unescapeJson(m.groupValues[1]).trim()
            val href = unescapeJson(m.groupValues[2]).trim()
            val poster = unescapeJson(m.groupValues[3]).trim()
            if (title.isEmpty() || href.isEmpty() || title.contains("+18")) continue
            if (!seen.add(href)) continue
            val type = if (href.contains("/movie/")) TvType.AnimeMovie else TvType.Anime
            results += newMovieSearchResponse(title, href, type) {
                this.posterUrl = poster.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, referer = "$mainUrl/").document
        val rawTitle = document.selectFirst("meta[property=og:title]")
            ?.attr("content")?.trim().orEmpty()
        val title = rawTitle.substringBefore("|").trim().ifBlank {
            document.selectFirst("title")?.text()?.substringBefore("|")?.trim().orEmpty()
        }.ifBlank { name }
        val poster: String? = document
            .selectFirst("meta[property=og:image]")?.attr("content")
            ?.trim()?.let { fixUrlNull(it) }
        val plot = document.selectFirst("meta[property=og:description]")
            ?.attr("content")?.trim()?.ifBlank { null }
        val tags = document.select("a[href*=/search/]")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() && it.length < 30 && !it.contains("+18") }
            .distinct()
            .take(12)
        val recommendations = document.parseCards()
            .filter { it.url.trimEnd('/') != url.trimEnd('/') }
            .distinctBy { it.url }
            .take(20)

        if (url.contains("/movie/")) {
            val id = url.trimEnd('/').substringAfterLast("/")
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, "$mainUrl/play/$id") {
                this.posterUrl = poster
                this.plot = plot
                this.tags = tags
                this.recommendations = recommendations
            }
        }

        // TV show: play page -> season ids -> season JSON episodes.
        val playUrl = document.select("a[href*=/play/]")
            .mapNotNull { fixUrlNull(it.attr("href")) }
            .firstOrNull { it.contains("/tvshow/") }
        val episodes = mutableListOf<Episode>()
        if (playUrl != null) {
            val playDoc = runCatching {
                app.get(playUrl, referer = enc(url)).document
            }.getOrNull()
            val seasons = playDoc?.select(".season-item[data-season-id]")
                ?.map {
                    it.attr("data-season-id").trim() to
                        it.attr("data-season-number").trim()
                }
                ?.filter { it.first.isNotEmpty() }
                ?.distinctBy { it.first }
                .orEmpty()
            val seenEpisodes = mutableSetOf<String>()
            for ((seasonId, seasonLabel) in seasons.take(30)) {
                val seasonNum = SEASON_NUM_REGEX.find(seasonLabel)
                    ?.groupValues?.get(1)?.toIntOrNull()
                val json = runCatching {
                    app.get(
                        "$mainUrl/series/season/$seasonId?X-Requested-With=XMLHttpRequest",
                        referer = enc(playUrl),
                        headers = mapOf("X-Requested-With" to "XMLHttpRequest")
                    ).text
                }.getOrNull() ?: continue
                for (m in EPISODE_JSON_REGEX.findAll(json)) {
                    val epId = m.groupValues[1]
                    val epNum = m.groupValues[2].toIntOrNull()
                    val epTitle = unescapeJson(m.groupValues[3]).trim()
                    val exclusive = m.groupValues[4] == "true"
                    val watchUrl = unescapeJson(m.groupValues[5]).trim()
                    // VIP/login-gated episodes are skipped, never bypassed.
                    if (exclusive || watchUrl.isEmpty()) continue
                    if (!seenEpisodes.add(epId)) continue
                    episodes += newEpisode(watchUrl) {
                        this.name = epTitle.ifBlank { "الحلقة ${epNum ?: ""}".trim() }
                        this.season = seasonNum
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                }
            }
        }
        if (episodes.isEmpty()) {
            val data = playUrl ?: url
            return newMovieLoadResponse(title, url, TvType.Anime, data) {
                this.posterUrl = poster
                this.plot = plot
                this.tags = tags
                this.recommendations = recommendations
            }
        }
        episodes.sortWith(compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE }))
        return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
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
        report.append(" data=").append(data.substringAfter(mainUrl).take(80))
        val sink = LinkSink()
        val seenStreams = linkedSetOf<String>()
        val stats = Stats()
        val subtitleSeen = mutableSetOf<String>()

        suspend fun processEmbed(label: String, embedUrl: String, referer: String) {
            var emitted = scrapeEmbed(
                embedUrl, label, referer, 0,
                sink, seenStreams, report, depth = 0, stats = stats,
                subtitleCallback = subtitleCallback, subtitleSeen = subtitleSeen
            )
            if (emitted == 0) {
                val collected = mutableListOf<ExtractorLink>()
                runCatching {
                    loadExtractor(embedUrl, enc(referer), subtitleCallback) {
                        collected += it
                    }
                }
                emitted = expandLinks(
                    label, collected, referer, sink, seenStreams,
                    qualityHint = 0, stats = stats
                )
                if (emitted > 0) report.append(" ").append(label).append(":extractor")
            }
            if (emitted == 0) report.append(" ").append(label).append(":none")
        }

        // Resolve the hyperwatching watch URL: directly (episode data)
        // or via the movie/show play page iframe.
        var watchUrl: String? = null
        var otherEmbed: String? = null
        if (data.contains("hyperwatching.com/watch/")) {
            watchUrl = data
        } else {
            val playResponse = try {
                app.get(data, referer = "$mainUrl/")
            } catch (e: Exception) {
                report.append(" playExc=").append(e.javaClass.simpleName)
                    .append(":").append(e.message?.take(80))
                emitDebug(report.toString(), data, callback)
                return true
            }
            report.append(" playCode=").append(playResponse.code)
            val iframe = playResponse.document
                .selectFirst("#video-player-container iframe[src], iframe[src*=hyperwatching]")
                ?.attr("src")?.trim()
            if (iframe != null && iframe.contains("hyperwatching.com/watch/")) {
                watchUrl = iframe
            } else if (iframe != null && iframe.startsWith("http")) {
                otherEmbed = iframe
            }
        }

        if (otherEmbed != null) {
            processEmbed(shortHost(otherEmbed), otherEmbed, data)
        }
        if (watchUrl != null) {
            processHyper(watchUrl, report) { label, embed ->
                processEmbed(label, embed, watchUrl)
            }
        }
        report.append(" mastersSplit=").append(stats.masters)
            .append(" variants=").append(stats.variants)
        if (sink.flush(callback) == 0) {
            emitDebug(report.toString(), data, callback)
        }
        return true
    }

    /**
     * Hyperwatching: watch page data-page JSON lists servers; each
     * non-VIP server resolves via /embed/<hash>/server/<id>/url to a
     * host embed URL handed to [onEmbed] (scrape, then extractor).
     */
    private suspend fun processHyper(
        watchUrl: String,
        report: StringBuilder,
        onEmbed: suspend (String, String) -> Unit
    ) {
        val hash = watchUrl.substringAfter("/watch/").substringBefore("?")
            .substringBefore("/")
        val watchResponse = try {
            app.get(watchUrl, referer = "$mainUrl/")
        } catch (e: Exception) {
            report.append(" hyperExc=").append(e.javaClass.simpleName)
            return
        }
        report.append(" hyperCode=").append(watchResponse.code)
        // data-page JSON is HTML-escaped in raw text; Jsoup attr decodes it.
        val pageJson = watchResponse.document.selectFirst("[data-page]")
            ?.attr("data-page")?.takeIf { it.isNotBlank() }
            ?: watchResponse.text.replace("&quot;", "\"")
        val servers = HYPER_SERVER_REGEX.findAll(pageJson)
            .map {
                Triple(
                    it.groupValues[1],
                    unescapeJson(it.groupValues[2]),
                    it.groupValues[3] == "true"
                )
            }
            .filter { !it.third } // skip VIP servers
            .distinctBy { it.first }
            .toList()
        report.append(" hyperServers=").append(servers.size)
            .append(" names=").append(servers.joinToString(",") { it.second })
        fun priority(label: String): Int = when (label.lowercase()) {
            "uqload" -> 0
            "mixdrop" -> 1
            "lulustream" -> 2
            "savefiles" -> 3
            "streamhg" -> 4
            else -> 5
        }
        val origin = "https://" + hostOf(watchUrl)
        for ((linkId, label, _) in servers.sortedBy { priority(it.second) }.take(6)) {
            val resolveUrl = "$origin/embed/$hash/server/$linkId/url"
            val response = try {
                app.get(
                    resolveUrl,
                    referer = enc(watchUrl),
                    cookies = watchResponse.cookies,
                    headers = mapOf("X-Requested-With" to "XMLHttpRequest")
                )
            } catch (e: Exception) {
                report.append(" ").append(label).append(":resolveExc=")
                    .append(e.javaClass.simpleName)
                continue
            }
            var embed = WATCH_URL_REGEX.find(response.text)?.groupValues?.get(1)
                ?.let { unescapeJson(it) }
            report.append(" ").append(label).append(":resolve")
                .append(response.code).append("/")
                .append(embed?.let { hostOf(it) } ?: "noUrl")
            if (embed == null) continue
            // Lulustream arrives wrapped: iimag.top/embed2/?id=<encoded url>
            val wrappedId = Regex("""[?&]id=([^&]+)""").find(embed)
                ?.groupValues?.get(1)
            if (wrappedId != null && embed.contains("embed2")) {
                val decoded = runCatching {
                    URLDecoder.decode(wrappedId, "UTF-8")
                }.getOrNull()
                if (decoded != null && decoded.startsWith("http")) embed = decoded
            }
            onEmbed(label, embed)
        }
    }

    /** Unescape JSON string content: \/ \" \\ and \uXXXX. */
    private fun unescapeJson(text: String): String {
        var out = text.replace("\\/", "/").replace("\\\"", "\"")
            .replace("\\n", " ").replace("\\r", " ").replace("\\t", " ")
        out = UNICODE_REGEX.replace(out) { m ->
            val code = m.groupValues[1].toIntOrNull(16)
            if (code != null) code.toChar().toString() else m.value
        }
        return out.replace("\\\\", "\\")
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
     * >760 and Auto-master candidates are buffered as fallbacks; when
     * no bucketed link exists for the whole title, exactly ONE fallback
     * (the lowest known quality) is flushed, so the quality filter
     * never turns a working title into zero links.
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
                val lowest = distinct.filter { it.quality > 0 }
                    .minByOrNull { it.quality }
                listOfNotNull(lowest ?: distinct.firstOrNull())
            }
            out.forEach(callback)
            return out.size
        }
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
        qualityHint: Int,
        sink: LinkSink,
        seenStreams: MutableSet<String>,
        report: StringBuilder,
        depth: Int,
        stats: Stats,
        subtitleCallback: (SubtitleFile) -> Unit,
        subtitleSeen: MutableSet<String>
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
        var emitted = 0
        // Site's own player: inline HLS master without a .m3u8 suffix,
        // plus an Arabic subtitle track.
        STREAM_URL_JS_REGEX.find(html)?.groupValues?.get(1)
            ?.replace("\\/", "/")?.let { streamUrl ->
                if (streamUrl !in seenStreams) {
                    emitted += emitStream(
                        label, streamUrl, embed, sink, seenStreams,
                        qualityHint = qualityHint, stats = stats, forceM3u8 = true
                    )
                }
            }
        for (m in SUBTITLE_REGEX.findAll(html)) {
            val subUrl = m.groupValues[1].replace("\\/", "/")
            if (subtitleSeen.add(subUrl)) {
                subtitleCallback(SubtitleFile("العربية", subUrl))
            }
        }
        // Quality hint from the embed <title> (e.g. "... EP 08 HD.mp4").
        val titleHint = qualityHint.takeIf { it > 0 } ?: run {
            val title = TITLE_REGEX.find(html)?.groupValues?.get(1).orEmpty()
            when {
                title.contains("FHD", ignoreCase = true) ||
                    title.contains("1080") -> 1080
                title.contains("HD", ignoreCase = true) ||
                    title.contains("720") -> 720
                title.contains("SD", ignoreCase = true) ||
                    title.contains("480") -> 480
                else -> 0
            }
        }
        val texts = mutableListOf(html)
        texts += unpackAll(html)
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val streamUrl = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')')
                if (streamUrl in seenStreams) continue
                emitted += emitStream(
                    label, streamUrl, embed, sink, seenStreams,
                    qualityHint = titleHint, stats = stats
                )
            }
        }
        report.append("/").append(emitted).append("streams")
        if (emitted == 0 && depth < 1) {
            val nested = IFRAME_REGEX.findAll(html)
                .map { it.groupValues[1].replace("\\/", "/") }
                .filter { it.startsWith("http") && hostOf(it) != hostOf(embed) }
                .distinct().toList()
            for (n in nested) {
                emitted += scrapeEmbed(
                    n, shortHost(n), embed, qualityHint,
                    sink, seenStreams, report, depth + 1, stats,
                    subtitleCallback, subtitleSeen
                )
            }
        }
        return emitted
    }

    private class Stats {
        var masters = 0
        var variants = 0
    }

    private fun shortHost(url: String): String =
        hostOf(url).removePrefix("www.").substringBefore(".")

    /**
     * Expand links collected from loadExtractor under the same rule:
     * HLS goes through [emitStream]; direct links are bucketed by their
     * known quality (or [qualityHint]); >760 and unknown-quality links
     * are buffered as fallbacks only. Scrape-first order is unchanged:
     * this runs only when our own scrape found nothing.
     */
    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        sink: LinkSink,
        seen: MutableSet<String>,
        qualityHint: Int = 0,
        stats: Stats? = null
    ): Int {
        var handled = 0
        for (link in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                handled += emitStream(
                    label, link.url, link.referer.ifBlank { fallbackReferer },
                    sink, seen, link.headers,
                    if (link.quality > 0) link.quality else qualityHint,
                    link.extractorData, link.audioTracks, stats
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
                        label, bucket, makeLink("$label ${bucket}p", bucket)
                    )
                    known > 760 -> sink.addFallback(
                        makeLink("$label ${known}p (fallback)", known)
                    )
                    else -> sink.addFallback(
                        makeLink("$label Auto (fallback)", 0)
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
     * (<=420->360, 421-600->480, 601-760->720, exact/closest height
     * wins, lighter wins ties), >760 variants dropped. A master with no
     * parseable variants is bucketed by [qualityHint] when known, else
     * buffered as "Auto (fallback)"; a master whose variants are all
     * >760 buffers its lowest variant as "(fallback)". Fallbacks flush
     * only if the title ends up with no bucketed link (see [LinkSink]).
     * [forceM3u8] covers the site's token HLS masters, whose URLs carry
     * no .m3u8 suffix. Returns 1 when the stream was handled (bucketed
     * or buffered), so callers do not fall through to extractors.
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
        stats: Stats? = null,
        forceM3u8: Boolean = false
    ): Int {
        if (!seen.add(streamUrl)) return 0
        val safeHeaders = headers.mapValues { (k, v) ->
            if (k.equals("Referer", ignoreCase = true)) enc(v) else v
        }
        val isM3u8 = forceM3u8 || streamUrl.lowercase().contains(".m3u8")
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
                    label, bucket,
                    makeLink("$label ${bucket}p", streamUrl, ExtractorLinkType.VIDEO, bucket)
                )
                qualityHint > 760 -> sink.addFallback(
                    makeLink(
                        "$label ${qualityHint}p (fallback)", streamUrl,
                        ExtractorLinkType.VIDEO, qualityHint
                    )
                )
                else -> sink.addFallback(
                    makeLink("$label Auto (fallback)", streamUrl, ExtractorLinkType.VIDEO, 0)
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
                    label, bucket,
                    makeLink("$label ${bucket}p", streamUrl, ExtractorLinkType.M3U8, bucket)
                )
                qualityHint > 760 -> sink.addFallback(
                    makeLink(
                        "$label ${qualityHint}p (fallback)", streamUrl,
                        ExtractorLinkType.M3U8, qualityHint
                    )
                )
                else -> sink.addFallback(
                    makeLink("$label Auto (fallback)", streamUrl, ExtractorLinkType.M3U8, 0)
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
                    "$label ${lowest.first}p (fallback)", lowest.second,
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
                label, bucket,
                makeLink("$label ${bucket}p", variantUrl, ExtractorLinkType.M3U8, bucket)
            )
        }
        return 1
    }

    /**
     * Dean Edwards packed JS unpacking by index parsing. Tries EVERY
     * .split('|') occurrence, since a page may contain an earlier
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

    private fun hostOf(url: String): String =
        url.substringAfter("://", "").substringBefore("/").substringBefore("?")

    companion object {
        private val PLAY_SUFFIX_REGEX = Regex("""/play/\d+$""")
        private val SEASON_NUM_REGEX = Regex("""^(\d+)""")
        private val JSON_VIDEO_REGEX = Regex(
            """"title":"((?:\\.|[^"\\])*)"(?:(?!"title":).)*?"url":"([^"]*)","poster_url":"([^"]*)""""
        )
        private val EPISODE_JSON_REGEX = Regex(
            """\{"id":(\d+),"episode_number":(\d+),"title":"((?:\\.|[^"\\])*)","is_exclusive":(true|false),"watch_url":"((?:\\.|[^"\\])*)"\}"""
        )
        private val HYPER_SERVER_REGEX = Regex(
            """\{"id":(\d+),"server_id":\d+,"name":"([^"]+)"[^}]*"is_vip":(true|false)\}"""
        )
        private val WATCH_URL_REGEX = Regex(""""watch_url"\s*:\s*"([^"]+)"""")
        private val UNICODE_REGEX = Regex("""\\u([0-9a-fA-F]{4})""")
        private val TITLE_REGEX = Regex("""<title>([^<]*)</title>""")
        private val STREAM_URL_JS_REGEX =
            Regex("""let streamUrl = "(https?://[^"]+)"""")
        private val SUBTITLE_REGEX =
            Regex(""""file"\s*:\s*"(https?://[^"]+\.vtt[^"]*)"""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
    }
}

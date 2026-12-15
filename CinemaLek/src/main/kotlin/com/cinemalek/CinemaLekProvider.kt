package com.cinemalek

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * CinemaLek (سيما ليك), verified live 2026-12-15 via curl raw HTML.
 * The old cinemalek.* / cimalek.* domains are dead, parked or
 * redirected to spam; the live site is https://cimaleek.my
 * ("سيما ليك الأصلى", WordPress, no login/paywall/Cloudflare gate).
 * cimaleek.to redirects to m.cimaleek.pw (same brand, smaller page).
 *
 * - Cards: div.item (series archive: div.item.series-card) with
 *   a.film-poster[href=/watch/<slug>/ or /series/<slug>/], title in
 *   .data .title, poster in img[src] (real URL, lazy class only).
 *   Category pages hold 30-36 cards, pagination /page/<n>/ (verified
 *   category/movies page 2, recent page 2, series-episodes page 2).
 * - Sections (all verified 200 with cards): /recent/,
 *   /category/movies/, /category/series/, /category/anime/,
 *   /series-episodes/, /anime-episodes/ plus the Arabic nav
 *   categories (foreign/asian/korean/hindi/turkish/anime/cartoon).
 * - Search: /?s=<q> (form input name=s; verified "Avatar": 12 cards).
 * - Detail: h1/h2.film-name, poster .anisc-poster img, plot
 *   .film-description .text, category in .item-list a. Series pages
 *   (/series/<slug>/) list ALL seasons inline: a.cimaleek-season-tab
 *   [data-season=season-<id>] with span.se-a = season number, panels
 *   div.cimaleek-season-panel#season-<id> holding
 *   li.episodesList > a[href=/watch/...] (verified From: 4 seasons,
 *   41 episode links). Episode posts (/watch/...الحلقة-N.../) load as
 *   a one-episode series so recent/episode sections still play.
 * - Playback (verified end to end with curl on Anaconda 2025):
 *   POST <detail> {watch=1} -> watch page with
 *   ul#watch-servers-list li.Hoverable onclick=
 *   loadIframe(this, &quot;<embed>&quot;) + server name text
 *   (Abyssplayer, Turbovidhls, Anafast, Vidspeed, Krakenfiles,
 *   Luluvid, Fastream) and iframe#videoPlayer = first server.
 *   Verified to stream: Anafast embed page contains a raw
 *   master.m3u8 (variants 864x360 + 1152x480, playlist 200);
 *   Vidspeed (redirects vidspeeds.org) hides its master.m3u8 in
 *   Dean Edwards packed JS (unpacked by index parsing). Abyssplayer
 *   data is encrypted, Turbovidhls/Luluvid timed out from curl,
 *   Krakenfiles embed 404, Fastream file expired: those rely on the
 *   built-in extractors / may be dead per title. Download links are
 *   file hosts only, so they are not probed.
 */
class CinemaLekProvider : MainAPI() {
    override var mainUrl = "https://cimaleek.my"
    override var name = "cinemalek_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/recent/" to "المضاف حديثًا",
        "$mainUrl/category/movies/" to "جديد الأفلام",
        "$mainUrl/category/series/" to "جديد المسلسلات",
        "$mainUrl/category/anime/" to "جديد الأنمي",
        "$mainUrl/series-episodes/" to "جديد حلقات المسلسلات",
        "$mainUrl/anime-episodes/" to "جديد حلقات الأنمي",
        "$mainUrl/category/%d9%85%d8%b4%d8%a7%d9%87%d8%af%d8%a9-%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d8%a7%d8%ac%d9%86%d8%a8%d9%89-%d9%85%d8%aa%d8%b1%d8%ac%d9%85/" to "أفلام أجنبية",
        "$mainUrl/category/%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%a3%d8%ac%d9%86%d8%a8%d9%8a%d8%a9/" to "مسلسلات أجنبية",
        "$mainUrl/category/%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d8%a7%d8%b3%d9%8a%d9%88%d9%8a%d8%a9/" to "أفلام آسيوية",
        "$mainUrl/category/%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d8%a7%d8%b3%d9%8a%d9%88%d9%8a%d8%a9/" to "مسلسلات آسيوية",
        "$mainUrl/category/%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d9%83%d9%88%d8%b1%d9%8a%d8%a9/" to "مسلسلات كورية",
        "$mainUrl/category/%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d9%87%d9%86%d8%af%d9%8a/" to "أفلام هندية",
        "$mainUrl/category/%d9%85%d8%b3%d9%84%d8%b3%d9%84%d8%a7%d8%aa-%d9%87%d9%86%d8%af%d9%8a%d8%a9/" to "مسلسلات هندية",
        "$mainUrl/category/%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d8%aa%d8%b1%d9%83%d9%8a%d8%a9/" to "أفلام تركية",
        "$mainUrl/category/%d8%a7%d9%81%d9%84%d8%a7%d9%85-%d8%a7%d9%86%d9%85%d9%8a/" to "أفلام أنمي",
        "$mainUrl/category/%d8%a7%d9%86%d9%85%d9%89-%d9%88%d9%83%d8%b1%d8%aa%d9%88%d9%86/" to "أنمي وكرتون"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data.trimEnd('/') + "/page/$page/"
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val items = document.parseCards()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=" + URLEncoder.encode(query, "UTF-8")
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val results = document.parseCards()
        val q = query.trim().lowercase()
        val tokens = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return results.sortedByDescending { item ->
            val title = item.name.lowercase()
            var score = 0
            if (q.isNotEmpty() && title.contains(q)) score += 100
            for (token in tokens) if (title.contains(token)) score += 10
            score
        }
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val out = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()
        for (card: Element in select("div.item")) {
            val a: Element = card.selectFirst("a.film-poster[href]") ?: continue
            val href: String = fixUrlNull(a.attr("href")) ?: continue
            if (!href.startsWith(mainUrl)) continue
            val path = href.removePrefix(mainUrl)
            if (!path.startsWith("/watch/") && !path.startsWith("/series/")) continue
            if (!seen.add(href)) continue
            val img: Element? = card.selectFirst("img")
            val rawTitle: String = card.selectFirst(".data .title, .title")
                ?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: img?.attr("alt")?.trim().orEmpty()
            if (rawTitle.isBlank() || isAdult(rawTitle)) continue
            val poster: String? = img?.let { el: Element ->
                val ds: String = el.attr("data-src")
                val s: String = el.attr("src")
                fixUrlNull(
                    ds.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                        ?: s.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                )
            }
            val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
                ?: card.selectFirst(".data .desc")?.text()?.trim()?.toIntOrNull()
            out += newMovieSearchResponse(
                cleanTitle(rawTitle), href, typeOf(rawTitle, path)
            ) {
                this.posterUrl = poster
                this.year = year
            }
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse {
        val document: Document = app.get(url, referer = enc("$mainUrl/")).document
        val rawTitle: String = document.selectFirst("h1.film-name, h2.film-name")
            ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:title]")
                ?.attr("content")?.substringBefore("|")?.trim().orEmpty()
        val poster: String? = fixUrlNull(
            document.selectFirst(".anisc-poster img")?.attr("src")?.ifBlank { null }
        )
        val plot: String? = document.selectFirst(".film-description .text")
            ?.text()?.trim()?.ifBlank { null }
            ?: document.selectFirst("meta[property=og:description]")
                ?.attr("content")?.trim()?.ifBlank { null }
        val tags: List<String> = document.select(".item-list a[href*=/category/]")
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        val recommendations = document.parseCards()
            .filter { it.url != url }.take(20)

        // Series page: all seasons/episodes are inline. Map each
        // panel id to its tab's season number (span.se-a = 01, 02..).
        val seasonByPanel = mutableMapOf<String, Int>()
        for (tab: Element in document.select("a.cimaleek-season-tab[data-season]")) {
            val panelId: String = tab.attr("data-season")
            val season: Int? = tab.selectFirst("span.se-a")?.text()
                ?.trim()?.toIntOrNull()
                ?: Regex("""\d+""").find(tab.text())?.value?.toIntOrNull()
            if (panelId.isNotBlank() && season != null) {
                seasonByPanel[panelId] = season
            }
        }
        val episodeMap = linkedMapOf<String, Episode>()
        for (panel: Element in document.select("div.cimaleek-season-panel")) {
            val season: Int? = seasonByPanel[panel.id()]
            for (anchor: Element in panel.select("li.episodesList a[href]")) {
                val href: String = fixUrlNull(anchor.attr("href")) ?: continue
                if (!href.startsWith(mainUrl)) continue
                val epNum: Int = EPISODE_REGEX.find(anchor.text())
                    ?.groupValues?.get(1)?.toIntOrNull()
                    ?: EPISODE_REGEX.find(
                        anchor.parent()?.attr("data-episode").orEmpty()
                    )?.groupValues?.get(1)?.toIntOrNull()
                    ?: continue
                val key = "${season ?: 1}|$epNum"
                if (episodeMap.containsKey(key)) continue
                episodeMap[key] = newEpisode(href) {
                    this.name = "الحلقة $epNum"
                    this.season = season
                    this.episode = epNum
                    this.posterUrl = poster
                }
            }
        }

        val isAnime = rawTitle.contains("انمي") || rawTitle.contains("أنمي") ||
            tags.any { it.contains("انمي") || it.contains("أنمي") }
        val isEpisodePost = EPISODE_REGEX.containsMatchIn(rawTitle)

        return when {
            episodeMap.isNotEmpty() -> newTvSeriesLoadResponse(
                cleanTitle(rawTitle), url,
                if (isAnime) TvType.Anime else TvType.TvSeries,
                episodeMap.values.sortedWith(
                    compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE })
                )
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
            isEpisodePost -> {
                val epNum = EPISODE_REGEX.find(rawTitle)
                    ?.groupValues?.get(1)?.toIntOrNull()
                val season = seasonNumberOf(rawTitle)
                newTvSeriesLoadResponse(
                    cleanTitle(rawTitle), url,
                    if (isAnime) TvType.Anime else TvType.TvSeries,
                    listOf(
                        newEpisode(url) {
                            this.name = epNum?.let { "الحلقة $it" }
                                ?: cleanTitle(rawTitle)
                            this.season = season
                            this.episode = epNum
                            this.posterUrl = poster
                        }
                    )
                ) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                    this.tags = tags
                    this.recommendations = recommendations
                }
            }
            else -> newMovieLoadResponse(
                cleanTitle(rawTitle), url,
                if (isAnime) TvType.Anime else TvType.Movie, url
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
        }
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

    /** 360/480/720-only rule: bucket an actual height, drop >760. */
    private fun bucketOf(height: Int): Int? = when {
        height <= 0 -> null
        height <= 420 -> 360
        height <= 600 -> 480
        height <= 760 -> 720
        else -> null
    }

    /**
     * Collects links instead of emitting immediately. Bucketed links
     * are flushed ordered 360/480/720, one per bucket per server.
     * Unknown and >760 candidates are buffered as fallbacks and, ONLY
     * when no bucketed link exists for the whole title, exactly one
     * fallback is flushed: the lowest known quality (unknown/Auto
     * last), labeled "(fallback)". The filter is global at title
     * level, never per server.
     */
    private class LinkSink {
        val bucketed = mutableListOf<Pair<Int, ExtractorLink>>()
        val fallbacks = mutableListOf<Pair<Int, ExtractorLink>>()
        private val bucketKeys = mutableSetOf<Pair<String, Int>>()

        fun addBucketed(server: String, bucket: Int, link: ExtractorLink): Boolean {
            if (!bucketKeys.add(server to bucket)) return false
            bucketed += bucket to link
            return true
        }

        fun addFallback(quality: Int, link: ExtractorLink) {
            fallbacks += quality to link
        }

        fun flush(callback: (ExtractorLink) -> Unit): Int {
            val out: List<ExtractorLink> = if (bucketed.isNotEmpty()) {
                bucketed.sortedBy { it.first }.map { it.second }
            } else {
                val lowest: Pair<Int, ExtractorLink>? = fallbacks
                    .distinctBy { it.second.url }
                    .minByOrNull { if (it.first > 0) it.first else Int.MAX_VALUE }
                listOfNotNull(lowest?.second)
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
        val debug = StringBuilder("DEBUG")
        val sink = LinkSink()
        val seen = linkedSetOf<String>()
        try {
            val detailUrl = if (data.endsWith("/")) data else "$data/"
            // Watch page is behind a POST form (watch=1) on the
            // detail URL itself; servers live in onclick handlers.
            val watchResponse = app.post(
                detailUrl,
                referer = enc(detailUrl),
                data = mapOf("watch" to "1")
            )
            val html: String = watchResponse.text
            debug.append(" watch=").append(watchResponse.code)

            val servers = mutableListOf<Pair<String, String>>()
            for (m in SERVER_REGEX.findAll(html)) {
                val embed: String = m.groupValues[1].replace("&amp;", "&").trim()
                val serverName: String = m.groupValues[2].trim()
                    .ifBlank { shortHost(embed) }
                if (embed.startsWith("http") &&
                    servers.none { it.second == embed }
                ) servers += serverName to embed
            }
            if (servers.isEmpty()) {
                val iframe: String? = watchResponse.document
                    .selectFirst("iframe#videoPlayer[src]")?.attr("src")
                    ?.let { fixUrlNull(it.replace("&amp;", "&")) }
                if (iframe != null && iframe.startsWith("http")) {
                    servers += shortHost(iframe) to iframe
                }
            }
            debug.append(" servers=").append(servers.size)

            // Verified scrapable hosts first (anafast raw m3u8,
            // vidspeed packed JS), then the rest; cap the count.
            val ordered = servers.sortedBy { hostPriority(it.second) }.take(8)
            for ((serverName, embed) in ordered) {
                val label = "$serverName (${shortHost(embed)})"
                val lower = embed.lowercase()
                if (lower.contains(".m3u8") || lower.contains(".mp4")) {
                    emitStream(label, embed, detailUrl, sink, seen)
                } else {
                    scrapeOrExtractor(
                        embed, detailUrl, label, subtitleCallback, sink, seen, debug
                    )
                }
            }
        } catch (e: Exception) {
            debug.append(" EXC ").append(e.javaClass.simpleName).append(": ")
                .append(e.message?.take(100))
        }
        val emitted = sink.flush(callback)
        debug.append(" links=").append(emitted)
        if (emitted == 0) {
            callback(
                newExtractorLink(name, debug.toString(), data, ExtractorLinkType.VIDEO) {
                    this.referer = enc(data)
                }
            )
        }
        return true
    }

    private fun hostPriority(url: String): Int {
        val host = shortHost(url)
        return when {
            host.contains("anafast") -> 0
            host.contains("vidspeed") -> 1
            host.contains("luluvid") || host.contains("lulu") -> 2
            host.contains("fastream") || host.contains("kraken") -> 3
            host.contains("abyss") || host.contains("turbovid") -> 5
            else -> 4
        }
    }

    /** Scrape the embed ourselves first; built-in extractors only as
     *  fallback, with their links collected and bucketed/filtered. */
    private suspend fun scrapeOrExtractor(
        embed: String,
        referer: String,
        label: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        sink: LinkSink,
        seen: MutableSet<String>,
        debug: StringBuilder
    ): Int {
        var count = scrapeEmbed(embed, referer, label, sink, seen, debug, 0)
        if (count == 0) {
            val collected = mutableListOf<ExtractorLink>()
            runCatching {
                loadExtractor(embed, enc(referer), subtitleCallback) { collected += it }
            }
            count += expandLinks(label, collected, referer, sink, seen)
        }
        return count
    }

    /**
     * Fetch an embed page and pull direct .m3u8/.mp4 URLs out of the
     * raw HTML and any Dean Edwards packed JS. Follows one nested
     * iframe / JS redirect when nothing is found. The embed page
     * itself is never emitted as a video link.
     */
    private suspend fun scrapeEmbed(
        embed: String,
        referer: String,
        label: String,
        sink: LinkSink,
        seen: MutableSet<String>,
        debug: StringBuilder,
        depth: Int
    ): Int {
        val resp = runCatching { app.get(embed, referer = enc(referer)) }.getOrNull()
            ?: return 0
        val html: String = resp.text
        var emitted = 0
        val texts = mutableListOf(html)
        unpackPacked(html)?.let { texts += it }
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                var url: String = m.value.replace("\\/", "/")
                    .replace("&amp;", "&")
                    .trimEnd('\\', '"', '\'', ')')
                if (url.startsWith("//")) url = "https:$url"
                if (url.contains("googleads") || url.contains("doubleclick")) continue
                emitted += emitStream(label, url, embed, sink, seen)
            }
        }
        if (emitted == 0 && depth < 2) {
            val redirect: String? = JS_REDIRECT_REGEX.find(html)?.groupValues?.get(1)
            val iframe: String? = resp.document.selectFirst("iframe[src]")
                ?.attr("src")?.let { fixUrlNull(it.replace("&amp;", "&")) }
            val next: String? = redirect?.let { fixUrlNull(it) } ?: iframe
            if (next != null && next != embed &&
                !next.contains("youtube.com") && !next.contains("google")
            ) {
                emitted += scrapeEmbed(
                    next, embed, label, sink, seen, debug, depth + 1
                )
            }
        }
        debug.append(" scrape:").append(shortHost(embed)).append("=")
            .append(resp.code).append("/").append(emitted)
        return emitted
    }

    private fun shortHost(url: String): String =
        url.substringAfter("://").substringBefore("/").substringBefore(":")
            .removePrefix("www.").substringBefore(".")
            .ifBlank { name }

    /**
     * Expand links collected from loadExtractor under the same rule:
     * HLS goes through [emitStream]; direct links are bucketed by
     * their known quality; >760 and unknown-quality links are
     * buffered as fallbacks only.
     */
    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        sink: LinkSink,
        seen: MutableSet<String>
    ): Int {
        var handled = 0
        for (link in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                handled += emitStream(
                    label, link.url, link.referer.ifBlank { fallbackReferer },
                    sink, seen, link.headers,
                    if (link.quality > 0) link.quality else 0,
                    link.extractorData, link.audioTracks
                )
            } else if (seen.add(link.url)) {
                val known = link.quality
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
                        known, makeLink("$label ${known}p (fallback)", known)
                    )
                    else -> sink.addFallback(
                        0, makeLink("$label Auto (fallback)", 0)
                    )
                }
                handled++
            }
        }
        return handled
    }

    /**
     * Buffer a stream under the 360/480/720-only rule. HLS masters
     * with parseable variants emit NO Auto link: one link per bucket
     * (<=420->360, 421-600->480, 601-760->720), >760 variants
     * dropped. A master with no parseable variants is bucketed by
     * [qualityHint] when known, else buffered as "Auto (fallback)";
     * a master whose variants are all >760 buffers its lowest
     * variant as "(fallback)". Fallbacks flush (single lowest only)
     * if the title ends up with no bucketed link (see [LinkSink]).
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
        audioTracks: List<AudioFile> = emptyList()
    ): Int {
        if (!seen.add(streamUrl)) return 0
        val safeHeaders = headers.mapValues { (k, v) ->
            if (k.equals("Referer", ignoreCase = true)) enc(v) else v
        }
        val isM3u8 = streamUrl.lowercase().contains(".m3u8")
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
                    qualityHint,
                    makeLink(
                        "$label ${qualityHint}p (fallback)", streamUrl,
                        ExtractorLinkType.VIDEO, qualityHint
                    )
                )
                else -> sink.addFallback(
                    0,
                    makeLink(
                        "$label Auto (fallback)", streamUrl,
                        ExtractorLinkType.VIDEO, 0
                    )
                )
            }
            return 1
        }
        val playlist: String? = runCatching {
            app.get(streamUrl, referer = enc(referer), headers = safeHeaders).text
        }.getOrNull()
        val variants = mutableListOf<Pair<Int, String>>()
        if (playlist != null && playlist.contains("#EXT-X-STREAM-INF")) {
            val lines = playlist.lines()
            for (i in lines.indices) {
                val line = lines[i].trim()
                // Skip I-FRAME variants: only real stream variants.
                if (!line.startsWith("#EXT-X-STREAM-INF")) continue
                val height: Int = Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val uri: String = lines.drop(i + 1).firstOrNull {
                    it.isNotBlank() && !it.startsWith("#")
                }?.trim() ?: continue
                val resolved: String = runCatching {
                    java.net.URL(java.net.URL(streamUrl), uri).toString()
                }.getOrNull() ?: continue
                variants += height to resolved
            }
        }
        val distinctVariants = variants.distinctBy { it.second }
        distinctVariants.forEach { seen.add(it.second) }
        if (distinctVariants.isEmpty()) {
            val bucket = bucketOf(qualityHint)
            when {
                bucket != null -> sink.addBucketed(
                    label, bucket,
                    makeLink("$label ${bucket}p", streamUrl, ExtractorLinkType.M3U8, bucket)
                )
                qualityHint > 760 -> sink.addFallback(
                    qualityHint,
                    makeLink(
                        "$label ${qualityHint}p (fallback)", streamUrl,
                        ExtractorLinkType.M3U8, qualityHint
                    )
                )
                else -> sink.addFallback(
                    0,
                    makeLink(
                        "$label Auto (fallback)", streamUrl,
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
                lowest.first,
                makeLink(
                    "$label ${lowest.first}p (fallback)", lowest.second,
                    ExtractorLinkType.M3U8, lowest.first
                )
            )
            return 1
        }
        for (bucket in byBucket.keys.sorted()) {
            val variantUrl: String = byBucket.getValue(bucket).minWithOrNull(
                compareBy<Pair<Int, String>>(
                    { if (it.first >= bucket) it.first - bucket else bucket - it.first },
                    { it.first }
                )
            )!!.second
            sink.addBucketed(
                label, bucket,
                makeLink("$label ${bucket}p", variantUrl, ExtractorLinkType.M3U8, bucket)
            )
        }
        return 1
    }

    /**
     * Dean Edwards packed-JS unpacking by index parsing (escaped
     * quotes break a single regex over the whole block). Tries EVERY
     * .split('|') occurrence: some hosts (vidspeed/uqload style)
     * carry an unrelated earlier split('|') before the real block.
     */
    private fun unpackPacked(html: String): String? {
        val out = StringBuilder()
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
            out.append(payload).append('\n')
        }
        return out.toString().takeIf { it.isNotBlank() }
    }

    private fun isAdult(text: String): Boolean =
        text.contains("+18") || text.contains("للكبار فقط") ||
            text.contains("18+", ignoreCase = true)

    private fun typeOf(rawTitle: String, path: String): TvType = when {
        rawTitle.contains("انمي") || rawTitle.contains("أنمي") -> TvType.Anime
        path.startsWith("/series/") || rawTitle.contains("مسلسل") ||
            EPISODE_REGEX.containsMatchIn(rawTitle) -> TvType.TvSeries
        else -> TvType.Movie
    }

    private fun seasonNumberOf(text: String): Int? {
        Regex("""الموسم\s*(\d+)""").find(text)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { return it }
        val ordinals = listOf(
            "الاول" to 1, "الأول" to 1, "الثاني" to 2, "الثالث" to 3,
            "الرابع" to 4, "الخامس" to 5, "السادس" to 6, "السابع" to 7,
            "الثامن" to 8, "التاسع" to 9, "العاشر" to 10
        )
        val seasonPart = text.substringAfter("الموسم", "")
        return ordinals.firstOrNull { seasonPart.contains(it.first) }?.second
    }

    private fun cleanTitle(raw: String): String {
        var title = raw.trim()
        title = title.replace(Regex("""^(مشاهدة|مشاهد)\s+"""), "")
        title = title.replace(Regex("""^(فيلم|مسلسل|انمي|أنمي|برنامج)\s+"""), "")
        title = title.replace(Regex("""\s+الحلقة\s+\d+.*$"""), "")
        title = title.replace(
            Regex(
                """\s+الموسم\s+(الاول|الأول|الثاني|الثالث|الرابع|الخامس|السادس|السابع|الثامن|التاسع|العاشر|\d+)(\s+.*)?$"""
            ), ""
        )
        title = title.replace(
            Regex("""\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل|HD|اون\s*لاين|أونلاين)(\s+.*)?$"""),
            ""
        )
        title = title.replace(Regex("""\s+\d{4}\s*$"""), "")
        title = title.replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
        title = title.replace(
            Regex("""\s+(مترجم|مترجمة|مدبلج|مدبلجة)\s*$"""), ""
        )
        return title.trim().ifEmpty { raw.trim() }
    }

    companion object {
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*\(?(\d+)\)?""")
        // li.Hoverable onclick="loadIframe(this, &quot;<embed>&quot;);"
        // followed by <i ...></i> ServerName
        private val SERVER_REGEX = Regex(
            """loadIframe\(this,\s*(?:&quot;|")([^"&]+)(?:&quot;|")\)[^>]*>\s*<i[^>]*></i>\s*([^<]+)"""
        )
        private val JS_REDIRECT_REGEX =
            Regex("""window\.location\.href\s*=\s*'([^']+)'""")
        private val STREAM_URL_REGEX =
            Regex("""(?:https?:)?//[^\s"'<>\\]+\.(?:m3u8|mp4|mkv)(?:\?[^\s"'<>\\]*)?""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
    }
}

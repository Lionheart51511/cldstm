package com.egybest2

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * EgyBest2 (egybeest.com) — inspected live 2026-12-13; same template/resolve flow as EgyDead, verified with curl, raw HTML accessible.
 *
 * - Cards: a.show-card > img (poster src) + p.title + span.categ + span.ep.
 * - Detail URLs: /film/<slug> movies, /episode/<slug>, /season/<slug>,
 *   /series/<slug>. Watch button -> /watch/<slug>, download -> /download/.
 * - Search: /search?s=<query>. Pagination: ?page=<n>.
 * - Watch page lists servers (earnvids, vinovo, uqload, voe, doodstream…)
 *   as buttons with data-token; page JS holds watchResolveKey + csrfToken.
 *   POST /watch/resolve {key, token, human_signal:null} with X-CSRF-TOKEN
 *   returns {"ok":true,"url":"/m/<hash>"}; that page iframes the real embed.
 *   Verified end-to-end with curl before writing this.
 */
class EgyBest2Provider : MainAPI() {
    override var mainUrl = "https://egybeest.com"
    override var name = "egybest_2_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "احدث الاضافات",
        "$mainUrl/category/افلام-اجنبي" to "أفلام أجنبي",
        "$mainUrl/category/افلام-عربي" to "أفلام عربي",
        "$mainUrl/category/مسلسلات-اجنبي" to "مسلسلات أجنبي",
        "$mainUrl/category/مسلسلات-عربي" to "مسلسلات عربي",
        "$mainUrl/category/افلام-انمي" to "أفلام أنمي",
        "$mainUrl/category/مسلسلات-انمي" to "مسلسلات أنمي",
        "$mainUrl/category/افلام-هندي" to "أفلام هندي",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else "${request.data}?page=$page"
        val document = app.get(url, referer = "$mainUrl/").document
        val items = document.parseCards()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/search?s=" + URLEncoder.encode(query, "UTF-8")
        val document = app.get(url, referer = "$mainUrl/").document
        val q = query.lowercase().trim()
        val words = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return document.parseCards().sortedByDescending { r ->
            val name = r.name.lowercase()
            (if (name.contains(q)) 100 else 0) + words.count { name.contains(it) } * 10
        }
    }

    private fun Document.parseCards(): List<SearchResponse> {
        return select("a.show-card[href]").mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = fixUrlNull(attr("href"))?.takeIf { it.startsWith(mainUrl) } ?: return null
        val img = selectFirst("img")
        val rawTitle = selectFirst("p.title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val poster: String? = img?.let { el: Element ->
            val ds: String = el.attr("data-src")
            val s: String = el.attr("src")
            fixUrlNull(ds.takeIf { it.isNotBlank() } ?: s)
        }
        val categ = selectFirst("span.categ")?.text().orEmpty()
        val title = cleanTitle(rawTitle)
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()

        return when (typeOf(rawTitle, href, categ)) {
            TvType.Anime -> newTvSeriesSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
                this.year = year
            }
            TvType.TvSeries -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
            }
            else -> newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, referer = "$mainUrl/").document
        val rawTitle = document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: url.substringAfterLast('/')
        val title = cleanTitle(rawTitle)
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
        val plot = document.selectFirst("meta[name=description]")?.attr("content")
            ?.substringAfter(": ", "")?.trim()?.takeIf { it.length > 20 }
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")
                ?.trim()?.takeIf { it.isNotEmpty() }
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            ?: document.selectFirst("a[href*=/release-year/]")?.text()
                ?.let { YEAR_REGEX.find(it)?.value?.toIntOrNull() }
        val tags = document.select("a[href*=/genre/], a[href*=/category/]")
            .map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
        val recommendations = document.parseCards().filter { it.url != url }
        val plotWithDebug = plot

        // Episode links on season/series/episode pages.
        val episodeLinks = document.select("a[href*=/episode/]")
            .mapNotNull { el ->
                val href: String = fixUrlNull(el.attr("href")) ?: return@mapNotNull null
                val text = el.text().trim()
                val epNum = EPISODE_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
                    ?: EPISODE_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull()
                Triple(href, text, epNum)
            }
            .distinctBy { it.first }
            .filter { it.first != url || url.contains("/episode/") }

        val isSeries = url.contains("/episode/") || url.contains("/season/") ||
            url.contains("/series/") || episodeLinks.size > 1

        // Series page lists seasons only; fetch each season for its episodes.
        val seasonEpisodes = mutableListOf<Triple<String, String, Int?>>()
        val seasonOf = mutableMapOf<String, Int>()
        if (url.contains("/series/")) {
            val seasonLinks = document.select("a[href*=/season/]")
                .mapNotNull { el: Element -> fixUrlNull(el.attr("href")) }
                .distinct()
            for (seasonUrl in seasonLinks) {
                val seasonNum = seasonNumberOf(seasonUrl)
                val seasonDoc = runCatching {
                    app.get(seasonUrl, referer = "$mainUrl/").document
                }.getOrNull() ?: continue
                seasonDoc.select("a[href*=/episode/]").forEach { el ->
                    val href: String = fixUrlNull(el.attr("href")) ?: return@forEach
                    val text = el.text().trim()
                    val epNum = EPISODE_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
                        ?: EPISODE_REGEX.find(href)?.groupValues?.get(1)?.toIntOrNull()
                    if (seasonEpisodes.none { it.first == href }) {
                        seasonEpisodes += Triple(href, text, epNum)
                        if (seasonNum != null) seasonOf[href] = seasonNum
                    }
                }
            }
        }
        val allEpisodeLinks = if (seasonEpisodes.isNotEmpty()) seasonEpisodes else episodeLinks

        return if (isSeries) {
            val episodes = if (allEpisodeLinks.isNotEmpty()) {
                allEpisodeLinks.map { (href, text, epNum) ->
                    newEpisode(href) {
                        this.name = text.takeIf { it.isNotEmpty() } ?: epNum?.let { "الحلقة $it" }
                        this.episode = epNum
                        this.season = seasonOf[href] ?: seasonNumberOf(href) ?: seasonNumberOf(url)
                        this.posterUrl = poster
                    }
                }.sortedWith(
                    compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE })
                )
            } else {
                listOf(newEpisode(url) { this.name = title; this.posterUrl = poster })
            }
            val type = if (rawTitle.contains("انمي") || url.contains("انمي")) {
                TvType.Anime
            } else {
                TvType.TvSeries
            }
            newTvSeriesLoadResponse(title, url, type, episodes) {
                this.posterUrl = poster
                this.plot = plotWithDebug
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plotWithDebug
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

    private suspend fun debugReport(data: String): String {
        val sb = StringBuilder("DEBUG: ")
        try {
            val detail = app.get(data, referer = "$mainUrl/").document
            val watchUrl = detail.selectFirst("a[href*=/watch/]")?.attr("href")
                ?.let { fixUrlNull(it) }
                ?: data.replace("/episode/", "/watch/").replace("/film/", "/watch/")
            sb.append("watch=").append(watchUrl.substringAfter(mainUrl)).append(" ")
            val watchResponse = app.get(watchUrl, referer = enc(data))
            val html = watchResponse.text
            val resolveKey = RESOLVE_KEY_REGEX.find(html)?.groupValues?.get(1)
            val csrf = CSRF_REGEX.find(html)?.groupValues?.get(1)
            val tokens = watchResponse.document
                .select("button.btn-server[data-token]")
                .map { it.attr("data-token") }.filter { it.isNotBlank() }
            sb.append("code=").append(watchResponse.code)
                .append(" key=").append(resolveKey != null)
                .append(" csrf=").append(csrf != null)
                .append(" tokens=").append(tokens.size).append(" ")
            if (resolveKey != null && csrf != null && tokens.isNotEmpty()) {
                val resolved = app.post(
                    "$mainUrl/watch/resolve",
                    referer = enc(watchUrl),
                    cookies = watchResponse.cookies,
                    headers = mapOf(
                        "Accept" to "application/json",
                        "X-CSRF-TOKEN" to csrf,
                        "X-Requested-With" to "XMLHttpRequest"
                    ),
                    json = mapOf(
                        "key" to resolveKey,
                        "token" to tokens.first(),
                        "human_signal" to null
                    )
                )
                sb.append("resolveCode=").append(resolved.code)
                    .append(" resp=").append(resolved.text.take(80)).append(" ")
                val path = RESOLVED_URL_REGEX.find(resolved.text)?.groupValues?.get(1)
                if (path != null) {
                    val mirror = app.get(
                        fixUrl(path), referer = enc(watchUrl),
                        cookies = watchResponse.cookies
                    )
                    val embed = mirror.document.selectFirst("iframe[src]")
                        ?.attr("src")?.let { fixUrlNull(it) }
                    sb.append("embed=").append(embed).append(" ")
                    if (embed != null) {
                        val page = app.get(embed, referer = enc(watchUrl))
                        sb.append("embedCode=").append(page.code)
                            .append(" len=").append(page.text.length)
                            .append(" packed=").append(page.text.contains(".split('|')"))
                            .append(" ")
                        val unpacked = unpackPacked(page.text)
                        sb.append("unpacked=").append(unpacked?.length ?: -1).append(" ")
                        val streams = STREAM_URL_REGEX.findAll(
                            (unpacked ?: "") + page.text
                        ).map { it.value }.distinct().toList()
                        sb.append("streams=").append(streams.size)
                            .append(" first=").append(streams.firstOrNull()?.take(90))
                    }
                }
            }
        } catch (e: Exception) {
            sb.append("EXC ").append(e.javaClass.simpleName).append(": ")
                .append(e.message?.take(100))
        }
        return sb.toString()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val detail = app.get(data, referer = "$mainUrl/").document
        val watchUrl = detail.selectFirst("a[href*=/watch/]")?.attr("href")
            ?.let { fixUrlNull(it) }
            ?: data.replace("/episode/", "/watch/").replace("/film/", "/watch/")

        val watchResponse = app.get(watchUrl, referer = enc(data))
        val watch = watchResponse.document
        val html = watch.html()
        val resolveKey = RESOLVE_KEY_REGEX.find(html)?.groupValues?.get(1)
        val csrf = CSRF_REGEX.find(html)?.groupValues?.get(1)
        val servers = watch.select("button.btn-server[data-token]")
            .map { btn: Element ->
                btn.text().trim().ifBlank { "سيرفر" } to btn.attr("data-token")
            }
            .filter { it.second.isNotBlank() }
            .distinctBy { it.second }
        val tokens = servers.map { it.second }

        val embeds = linkedMapOf<String, String>() // embed url -> server name
        debugLog.clear()
        var debugResponse: String? = null
        if (resolveKey != null && csrf != null) {
            for ((serverName, token) in servers) {
                // Try several request shapes; the site JS sends JSON with a
                // human_signal snapshot, but null worked in manual testing.
                val bodies: List<suspend () -> String?> = listOf(
                    {
                        runCatching {
                            app.post(
                                "$mainUrl/watch/resolve",
                                headers = mapOf(
                                    "Accept" to "application/json",
                                    "Content-Type" to "application/json",
                                    "X-CSRF-TOKEN" to csrf,
                                    "X-Requested-With" to "XMLHttpRequest",
                                ),
                                cookies = watchResponse.cookies,
                                referer = enc(watchUrl),
                                json = mapOf<String, Any?>(
                                    "key" to resolveKey,
                                    "token" to token,
                                    "human_signal" to mapOf(
                                        "pointer" to 5, "click" to 2, "touch" to 1,
                                        "scroll" to 3, "key" to 0,
                                    ),
                                ),
                            ).text
                        }.getOrNull()
                    },
                    {
                        runCatching {
                            app.post(
                                "$mainUrl/watch/resolve",
                                headers = mapOf(
                                    "Accept" to "application/json",
                                    "X-CSRF-TOKEN" to csrf,
                                    "X-Requested-With" to "XMLHttpRequest",
                                ),
                                referer = enc(watchUrl),
                                data = mapOf(
                                    "key" to resolveKey,
                                    "token" to token,
                                    "_token" to csrf,
                                ),
                            ).text
                        }.getOrNull()
                    },
                )
                var path: String? = null
                for (body in bodies) {
                    val resolved = body() ?: continue
                    if (debugResponse == null) debugResponse = resolved.take(120)
                    path = RESOLVED_URL_REGEX.find(resolved)?.groupValues?.get(1)
                        ?.replace("\\/", "/")
                    if (path != null) break
                }
                if (path == null) continue
                val mirror = runCatching {
                    app.get(fixUrl(path), referer = enc(watchUrl), cookies = watchResponse.cookies)
                        .document
                }.getOrNull() ?: continue
                mirror.select("iframe[src]").forEach { frame ->
                    fixUrlNull(frame.attr("src"))?.let { embeds[it] = serverName }
                }
            }
        }

        val seenStreams = linkedSetOf<String>()
        val stats = Stats()
        val succeededIds = mutableSetOf<String>()
        for ((embed, serverName) in embeds) {
            fileIdOf(embed)?.let { succeededIds += it }
            val lower = embed.lowercase()
            when {
                lower.contains(".m3u8") || lower.contains(".mp4") -> {
                    if (seenStreams.add(embed)) {
                        emitStream(
                            serverName, embed, watchUrl, callback,
                            seenStreams, stats, null
                        )
                        found = true
                    }
                }
                else -> {
                    // Scrape first: some built-in extractors claim these
                    // hosts but emit unplayable links.
                    if (scrapeEmbed(
                            embed, serverName, watchUrl, callback,
                            seenStreams, stats, null, 0
                        ) > 0
                    ) {
                        found = true
                    } else if (runCatching {
                            loadExtractor(embed, enc(watchUrl), subtitleCallback, callback)
                        }.getOrDefault(false)
                    ) {
                        found = true
                    }
                }
            }
        }

        // Download-page hosts as EXTRA sources after watch servers.
        // /download/<slug> lists 720/480 sections; anchor text carries
        // host + quality; hrefs are session-bound expiring /m/<48hex>
        // resolvers (404 "انتهت صلاحية الرابط" without the download
        // page's cookies), so reuse those cookies immediately.
        try {
            val downloadUrl = detail.selectFirst("a[href*=/download/]")
                ?.attr("href")?.let { fixUrlNull(it) }
                ?: watchUrl.replace("/watch/", "/download/")
            val dlResponse = app.get(downloadUrl, referer = enc(data))
            data class DlLink(val host: String, val quality: Int, val url: String)
            val dlLinks = dlResponse.document.select("a[href*=/m/]")
                .mapNotNull { a: Element ->
                    val href: String = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
                    if (!Regex("""/m/[0-9a-f]{32,}""").containsMatchIn(href)) {
                        return@mapNotNull null
                    }
                    val text = a.text().trim()
                    val quality = Regex("""(\d{3,4})\s*$""").find(text)
                        ?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    val host = text.replace(Regex("""\d{3,4}\s*$"""), "")
                        .trim().trim('.').ifBlank { "تحميل" }
                    DlLink(host, quality, href)
                }
                .distinctBy { it.url }
            val preferred = listOf(
                "vinovo", "voe", "uqload", "streamtape", "doodstream",
                "fastvid", "fastved", "mixdrop", "m1xdrop", "hexload",
                "savefiles", "content"
            )
            val chosen = dlLinks
                .groupBy { it.quality }
                .values.flatMap { group ->
                    group.sortedBy { link ->
                        preferred.indexOfFirst { link.host.contains(it) }
                            .let { if (it < 0) 99 else it }
                    }.take(8)
                }
                .sortedByDescending { it.quality }
            for (link in chosen) {
                stats.downloadTried++
                val resolved = runCatching {
                    app.get(
                        link.url, referer = enc(downloadUrl),
                        cookies = dlResponse.cookies
                    )
                }.getOrNull() ?: continue
                val finalUrl: String = resolved.url
                if (resolved.code !in 200..299 ||
                    finalUrl.contains("egybeest.com")
                ) continue
                val fid = fileIdOf(finalUrl)
                if (fid != null && fid in succeededIds) continue
                var emitted = 0
                for (candidate in embedVariantsOf(finalUrl)) {
                    emitted = scrapeEmbed(
                        candidate, link.host, downloadUrl, callback,
                        seenStreams, stats, link.quality, 0
                    )
                    if (emitted > 0) break
                }
                if (emitted > 0) {
                    found = true
                    stats.downloadFound++
                } else if (runCatching {
                        loadExtractor(
                            finalUrl, enc(downloadUrl), subtitleCallback, callback
                        )
                    }.getOrDefault(false)
                ) {
                    found = true
                    stats.downloadFound++
                }
            }
        } catch (e: Exception) {
            debugLog += "dlExc=" + e.javaClass.simpleName
        }

        if (!found) {
            val report = debugReport(data) +
                " servers=" + tokens.size +
                " embeds=" + embeds.size +
                " hosts=" + embeds.keys.map {
                    it.substringAfter("://").substringBefore("/")
                }.distinct().joinToString(",") +
                " watchTried=" + embeds.size +
                " mastersSplit=" + stats.masters +
                " variants=" + stats.variants +
                " dlTried=" + stats.downloadTried +
                " dlFound=" + stats.downloadFound +
                " " + debugLog.joinToString(" | ")
            callback(
                newExtractorLink(name, report, watchUrl, ExtractorLinkType.VIDEO) {
                    this.referer = enc(watchUrl)
                }
            )
            return true
        }
        return found
    }


    /** Fetch an embed page and pull direct m3u8/mp4 URLs out of its scripts,
     *  including Dean Edwards packed JS used by earnvids/fastvid-style hosts. */
    private suspend fun scrapeEmbed(
        embed: String,
        label: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        seenStreams: MutableSet<String>,
        stats: Stats,
        downloadQuality: Int?,
        depth: Int
    ): Int {
        val resp = runCatching { app.get(embed, referer = enc(referer)) }.getOrNull()
        if (resp == null) {
            debugLog += "scrape ${embed.substringAfter("://").substringBefore("/")} ERR"
            return 0
        }
        val html = resp.text
        debugLog += "scrape ${embed.substringAfter("://").substringBefore("/")} " +
            "code=${resp.code} len=${html.length} packed=${html.contains(".split('|')")}"
        if (resp.code !in 200..299) return 0
        val texts = mutableListOf(html)
        unpackPacked(html)?.let { texts += it }
        var emitted = 0
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val url = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')')
                if (!seenStreams.add(url)) continue
                emitted += emitStream(
                    label, url, embed, callback, seenStreams,
                    stats, downloadQuality
                )
            }
        }
        debugLog += "streams=$emitted"
        if (emitted == 0 && depth < 1) {
            val nested = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
                .findAll(html)
                .map { it.groupValues[1].replace("\\/", "/") }
                .filter { it.startsWith("http") && !it.contains("egybeest.com") }
                .distinct().toList()
            for (n in nested) {
                emitted += scrapeEmbed(
                    n, label, embed, callback, seenStreams,
                    stats, downloadQuality, depth + 1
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

    private fun hostOf(url: String): String =
        url.substringAfter("://", "").substringBefore("/").substringBefore("?")

    private fun fileIdOf(url: String): String? =
        Regex("""(?:embed[-/]|/d/|/e/|/f/)([A-Za-z0-9]{6,})""").find(url)?.groupValues?.get(1)

    /** Download file-page URL -> likely embed URL forms, original last. */
    private fun embedVariantsOf(url: String): List<String> {
        val out = linkedSetOf<String>()
        val id = fileIdOf(url)
        if (id != null) {
            val origin = url.substringBefore("://") + "://" + hostOf(url)
            out += "$origin/e/$id"
            out += "$origin/embed-$id.html"
            out += "$origin/embed/$id"
        }
        out += url
        return out.toList()
    }

    /**
     * Emit a stream link. For HLS masters: original as "Auto" first
     * (the v1 working link), then one link per #EXT-X-STREAM-INF variant
     * labeled with its height, highest first, max 6.
     * downloadQuality: null = watch server; >0 = download section quality.
     */
    private suspend fun emitStream(
        label: String,
        streamUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        seenStreams: MutableSet<String>,
        stats: Stats,
        downloadQuality: Int?
    ): Int {
        val isM3u8 = streamUrl.lowercase().contains(".m3u8")
        val autoName = if (downloadQuality != null && downloadQuality > 0) {
            "$label ${downloadQuality}p (تحميل) Auto"
        } else {
            "$label Auto"
        }
        callback(
            newExtractorLink(
                name, autoName, streamUrl,
                if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = enc(referer)
                if (downloadQuality != null && downloadQuality > 0) {
                    this.quality = downloadQuality
                }
            }
        )
        if (!isM3u8) return 1
        var emitted = 1
        val playlist = runCatching {
            app.get(streamUrl, referer = enc(referer)).text
        }.getOrNull() ?: return emitted
        if (!playlist.contains("#EXT-X-STREAM-INF")) return emitted
        stats.masters++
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
            if (!seenStreams.add(variantUrl)) continue
            val variantName = if (downloadQuality != null) {
                "$label ${height}p (تحميل)"
            } else {
                "$label ${height}p"
            }
            callback(
                newExtractorLink(
                    name, variantName, variantUrl, ExtractorLinkType.M3U8
                ) {
                    this.referer = enc(referer)
                    this.quality = height
                }
            )
            stats.variants++
            emitted++
        }
        return emitted
    }

    private fun unpackPacked(html: String): String? {
        // Try every .split('|') occurrence: some hosts put a fake one first.
        var searchFrom = 0
        while (true) {
            val splitIdx = html.indexOf(".split('|')", searchFrom)
            if (splitIdx < 0) return null
            searchFrom = splitIdx + 1
            val result = unpackAt(html, splitIdx)
            if (result != null && STREAM_URL_REGEX.containsMatchIn(result)) return result
            if (result != null && html.indexOf(".split('|')", searchFrom) < 0) return result
        }
    }

    private fun unpackAt(html: String, splitIdx: Int): String? {
        val marker = Regex("""',(\d+),(\d+),'""").findAll(html.substring(0, splitIdx)).lastOrNull()
            ?: return null
        val radix = marker.groupValues[1].toIntOrNull() ?: return null
        val count = marker.groupValues[2].toIntOrNull() ?: return null
        val words = html.substring(marker.range.last + 1, splitIdx - 1).split('|')
        val payloadStart = html.lastIndexOf("}('", marker.range.first)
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

    private fun seasonNumberOf(text: String): Int? {
        val decoded = runCatching {
            java.net.URLDecoder.decode(text, "UTF-8")
        }.getOrDefault(text)
        val ordinals = mapOf(
            "الأول" to 1, "الاول" to 1, "الثاني" to 2, "الثالث" to 3,
            "الرابع" to 4, "الخامس" to 5, "السادس" to 6, "السابع" to 7,
            "الثامن" to 8, "التاسع" to 9, "العاشر" to 10
        )
        val m = Regex("""الموسم\s+(\S+)""").find(decoded) ?: return null
        val w = m.groupValues[1].trim('-', ' ')
        return w.toIntOrNull() ?: ordinals[w]
    }

    private fun typeOf(rawTitle: String, href: String, categ: String): TvType {
        val text = rawTitle + " " + categ
        return when {
            text.contains("انمي") -> TvType.Anime
            href.contains("/episode/") || href.contains("/season/") ||
                href.contains("/series/") || text.contains("مسلسل") ||
                text.contains("برنامج") -> TvType.TvSeries
            else -> TvType.Movie
        }
    }

    private fun cleanTitle(raw: String): String {
        var title = raw.trim()
        title = title.replace(Regex("""^(فيلم|مسلسل|برنامج|انمي|عرض)\s+"""), "")
        title = title.replace(Regex("""\s+الموسم\s+\S+.*$"""), "")
        title = title.replace(Regex("""\s+الحلقة\s+\d+.*$"""), "")
        title = title.replace(Regex("""\s+(اون لاين|أون لاين)\s*$"""), "")
        title = title.replace(Regex("""\s+(مترجم|مترجمة|مدبلج|مدبلجة)\s*$"""), "")
        title = title.replace(Regex("""\s+\d{4}\s*$"""), "")
        title = title.replace(Regex("""\s+(مترجم|مترجمة|مدبلج|مدبلجة)\s*$"""), "")
        return title.trim().ifEmpty { raw.trim() }
    }

    companion object {
        private val debugLog = mutableListOf<String>()
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val RESOLVE_KEY_REGEX = Regex("""watchResolveKey\s*=\s*"([^"]+)"""")
        private val CSRF_REGEX = Regex("""csrfToken\s*=\s*"([^"]+)"""")
        private val RESOLVED_URL_REGEX = Regex(""""url"\s*:\s*"([^"]+)"""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val PACKED_REGEX =
            Regex("""eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\(.*?\)\)""", RegexOption.DOT_MATCHES_ALL)
        private val PACKED_PARTS_REGEX =
            Regex("""\}\('(.*)',(\d+),(\d+),'([^']*)'\.split\('\|'\)""", RegexOption.DOT_MATCHES_ALL)
    }
}

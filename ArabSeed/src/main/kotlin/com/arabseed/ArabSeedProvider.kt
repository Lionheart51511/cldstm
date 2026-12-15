package com.arabseed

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
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * ArabSeed / MySeed (myseed.sbs since 2026-12-15; myseed.tv 301-redirects
 * there) — inspected
 * live 2026-12-13 from raw HTML with curl: no login, no paywall, no
 * Cloudflare hard gate on listing/detail/watch/download pages.
 *
 * - Cards: a.movie__block[title] > .post__image img (poster in src, some
 *   lazy ones in data-src); series sliders use .innov-series-card a + h3,
 *   related series use .series__box a[title] img[data-src].
 * - Sections: /recently/ /trend/ /category/<slug>/, 40 cards/page,
 *   pagination /page/<n>/. No anime category (404) -> Movie/TvSeries only.
 * - Search: /find/?word=<q>&type= returns movie + episode posts (24 on the
 *   inspected query). Episode posts link back to the parent /selary/<slug>/
 *   series page, which lists episodes in ul.episodes__list (40/page, more
 *   via a.myseed-more-episodes -> /selary/<slug>/page/<n>/). Episode slugs
 *   look like ...-s2-eps11/.
 * - Detail: h1.post__name, .poster__single img, .post__story plot,
 *   .info__area__ul metadata (genre/year/quality), watch+download buttons
 *   to <detail>/watch/ and <detail>/download/.
 * - Watch page: quality tabs .qualities__list li[data-quality] (480/720/
 *   1080 on the inspected film) and .servers__list li[data-post][data-server]
 *   [data-qu][data-link][data-server-name] for the first quality only
 *   (direct server /vids.php?t=<hash>, others m.myseed.pics/vid/?id=<b64
 *   embed>). Other qualities: POST /get__quality__servers/ {post_id,
 *   quality, csrf_token} -> {"html":"<li…>","server":"<first embed>"}.
 *   Each server resolves via POST /get__watch__server/ {post_id, quality,
 *   server, csrf_token} -> {"server":"<embed url>"}. csrf from
 *   main__obj.csrf__token, post_id from object__info.psot_id / data-post.
 *   Verified with curl: direct embed /vids.php?t= iframes
 *   d.myseed.tv/player-gateway.php which contains a plain .mp4 CDN URL;
 *   vidara.to/e/<code> exposes POST /api/stream {filecode} ->
 *   streaming_url master.m3u8; other hosts seen: bysezejataos.com (SPA),
 *   voe.sx (JS redirect stub). Tokens in /vids.php?t= expire (410 when
 *   stale), so every server is resolved fresh in loadLinks.
 * - Download page: .tab__inner[data-quality] a.download__item[href=/l/<b64>]
 *   (b64 target: d.arabseed.top/<id> direct, frdl.io, up-4ever.net).
 *   d.arabseed.top is XFileSharing: GET file page (hidden id/fname), POST
 *   op=download1, POST op=download2 -> direct .mp4 CDN link (verified).
 */
class ArabSeedProvider : MainAPI() {
    override var mainUrl = "https://myseed.sbs"
    override var name = "arabseed_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "$mainUrl/recently/" to "المضاف حديثًا",
        "$mainUrl/trend/" to "الأكثر مشاهدة",
        "$mainUrl/category/foreign-movies/" to "أفلام أجنبية",
        "$mainUrl/category/arabic-movies/" to "أفلام عربية",
        "$mainUrl/category/indian-movies/" to "أفلام هندية",
        "$mainUrl/category/dubbed-movies/" to "أفلام مدبلجة",
        "$mainUrl/category/animation-movies/" to "أفلام أنيميشن",
        "$mainUrl/category/foreign-series/" to "مسلسلات أجنبية",
        "$mainUrl/category/arabic-series/" to "مسلسلات عربية",
        "$mainUrl/category/turkish-series/" to "مسلسلات تركية",
        "$mainUrl/category/cartoon-series/" to "مسلسلات كرتون",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else request.data + "page/$page/"
        val document: Document = app.get(url, referer = "$mainUrl/").document
        val items = document.parseCards()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/find/?word=" + URLEncoder.encode(query, "UTF-8") + "&type="
        val document: Document = app.get(url, referer = "$mainUrl/").document
        val results = document.parseCards()
        // Rank: full-phrase title match first, then per-token matches.
        val q = query.trim().lowercase()
        val tokens = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return results.sortedByDescending { item ->
            val title = item.name.lowercase()
            var score = 0
            if (q.isNotEmpty() && title.contains(q)) score += 100
            for (token in tokens) if (title.contains(token)) score += 10
            if (item.type == TvType.Movie) score += 1
            score
        }
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val out = mutableListOf<SearchResponse>()
        for (el: Element in select("a.movie__block[href]")) {
            el.toSearchResponse(el.attr("title"))?.let { out += it }
        }
        for (card: Element in select(".innov-series-card")) {
            val a: Element = card.selectFirst("a[href]") ?: continue
            val title: String = card.selectFirst("h3")?.text()?.trim().orEmpty()
            a.toSearchResponse(title, card)?.let { out += it }
        }
        for (card: Element in select(".series__box")) {
            val a: Element = card.selectFirst("a[href]") ?: continue
            a.toSearchResponse(a.attr("title"), card)?.let { out += it }
        }
        return out.distinctBy { it.url }
    }

    private fun Element.toSearchResponse(
        rawTitleIn: String,
        posterScope: Element = this
    ): SearchResponse? {
        val href: String = fixUrlNull(attr("href"))?.takeIf { it.startsWith(mainUrl) }
            ?: return null
        if (href.contains("/category/") || href.contains("/actor/") ||
            href.contains("/genre/") || href.endsWith("/watch/") ||
            href.endsWith("/download/")
        ) return null
        val img: Element? = posterScope.selectFirst("img")
        val rawTitle = rawTitleIn.trim().ifBlank {
            img?.attr("alt")?.trim().orEmpty()
        }
        if (rawTitle.isBlank()) return null
        val poster: String? = img?.let { el: Element ->
            val ds: String = el.attr("data-src")
            val s: String = el.attr("src")
            fixUrlNull(ds.takeIf { it.isNotBlank() } ?: s)
        }
        val title = cleanTitle(rawTitle)
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        val isSeries = href.contains("/selary/") || EP_SLUG_REGEX.containsMatchIn(href) ||
            rawTitle.contains("مسلسل") || rawTitle.contains("الحلقة")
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

    override suspend fun load(url: String): LoadResponse {
        val document: Document = app.get(url, referer = "$mainUrl/").document
        if (url.contains("/selary/")) return loadSeries(url, document)

        val rawTitle = document.selectFirst("h1.post__name")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: url.substringAfterLast('/')
        val isEpisode = EP_SLUG_REGEX.containsMatchIn(url) ||
            EPISODE_REGEX.containsMatchIn(rawTitle)
        if (isEpisode) {
            // Episode post -> parent series page (shortest /selary/ link is
            // the base series; longer ones are per-season pages).
            val parent: String? = document.select("a[href*=/selary/]")
                .mapNotNull { el: Element -> fixUrlNull(el.attr("href")) }
                .distinct()
                .minByOrNull { it.length }
            if (parent != null) {
                val parentDoc: Document? = runCatching {
                    app.get(parent, referer = enc(url)).document
                }.getOrNull()
                if (parentDoc != null) return loadSeries(parent, parentDoc)
            }
            // Fallback: single-episode series so playback still works.
            val poster = detailPoster(document)
            return newTvSeriesLoadResponse(
                cleanTitle(rawTitle), url, TvType.TvSeries,
                listOf(newEpisode(url) {
                    this.name = rawTitle
                    this.posterUrl = poster
                })
            ) {
                this.posterUrl = poster
                this.plot = detailPlot(document)
                this.year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
                this.tags = detailTags(document)
                this.recommendations = document.parseCards().filter { it.url != url }
            }
        }

        val poster = detailPoster(document)
        return newMovieLoadResponse(cleanTitle(rawTitle), url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = detailPlot(document)
            this.year = document.selectFirst("a[href*=/release-year/]")?.text()
                ?.let { YEAR_REGEX.find(it)?.value?.toIntOrNull() }
                ?: YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            this.tags = detailTags(document)
            this.recommendations = document.parseCards().filter { it.url != url }
        }
    }

    private suspend fun loadSeries(url: String, firstDoc: Document): LoadResponse {
        val rawTitle = firstDoc.selectFirst("h1.post__name")?.text()?.trim()
            ?: firstDoc.selectFirst("h1")?.text()?.trim()
            ?: url.substringAfterLast('/')
        val poster = detailPoster(firstDoc)

        // Episodes: ul.episodes__list, 40/page, a.myseed-more-episodes next.
        val episodeUrls = linkedMapOf<String, String>() // href -> link text
        var doc: Document? = firstDoc
        var pages = 0
        while (doc != null && pages < 8) {
            pages++
            for (a: Element in doc.select("ul.episodes__list a[href]")) {
                val href: String = fixUrlNull(a.attr("href")) ?: continue
                if (href.endsWith("/watch/") || href.endsWith("/download/")) continue
                if (href !in episodeUrls) episodeUrls[href] = a.text().trim()
            }
            val next: String? = doc.selectFirst("a.myseed-more-episodes[href]")
                ?.let { el: Element -> fixUrlNull(el.attr("href")) }
            doc = if (next != null) {
                runCatching { app.get(next, referer = enc(url)).document }.getOrNull()
            } else null
        }

        val episodes = episodeUrls.map { (href, text) ->
            val slugMatch = EP_SLUG_REGEX.find(href)
            val season = slugMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val epNum = slugMatch?.groupValues?.get(2)?.toIntOrNull()
                ?: EPISODE_REGEX.find(text)?.groupValues?.get(1)?.toIntOrNull()
            newEpisode(href) {
                this.name = epNum?.let { "الحلقة $it" } ?: text.takeIf { it.isNotBlank() }
                this.season = season
                this.episode = epNum
                this.posterUrl = poster
            }
        }.sortedWith(
            compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE })
        )

        return newTvSeriesLoadResponse(
            cleanTitle(rawTitle), url, TvType.TvSeries,
            episodes.ifEmpty {
                listOf(newEpisode(url) { this.name = cleanTitle(rawTitle); this.posterUrl = poster })
            }
        ) {
            this.posterUrl = poster
            this.plot = detailPlot(firstDoc)
            this.year = firstDoc.selectFirst("a[href*=/release-year/]")?.text()
                ?.let { YEAR_REGEX.find(it)?.value?.toIntOrNull() }
                ?: YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            this.tags = detailTags(firstDoc)
            this.recommendations = firstDoc.parseCards().filter { it.url != url }
        }
    }

    private fun detailPoster(document: Document): String? =
        document.selectFirst(".poster__single img")?.let { el: Element ->
            val ds: String = el.attr("data-src")
            val s: String = el.attr("src")
            fixUrlNull(ds.takeIf { it.isNotBlank() } ?: s)
        } ?: document.selectFirst("meta[property=og:image]")?.attr("content")
            ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }

    private fun detailPlot(document: Document): String? =
        document.selectFirst(".post__story")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")
                ?.trim()?.takeIf { it.isNotEmpty() }

    private fun detailTags(document: Document): List<String> =
        document.select(".info__area__ul a[href*=/genre/]")
            .map { el: Element -> el.text().trim() }
            .filter { it.isNotEmpty() }
            .distinct()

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
                fallbacks.distinctBy { it.url }
            }
            out.forEach(callback)
            return out.size
        }
    }

    private data class ServerJob(
        val quality: Int,
        val serverIndex: String,
        val serverName: String,
        val dataLink: String?
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val debug = StringBuilder("DEBUG")
        // 360/480/720-only: collect into the sink, flush ordered at the
        // end; buffered fallbacks flush only if nothing bucketed exists.
        val sink = LinkSink()
        val seen = linkedSetOf<String>()
        try {
            val detailUrl = if (data.endsWith("/")) data else "$data/"
            val watchUrl = detailUrl + "watch/"
            val downloadUrl = detailUrl + "download/"

            val watchResponse = app.get(watchUrl, referer = enc(detailUrl))
            val watch: Document = watchResponse.document
            val watchHtml = watch.html()
            val csrf = CSRF_REGEX.find(watchHtml)?.groupValues?.get(1)
            val postId = POST_ID_REGEX.find(watchHtml)?.groupValues?.get(1)
                ?: watch.selectFirst(".servers__list li[data-post]")?.attr("data-post")
            val cookies = watchResponse.cookies
            debug.append(" watch=").append(watchResponse.code)
                .append(" csrf=").append(csrf != null)
                .append(" post=").append(postId)

            val allQualities = watch.select(".qualities__list li[data-quality]")
                .mapNotNull { el: Element -> el.attr("data-quality").toIntOrNull() }
                .distinct()
            // Skip >720 quality tabs BEFORE any AJAX/resolve when a lower
            // quality exists; keep them only as fallback when the title
            // has nothing <=720 at all.
            val lowerQualities = allQualities.filter { it <= 720 }
            val qualities = if (lowerQualities.isNotEmpty()) {
                lowerQualities
            } else {
                allQualities
            }
            val jobs = mutableListOf<ServerJob>()
            // Servers rendered in the initial HTML (first quality); the
            // same >720 skip applies to them before resolving.
            for (li: Element in watch.select(".servers__list li[data-server]")) {
                val qu = li.attr("data-qu").toIntOrNull() ?: continue
                if (lowerQualities.isNotEmpty() && qu > 720) continue
                jobs += ServerJob(
                    qu, li.attr("data-server"),
                    li.attr("data-server-name").ifBlank { li.text().trim() },
                    li.attr("data-link").takeIf { it.isNotBlank() }
                )
            }
            // Other qualities come from the quality-switch AJAX (already
            // filtered to <=720 above when a lower quality exists).
            val knownQualities = jobs.map { it.quality }.toSet()
            if (csrf != null && postId != null) {
                for (quality in qualities.filter { it !in knownQualities }) {
                    val resp = runCatching {
                        app.post(
                            "$mainUrl/get__quality__servers/",
                            headers = mapOf("X-Requested-With" to "XMLHttpRequest"),
                            cookies = cookies,
                            referer = enc(watchUrl),
                            data = mapOf(
                                "post_id" to postId,
                                "quality" to quality.toString(),
                                "csrf_token" to csrf
                            )
                        )
                    }.getOrNull() ?: continue
                    val htmlFragment = HTML_FIELD_REGEX.find(resp.text)
                        ?.groupValues?.get(1)?.let { unescapeJson(it) } ?: continue
                    val fragment: Document = Jsoup.parse(htmlFragment)
                    for (li: Element in fragment.select("li[data-server]")) {
                        jobs += ServerJob(
                            quality, li.attr("data-server"),
                            li.attr("data-server-name").ifBlank { li.text().trim() },
                            li.attr("data-link").takeIf { it.isNotBlank() }
                        )
                    }
                }
            }
            debug.append(" qualities=").append(allQualities)
                .append(" used=").append(qualities)
                .append(" servers=").append(jobs.size)

            // Lightest first (360/480/720), direct server (index 0) first
            // within a quality; the sink also flushes in bucket order.
            val orderedJobs = jobs.distinctBy { it.quality to it.serverIndex }
                .sortedWith(
                    compareBy<ServerJob> { it.quality }
                        .thenBy { it.serverIndex.toIntOrNull() ?: Int.MAX_VALUE }
                )
            var resolved = 0
            for (job in orderedJobs) {
                val embed = resolveServer(job, postId, csrf, cookies, watchUrl)
                    ?: job.dataLink?.let { fixUrlNull(it) }
                    ?: continue
                resolved++
                val label = job.serverName.ifBlank { shortHost(embed) }
                handleEmbed(
                    embed, watchUrl, cookies, label, job.quality,
                    subtitleCallback, sink, seen, debug
                )
            }
            debug.append(" resolved=").append(resolved)

            // Download-page sources as extra labeled links.
            downloadSources(
                downloadUrl, detailUrl, subtitleCallback, sink, seen, debug
            )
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

    /** POST /get__watch__server/ -> fresh embed URL (tokens expire). */
    private suspend fun resolveServer(
        job: ServerJob,
        postId: String?,
        csrf: String?,
        cookies: Map<String, String>,
        watchUrl: String
    ): String? {
        if (postId == null || csrf == null) return null
        val resp = runCatching {
            app.post(
                "$mainUrl/get__watch__server/",
                headers = mapOf("X-Requested-With" to "XMLHttpRequest"),
                cookies = cookies,
                referer = enc(watchUrl),
                data = mapOf(
                    "post_id" to postId,
                    "quality" to job.quality.toString(),
                    "server" to job.serverIndex,
                    "csrf_token" to csrf
                )
            )
        }.getOrNull() ?: return null
        val server = SERVER_FIELD_REGEX.find(resp.text)?.groupValues?.get(1)
            ?.let { unescapeJson(it) } ?: return null
        return fixUrlNull(server)
    }

    private suspend fun handleEmbed(
        embed: String,
        watchUrl: String,
        cookies: Map<String, String>,
        label: String,
        quality: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        sink: LinkSink,
        seen: MutableSet<String>,
        debug: StringBuilder
    ): Int {
        val lower = embed.lowercase()
        return when {
            lower.contains(".m3u8") || lower.contains(".mp4") ->
                emitStream(label, embed, watchUrl, sink, seen, qualityHint = quality)
            // Direct MySeed server: /vids.php?t= -> gateway iframe -> mp4.
            lower.contains("vids.php") -> {
                var count = 0
                val page = runCatching {
                    app.get(embed, referer = enc(watchUrl), cookies = cookies)
                }.getOrNull()
                val gateway: String? = page?.document
                    ?.selectFirst("iframe[src]")?.attr("src")
                    ?.let { fixUrlNull(it.replace("&amp;", "&")) }
                debug.append(" direct=").append(page?.code).append("/")
                    .append(gateway != null)
                if (gateway != null) {
                    count += scrapeEmbed(
                        gateway, embed, label, quality, sink, seen, debug, depth = 1
                    )
                }
                count
            }
            // Vidara: POST /api/stream {filecode} -> streaming_url m3u8.
            lower.contains("vidara.") -> {
                val filecode = FILECODE_REGEX.find(embed)?.groupValues?.get(1)
                var count = 0
                if (filecode != null) {
                    val resp = runCatching {
                        app.post(
                            "https://vidara.to/api/stream",
                            headers = mapOf("Content-Type" to "application/json"),
                            referer = enc(embed),
                            json = mapOf(
                                "filecode" to filecode,
                                "device" to "desktop",
                                "codecs" to listOf("h264")
                            )
                        )
                    }.getOrNull()
                    val stream = resp?.text?.let {
                        STREAMING_URL_REGEX.find(it)?.groupValues?.get(1)
                    }?.let { unescapeJson(it) }
                    debug.append(" vidara=").append(resp?.code).append("/")
                        .append(stream != null)
                    if (stream != null) {
                        count += emitStream(
                            label, stream, embed, sink, seen, qualityHint = quality
                        )
                    }
                }
                if (count == 0) {
                    count += scrapeOrExtractor(
                        embed, watchUrl, label, quality,
                        subtitleCallback, sink, seen, debug
                    )
                }
                count
            }
            else -> scrapeOrExtractor(
                embed, watchUrl, label, quality,
                subtitleCallback, sink, seen, debug
            )
        }
    }

    /** Scrape the embed ourselves first; built-in extractors only as
     *  fallback, with their links collected and bucketed/filtered. */
    private suspend fun scrapeOrExtractor(
        embed: String,
        watchUrl: String,
        label: String,
        quality: Int,
        subtitleCallback: (SubtitleFile) -> Unit,
        sink: LinkSink,
        seen: MutableSet<String>,
        debug: StringBuilder
    ): Int {
        var count = scrapeEmbed(embed, watchUrl, label, quality, sink, seen, debug, 0)
        if (count == 0) {
            val collected = mutableListOf<ExtractorLink>()
            runCatching {
                loadExtractor(embed, enc(watchUrl), subtitleCallback) { collected += it }
            }
            count += expandLinks(
                label, collected, watchUrl, sink, seen, qualityHint = quality
            )
        }
        return count
    }

    /**
     * Download page sources: .tab__inner[data-quality] a.download__item
     * href=/l/<base64 target>. Known >720 items are skipped BEFORE any
     * probing when a <=720 item exists; if only >720 items exist they
     * are probed as fallback, unless bucketed watch links already exist
     * (then probing them would only add dropped links). Remaining items
     * are probed lightest-first (360/480/720, direct host first within
     * a quality), capped at 8 attempts total.
     */
    private suspend fun downloadSources(
        downloadUrl: String,
        detailUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        sink: LinkSink,
        seen: MutableSet<String>,
        debug: StringBuilder
    ): Int {
        var emitted = 0
        val page = runCatching {
            app.get(downloadUrl, referer = enc(detailUrl))
        }.getOrNull() ?: return 0
        data class DlItem(val quality: Int, val serverName: String, val target: String)
        val items = mutableListOf<DlItem>()
        for (tab: Element in page.document.select(".tab__inner[data-quality]")) {
            val quality = tab.attr("data-quality").toIntOrNull() ?: continue
            for (a: Element in tab.select("a.download__item[href]")) {
                val href: String = a.attr("href")
                val b64 = href.substringAfter("/l/", "").substringBefore("/")
                    .substringBefore("?")
                if (b64.isBlank()) continue
                val target = runCatching {
                    String(
                        android.util.Base64.decode(b64, android.util.Base64.DEFAULT),
                        Charsets.UTF_8
                    )
                }.getOrNull()?.takeIf { it.startsWith("http") } ?: continue
                val serverName = a.selectFirst("h4")?.text()?.trim()
                    ?.ifBlank { null } ?: shortHost(target)
                items += DlItem(quality, serverName, target)
            }
        }
        debug.append(" dlItems=").append(items.size)
        val lowerItems = items.filter { it.quality <= 720 }
        val usable = when {
            lowerItems.isNotEmpty() -> lowerItems
            sink.hasBucketed -> emptyList()
            else -> items
        }
        val ordered = usable.sortedWith(
            compareBy<DlItem> { it.quality }
                .thenBy { if (it.target.contains("d.arabseed.top")) 0 else 1 }
        )
        var attempts = 0
        for (item in ordered) {
            if (attempts >= 8) break
            attempts++
            if (item.target.contains("d.arabseed.top")) {
                val direct = resolveXFileSharing(item.target, downloadUrl, debug)
                if (direct != null) {
                    emitted += emitStream(
                        item.serverName, direct, item.target, sink, seen,
                        qualityHint = item.quality, download = true
                    )
                }
            } else {
                val collected = mutableListOf<ExtractorLink>()
                runCatching {
                    loadExtractor(item.target, enc(downloadUrl), subtitleCallback) {
                        collected += it
                    }
                }
                emitted += expandLinks(
                    item.serverName, collected, downloadUrl, sink, seen,
                    qualityHint = item.quality, download = true
                )
            }
        }
        debug.append(" dlAttempts=").append(attempts)
        return emitted
    }

    /** XFileSharing chain on d.arabseed.top -> direct file URL. */
    private suspend fun resolveXFileSharing(
        target: String,
        referer: String,
        debug: StringBuilder
    ): String? {
        return runCatching {
            val first = app.get(target, referer = enc(referer))
            val doc: Document = first.document
            val id = doc.selectFirst("input[name=id]")?.attr("value")
                ?.takeIf { it.isNotBlank() }
                ?: target.substringAfterLast('/').substringBefore('?')
            val fname = doc.selectFirst("input[name=fname]")?.attr("value").orEmpty()
            val step1 = app.post(
                target,
                cookies = first.cookies,
                referer = enc(target),
                data = mapOf(
                    "op" to "download1",
                    "usr_login" to "",
                    "id" to id,
                    "fname" to fname,
                    "referer" to "$mainUrl/",
                    "method_free" to "Free Download"
                )
            )
            val cookies = first.cookies + step1.cookies
            val step2 = app.post(
                target,
                cookies = cookies,
                referer = enc(target),
                data = mapOf(
                    "op" to "download2",
                    "id" to id,
                    "rand" to "",
                    "referer" to "$mainUrl/",
                    "method_free" to "Free Download",
                    "method_premium" to ""
                )
            )
            val direct = STREAM_URL_REGEX.find(step2.text)?.value
                ?.replace("\\/", "/")
            debug.append(" xfs=").append(step2.code).append("/").append(direct != null)
            direct
        }.getOrNull()
    }

    /**
     * Fetch an embed page and pull direct m3u8/mp4 URLs out of its scripts,
     * including Dean Edwards packed JS. Follows one JS-redirect stub
     * (voe.sx style) and one nested iframe level. Never emits the embed
     * page itself as a video link.
     */
    private suspend fun scrapeEmbed(
        embed: String,
        referer: String,
        label: String,
        quality: Int,
        sink: LinkSink,
        seen: MutableSet<String>,
        debug: StringBuilder,
        depth: Int
    ): Int {
        val resp = runCatching { app.get(embed, referer = enc(referer)) }.getOrNull()
            ?: return 0
        val html = resp.text
        var emitted = 0
        val texts = mutableListOf(html)
        unpackPacked(html)?.let { texts += it }
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val url = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')', '&')
                if (url.contains("googleads") || url.contains("doubleclick")) continue
                emitted += emitStream(
                    label, url, embed, sink, seen, qualityHint = quality
                )
            }
        }
        if (emitted == 0 && depth < 2) {
            val redirect = JS_REDIRECT_REGEX.find(html)?.groupValues?.get(1)
            val iframe: String? = resp.document.selectFirst("iframe[src]")
                ?.attr("src")?.let { fixUrlNull(it.replace("&amp;", "&")) }
            val next = redirect?.let { fixUrlNull(it) } ?: iframe
            if (next != null && next != embed &&
                !next.contains("youtube.com") && !next.contains("google")
            ) {
                emitted += scrapeEmbed(
                    next, embed, label, quality, sink, seen, debug, depth + 1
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

    private fun unescapeJson(value: String): String =
        value.replace("\\/", "/")
            .replace("\\\"", "\"")
            .replace("\\n", "\n")
            .replace("\\t", "\t")
            .replace("\\r", "")
            .replace("\\\\", "\\")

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
        download: Boolean = false
    ): Int {
        var handled = 0
        val suffix = if (download) " (تحميل)" else ""
        for (link in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                handled += emitStream(
                    label, link.url, link.referer.ifBlank { fallbackReferer },
                    sink, seen, link.headers,
                    if (link.quality > 0) link.quality else qualityHint,
                    link.extractorData, link.audioTracks, download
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
     * (<=420->360, 421-600->480, 601-760->720, exact/closest height
     * wins, lighter wins ties), >760 variants dropped. A master with no
     * parseable variants is bucketed by [qualityHint] when known, else
     * buffered as "Auto (fallback)"; a master whose variants are all
     * >760 buffers its lowest variant as "(fallback)". Fallbacks flush
     * only if the title ends up with no bucketed link (see [LinkSink]).
     * Returns 1 when the stream was handled (bucketed or buffered), so
     * callers do not fall through to extractors for a working stream.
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
        download: Boolean = false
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
        distinctVariants.forEach { seen.add(it.second) }
        if (distinctVariants.isEmpty()) {
            // No parseable variants: bucket by known quality if we have
            // one, otherwise buffer the master as an Auto fallback.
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
        // Variants exist: no Auto master. One link per bucket; drop >760.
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

    /** Dean Edwards packed-JS unpacking by index parsing (escaped quotes
     *  break a single regex over the whole block). */
    private fun unpackPacked(html: String): String? {
        val splitIdx = html.indexOf(".split('|')")
        if (splitIdx < 0) return null
        val marker = Regex("""',(\d+),(\d+),'""")
            .findAll(html.substring(0, splitIdx)).lastOrNull() ?: return null
        val radix = marker.groupValues[1].toIntOrNull() ?: return null
        val count = marker.groupValues[2].toIntOrNull() ?: return null
        val words = html.substring(marker.range.last + 1, splitIdx - 1).split('|')
        val payloadStart = html.indexOf("}('")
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

    private fun cleanTitle(raw: String): String {
        var title = raw.trim()
        title = title.replace(Regex("""^(فيلم|مسلسل|برنامج|عرض)\s+"""), "")
        title = title.replace(Regex("""\s+الموسم\s+\S+.*$"""), "")
        title = title.replace(Regex("""\s+الحلقة\s+\d+.*$"""), "")
        title = title.replace(Regex("""\s+(مترجم|مترجمة|مدبلج|مدبلجة)\s*$"""), "")
        title = title.replace(Regex("""\s+\d{4}\s*$"""), "")
        return title.trim().ifEmpty { raw.trim() }
    }

    companion object {
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val EP_SLUG_REGEX = Regex("""-s(\d+)-eps(\d+)""")
        private val CSRF_REGEX = Regex("""csrf__token['"]?\s*:\s*['"]([^'"]+)['"]""")
        private val POST_ID_REGEX = Regex("""psot_id['"]?\s*:\s*['"](\d+)['"]""")
        private val SERVER_FIELD_REGEX = Regex(""""server"\s*:\s*"([^"]+)"""")
        private val HTML_FIELD_REGEX =
            Regex(""""html"\s*:\s*"(.*?)"\s*,\s*"server"""", RegexOption.DOT_MATCHES_ALL)
        private val STREAMING_URL_REGEX = Regex(""""streaming_url"\s*:\s*"([^"]+)"""")
        private val FILECODE_REGEX = Regex("""/e/([A-Za-z0-9]+)""")
        private val JS_REDIRECT_REGEX =
            Regex("""window\.location\.href\s*=\s*'([^']+)'""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4|mkv)(?:\?[^\s"'<>\\]*)?""")
    }
}

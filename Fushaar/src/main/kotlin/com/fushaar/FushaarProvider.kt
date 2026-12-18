package com.fushaar

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Fushaar (fushaar.my) — inspected live 2026-12-14/15 from raw HTML with
 * curl: WordPress, movies only (every category is /category/aflamak/...;
 * searching "مسلسل" returns movies; no series/episode structure found),
 * no login, no paywall, no Cloudflare hard gate.
 *
 * - Cards: li.video-grid / li.m-s2 / li.widget-video-s2 with
 *   a[href=/video/<slug>/], title in h2.title a (home) or img[alt],
 *   poster in img[data-src] (src is an svg placeholder). 20 cards/page on
 *   category/latest/trending, pagination /page/<n>/ (verified page 2).
 *   /most-viewed/ renders no cards in raw HTML -> not used as a section.
 * - Search: /?s=<q> (verified "Avatar": 5 results), same video-grid cards.
 * - Detail: h1.video-title, og:image poster, plot in .allcontent p /
 *   .excerpt, category links as tags, recommendations li.widget-video-s2.
 *   Play button -> <detail>?vid=watch, which iframes /embed/<slug>/ and
 *   loads servers via AJAX (below). post_id from body class postid-<id>.
 * - Playback (verified end to end with curl on Colony 2026 post 6522 and
 *   Avatar: Fire and Ash 2025 post 3439): GET
 *   /wp-admin/admin-ajax.php?action=video_info&post_id=<id> with
 *   X-Requested-With: XMLHttpRequest -> JSON data.sources[{name,src}]
 *   (8-9 embeds: streamwish, updown, dood, earnvids, streamtape,
 *   luluvdo, uqload, mixdrop, vidhideplus, filemoon, hlswish, 1vid,
 *   vidspeed, dsvplay...). /embed/<slug>/ iframes the first source.
 *   Embeds are scraped first: Dean Edwards packed JS unpacked by index
 *   parsing (verified: uqload -> master.m3u8 with 360/720/800-height
 *   variants, mixdrop -> protocol-relative .mp4); built-in extractors
 *   only as fallback. Some hosts were dead/blocked from curl
 *   (streamtape 404, updown 403, earnvids/dood/luluvdo timeouts) — the
 *   remaining servers still yielded streams.
 */
class FushaarProvider : MainAPI() {
    override var mainUrl = "https://fushaar.my"
    override var name = "fushaar_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie)

    override val mainPage = mainPageOf(
        "$mainUrl/latest/" to "المضاف حديثًا",
        "$mainUrl/trending/" to "تريند",
        "$mainUrl/category/aflamak/" to "كل الأفلام",
        "$mainUrl/category/aflamak/aflam-agnaby-online/" to "أفلام أجنبية",
        "$mainUrl/category/aflamak/aflam-hindi-online/" to "أفلام هندية",
        "$mainUrl/category/aflamak/aflam-asyawi-online/" to "أفلام آسيوية",
        "$mainUrl/category/aflamak/aflam-turki-online/" to "أفلام تركية",
        "$mainUrl/category/aflamak/aflam-modablaga-online/" to "أفلام مدبلجة",
        "$mainUrl/category/aflamak/aflam-anime-cartoon/" to "أنيمي وكرتون",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else request.data + "page/$page/"
        val document: Document = app.get(url, referer = "$mainUrl/").document
        val items = document.parseCards()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=" + URLEncoder.encode(query, "UTF-8")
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
            score
        }
    }

    private fun Document.parseCards(): List<SearchResponse> {
        val out = mutableListOf<SearchResponse>()
        for (card: Element in select(
            "li.video-grid, li.m-s2, li.widget-video-s2"
        )) {
            val a: Element = card.selectFirst("a[href*=/video/]") ?: continue
            val href: String = fixUrlNull(a.attr("href")) ?: continue
            if (!href.startsWith(mainUrl)) continue
            val img: Element? = card.selectFirst("img")
            val rawTitle: String = card.selectFirst("h2.title a, h2 a, h3 a")
                ?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: a.attr("title").trim().takeIf { it.isNotEmpty() }
                ?: img?.attr("alt")?.trim().orEmpty()
            if (rawTitle.isBlank()) continue
            val poster: String? = img?.let { el: Element ->
                val ds: String = el.attr("data-src")
                val s: String = el.attr("src")
                fixUrlNull(
                    ds.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                        ?: s.takeIf { !it.startsWith("data:") }
                )
            }
            out += newMovieSearchResponse(cleanTitle(rawTitle), href, TvType.Movie) {
                this.posterUrl = poster
                this.year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            }
        }
        return out.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse {
        val document: Document = app.get(url, referer = "$mainUrl/").document
        val rawTitle: String = document.selectFirst("h1.video-title")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")
                ?.attr("content")?.trim()
            ?: url.trimEnd('/').substringAfterLast('/')
        val poster: String? = document.selectFirst("meta[property=og:image]")
            ?.attr("content")?.takeIf { it.isNotBlank() }
            ?.let { fixUrlNull(it) }
        val plot: String? = document.selectFirst(".allcontent p")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst(".excerpt")?.text()?.trim()
                ?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("meta[property=og:description]")
                ?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
        val tags: List<String> = document.select("a[href*=/category/aflamak/]")
            .map { el: Element -> el.text().trim() }
            .filter { it.isNotEmpty() && !YEAR_REGEX.containsMatchIn(it) }
            .distinct()
            .take(6)
        return newMovieLoadResponse(cleanTitle(rawTitle), url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = plot
            this.year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            this.tags = tags
            this.recommendations = document.parseCards().filter { it.url != url }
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
     * Collects links instead of emitting immediately. Bucketed links are
     * flushed ordered 360/480/720, one per bucket per server. Unknown and
     * >760 candidates are buffered as fallbacks and, ONLY when no
     * bucketed link exists for the whole title, exactly one fallback is
     * flushed: the lowest known quality (unknown/Auto last), labeled
     * "(fallback)". The filter is global at title level, never per
     * server, so a 1080-only server cannot leak past other servers'
     * 360/480/720 links.
     */
    private class LinkSink {
        val bucketed = mutableListOf<Pair<Int, ExtractorLink>>()
        // quality (0 = unknown/Auto) to link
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
        // 360/480/720-only: collect into the sink, flush ordered at the
        // end; the single fallback flushes only if nothing bucketed.
        val sink = LinkSink()
        val seen = linkedSetOf<String>()
        try {
            val detailUrl = if (data.endsWith("/")) data else "$data/"
            val detailResponse = app.get(detailUrl, referer = "$mainUrl/")
            val detailHtml: String = detailResponse.text
            val postId: String? = POST_ID_REGEX.find(detailHtml)
                ?.groupValues?.get(1)
            debug.append(" detail=").append(detailResponse.code)
                .append(" post=").append(postId)

            // Servers come from the video_info AJAX (fresh every time;
            // embed tokens expire). Fallback: /embed/<slug>/ iframe.
            val servers = mutableListOf<Pair<String, String>>() // name to src
            if (postId != null) {
                val ajaxUrl = "$mainUrl/wp-admin/admin-ajax.php" +
                    "?action=video_info&post_id=$postId"
                val resp = runCatching {
                    app.get(
                        ajaxUrl,
                        headers = mapOf("X-Requested-With" to "XMLHttpRequest"),
                        cookies = detailResponse.cookies,
                        referer = enc(detailUrl + "?vid=watch")
                    )
                }.getOrNull()
                debug.append(" ajax=").append(resp?.code)
                if (resp != null) {
                    for (m in SOURCE_REGEX.findAll(resp.text)) {
                        val serverName: String = unescapeJson(m.groupValues[1])
                            .trim().ifBlank { "Server" }
                        val src: String = unescapeJson(m.groupValues[2]).trim()
                        if (src.startsWith("http")) servers += serverName to src
                    }
                }
            }
            if (servers.isEmpty()) {
                val slug: String = detailUrl.trimEnd('/').substringAfterLast('/')
                val embedPage = runCatching {
                    app.get(
                        "$mainUrl/embed/$slug/",
                        referer = enc(detailUrl + "?vid=watch")
                    )
                }.getOrNull()
                val iframe: String? = embedPage?.document
                    ?.selectFirst("iframe[src]")?.attr("src")
                    ?.let { fixUrlNull(it.replace("&amp;", "&")) }
                debug.append(" embedpage=").append(embedPage?.code)
                    .append("/").append(iframe != null)
                if (iframe != null) servers += "Server 1" to iframe
            }
            debug.append(" servers=").append(servers.size)

            for ((serverName, embed) in servers.distinctBy { it.second }.take(12)) {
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
     * Fetch an embed page and pull direct .m3u8/.mp4 URLs out of the raw
     * HTML and any Dean Edwards packed JS. Follows one nested iframe /
     * JS redirect when nothing is found. The embed page itself is never
     * emitted as a video link.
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
                    .trimEnd('\\', '"', '\'', ',', ')', '&')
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
     * known quality; >760 and unknown-quality links are buffered as
     * fallbacks only. Scrape-first order is unchanged: this runs only
     * when our own scrape found nothing.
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
     * Buffer a stream under the 360/480/720-only rule. HLS masters with
     * parseable variants emit NO Auto link: one link per bucket
     * (<=420->360, 421-600->480, 601-760->720, exact/closest height
     * wins, lighter wins ties), >760 variants dropped. A master with no
     * parseable variants is bucketed by [qualityHint] when known, else
     * buffered as "Auto (fallback)"; a master whose variants are all
     * >760 buffers its lowest variant as "(fallback)". Fallbacks flush
     * (single lowest only) if the title ends up with no bucketed link
     * (see [LinkSink]). Returns 1 when the stream was handled (bucketed
     * or buffered), so callers do not fall through to extractors for a
     * working stream.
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
        audioTracks: List<com.lagradost.cloudstream3.AudioFile> = emptyList()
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
            // No parseable variants: bucket by known quality if we have
            // one, otherwise buffer the master as an Auto fallback.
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
        // Variants exist: no Auto master. One link per bucket; drop >760.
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
     * Dean Edwards packed-JS unpacking by index parsing (escaped quotes
     * break a single regex over the whole block). Handles every
     * eval(function(p,a,c,k,...) block on the page: an unrelated earlier
     * .split('|') (e.g. uqload's adblock check) must not hijack the
     * parse, so each block is located from its own eval marker.
     */
    private fun unpackPacked(html: String): String? {
        val out = StringBuilder()
        var searchFrom = 0
        while (true) {
            val evalIdx = html.indexOf("eval(function(p,a,c,k", searchFrom)
            if (evalIdx < 0) break
            searchFrom = evalIdx + 1
            val payloadStart = html.indexOf("}('", evalIdx)
            if (payloadStart < 0) continue
            val marker = Regex("""',(\d+),(\d+),'""")
                .find(html, payloadStart) ?: continue
            val radix = marker.groupValues[1].toIntOrNull() ?: continue
            val count = marker.groupValues[2].toIntOrNull() ?: continue
            val splitIdx = html.indexOf(".split('|')", marker.range.last)
            if (splitIdx < 0) continue
            val words = html.substring(marker.range.last + 1, splitIdx - 1).split('|')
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
            out.append(payload).append('\n')
        }
        return out.toString().takeIf { it.isNotBlank() }
    }

    private fun cleanTitle(raw: String): String {
        var title = raw.trim()
        title = title.replace(Regex("""^حصريا\s+شاهد\s+"""), "")
        title = title.replace(Regex("""^(فيلم|مسلسل|برنامج|عرض)\s+"""), "")
        title = title.replace(
            Regex("""\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل|HD|اون\s*لاين|أونلاين)(\s+.*)?$"""),
            ""
        )
        title = title.replace(Regex("""\s+\d{4}\s*$"""), "")
        title = title.replace(Regex("""\s*\(\d{4}\)\s*$"""), "")
        return title.trim().ifEmpty { raw.trim() }
    }

    companion object {
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val POST_ID_REGEX = Regex("""postid-(\d+)""")
        private val SOURCE_REGEX = Regex(
            """"name"\s*:\s*"([^"]*)"\s*,\s*"src"\s*:\s*"([^"]+)""""
        )
        private val JS_REDIRECT_REGEX =
            Regex("""window\.location\.href\s*=\s*'([^']+)'""")
        private val STREAM_URL_REGEX =
            Regex("""(?:https?:)?//[^\s"'<>\\]+\.(?:m3u8|mp4|mkv)(?:\?[^\s"'<>\\]*)?""")
    }
}

package com.cimaclub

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
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * CimaClub (w.cimacub.com) — inspected live 2026-12-15 from raw HTML
 * with curl. Older domains are dead/gated (cimaclub.com unreachable,
 * cimaclub.us 401 token gate, cimaclub.watch seized/redirected); the
 * live mirror w.cimacub.com answers plain HTTP 200 with no Cloudflare
 * challenge. WordPress, episode-per-post, no login/paywall, no +18
 * category found among its 47 categories.
 *
 * - Cards: div.Small--Box > a.recent--block[href,title], poster in
 *   img[data-src] (src is an icon placeholder), episode badge
 *   .number em. Pagination /page/<n>/ (home) and
 *   /category/<slug>/page/<n>/ (verified page 2). Sections below all
 *   verified 200 with cards; Arabic search /?s=<q> verified.
 * - Detail: h1 a title, og:image poster, og:description plot,
 *   episode list section.allepcont a[href] with .epnum (verified 32
 *   episodes on an Asian series post), related div.Small--Box cards.
 * - Playback: watch page = <post>/watch (verified 200), servers in
 *   .ServersList li[data-watch] — only doodstream and mixdrop hosts,
 *   9-12 unlabeled copies per title (quality mirrors). Mixdrop chain
 *   verified end to end with curl on a movie (Couture 2026) and a
 *   foreign-series episode: embed page Dean Edwards packed JS ->
 *   MDCore.wurl protocol-relative .mp4 on mxcontent.net, Range
 *   requests accepted, moov at file start. Actual heights measured
 *   via tkhd/ffprobe: copies are 720p and ~428-460p (no 360p and no
 *   >720p seen), so quality is probed from the mp4 tkhd box in-app
 *   (first 256KB) instead of trusting server order. Doodstream
 *   embeds were 403 (ddos-guard, redirects to my3cloud.com) from the
 *   inspection IP, so the dood pass_md5 chain + built-in extractor
 *   fallback are implemented but unverified until device test;
 *   mixdrop-only titles already play without it.
 */
class CimaClubProvider : MainAPI() {
    override var mainUrl = "https://w.cimacub.com"
    override var name = "cimaclub_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        "$mainUrl/" to "المضاف حديثًا",
        "$mainUrl/category/افلام-اجنبي/" to "أفلام أجنبية",
        "$mainUrl/category/مسلسلات-اجنبي/" to "مسلسلات أجنبية",
        "$mainUrl/category/مسلسلات-تركية/" to "مسلسلات تركية",
        "$mainUrl/category/افلام-عربي/" to "أفلام عربية",
        "$mainUrl/category/مسلسلات-عربية/" to "مسلسلات عربية",
        "$mainUrl/category/افلام-هندي/" to "أفلام هندية",
        "$mainUrl/category/مسلسلات-اسيوية/" to "مسلسلات آسيوية",
        "$mainUrl/category/مسلسلات-انمي/" to "أنمي",
        "$mainUrl/category/افلام-كرتون/" to "أفلام كرتون",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else request.data + "page/$page/"
        val document: Document = app.get(enc(url), referer = "$mainUrl/").document
        val items = document.parseCards()
        return newHomePageResponse(request.name, items, hasNext = items.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=" + URLEncoder.encode(query, "UTF-8")
        val document: Document = app.get(url, referer = "$mainUrl/").document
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
        for (card: Element in select("div.Small--Box")) {
            val a: Element = card.selectFirst("a.recent--block[href]") ?: continue
            val href: String = fixUrlNull(a.attr("href")) ?: continue
            if (!href.startsWith(mainUrl)) continue
            val img: Element? = card.selectFirst(".Poster img, img")
            val rawTitle: String = a.attr("title").trim().takeIf { it.isNotEmpty() }
                ?: img?.attr("alt")?.trim().orEmpty()
            if (rawTitle.isBlank()) continue
            val poster: String? = img?.let { el: Element ->
                val ds: String = el.attr("data-src")
                val s: String = el.attr("src")
                fixUrlNull(
                    ds.takeIf { it.isNotBlank() && !it.startsWith("data:") }
                        ?: s.takeIf { !it.startsWith("data:") && !it.contains("icon") }
                )
            }
            out += newMovieSearchResponse(cleanTitle(rawTitle), href, typeOf(rawTitle)) {
                this.posterUrl = poster
                this.year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
            }
        }
        return out.distinctBy { it.url }
    }

    private fun typeOf(rawTitle: String): TvType = when {
        rawTitle.contains("انمي") || rawTitle.contains("أنمي") -> TvType.Anime
        rawTitle.contains("مسلسل") || rawTitle.contains("الحلقة") -> TvType.TvSeries
        else -> TvType.Movie
    }

    override suspend fun load(url: String): LoadResponse {
        val document: Document = app.get(enc(url), referer = "$mainUrl/").document
        val rawTitle: String = document.selectFirst("h1 a")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")
                ?.attr("content")?.trim()
            ?: url.trimEnd('/').substringAfterLast('/')
        val poster: String? = document.selectFirst("meta[property=og:image]")
            ?.attr("content")?.takeIf { it.isNotBlank() }
            ?.let { fixUrlNull(it) }
        val plot: String? = document.selectFirst("meta[property=og:description]")
            ?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
        val recommendations = document.parseCards().filter { it.url != url }
        val year = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()

        val episodes = document.select("section.allepcont a[href]")
            .mapNotNull { el: Element ->
                val href: String = fixUrlNull(el.attr("href")) ?: return@mapNotNull null
                if (!href.startsWith(mainUrl)) return@mapNotNull null
                val epTitle: String = el.attr("title").trim()
                    .ifBlank { el.selectFirst(".ep-info h2")?.text()?.trim().orEmpty() }
                val epNum: Int? = EPISODE_REGEX.find(el.selectFirst(".epnum")?.text().orEmpty())
                    ?.groupValues?.get(1)?.toIntOrNull()
                    ?: EPISODE_REGEX.find(epTitle)?.groupValues?.get(1)?.toIntOrNull()
                val epPoster: String? = el.selectFirst("img")?.attr("data-src")
                    ?.takeIf { it.isNotBlank() }?.let { fixUrlNull(it) }
                Triple(href, epTitle, epNum) to epPoster
            }
            .distinctBy { it.first.first }
            .map { (triple, epPoster) ->
                newEpisode(triple.first) {
                    this.name = triple.second.ifBlank { null }
                    this.episode = triple.third
                    this.posterUrl = epPoster ?: poster
                }
            }
            .sortedBy { it.episode ?: Int.MAX_VALUE }

        val isSeries = episodes.isNotEmpty() || typeOf(rawTitle) != TvType.Movie
        return if (isSeries) {
            val eps = episodes.ifEmpty {
                listOf(newEpisode(url) {
                    this.name = rawTitle
                    this.episode = EPISODE_REGEX.find(rawTitle)
                        ?.groupValues?.get(1)?.toIntOrNull()
                    this.posterUrl = poster
                })
            }
            newTvSeriesLoadResponse(cleanTitle(rawTitle), url, typeOf(rawTitle), eps) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(cleanTitle(rawTitle), url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.recommendations = recommendations
            }
        }
    }

    /** Percent-encode non-ASCII so Arabic slugs are legal in headers/URLs. */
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
     * flushed ordered 360/480/720, one per bucket per server host (the
     * site lists many identical mirrors). Unknown and >760 candidates
     * are buffered as fallbacks and, ONLY when no bucketed link exists
     * for the whole title, exactly one fallback is flushed: the lowest
     * known quality (unknown/Auto last), labeled "(fallback)". The
     * filter is global at title level, never per server.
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

        fun hasBucket(server: String, bucket: Int): Boolean =
            bucketKeys.contains(server to bucket)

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
            val postUrl = data.trimEnd('/')
            val watchUrl = "$postUrl/watch"
            val watchResponse = app.get(enc(watchUrl), referer = enc("$postUrl/"))
            debug.append(" watch=").append(watchResponse.code)
            val servers: List<String> = watchResponse.document
                .select(".ServersList li[data-watch]")
                .map { el: Element -> el.attr("data-watch").trim() }
                .filter { it.startsWith("http") }
                .distinct()
            debug.append(" servers=").append(servers.size)

            for (embed in servers.take(12)) {
                val label = shortHost(embed)
                // Mirrors of a host already bucketed at 480+720 add
                // nothing (verified copy pattern: 720/720/~460 groups);
                // still probe while either bucket is missing.
                if (sink.hasBucket(label, 480) && sink.hasBucket(label, 720)) continue
                scrapeOrExtractor(
                    embed, watchUrl, label, subtitleCallback, sink, seen, debug
                )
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
     * HTML and any Dean Edwards packed JS (mixdrop MDCore.wurl).
     * Doodstream embeds use the pass_md5 chain instead. Follows one
     * nested iframe / JS redirect when nothing is found. The embed
     * page itself is never emitted as a video link.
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

        // Doodstream: /pass_md5/<...>/<token> returns the stream base;
        // final URL = base + 10 random chars + ?token=..&expiry=..
        val passMd5: String? = PASS_MD5_REGEX.find(html)?.value
        if (passMd5 != null) {
            val origin = embed.substring(0, embed.indexOf('/', embed.indexOf("://") + 3).takeIf { it > 0 } ?: embed.length)
            val token = passMd5.trimEnd('/').substringAfterLast('/')
            val base: String? = runCatching {
                app.get(origin + passMd5, referer = enc(embed)).text.trim()
            }.getOrNull()
            if (!base.isNullOrBlank() && base.startsWith("http")) {
                val stream = base + randomString(10) +
                    "?token=$token&expiry=${System.currentTimeMillis()}"
                emitted += emitStream(label, stream, embed, sink, seen)
            }
        }

        if (emitted == 0) {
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

    private fun randomString(length: Int): String {
        val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        return (1..length).map { chars.random() }.joinToString("")
    }

    private fun shortHost(url: String): String =
        url.substringAfter("://").substringBefore("/").substringBefore(":")
            .removePrefix("www.").substringBefore(".")
            .ifBlank { name }

    /**
     * Expand links collected from loadExtractor under the same rule:
     * HLS goes through [emitStream]; direct links are bucketed by their
     * known quality (probed from tkhd when unknown); >760 and
     * unknown-quality links are buffered as fallbacks only.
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
            } else {
                handled += emitStream(
                    label, link.url, link.referer.ifBlank { fallbackReferer },
                    sink, seen, link.headers,
                    if (link.quality > 0) link.quality else 0,
                    link.extractorData, link.audioTracks
                )
            }
        }
        return handled
    }

    /**
     * Buffer a stream under the 360/480/720-only rule. Progressive mp4
     * quality is probed from the tkhd box (servers are unlabeled
     * mirrors; verified heights 720 and ~428-460). HLS masters with
     * parseable variants emit NO Auto link: one link per bucket,
     * >760 variants dropped. Fallbacks flush (single lowest only) if
     * the title ends up with no bucketed link (see [LinkSink]).
     * Returns 1 when handled, so callers do not fall through to
     * extractors for a working stream.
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
            if (audioTracks.isNotEmpty()) {
                this.audioTracks = audioTracks
            }
        }
        if (!isM3u8) {
            val height = if (qualityHint > 0) qualityHint
                else probeMp4Height(streamUrl, referer, safeHeaders)
            val bucket = bucketOf(height)
            when {
                bucket != null -> sink.addBucketed(
                    label, bucket,
                    makeLink("$label ${bucket}p", streamUrl, ExtractorLinkType.VIDEO, bucket)
                )
                height > 760 -> sink.addFallback(
                    height,
                    makeLink(
                        "$label ${height}p (fallback)", streamUrl,
                        ExtractorLinkType.VIDEO, height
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
     * Probe a progressive mp4's real height from its tkhd box: Range
     * request for the first 256KB (moov is at the file start on
     * mixdrop, verified tkhd at byte ~160), read a bounded prefix so
     * an ignored Range cannot download the whole file, take the
     * largest tkhd height (audio tracks report 0). 0 = unknown.
     */
    private suspend fun probeMp4Height(
        streamUrl: String,
        referer: String,
        headers: Map<String, String>
    ): Int = runCatching {
        val probeHeaders = headers.toMutableMap()
        probeHeaders["Range"] = "bytes=0-262143"
        val body = app.get(
            streamUrl, referer = enc(referer), headers = probeHeaders
        ).body
        val bytes = body.byteStream().use { input ->
            val buffer = ByteArray(262144)
            var read = 0
            while (read < buffer.size) {
                val n = input.read(buffer, read, buffer.size - read)
                if (n < 0) break
                read += n
            }
            buffer.copyOf(read)
        }
        var best = 0
        var i = 0
        while (i + 8 < bytes.size) {
            if (bytes[i] == 't'.code.toByte() && bytes[i + 1] == 'k'.code.toByte() &&
                bytes[i + 2] == 'h'.code.toByte() && bytes[i + 3] == 'd'.code.toByte()
            ) {
                // Box size is the 4 bytes before "tkhd"; width/height
                // are the last 8 bytes (16.16 fixed point).
                val boxStart = i - 4
                if (boxStart >= 0) {
                    val boxSize = readInt32(bytes, boxStart)
                    val heightPos = boxStart + boxSize - 4
                    if (boxSize in 32..4096 && heightPos + 4 <= bytes.size) {
                        val height = readInt32(bytes, heightPos) ushr 16
                        if (height in 100..4320 && height > best) best = height
                    }
                }
            }
            i++
        }
        best
    }.getOrDefault(0)

    private fun readInt32(bytes: ByteArray, pos: Int): Int =
        ((bytes[pos].toInt() and 0xFF) shl 24) or
            ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
            ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
            (bytes[pos + 3].toInt() and 0xFF)

    /**
     * Dean Edwards packed-JS unpacking by index parsing (escaped quotes
     * break a single regex over the whole block). Each
     * eval(function(p,a,c,k,...) block is located from its own marker.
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
        title = title.replace(Regex("""^نسخة\s+\d+p\s+\w+\s*\|\s*"""), "")
        title = title.replace(Regex("""^(فيلم|مسلسل|انمي|أنمي|برنامج|عرض)\s+"""), "")
        title = title.replace(Regex("""\s+الحلقة\s+\d+.*$"""), "")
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
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val PASS_MD5_REGEX = Regex("""/pass_md5/[^"'\s]+""")
        private val JS_REDIRECT_REGEX =
            Regex("""window\.location\.href\s*=\s*'([^']+)'""")
        private val STREAM_URL_REGEX =
            Regex("""(?:https?:)?//[^\s"'<>\\]+\.(?:m3u8|mp4|mkv)(?:\?[^\s"'<>\\]*)?""")
    }
}

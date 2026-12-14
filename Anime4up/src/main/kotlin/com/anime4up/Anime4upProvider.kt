package com.anime4up

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Anime4up (anime4up.moe) — structure verified from raw HTML 2026-12-14
 * (curl, mobile UA, no login, no subscription/human gate on playback;
 * a Premium upsell exists but free servers resolve without an account):
 * - anime4up.moe itself is only a gateway page: every path returns the
 *   same landing HTML whose section links are href="#" with an AES-GCM
 *   encrypted data-x blob (PBKDF2-HMAC-SHA256, 100k iterations, password
 *   passed to initSecureLinks in the page script). Decrypting it yields
 *   a rotating mirror (https://4t.mcx8gh7.shop/ at inspection time) that
 *   redirects to the real WordPress catalog https://animee4up.com/.
 *   [resolveBase] repeats that decryption once per session and falls
 *   back to animee4up.com if anything fails, so a domain rotation is
 *   picked up automatically.
 * - Cards: div.anime-card-themex, poster img.imgInit (real URL in src,
 *   mirrored in data-image), title .anime-card-title h3 a -> /anime/<slug>/,
 *   type .anime-card-type (TV/Movie/ONA), episode cards add .ep_num a
 *   -> /episode/<arabic-slug>/ with text "الحلقة N" / "الفلم 1".
 * - Sections: آخر الحلقات /episode/ (paginates /episode/page/N/),
 *   قائمة الأنمي /قائمة-الانمي/ (paginates .../page/N/),
 *   أفلام الأنمي /anime-type/movie-3/ (24 cards, page/2/ is a real 404,
 *   so no pagination). Search is WordPress /?s=<query> (single page,
 *   &page= is ignored by the site).
 * - Anime page: h1.anime-details-title, .anime-thumbnail img poster,
 *   p.anime-story plot, ul.anime-genres a tags, .anime-info rows
 *   (نوع الأنمي/بداية العرض/مدة الحلقة), episodes as cards inside
 *   #episodesList, paginated /anime/<slug>/page/N/ (One Piece: 26
 *   pages) via .episodes-pagination-holder.
 * - Playback: episode page lists #episode-servers li[data-watch] where
 *   data-watch is an opaque 64-hex id, name in .watch-server-name and
 *   quality label in span.quality (متعدد الجودات/FHD/SD). The page
 *   script POSTs ep=<episodeId>&kind=watch&id=<hash> to the episode
 *   URL with ?a4sl_media=1 (Accept: application/json, same-origin
 *   cookies) and gets {"play":"<embed url>"}. Verified end to end:
 *   anime4up1/2/3 embeds are the site's own player page whose inline
 *   `let streamUrl = "https://cdn1.<rotating>.shop/?token=..."` is an
 *   HLS master (no .m3u8 suffix) with 360/480/720/1080 variants;
 *   variant playlists returned 200 via curl. mp4upload embeds expose a
 *   direct .mp4; uqload/doodstream(playmogo, 403 to curl)/mega.nz/
 *   vik1ngfile/megamax (SPA, no stream in HTML) rely on extractors.
 */
class Anime4upProvider : MainAPI() {
    override var mainUrl = "https://animee4up.com"
    override var name = "anime4up_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "$mainUrl/episode/" to "آخر الحلقات",
        "$mainUrl/%D9%82%D8%A7%D8%A6%D9%85%D8%A9-%D8%A7%D9%84%D8%A7%D9%86%D9%85%D9%8A/" to "قائمة الأنمي",
        "$mainUrl/anime-type/movie-3/" to "أفلام الأنمي"
    )

    /**
     * Resolve the current catalog origin through the anime4up.moe
     * gateway (see class doc). Cached per session; any failure falls
     * back to the last known catalog domain.
     */
    private suspend fun resolveBase(): String {
        cachedBase?.let { return it }
        val resolved = runCatching {
            val gateway = app.get(GATEWAY_URL, referer = GATEWAY_URL).text
            val blob: String = DATA_X_REGEX.find(gateway)?.groupValues?.get(1)
                ?: error("no data-x")
            val password: String = PASSWORD_REGEX.find(gateway)?.groupValues?.get(1)
                ?: error("no password")
            val mirror = decryptGatewayUrl(blob, password)
            require(mirror.startsWith("http")) { "bad mirror" }
            val landing = app.get(mirror, referer = enc(GATEWAY_URL))
            val canonical: String? = landing.document
                .selectFirst("link[rel=canonical]")?.attr("href")?.trim()
            val origin = canonical?.let { originOf(it) }
            require(!origin.isNullOrBlank() && !origin.contains("anime4up.moe")) {
                "bad canonical"
            }
            origin
        }.getOrNull() ?: mainUrl
        cachedBase = resolved
        return resolved
    }

    private fun decryptGatewayUrl(blob: String, password: String): String {
        val data: ByteArray = Base64.decode(blob, Base64.DEFAULT)
        val salt: ByteArray = data.copyOfRange(0, 16)
        val iv: ByteArray = data.copyOfRange(16, 28)
        val cipherText: ByteArray = data.copyOfRange(28, data.size)
        val spec = PBEKeySpec(password.toCharArray(), salt, 100_000, 256)
        val keyBytes: ByteArray = SecretKeyFactory
            .getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(keyBytes, "AES"),
            GCMParameterSpec(128, iv)
        )
        return String(cipher.doFinal(cipherText), Charsets.UTF_8)
    }

    private fun originOf(url: String): String {
        val scheme = url.substringBefore("://", "https")
        return "$scheme://${hostOf(url)}"
    }

    /** Point a stored/absolute catalog URL at the resolved origin. */
    private fun rebase(url: String, base: String): String {
        if (base == mainUrl) return url
        return when {
            url.startsWith(mainUrl) -> base + url.removePrefix(mainUrl)
            url.startsWith("https://www.animee4up.com") ->
                base + url.removePrefix("https://www.animee4up.com")
            else -> url
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = resolveBase()
        val section = rebase(request.data, base)
        val isMovies = section.contains("/anime-type/movie")
        if (isMovies && page > 1) {
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
        val url = if (page <= 1) section else section.trimEnd('/') + "/page/$page/"
        val document = app.get(url, referer = "$base/").document
        val cards = document.parseCards()
        return newHomePageResponse(
            request.name, cards, hasNext = !isMovies && cards.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val base = resolveBase()
        val url = "$base/?s=" + URLEncoder.encode(query, "UTF-8")
        val results = app.get(url, referer = "$base/").document.parseCards()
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
        for (card: Element in select("div.anime-card-themex")) {
            val titleLink: Element = card.selectFirst(".anime-card-title h3 a[href]")
                ?: continue
            val href: String = fixUrlNull(titleLink.attr("href")) ?: continue
            if (!href.contains("/anime/")) continue
            val title = titleLink.text().trim().ifBlank {
                card.selectFirst(".anime-card-title")?.attr("title")?.trim().orEmpty()
            }
            if (title.isEmpty()) continue
            val epLabel = card.selectFirst(".ep_num a")?.text()?.trim().orEmpty()
            val displayName = if (epLabel.isNotEmpty()) "$title - $epLabel" else title
            if (!seen.add(href + "|" + epLabel)) continue
            val img: Element? = card.selectFirst(".anime-card-poster img")
            val posterRaw: String = img?.attr("data-image")?.trim().orEmpty()
                .ifBlank { img?.attr("src")?.trim().orEmpty() }
            val poster: String? = posterRaw.takeIf { it.isNotEmpty() }
                ?.let { fixUrlNull(it) }
            val typeText = card.selectFirst(".anime-card-type")?.text()?.trim().orEmpty()
            val type = if (typeText.equals("Movie", ignoreCase = true)) {
                TvType.AnimeMovie
            } else {
                TvType.Anime
            }
            results += newMovieSearchResponse(displayName, href, type) {
                this.posterUrl = poster
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val base = resolveBase()
        val pageUrl = rebase(url, base)
        val document = app.get(pageUrl, referer = "$base/").document
        if (pageUrl.contains("/episode/")) {
            // Direct episode link: play it as a single title.
            val rawTitle = document.selectFirst("h1")?.text()?.trim().orEmpty()
            val poster: String? = document
                .selectFirst("meta[property=og:image]")?.attr("content")
                ?.trim()?.let { fixUrlNull(it) }
            return newMovieLoadResponse(
                rawTitle.ifBlank { name }, pageUrl, TvType.Anime, pageUrl
            ) {
                this.posterUrl = poster
            }
        }
        val title = document.selectFirst("h1.anime-details-title")?.text()?.trim()
            ?.ifBlank { null }
            ?: document.selectFirst("h1")?.text()?.trim().orEmpty()
        val poster: String? = document.selectFirst(".anime-thumbnail img")
            ?.attr("src")?.trim()?.let { fixUrlNull(it) }
        val plot = document.selectFirst("p.anime-story")?.text()?.trim()
            ?.ifBlank { null }
        val tags = document.select("ul.anime-genres a")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() && !it.contains("+18") }
            .distinct()
        var typeText = ""
        var year: Int? = null
        var duration: Int? = null
        for (info: Element in document.select(".anime-info")) {
            val label = info.selectFirst("span")?.text()?.trim().orEmpty()
            val value = info.text().removePrefix(label).trim()
            when {
                label.contains("نوع الأنمي") -> typeText = value
                label.contains("بداية العرض") ->
                    year = YEAR_REGEX.find(value)?.value?.toIntOrNull()
                label.contains("مدة الحلقة") -> duration = parseDuration(value)
            }
        }
        // Episode cards, following /page/N/ pagination (cap 30 pages;
        // the longest inspected series, One Piece, had 26).
        val episodeLinks = linkedMapOf<String, Pair<String, Int?>>()
        fun collectEpisodes(doc: Document) {
            for (card: Element in doc.select("#episodesList div.anime-card-themex")) {
                val epLink: Element = card.selectFirst(".ep_num a[href]") ?: continue
                val href: String = fixUrlNull(epLink.attr("href")) ?: continue
                val label = epLink.text().trim()
                val epNum = EP_NUM_REGEX.find(label)?.groupValues?.get(1)?.toIntOrNull()
                if (href !in episodeLinks) episodeLinks[href] = label to epNum
            }
        }
        collectEpisodes(document)
        val maxPage = document.select(".episodes-pagination-holder a.page-numbers[href]")
            .mapNotNull { PAGE_NUM_REGEX.find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull() }
            .maxOrNull() ?: 1
        for (p in 2..minOf(maxPage, 30)) {
            val pageDoc = runCatching {
                app.get(pageUrl.trimEnd('/') + "/page/$p/", referer = enc(pageUrl)).document
            }.getOrNull() ?: break
            collectEpisodes(pageDoc)
        }
        val recommendations = document.parseCards()
            .filter { it.url.trimEnd('/') != pageUrl.trimEnd('/') }
            .distinctBy { it.url }
            .take(20)
        val isMovie = typeText.equals("Movie", ignoreCase = true) ||
            (episodeLinks.size == 1 &&
                episodeLinks.values.first().first.contains("فلم"))
        return if (isMovie) {
            val data = episodeLinks.keys.firstOrNull() ?: pageUrl
            newMovieLoadResponse(title, pageUrl, TvType.AnimeMovie, data) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.recommendations = recommendations
            }
        } else {
            val episodes = episodeLinks.entries.map { (href, labelAndNum) ->
                newEpisode(href) {
                    this.name = labelAndNum.first.ifBlank { title }
                    this.episode = labelAndNum.second
                    this.posterUrl = poster
                }
            }.sortedBy { it.episode ?: Int.MAX_VALUE }
            newTvSeriesLoadResponse(title, pageUrl, TvType.Anime, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.duration = duration
                this.recommendations = recommendations
            }
        }
    }

    private fun parseDuration(text: String): Int? {
        val hours = Regex("""(\d+)\s*ساعة""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val minutes = Regex("""(\d+)\s*دقيقة""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val total = hours * 60 + minutes
        return total.takeIf { it > 0 }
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

    private data class ServerEntry(val id: String, val label: String, val quality: String)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val report = StringBuilder("DEBUG")
        val base = resolveBase()
        val episodeUrl = rebase(data, base)
        report.append(" ep=").append(episodeUrl.substringAfter(base))

        val episodeResponse = try {
            app.get(episodeUrl, referer = "$base/")
        } catch (e: Exception) {
            report.append(" epExc=").append(e.javaClass.simpleName)
                .append(":").append(e.message?.take(80))
            emitDebug(report.toString(), episodeUrl, callback)
            return true
        }
        report.append(" epCode=").append(episodeResponse.code)
        val episodeId = EPISODE_ID_REGEX.find(episodeResponse.text)
            ?.groupValues?.get(1)
        report.append(" epId=").append(episodeId)
        val servers = mutableListOf<ServerEntry>()
        for (li: Element in episodeResponse.document.select("#episode-servers li[data-watch]")) {
            val id = li.attr("data-watch").trim()
            if (!SERVER_ID_REGEX.matches(id)) continue
            val serverName = li.selectFirst(".watch-server-name")?.text()?.trim()
                .orEmpty().ifBlank { "server" }
            val quality = li.selectFirst("span.quality")?.text()?.trim().orEmpty()
            val label = if (quality.isEmpty() || quality.contains("متعدد")) {
                serverName
            } else {
                "$serverName $quality"
            }
            servers += ServerEntry(id, label, quality)
        }
        report.append(" servers=").append(servers.size)
            .append(" names=").append(servers.joinToString(",") { it.label })
        if (episodeId == null || servers.isEmpty()) {
            emitDebug(report.toString(), episodeUrl, callback)
            return true
        }

        // Own HLS servers first (verified multi-quality), then the rest;
        // FHD-labelled entries are known 1080p, so they are only probed
        // if nothing at or below 720p was found.
        fun priority(entry: ServerEntry): Int {
            val n = entry.label.lowercase()
            return when {
                n.startsWith("anime4up") -> 0
                n.startsWith("megamax") -> 1
                n.startsWith("mp4upload") -> 2
                n.startsWith("uqload") -> 3
                n.startsWith("dood") -> 4
                n.startsWith("vik") -> 5
                n.startsWith("mega") -> 6
                else -> 7
            }
        }
        val ordered = servers.sortedBy { priority(it) }
        val normal = ordered.filter { !it.quality.contains("FHD", ignoreCase = true) }
            .take(12)
        val fhdOnly = ordered.filter { it.quality.contains("FHD", ignoreCase = true) }

        val sink = LinkSink()
        val seenStreams = linkedSetOf<String>()
        val stats = Stats()
        val subtitleSeen = mutableSetOf<String>()
        suspend fun process(entry: ServerEntry) {
            val embedUrl = resolveServer(
                episodeUrl, base, episodeId, entry, episodeResponse.cookies, report
            ) ?: return
            val hint = if (entry.quality.contains("SD", ignoreCase = true)) 480 else 0
            var emitted = scrapeEmbed(
                embedUrl, entry.label, episodeUrl, hint,
                sink, seenStreams, report, depth = 0, stats = stats,
                subtitleCallback = subtitleCallback, subtitleSeen = subtitleSeen
            )
            if (emitted == 0) {
                val collected = mutableListOf<ExtractorLink>()
                runCatching {
                    loadExtractor(embedUrl, enc(episodeUrl), subtitleCallback) {
                        collected += it
                    }
                }
                emitted = expandLinks(
                    entry.label, collected, episodeUrl, sink, seenStreams,
                    qualityHint = hint, stats = stats
                )
                if (emitted > 0) {
                    report.append(" ").append(entry.label).append(":extractor")
                }
            }
            if (emitted == 0) {
                report.append(" ").append(entry.label).append(":none")
            }
        }
        for (entry in normal) process(entry)
        if (!sink.hasBucketed && sink.fallbacks.isEmpty()) {
            for (entry in fhdOnly.take(3)) process(entry)
        }
        report.append(" mastersSplit=").append(stats.masters)
            .append(" variants=").append(stats.variants)

        if (sink.flush(callback) == 0) {
            emitDebug(report.toString(), episodeUrl, callback)
        }
        return true
    }

    /** POST ep/kind/id to the episode URL; returns the embed ("play") URL. */
    private suspend fun resolveServer(
        episodeUrl: String,
        base: String,
        episodeId: String,
        entry: ServerEntry,
        cookies: Map<String, String>,
        report: StringBuilder
    ): String? {
        val resolveUrl = episodeUrl.substringBefore("?") + "?a4sl_media=1"
        val response = try {
            app.post(
                resolveUrl,
                referer = enc(episodeUrl),
                cookies = cookies,
                headers = mapOf(
                    "Accept" to "application/json",
                    "Origin" to base
                ),
                data = mapOf(
                    "ep" to episodeId,
                    "kind" to "watch",
                    "id" to entry.id
                )
            )
        } catch (e: Exception) {
            report.append(" ").append(entry.label).append(":resolveExc=")
                .append(e.javaClass.simpleName)
            return null
        }
        val play = PLAY_REGEX.find(response.text)?.groupValues?.get(1)
            ?.replace("\\/", "/")
        report.append(" ").append(entry.label).append(":resolve")
            .append(response.code).append("/").append(play?.let { hostOf(it) } ?: "noPlay")
        return play?.takeIf { it.startsWith("http") }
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
                .filter { it.startsWith("http") && !it.contains("animee4up") }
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
        private const val GATEWAY_URL = "https://anime4up.moe/"
        @Volatile
        private var cachedBase: String? = null
        private val DATA_X_REGEX = Regex("""data-x="([^"]+)"""")
        private val PASSWORD_REGEX = Regex("""initSecureLinks\("([^"]+)"\)""")
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EP_NUM_REGEX = Regex("""(\d+)""")
        private val PAGE_NUM_REGEX = Regex("""/page/(\d+)/""")
        private val EPISODE_ID_REGEX = Regex("""const episodeId = (\d+)""")
        private val SERVER_ID_REGEX = Regex("""[a-f0-9]{64}""")
        private val PLAY_REGEX = Regex(""""play"\s*:\s*"([^"]+)"""")
        private val STREAM_URL_JS_REGEX =
            Regex("""let streamUrl = "(https?://[^"]+)"""")
        private val SUBTITLE_REGEX =
            Regex(""""file"\s*:\s*"(https?://[^"]+\.vtt[^"]*)"""")
        private val TITLE_REGEX = Regex("""<title>([^<]*)</title>""")
        private val STREAM_URL_REGEX =
            Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)""")
        private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
    }
}

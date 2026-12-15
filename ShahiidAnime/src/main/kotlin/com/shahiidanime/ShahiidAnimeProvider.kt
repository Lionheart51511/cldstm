package com.shahiidanime

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

/**
 * Shahiid Anime (shahiid-anime.net) — substitute for Animeiat
 * (animeiat.tv now redirects to example.com; verified 2026-12-15).
 * Structure verified from raw HTML via curl (mobile UA, no login):
 * - WordPress catalog. Cards: div.one-poster, title h2 a, poster
 *   img.wp-post-image src, type span.poster-type (TV/ONA/Bluray...).
 * - Sections: آخر الحلقات /episodes/, قائمة الأنمي /series/,
 *   أفلام الأنمي /anime/, الأنميات المدبلجة /seriesDubbed/;
 *   all paginate /page/N/. Search is WordPress /?s=<query>.
 * - Series page /series/<slug>/ (dubbed: /seriesDubbed/) lists season
 *   cards linking /seasons/<slug>/ (dubbed: /seasonsDubbed/); a season
 *   page lists episode links /episodes/<slug>/ (dubbed:
 *   /episodesDubbed/) with text "أنمي X الحلقة N مترجمة".
 * - Playback: episode page server tabs .movies-servers a.buttosn carry
 *   data-serv/data-server-id/data-post; GET wp-admin/admin-ajax.php
 *   ?action=codecanal_ajax_request&post=&server_id=&serv= returns an
 *   iframe (verified: Megamax share4max.com/iframe/<id>, Okru
 *   ok.ru/videoembed/<id>, Dood dood.to/e/<id>, Leech
 *   share4max.com/e/<id>). Movie pages instead embed the iframe HTML
 *   directly in data-frameserver (megamax.me/iframe, ok.ru...).
 *   ok.ru embed exposes an HLS master (144/240/360/480/720/1080
 *   variants verified via curl) so the 360/480/720 rule buckets it;
 *   share4max/megamax are SPA players with no stream in HTML and
 *   dood is Cloudflare-gated to curl, so those rely on extractors
 *   after our own scrape finds nothing.
 */
class ShahiidAnimeProvider : MainAPI() {
    override var mainUrl = "https://shahiid-anime.net"
    override var name = "shahiidanime_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "$mainUrl/episodes/" to "آخر الحلقات",
        "$mainUrl/series/" to "قائمة الأنمي",
        "$mainUrl/anime/" to "أفلام الأنمي",
        "$mainUrl/seriesDubbed/" to "الأنميات المدبلجة"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data
        else request.data.trimEnd('/') + "/page/$page/"
        val document = app.get(url, referer = "$mainUrl/").document
        val cards = document.parseCards()
        return newHomePageResponse(request.name, cards, hasNext = cards.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val url = "$mainUrl/?s=" + URLEncoder.encode(query, "UTF-8")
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
        for (card: Element in select("div.one-poster")) {
            val titleLink: Element = card.selectFirst("h2 a[href]") ?: continue
            val href: String = fixUrlNull(titleLink.attr("href")) ?: continue
            if (!href.contains("shahiid-anime.net")) continue
            val title = titleLink.text().trim()
            if (title.isEmpty() || title.contains("+18") || title.contains("هنتاي")) continue
            if (!seen.add(href)) continue
            val poster: String? = card.selectFirst("img.wp-post-image")
                ?.attr("src")?.trim()?.let { fixUrlNull(it) }
            val type = if (href.contains("/anime/")) TvType.AnimeMovie else TvType.Anime
            results += newMovieSearchResponse(title, href, type) {
                this.posterUrl = poster
            }
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val document = app.get(url, referer = "$mainUrl/").document
        val title = document.selectFirst("h1")?.text()?.trim().orEmpty()
            .ifBlank { name }
        val poster: String? = document
            .selectFirst("meta[property=og:image]")?.attr("content")
            ?.trim()?.let { fixUrlNull(it) }
        val plot = document.selectFirst(".head-s-story")?.text()?.trim()
            ?.removePrefix("قصة هذا الموسم:")?.removePrefix("قصة الأنمي:")
            ?.trim()?.ifBlank { null }
            ?: document.selectFirst("meta[property=og:description]")
                ?.attr("content")?.trim()?.ifBlank { null }
        val tags = document.select("a[href*=/series-cats/], a[href*=/anime-cats/]")
            .map { it.text().trim() }
            .filter { it.isNotEmpty() && !it.contains("+18") && !it.contains("هنتاي") }
            .distinct()
        val year = document.selectFirst("a[href*=_years/]")?.text()?.trim()
            ?.let { YEAR_REGEX.find(it)?.value?.toIntOrNull() }
        val recommendations = document.parseCards()
            .filter { it.url.trimEnd('/') != url.trimEnd('/') }
            .distinctBy { it.url }
            .take(20)

        val isSingle = url.contains("/anime/") || url.contains("/episodes") ||
            url.contains("/seasons") && collectEpisodeLinks(document).isEmpty()
        if (isSingle) {
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
        }

        // Series page lists season cards; season page lists episodes.
        val seasonUrls = document.select("div.one-poster h2 a[href]")
            .mapNotNull { fixUrlNull(it.attr("href")) }
            .filter { it.contains("/seasons") }
            .distinct()
        val episodes = mutableListOf<Episode>()
        val seenEpisodes = mutableSetOf<String>()
        if (seasonUrls.isEmpty()) {
            addEpisodes(document, 1, poster, seenEpisodes, episodes)
        } else {
            for ((index, seasonUrl) in seasonUrls.take(20).withIndex()) {
                val seasonDoc = if (seasonUrl.trimEnd('/') == url.trimEnd('/')) {
                    document
                } else {
                    runCatching {
                        app.get(seasonUrl, referer = enc(url)).document
                    }.getOrNull() ?: continue
                }
                addEpisodes(seasonDoc, index + 1, poster, seenEpisodes, episodes)
            }
        }
        if (episodes.isEmpty()) {
            return newMovieLoadResponse(title, url, TvType.Anime, url) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
            }
        }
        episodes.sortWith(compareBy({ it.season ?: 1 }, { it.episode ?: Int.MAX_VALUE }))
        return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.tags = tags
            this.recommendations = recommendations
        }
    }

    private fun collectEpisodeLinks(document: Document): List<Pair<String, String>> {
        val links = linkedMapOf<String, String>()
        for (a: Element in document.select("a[href]")) {
            val href: String = fixUrlNull(a.attr("href")) ?: continue
            if (!href.contains("/episodes")) continue
            val text = a.text().trim()
            if (!text.contains("الحلقة")) continue
            if (href !in links) links[href] = text
        }
        return links.entries.map { it.key to it.value }
    }

    private fun addEpisodes(
        document: Document,
        season: Int,
        poster: String?,
        seen: MutableSet<String>,
        out: MutableList<Episode>
    ) {
        for ((href, label) in collectEpisodeLinks(document)) {
            if (!seen.add(href)) continue
            val epNum = EP_NUM_REGEX.find(label)?.groupValues?.get(1)?.toIntOrNull()
            out += newEpisode(href) {
                this.name = label
                this.season = season
                this.episode = epNum
                this.posterUrl = poster
            }
        }
    }

    private data class ServerEntry(
        val label: String,
        val embed: String?,
        val serv: String,
        val serverId: String,
        val post: String,
        val isFilm: String
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val report = StringBuilder("DEBUG")
        report.append(" page=").append(data.substringAfter(mainUrl))
        val pageResponse = try {
            app.get(data, referer = "$mainUrl/")
        } catch (e: Exception) {
            report.append(" pageExc=").append(e.javaClass.simpleName)
                .append(":").append(e.message?.take(80))
            emitDebug(report.toString(), data, callback)
            return true
        }
        report.append(" pageCode=").append(pageResponse.code)
        val document = pageResponse.document
        val servers = mutableListOf<ServerEntry>()
        for (a: Element in document.select(".movies-servers a.buttosn")) {
            val label = a.text().trim().ifBlank { "server" }
            val frame = a.attr("data-frameserver")
            val embed = IFRAME_REGEX.find(frame)?.groupValues?.get(1)
                ?.let { fixEmbed(it) }
            servers += ServerEntry(
                label = label,
                embed = embed,
                serv = a.attr("data-serv").trim(),
                serverId = a.attr("data-server-id").trim(),
                post = a.attr("data-post").trim(),
                isFilm = a.attr("data-is_film").trim()
            )
        }
        // Initial iframe already rendered in the page (first server).
        val initialEmbed = document.selectFirst("#services-cntn-ajax iframe[src]")
            ?.attr("src")?.trim()?.let { fixEmbed(it) }
        report.append(" servers=").append(servers.size)
            .append(" names=").append(servers.joinToString(",") { it.label })
        if (servers.isEmpty() && initialEmbed == null) {
            emitDebug(report.toString(), data, callback)
            return true
        }

        fun priority(entry: ServerEntry): Int {
            val n = entry.label.lowercase()
            return when {
                n.startsWith("ok") -> 0
                n.contains("megamax") -> 1
                n.contains("leech") -> 2
                n.contains("dood") -> 3
                else -> 4
            }
        }
        val sink = LinkSink()
        val seenStreams = linkedSetOf<String>()
        val seenEmbeds = mutableSetOf<String>()
        val stats = Stats()
        val subtitleSeen = mutableSetOf<String>()

        suspend fun process(label: String, embedUrl: String) {
            if (!seenEmbeds.add(embedUrl)) return
            val hint = when {
                label.contains("FHD", ignoreCase = true) || label.contains("1080") -> 1080
                label.contains("HD", ignoreCase = true) || label.contains("720") -> 720
                label.contains("SD", ignoreCase = true) || label.contains("480") -> 480
                else -> 0
            }
            var emitted = scrapeEmbed(
                embedUrl, label, data, hint,
                sink, seenStreams, report, depth = 0, stats = stats,
                subtitleCallback = subtitleCallback, subtitleSeen = subtitleSeen
            )
            if (emitted == 0) {
                val collected = mutableListOf<ExtractorLink>()
                runCatching {
                    loadExtractor(embedUrl, enc(data), subtitleCallback) {
                        collected += it
                    }
                }
                emitted = expandLinks(
                    label, collected, data, sink, seenStreams,
                    qualityHint = hint, stats = stats
                )
                if (emitted > 0) report.append(" ").append(label).append(":extractor")
            }
            if (emitted == 0) report.append(" ").append(label).append(":none")
        }

        for (entry in servers.sortedBy { priority(it) }.take(8)) {
            val embedUrl = entry.embed ?: resolveServer(entry, data, pageResponse.cookies, report)
            if (embedUrl != null) process(entry.label, embedUrl)
        }
        if (initialEmbed != null && sink.fallbacks.isEmpty() && !sink.hasBucketed) {
            process("Megamax", initialEmbed)
        }
        report.append(" mastersSplit=").append(stats.masters)
            .append(" variants=").append(stats.variants)
        if (sink.flush(callback) == 0) {
            emitDebug(report.toString(), data, callback)
        }
        return true
    }

    /** GET admin-ajax codecanal_ajax_request; returns the iframe URL. */
    private suspend fun resolveServer(
        entry: ServerEntry,
        pageUrl: String,
        cookies: Map<String, String>,
        report: StringBuilder
    ): String? {
        if (entry.post.isEmpty() || entry.serv.isEmpty()) return null
        val query = StringBuilder("$mainUrl/wp-admin/admin-ajax.php")
            .append("?action=codecanal_ajax_request")
            .append("&post=").append(entry.post)
            .append("&server_id=").append(entry.serverId)
            .append("&serv=").append(entry.serv)
        if (entry.isFilm.isNotEmpty()) query.append("&is_film=").append(entry.isFilm)
        val response = try {
            app.get(
                query.toString(),
                referer = enc(pageUrl),
                cookies = cookies,
                headers = mapOf("X-Requested-With" to "XMLHttpRequest")
            )
        } catch (e: Exception) {
            report.append(" ").append(entry.label).append(":ajaxExc=")
                .append(e.javaClass.simpleName)
            return null
        }
        val embed = IFRAME_REGEX.find(response.text)?.groupValues?.get(1)
            ?.let { fixEmbed(it) }
        report.append(" ").append(entry.label).append(":ajax")
            .append(response.code).append("/").append(embed?.let { hostOf(it) } ?: "noIframe")
        return embed
    }

    private fun fixEmbed(url: String): String? {
        val clean = url.replace("\\/", "/").trim()
        return when {
            clean.startsWith("http") -> clean
            clean.startsWith("//") -> "https:$clean"
            else -> fixUrlNull(clean)
        }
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
        private val YEAR_REGEX = Regex("""(19|20)\d{2}""")
        private val EP_NUM_REGEX = Regex("""الحلقة\s*(\d+)""")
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

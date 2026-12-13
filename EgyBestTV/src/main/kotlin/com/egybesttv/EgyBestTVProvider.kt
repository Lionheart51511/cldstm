package com.egybesttv

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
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
 * EgyBestTV (egybesttv.net) — WordPress site.
 *
 * Verified against the live site (Dec 2026):
 * - Cards (home / listings / search): a single <a> wrapping <img> poster + <h3>
 *   title, an optional bare rating text and a ribbon. Posters lazy-load, the
 *   real URL lives in a data-* attribute and points at wp-content/uploads.
 * - Listings: /last/, /movies/, /series/ (latest episodes),
 *   /category/series/, /category/anime/ — pagination is <listing>/page/<n>/.
 * - Search: WordPress style  /?s=<query>  (pagination uses &page=<n>).
 * - Detail: <h1> title, metadata <table> with Arabic label/value rows,
 *   plot under an <h2>القصة</h2>, cast under <h2>الابطال</h2>, a player box
 *   under المشاهدة, a download table (الجودة | اسم الملف | التحميل) and, for
 *   series/episodes, an episode list under الحلقات والموسم.
 */
class EgyBestTVProvider : MainAPI() {
    override var mainUrl = "https://egybesttv.net"
    override var name = "egybesttv_abdo"
    override var lang = "ar"

    // Must stay in sync with tvTypes in EgyBestTV/build.gradle.kts.
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val hasMainPage = true
    override val hasDownloadSupport = true

    override val mainPage = mainPageOf(
        "$mainUrl/last/" to "أحدث الإضافات",
        "$mainUrl/movies/" to "أفلام",
        "$mainUrl/category/series/" to "مسلسلات",
        "$mainUrl/series/" to "أحدث الحلقات",
        "$mainUrl/category/anime/" to "أنمي",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else "${request.data}page/$page/"
        val document = app.get(url, referer = "$mainUrl/").document
        val home = document.selectCards()
        return newHomePageResponse(request.name, home, hasNext = home.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val document = app.get("$mainUrl/?s=$encoded", referer = "$mainUrl/").document
        return document.selectCards()
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url, referer = "$mainUrl/").document

        val title = document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val poster = document.select("img")
            .firstNotNullOfOrNull { it.posterUrl() }
        val plot = document.sectionText("القصة")
        val meta = document.metadata()
        val year = meta["سنة الإنتاج"]?.let { YEAR_REGEX.find(it)?.value?.toIntOrNull() }
            ?: YEAR_REGEX.find(title)?.value?.toIntOrNull()
        val score = meta["التقييم"]?.let { RATING_REGEX.find(it)?.value?.toDoubleOrNull() }
        val duration = meta["المدة"]?.let { parseDuration(it) }
        val tags = meta["النوع"]?.split("،", ",", "/")
            ?.map { it.trim() }?.filter { it.isNotEmpty() }
        val recommendations = document.selectCards()
            .filter { it.url != url }
            .distinctBy { it.url }
            .take(20)

        val episodes = document.episodes()
        val type = typeOf(title, url)

        return if (episodes.isNotEmpty() || type == TvType.TvSeries) {
            val episodeList = episodes.ifEmpty {
                listOf(newEpisode(url) { this.name = title; this.episode = 1 })
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodeList) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.duration = duration
                this.score = score?.let { Score.from10(it) }
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, type, url) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.duration = duration
                this.score = score?.let { Score.from10(it) }
                this.recommendations = recommendations
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = app.get(data, referer = "$mainUrl/").document
        var found = false

        val seen = linkedSetOf<String>()
        for (candidate in document.serverCandidates()) {
            val lower = candidate.lowercase()
            val label = shortHost(candidate)
            when {
                lower.contains(".m3u8") || lower.contains(".mp4") -> {
                    if (emitStream(label, candidate, data, callback, seen,
                            qualityHint = qualityOf(candidate)) > 0) {
                        found = true
                    }
                }
                else -> {
                    val collected = mutableListOf<ExtractorLink>()
                    val ok = runCatching {
                        loadExtractor(candidate, enc(data), subtitleCallback) {
                            collected += it
                        }
                    }.getOrDefault(false)
                    if (expandLinks(label, collected, data, callback, seen) > 0 || ok) {
                        found = true
                    }
                }
            }
        }
        return found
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

    private fun shortHost(url: String): String =
        url.substringAfter("://").substringBefore("/").substringBefore(":")
            .removePrefix("www.").substringBefore(".")
            .ifBlank { name }

    /**
     * Emit a stream link. For HLS masters: original as "Auto" first
     * (the previously working link), then one link per #EXT-X-STREAM-INF
     * variant labeled with its height, highest first, max 6.
     * Same implementation as qfilm_abdo / egybest_2_abdo v2.
     */
    private suspend fun emitStream(
        label: String,
        streamUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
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
        callback(
            newExtractorLink(
                name, "$label Auto", streamUrl,
                if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = enc(referer)
                if (qualityHint > 0) this.quality = qualityHint
                if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                this.extractorData = extractorData
                if (audioTracks.isNotEmpty()) this.audioTracks = audioTracks
            }
        )
        if (!isM3u8) return 1
        var emitted = 1
        val playlist = runCatching {
            app.get(streamUrl, referer = enc(referer), headers = safeHeaders).text
        }.getOrNull() ?: return emitted
        if (!playlist.contains("#EXT-X-STREAM-INF")) return emitted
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
            if (!seen.add(variantUrl)) continue
            callback(
                newExtractorLink(
                    name, "$label ${height}p", variantUrl, ExtractorLinkType.M3U8
                ) {
                    this.referer = enc(referer)
                    this.quality = height
                    if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                    this.extractorData = extractorData
                    if (audioTracks.isNotEmpty()) this.audioTracks = audioTracks
                }
            )
            emitted++
        }
        return emitted
    }

    /**
     * Expand links collected from loadExtractor: HLS masters go through
     * emitStream (Auto + quality variants, headers preserved), other
     * links pass through unchanged apart from an encoded referer.
     */
    private suspend fun expandLinks(
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        var emitted = 0
        for (link in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                emitted += emitStream(
                    label.ifBlank { link.name }, link.url,
                    link.referer.ifBlank { fallbackReferer }, callback, seen,
                    link.headers, link.quality, link.extractorData, link.audioTracks
                )
            } else if (seen.add(link.url)) {
                link.referer = enc(link.referer.ifBlank { fallbackReferer })
                callback(link)
                emitted++
            }
        }
        return emitted
    }

    // ---------------------------------------------------------------- cards

    private fun Document.selectCards(): List<SearchResponse> {
        // Real card markup (verified in raw HTML): <a class="postBlockCol">
        // wrapping <div class="postBlockColImg"><img data-src=poster></div>
        // and <h3 class="title">. The img is NOT a direct child of the <a>.
        val cards = select("a.postBlockCol")
            .ifEmpty { select("a:has(img):has(h3)") }
        return cards.mapNotNull { it.toSearchResponse() }.distinctBy { it.url }
    }

    private fun Element.toSearchResponse(): SearchResponse? {
        val href = fixUrlNull(attr("href"))?.takeIf { it.startsWith(mainUrl) } ?: return null
        val title = selectFirst("h3")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val poster = selectFirst("img")?.posterUrl()
        val year = YEAR_REGEX.find(title)?.value?.toIntOrNull()
        // Rating is a bare number inside the card link, next to the ribbon.
        val rating = ownText().let { RATING_REGEX.find(it)?.value?.toDoubleOrNull() }

        return when (typeOf(title, href)) {
            TvType.TvSeries -> newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
            TvType.Anime -> newMovieSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = poster
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
            else -> newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
        }
    }

    /** Real poster URL, skipping the lazy-load placeholder. */
    private fun Element.posterUrl(): String? {
        val candidates = listOf(
            attr("data-src"), attr("data-lazy-src"), attr("data-original"),
            attr("srcset").substringBefore(" "), attr("src"),
        ).filter { it.isNotBlank() }
        val real = candidates.firstOrNull { it.contains("wp-content/uploads") }
            ?: candidates.firstOrNull { !it.contains("placeholder", ignoreCase = true) }
        return fixUrlNull(real)
    }

    private fun typeOf(title: String, url: String): TvType {
        val decoded = runCatching { java.net.URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)
        return when {
            title.startsWith("مسلسل") || title.startsWith("برنامج") ||
                decoded.contains("/series/") || decoded.contains("الحلقة") -> TvType.TvSeries
            title.startsWith("انمي") || title.startsWith("أنمي") ||
                decoded.contains("/category/anime") -> TvType.Anime
            else -> TvType.Movie
        }
    }

    // --------------------------------------------------------------- detail

    /** Arabic label -> value rows from the metadata table. */
    private fun Document.metadata(): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (row in select("table tr")) {
            val cells = row.select("td, th")
            if (cells.size >= 2) {
                val label = cells[0].text().trim()
                val value = cells[1].text().trim()
                if (label.isNotEmpty() && value.isNotEmpty() && label.length <= 30) {
                    map.putIfAbsent(label, value)
                }
            }
        }
        return map
    }

    /** Paragraph following the <h2> whose text contains [heading]. */
    private fun Document.sectionText(heading: String): String? {
        val h2 = select("h2").firstOrNull { it.text().contains(heading) } ?: return null
        var el = h2.nextElementSibling()
        while (el != null) {
            if (el.tagName() == "p" && el.text().isNotBlank()) return el.text().trim()
            if (el.tagName() == "h2") break
            el = el.nextElementSibling()
        }
        return h2.parent()?.selectFirst("p")?.text()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun Document.episodes() =
        select("a[href]")
            .filter { link ->
                val text = link.text()
                text.contains("الحلقة") && EPISODE_REGEX.containsMatchIn(text)
            }
            .mapNotNull { link ->
                val href = fixUrlNull(link.attr("href")) ?: return@mapNotNull null
                val number = EPISODE_REGEX.find(link.text())?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@mapNotNull null
                newEpisode(href) {
                    this.name = "الحلقة $number"
                    this.episode = number
                    this.season = 1
                }
            }
            .distinctBy { it.episode }
            .sortedBy { it.episode }

    // -------------------------------------------------------------- servers

    /**
     * Candidate watch/embed/download URLs on a detail page: player iframes,
     * <video>/<source>, data-* / onclick attributes holding a URL, download
     * table links, and stream URLs embedded in scripts. The site gates some
     * content behind a subscription, so this can legitimately be empty for
     * guests — loadLinks then returns false instead of inventing links.
     */
    private fun Document.serverCandidates(): List<String> {
        val candidates = linkedSetOf<String>()

        // Real server markup (verified in raw HTML): each server is
        // <li onclick="loadIframe(this, 'https://egybesttv.net/watch/?url=<base64>')">
        // where the base64 decodes to the real embed URL on the host
        // (bysetayico, cybervynx, vidmoly, ...). Decode it so loadExtractor
        // receives the embed directly instead of the site's watch wrapper.
        for (li in select("#watch-servers-list li[onclick], .servList li[onclick]")) {
            val watchUrl = URL_REGEX.find(li.attr("onclick"))?.value ?: continue
            decodeWatchUrl(watchUrl)?.let { candidates += it }
        }

        select("iframe[src], embed[src], video[src], source[src]").forEach { el ->
            fixUrlNull(el.attr("src"))?.let { candidates += it }
        }

        // Any element carrying a URL in a data-* or onclick attribute
        // (player box, server buttons, download buttons with href="#").
        for (el in select("[data-src], [data-url], [data-link], [data-embed], [data-video], [onclick]")) {
            for (attr in el.attributes()) {
                URL_REGEX.findAll(attr.value).forEach { candidates += it.value }
            }
        }

        // Download table: real hrefs only (the site also renders href="#").
        select("table a[href]").forEach { el ->
            val href = el.attr("href")
            if (href.startsWith("http")) candidates += fixUrl(href)
        }

        // Stream / embed URLs inside inline scripts.
        for (script in select("script")) {
            for (match in URL_REGEX.findAll(script.data())) {
                val u = match.value
                if (u.contains(".m3u8") || u.contains(".mp4") ||
                    u.contains("embed") || u.contains("player")
                ) {
                    candidates += u.replace("\\/", "/")
                }
            }
        }

        return candidates.map { candidate ->
            // Any leftover watch-wrapper URL gets decoded to its embed too.
            if (candidate.contains("/watch/?url=")) decodeWatchUrl(candidate) ?: candidate
            else candidate
        }.filter { candidate ->
            val lower = candidate.lowercase()
            !lower.contains("wp-content/uploads") &&
                !lower.contains("egybesttv.net/watch") &&
                !lower.endsWith(".jpg") && !lower.endsWith(".png") &&
                !lower.contains("facebook.com") && !lower.contains("twitter.com") &&
                !lower.contains("t.me/") && !lower.contains("youtube.com")
        }
    }

    /** egybesttv.net/watch/?url=<url-encoded base64 embed> -> embed URL. */
    private fun decodeWatchUrl(watchUrl: String): String? = runCatching {
        val encoded = watchUrl.substringAfter("url=", "").substringBefore("&")
        val base64 = java.net.URLDecoder.decode(encoded, "UTF-8")
        val decoded = String(android.util.Base64.decode(base64, android.util.Base64.DEFAULT))
        decoded.takeIf { it.startsWith("http") }
    }.getOrNull()

    private fun qualityOf(url: String): Int =
        QUALITY_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun parseDuration(text: String): Int? {
        // Site formats seen: "1:42:52" and "1h 20m".
        Regex("""(\d+):(\d{2})(?::(\d{2}))?""").find(text)?.let { match ->
            val first = match.groupValues[1].toIntOrNull() ?: return null
            val second = match.groupValues[2].toIntOrNull() ?: return null
            return if (match.groupValues[3].isNotEmpty()) first * 60 + second else first
        }
        val hours = Regex("""(\d+)\s*h""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val minutes = Regex("""(\d+)\s*m""").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val total = hours * 60 + minutes
        return total.takeIf { it > 0 }
    }

    companion object {
        private val YEAR_REGEX = Regex("""\b(19|20)\d{2}\b""")
        private val RATING_REGEX = Regex("""\b\d{1,2}(?:\.\d+)?\b""")
        private val EPISODE_REGEX = Regex("""الحلقة\s*(\d+)""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        private val URL_REGEX = Regex("""https?://[^\s"'<>\\)]+""")
    }
}

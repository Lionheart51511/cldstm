package com.onlinewrestling

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup

/** One playback candidate: a direct stream URL or an embed page. */
data class Candidate(
    val label: String,
    val url: String,
    val referer: String,
    val qualityHint: Int = 0
)

/**
 * Shared playback engine (adapted from the proven TopCinema provider
 * and FaselHD Vinovo extractor):
 * - Embed pages are scraped ourselves first (raw HTML + Dean Edwards
 *   packed JS unpacked by index parsing + Streamtape robotlink +
 *   nested iframes + Vinovo API); built-in extractors are fallback.
 *   An embed page itself is never emitted as VIDEO.
 * - Candidate streams are probed (HLS playlist fetched and expanded
 *   to real variants; MP4 range-probed, explicit 403/404/410 dropped).
 * - Quality rule, applied once over the WHOLE title after collecting
 *   from every server: only 360p, 480p, then 720p (bucketed by
 *   height), one per bucket per server, in that order. No Auto above
 *   720p, nothing higher, unknown quality treated as above the cap.
 *   Sole exception: if the title has nothing at or below 720p from
 *   any source, the single lowest available link is emitted, labeled
 *   "(fallback)".
 * - Every referer/header URL goes through enc() so Arabic slugs are
 *   percent-encoded and legal in HTTP headers.
 * - DEBUG links (two inert debug.invalid) only when zero links.
 */
object Shared {
    fun enc(url: String): String {
        val sb = StringBuilder()
        for (b in url.toByteArray(Charsets.UTF_8)) {
            val c = b.toInt() and 0xFF
            if (c < 128) sb.append(c.toChar())
            else sb.append('%').append(String.format("%02X", c))
        }
        return sb.toString()
    }

    fun isAdult(text: String): Boolean =
        text.contains("+18") || text.contains("18+", ignoreCase = true) ||
            text.contains("للكبار فقط") || text.contains("adult", ignoreCase = true)

    fun cleanTitle(raw: String): String = raw
        .replace(Regex("^(مشاهدة\\s+)?(فيلم|مسلسل|انمي|أنمي|برنامج|عرض)\\s+"), "")
        .replace(Regex("\\s+(اون لاين|أون لاين)\\s*$"), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة|كامل)\\s*$"), "")
        .replace(Regex("\\s*\\((19|20)\\d{2}\\)\\s*$"), "")
        .replace(Regex("\\s+(19|20)\\d{2}\\s*$"), "")
        .replace(Regex("\\s+(مترجم|مترجمة|مدبلج|مدبلجة)\\s*$"), "")
        .trim()
        .ifEmpty { raw.trim() }

    fun cleanSeriesTitle(raw: String): String {
        var title = raw
            .replace(Regex("\\s+(الحلقة|حلقة)\\s+\\d+.*$"), "")
            .replace(
                Regex(
                    "\\s+الموسم\\s+(الاول|الأول|الثاني عشر|الثاني|الثالث|الرابع|" +
                        "الخامس|السادس|السابع|الثامن|التاسع|العاشر|" +
                        "الحادي عشر|\\d+)\\s*$"
                ), ""
            )
        title = cleanTitle(title)
        return title.ifEmpty { cleanTitle(raw) }
    }

    fun seasonOf(text: String): Int? {
        Regex("""الموسم\s*(\d+)""").find(text)?.groupValues?.get(1)
            ?.toIntOrNull()?.let { return it }
        val ordinals = listOf(
            "الاول" to 1, "الأول" to 1, "الثاني" to 2, "الثالث" to 3,
            "الرابع" to 4, "الخامس" to 5, "السادس" to 6, "السابع" to 7,
            "الثامن" to 8, "التاسع" to 9, "العاشر" to 10,
            "الحادي عشر" to 11, "الثاني عشر" to 12
        )
        return ordinals.sortedByDescending { it.first.length }
            .firstOrNull { text.contains("الموسم ${it.first}") }?.second
    }

    fun episodeOf(text: String): Int? =
        Regex("""(?:الحلقة|حلقة)\s*(\d+)""").find(text)?.groupValues?.get(1)?.toIntOrNull()

    fun yearOf(text: String): Int? =
        Regex("""(19|20)\d{2}""").find(text)?.value?.toIntOrNull()

    fun hostLabel(url: String): String =
        url.substringAfter("://").substringBefore("/").substringBefore(":")
            .removePrefix("www.").substringBefore(".")
            .replaceFirstChar { it.uppercase() }
            .ifBlank { "Server" }

    suspend fun resolveAll(
        providerName: String,
        candidates: List<Candidate>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        debug: MutableList<String>
    ): Boolean {
        val unique = candidates
            .filter { it.url.startsWith("http") }
            .distinctBy { it.url }
            .sortedBy { hostPriority(it.url) }
            .take(10)
        debug += "servers=${unique.size}"
        val collected = mutableListOf<ExtractorLink>()
        val collect: (ExtractorLink) -> Unit = { collected += it }
        val seen = linkedSetOf<String>()
        for (candidate in unique) {
            runCatching {
                resolveCandidate(
                    providerName, candidate, subtitleCallback, collect, seen, debug
                )
            }.onFailure { debug += "${candidate.label}=${it.javaClass.simpleName}" }
        }
        debug += "links=${collected.size}"
        val selected = selectLinks(collected)
        selected.forEach(callback)
        if (selected.isEmpty()) {
            val info = debug.joinToString(" ").take(380)
            callback(
                newExtractorLink(
                    providerName, "DEBUG 1: $info",
                    "https://debug.invalid/$providerName/1", ExtractorLinkType.VIDEO
                ) { this.referer = "https://debug.invalid/" }
            )
            callback(
                newExtractorLink(
                    providerName,
                    "DEBUG 2: hosts=" + unique.joinToString(",") { hostLabel(it.url) }.take(300),
                    "https://debug.invalid/$providerName/2", ExtractorLinkType.VIDEO
                ) { this.referer = "https://debug.invalid/" }
            )
        }
        return true
    }

    private fun hostPriority(url: String): Int {
        val host = url.lowercase()
        return when {
            host.contains("vidmoly") || host.contains("vinovo") ||
                host.contains("streamtape") -> 0
            host.contains("mixdrop") || host.contains("mxdrop") ||
                host.contains("lulu") || host.contains("luplay") ||
                host.contains("byse") || host.contains("filemoon") ||
                host.contains("voe") || host.contains("vidlo") ||
                host.contains("megamax") || host.contains("liiivideo") ||
                host.contains("ok.ru") || host.contains("vk") -> 1
            host.contains(".m3u8") || host.contains(".mp4") -> 0
            else -> 2
        }
    }

    private suspend fun resolveCandidate(
        providerName: String,
        candidate: Candidate,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>,
        debug: MutableList<String>
    ): Int {
        val lower = candidate.url.lowercase()
        if (lower.contains(".m3u8") || lower.contains(".mp4")) {
            return emitStream(
                providerName, candidate.label, candidate.url, candidate.referer,
                callback, seen, qualityHint = candidate.qualityHint
            )
        }
        if (lower.contains("vinovo.")) {
            val emitted = vinovoExtract(
                providerName, candidate, subtitleCallback, callback, seen
            )
            if (emitted > 0) {
                debug += "${candidate.label} vinovo=$emitted"
                return emitted
            }
        }
        val scraped = scrapeEmbed(
            providerName, candidate.label, candidate.url, candidate.referer,
            candidate.qualityHint, callback, seen, 0
        )
        if (scraped > 0) {
            debug += "${candidate.label} streams=$scraped"
            return scraped
        }
        val extracted = mutableListOf<ExtractorLink>()
        runCatching {
            loadExtractor(candidate.url, enc(candidate.referer), subtitleCallback) {
                extracted += it
            }
        }
        val emitted = expandLinks(
            providerName, candidate.label, extracted, candidate.referer,
            candidate.qualityHint, callback, seen
        )
        if (extracted.isNotEmpty() || emitted > 0) {
            debug += "${candidate.label} extractor=${extracted.size} emitted=$emitted"
        }
        return emitted
    }

    /** Vinovo (vidbom): meta token + POST /api/file/url/<code> ->
     *  stream token on the data-base CDN host. Proven in FaselHD. */
    private suspend fun vinovoExtract(
        providerName: String,
        candidate: Candidate,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        val embedUrl = candidate.url
        val code = embedUrl.substringAfter("/e/").substringBefore('?')
            .substringBefore('/')
        if (code.isBlank()) return 0
        val response = runCatching {
            app.get(embedUrl, referer = enc(candidate.referer))
        }.getOrNull() ?: return 0
        if (response.code !in 200..299) return 0
        val doc = Jsoup.parse(response.text, embedUrl)
        val token = doc.selectFirst("meta[name=token]")?.attr("content")
            ?.trim().orEmpty()
        val fileCode = doc.selectFirst("meta[name=file_code]")
            ?.attr("content")?.trim().orEmpty().ifBlank { code }
        val video = doc.selectFirst("video#video, video")
        val base = video?.attr("data-base")?.trim().orEmpty()
        if (token.isBlank() || base.isBlank()) return 0
        val origin = embedUrl.substringBefore("/e/")
        val apiResponse = runCatching {
            app.post(
                "$origin/api/file/url/$fileCode",
                referer = enc(embedUrl),
                headers = mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "Origin" to origin
                ),
                data = mapOf("recaptcha" to "", "token" to token)
            ).text
        }.getOrNull() ?: return 0
        val streamToken = Regex(""""token"\s*:\s*"([^"]+)"""")
            .find(apiResponse)?.groupValues?.get(1) ?: return 0
        val streamUrl = base.trimEnd('/') + "/stream/" + streamToken
        val headers = mapOf("Origin" to origin)
        val head = runCatching {
            app.get(
                streamUrl, referer = enc(embedUrl),
                headers = headers + ("Range" to "bytes=0-2047")
            ).text
        }.getOrNull().orEmpty()
        return if (head.contains("#EXTM3U")) {
            emitStream(
                providerName, candidate.label, streamUrl, embedUrl, callback, seen,
                headers = headers, qualityHint = candidate.qualityHint,
                forceM3u8 = true
            )
        } else {
            emitStream(
                providerName, candidate.label, streamUrl, embedUrl, callback, seen,
                headers = headers, qualityHint = candidate.qualityHint,
                probed = true
            )
        }
    }

    private suspend fun scrapeEmbed(
        providerName: String,
        label: String,
        embed: String,
        referer: String,
        qualityHint: Int,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>,
        depth: Int
    ): Int {
        val response = runCatching { app.get(embed, referer = enc(referer)) }
            .getOrNull() ?: return 0
        if (response.code !in 200..299) return 0
        // Embed redirected to the host homepage: nothing playable here
        // (e.g. uqload mirror landing page with a hero.mp4).
        val finalUrl = response.url
        if (finalUrl.isNotBlank()) {
            val finalPath = finalUrl.substringAfter("://")
                .substringAfter("/", "")
            if (finalPath.isBlank() || finalPath.startsWith("?")) return 0
        }
        val html = response.text
        var emitted = scrapeHtml(
            providerName, label, html, embed, qualityHint, callback, seen
        )
        if (emitted == 0 && embed.lowercase().contains("streamtape")) {
            val match = STREAMTAPE_REGEX.find(html)
            if (match != null) {
                var tail = match.groupValues[2]
                for (sub in SUBSTRING_REGEX.findAll(match.groupValues[3])) {
                    val n = sub.groupValues[1].toIntOrNull() ?: 0
                    if (n in 0..tail.length) tail = tail.substring(n)
                }
                var videoUrl = match.groupValues[1] + tail
                if (videoUrl.startsWith("//")) videoUrl = "https:$videoUrl"
                if (videoUrl.contains("get_video")) {
                    emitted += emitStream(
                        providerName, label, videoUrl, embed, callback, seen,
                        qualityHint = qualityHint
                    )
                }
            }
        }
        if (emitted == 0 && depth < 1) {
            val nested = IFRAME_REGEX.findAll(html)
                .map { it.groupValues[1].replace("&amp;", "&") }
                .filter { it.startsWith("http") && it != embed }
                .distinct().take(4).toList()
            for (n in nested) {
                emitted += scrapeEmbed(
                    providerName, hostLabel(n), n, embed, qualityHint,
                    callback, seen, depth + 1
                )
            }
        }
        return emitted
    }

    private suspend fun scrapeHtml(
        providerName: String,
        label: String,
        html: String,
        referer: String,
        qualityHint: Int,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        var emitted = 0
        val texts = mutableListOf(html)
        texts += unpackAll(html)
        for (text in texts) {
            for (m in STREAM_URL_REGEX.findAll(text)) {
                val url = m.value.replace("\\/", "/")
                    .trimEnd('\\', '"', '\'', ',', ')')
                val lower = url.lowercase()
                if (lower.contains("hero.mp4") || lower.contains("sample") ||
                    lower.contains("trailer") || lower.contains("preview.mp4")
                ) continue
                if (url in seen) continue
                emitted += emitStream(
                    providerName, label, url, referer, callback, seen,
                    qualityHint = qualityHint
                )
            }
        }
        return emitted
    }

    private fun bucketOf(height: Int): Int? = when {
        height in 1..420 -> 360
        height in 421..600 -> 480
        height in 601..760 -> 720
        else -> null
    }

    private fun isBucketed(link: ExtractorLink): Boolean =
        link.quality in intArrayOf(360, 480, 720) &&
            !link.name.contains("(fallback)")

    private fun effectiveQuality(link: ExtractorLink): Int {
        if (link.quality > 0) return link.quality
        return Regex("""(\d{3,4})p""").find(link.name)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    private fun baseName(link: ExtractorLink): String =
        link.name.removeSuffix(" (fallback)")
            .removeSuffix(" Auto")
            .replace(Regex(""" \d{3,4}p$"""), "")

    private fun selectLinks(collected: List<ExtractorLink>): List<ExtractorLink> {
        val bucketed = collected.filter { isBucketed(it) }
        if (bucketed.isNotEmpty()) {
            val seenBuckets = mutableSetOf<String>()
            return bucketed
                .filter { seenBuckets.add("${baseName(it)}|${it.quality}") }
                .sortedBy { it.quality }
        }
        return collected
            .sortedBy {
                val q = effectiveQuality(it)
                when {
                    it.name.contains("Auto (fallback)") -> 761
                    q > 0 -> q
                    else -> Int.MAX_VALUE
                }
            }
            .take(1)
    }

    private suspend fun emitStream(
        providerName: String,
        label: String,
        streamUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>,
        headers: Map<String, String> = emptyMap(),
        qualityHint: Int = 0,
        extractorData: String? = null,
        audioTracks: List<com.lagradost.cloudstream3.AudioFile> = emptyList(),
        forceM3u8: Boolean = false,
        probed: Boolean = false
    ): Int {
        if (!seen.add(streamUrl)) return 0
        val safeHeaders = headers.mapValues { (k, v) ->
            if (k.equals("Referer", ignoreCase = true)) enc(v) else v
        }
        val isM3u8 = forceM3u8 || streamUrl.lowercase().contains(".m3u8")

        suspend fun emit(
            linkName: String, url: String, type: ExtractorLinkType, quality: Int
        ) {
            callback(
                newExtractorLink(providerName, linkName, url, type) {
                    this.referer = enc(referer)
                    if (quality > 0) this.quality = quality
                    if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                    this.extractorData = extractorData
                    if (audioTracks.isNotEmpty()) this.audioTracks = audioTracks
                }
            )
        }

        val variants = mutableListOf<Pair<Int, String>>()
        if (isM3u8) {
            val response = runCatching {
                app.get(streamUrl, referer = enc(referer), headers = safeHeaders)
            }.getOrNull()
            val playlist = response?.text
            if (response != null && response.code >= 400) return 0
            if (playlist != null && !playlist.contains("#EXTM3U")) return 0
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
        } else if (!probed) {
            val code = runCatching {
                app.get(
                    streamUrl, referer = enc(referer),
                    headers = safeHeaders + ("Range" to "bytes=0-1023")
                ).code
            }.getOrNull()
            if (code == 403 || code == 404 || code == 410) return 0
        }

        if (variants.isNotEmpty()) {
            val byBucket: Map<Int, Pair<Int, String>> = variants
                .mapNotNull { (height, url) ->
                    bucketOf(height)?.let { bucket -> bucket to (height to url) }
                }
                .groupBy({ it.first }, { it.second })
                .mapValues { (bucket, options) ->
                    options.sortedWith(
                        compareBy<Pair<Int, String>> {
                            kotlin.math.abs(it.first - bucket)
                        }.thenBy { it.first }
                    ).first()
                }
            if (byBucket.isNotEmpty()) {
                var emitted = 0
                for (bucket in byBucket.keys.sorted()) {
                    val variantUrl = byBucket.getValue(bucket).second
                    if (!seen.add(variantUrl)) continue
                    emit("$label ${bucket}p", variantUrl, ExtractorLinkType.M3U8, bucket)
                    emitted++
                }
                return emitted
            }
            val (height, variantUrl) = variants.minByOrNull { it.first } ?: return 0
            if (!seen.add(variantUrl)) return 0
            emit(
                "$label ${height}p (fallback)", variantUrl,
                ExtractorLinkType.M3U8, height
            )
            return 1
        }

        val bucket = bucketOf(qualityHint)
        val type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        when {
            bucket != null -> emit("$label ${bucket}p", streamUrl, type, bucket)
            qualityHint > 0 -> emit(
                "$label ${qualityHint}p (fallback)", streamUrl, type, qualityHint
            )
            isM3u8 -> emit("$label Auto (fallback)", streamUrl, type, 0)
            else -> emit("$label (fallback)", streamUrl, type, 0)
        }
        return 1
    }

    private suspend fun expandLinks(
        providerName: String,
        label: String,
        links: List<ExtractorLink>,
        fallbackReferer: String,
        qualityHint: Int,
        callback: (ExtractorLink) -> Unit,
        seen: MutableSet<String>
    ): Int {
        var emitted = 0
        suspend fun relabel(
            link: ExtractorLink, linkName: String, quality: Int
        ): ExtractorLink = newExtractorLink(
            providerName, linkName, link.url, ExtractorLinkType.VIDEO
        ) {
            this.referer = enc(link.referer.ifBlank { fallbackReferer })
            if (quality > 0) this.quality = quality
            val safeHeaders = link.headers.mapValues { (k, v) ->
                if (k.equals("Referer", ignoreCase = true)) enc(v) else v
            }
            if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
            this.extractorData = link.extractorData
            if (link.audioTracks.isNotEmpty()) this.audioTracks = link.audioTracks
        }
        for (link in links) {
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                emitted += emitStream(
                    providerName, label.ifBlank { link.name }, link.url,
                    link.referer.ifBlank { fallbackReferer }, callback, seen,
                    link.headers,
                    if (link.quality > 0) link.quality else qualityHint,
                    link.extractorData, link.audioTracks
                )
            } else if (seen.add(link.url)) {
                val knownQuality =
                    if (link.quality > 0) link.quality else qualityHint
                val bucket = bucketOf(knownQuality)
                callback(
                    when {
                        bucket != null -> relabel(link, "$label ${bucket}p", bucket)
                        knownQuality > 0 -> relabel(
                            link, "$label ${knownQuality}p (fallback)", knownQuality
                        )
                        else -> relabel(link, "$label (fallback)", 0)
                    }
                )
                emitted++
            }
        }
        return emitted
    }

    /**
     * Dean Edwards packed JS unpacking by index parsing. Tries EVERY
     * .split('|') occurrence; the payload starts at the last }('
     * before the radix/count marker.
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

    private val STREAM_URL_REGEX =
        Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
    private val IFRAME_REGEX = Regex("""<iframe[^>]+src=["']([^"']+)["']""")
    private val PACKED_MARKER_REGEX = Regex("""',(\d+),(\d+),'""")
    private val STREAMTAPE_REGEX = Regex(
        """getElementById\('robotlink'\)\.innerHTML\s*=\s*'([^']+)'\s*\+\s*\('([^']+)'\)((?:\.substring\(\d+\))+)"""
    )
    private val SUBSTRING_REGEX = Regex("""\.substring\((\d+)\)""")
}

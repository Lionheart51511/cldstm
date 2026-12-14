package com.wecima

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink

/**
 * Dean Edwards packed-JS unpacking by index parsing (never one regex over
 * the whole block: escaped quotes stop it early). For each block: find
 * ".split('|')", take the last "',<radix>,<count>,'" marker before it, and
 * the payload between "}('" and that marker; then substitute tokens.
 * Verified on vidspeeds/vidoba/forafile/uqload embeds from wecima.beauty.
 */
object PackedJs {
    private fun baseToken(index: Int, radix: Int): String {
        val digits = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        if (index < radix) return digits[index].toString()
        return baseToken(index / radix, radix) + digits[index % radix]
    }

    private fun unescapeJs(s: String): String {
        return s.replace("\\'", "'").replace("\\\"", "\"").replace("\\/", "/")
    }

    fun unpackAll(html: String): List<String> {
        val results = mutableListOf<String>()
        var searchFrom = 0
        while (true) {
            val splitIdx: Int = html.indexOf(".split('|')", searchFrom)
            if (splitIdx < 0) break
            searchFrom = splitIdx + 10
            try {
                val before: String = html.substring(0, splitIdx)
                val marker = Regex("""',(\d+),(\d+),'""").findAll(before).lastOrNull() ?: continue
                val radix: Int = marker.groupValues[1].toIntOrNull() ?: continue
                val count: Int = marker.groupValues[2].toIntOrNull() ?: continue
                if (radix < 2 || count <= 0) continue
                val words: List<String> =
                    unescapeJs(html.substring(marker.range.last + 1, splitIdx - 1)).split('|')
                val payloadStart: Int = before.lastIndexOf("}('", marker.range.first)
                if (payloadStart < 0) continue
                val payload: String =
                    unescapeJs(html.substring(payloadStart + 3, marker.range.first))
                val map = HashMap<String, String>()
                for (i in 0 until count) {
                    val key: String = baseToken(i, radix)
                    val word: String? = words.getOrNull(i)
                    map[key] = if (!word.isNullOrEmpty()) word else key
                }
                val unpacked: String = Regex("""\b\w+\b""").replace(payload) { match ->
                    map[match.value] ?: match.value
                }
                results.add(unpacked)
            } catch (e: Exception) {
                // ignore malformed packed blocks
            }
        }
        return results
    }
}

/**
 * Quality rule (user's settled rule): only 360p, then 480p, then 720p, in
 * that order; no Auto and nothing above 720p. Sole exception: when a title
 * has nothing at or below 720p from any source, emit the single lowest
 * available link labeled "(fallback)". Filtering is global/title-level in
 * [selectLinks] — never per server, or a 1080-only server leaks its link
 * next to another server's 360p (the faselhd lesson).
 */
object StreamEmit {
    fun browserHeaders(referer: String, origin: String? = null): Map<String, String> {
        val headers = mutableMapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to Utils.encodeUrl(referer)
        )
        if (!origin.isNullOrBlank()) headers["Origin"] = origin
        return headers
    }

    /** Height buckets: <=420 -> 360, 421-600 -> 480, 601-760 -> 720, else none. */
    fun bucketOf(height: Int): Int? = when {
        height in 1..420 -> 360
        height in 421..600 -> 480
        height in 601..760 -> 720
        else -> null
    }

    private fun isBucketed(link: ExtractorLink): Boolean =
        link.quality in intArrayOf(360, 480, 720) && !link.name.contains("(fallback)")

    private fun effectiveQuality(link: ExtractorLink): Int {
        if (link.quality > 0) return link.quality
        return Utils.qualityHintFromText(link.name) ?: 0
    }

    private fun baseName(link: ExtractorLink): String =
        link.name.removeSuffix(" (fallback)")
            .replace(Regex(""" \d{3,4}p$"""), "")
            .removeSuffix(" Auto")

    /**
     * Global title-level selection over every collected candidate.
     * Bucketed links win (one per bucket per server, ordered 360/480/720);
     * Auto/>720/unknown are dropped. With no bucketed link, exactly one
     * lowest fallback survives (Auto ranked just above 720, unknown last).
     */
    fun selectLinks(collected: List<ExtractorLink>): List<ExtractorLink> {
        val bucketed: List<ExtractorLink> = collected.filter { isBucketed(it) }
        if (bucketed.isNotEmpty()) {
            val seenBuckets = HashSet<String>()
            return bucketed
                .filter { seenBuckets.add("${baseName(it)}|${it.quality}") }
                .sortedWith(compareBy<ExtractorLink> { it.quality }.thenBy { it.name })
        }
        return collected.sortedWith(
            compareBy<ExtractorLink> {
                val q: Int = effectiveQuality(it)
                when {
                    it.name.contains("Auto (fallback)") -> 761
                    q > 0 -> q
                    else -> Int.MAX_VALUE
                }
            }.thenBy { it.name }
        ).take(1)
    }

    /**
     * Emit one stream under the quality rule. HLS master: one link per
     * bucket (variant closest to the bucket height), >760 variants dropped,
     * no Auto; if every variant is >760, only the lowest, labeled fallback.
     * No variants (single rendition, mp4, or playlist fetch failed — e.g.
     * anafast's master answering 403): bucket the known hint, otherwise a
     * labeled fallback that [selectLinks] drops when bucketed links exist.
     */
    suspend fun emitStream(
        label: String,
        streamUrl: String,
        referer: String,
        qualityHint: Int,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
        headers: Map<String, String> = browserHeaders(referer, Utils.originOf(streamUrl))
    ): Int {
        if (!seen.add(streamUrl)) return 0
        val safeHeaders: Map<String, String> = headers.mapValues { (k, v) ->
            if (k.equals("Referer", ignoreCase = true)) Utils.encodeUrl(v) else v
        }
        val isM3u8: Boolean = streamUrl.lowercase().contains(".m3u8")

        suspend fun emit(linkName: String, url: String, type: ExtractorLinkType, quality: Int) {
            callback(
                newExtractorLink("wecima_abdo", linkName, url, type) {
                    this.referer = Utils.encodeUrl(referer)
                    if (quality > 0) this.quality = quality
                    this.headers = safeHeaders
                }
            )
        }

        val variants = mutableListOf<Pair<Int, String>>()
        if (isM3u8) {
            val playlist: String? = try {
                app.get(streamUrl, headers = safeHeaders).text
            } catch (e: Exception) {
                null
            }
            if (playlist != null && playlist.contains("#EXT-X-STREAM-INF")) {
                val lines: List<String> = playlist.lines()
                for (i in lines.indices) {
                    val line: String = lines[i].trim()
                    if (!line.startsWith("#EXT-X-STREAM-INF")) continue
                    val height: Int = Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                        ?.groupValues?.get(1)?.toIntOrNull() ?: continue
                    val uri: String = lines.drop(i + 1).firstOrNull {
                        it.isNotBlank() && !it.startsWith("#")
                    }?.trim() ?: continue
                    variants.add(height to Utils.resolveUrl(streamUrl, uri))
                }
            }
        }

        if (variants.isNotEmpty()) {
            val byBucket: Map<Int, Pair<Int, String>> = variants
                .mapNotNull { (height, url) -> bucketOf(height)?.let { it to (height to url) } }
                .groupBy({ it.first }, { it.second })
                .mapValues { (bucket, options) ->
                    options.sortedWith(
                        compareBy<Pair<Int, String>> { kotlin.math.abs(it.first - bucket) }
                            .thenBy { it.first }
                    ).first()
                }
            if (byBucket.isNotEmpty()) {
                var emitted = 0
                for (bucket in byBucket.keys.sorted()) {
                    val variantUrl: String = byBucket.getValue(bucket).second
                    if (!seen.add(variantUrl)) continue
                    emit("$label ${bucket}p", variantUrl, ExtractorLinkType.M3U8, bucket)
                    emitted++
                }
                return emitted
            }
            val lowest: Pair<Int, String> = variants.minByOrNull { it.first } ?: return 0
            if (!seen.add(lowest.second)) return 0
            emit("$label ${lowest.first}p (fallback)", lowest.second, ExtractorLinkType.M3U8, lowest.first)
            return 1
        }

        val bucket: Int? = bucketOf(qualityHint)
        val type: ExtractorLinkType = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        when {
            bucket != null -> emit("$label ${bucket}p", streamUrl, type, bucket)
            qualityHint > 0 -> emit("$label ${qualityHint}p (fallback)", streamUrl, type, qualityHint)
            isM3u8 -> emit("$label Auto (fallback)", streamUrl, type, 0)
            else -> emit("$label (fallback)", streamUrl, type, 0)
        }
        return 1
    }
}

/**
 * Scrape an embed page ourselves first (direct m3u8/mp4 in the HTML or in
 * unpacked packed-JS, plus subtitle tracks); only if that yields nothing,
 * hand it to CloudStream's built-in extractors and re-bucket their links.
 * The embed page itself is never emitted as a video link.
 */
object EmbedScraper {
    private val streamRegex = Regex(
        """https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE
    )
    private val trackRegex = Regex(
        """\{\s*file\s*:\s*["']([^"']+)["']\s*,\s*label\s*:\s*["']([^"']*)["']"""
    )
    private val iframeRegex = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

    /** Byse hosts demand human verification before playback; never bypassed. */
    fun isHumanVerificationHost(url: String): Boolean {
        val host: String = Utils.originOf(url).lowercase()
        return host.contains("byse")
    }

    private fun emitSubtitles(
        texts: List<String>,
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val seen = HashSet<String>()
        for (text in texts) {
            for (m in trackRegex.findAll(text)) {
                val file: String = m.groupValues[1].trim()
                val label: String = m.groupValues[2].trim()
                if (file.isBlank() || file.contains("empty.srt")) continue
                if (!file.contains(".srt") && !file.contains(".vtt")) continue
                val url: String = Utils.resolveUrl(embedUrl, file)
                if (!seen.add(url)) continue
                val sub = SubtitleFile(label.ifBlank { "Subtitle" }, Utils.encodeUrl(url))
                sub.headers = StreamEmit.browserHeaders(embedUrl, Utils.originOf(embedUrl))
                subtitleCallback(sub)
            }
        }
    }

    suspend fun resolve(
        label: String,
        embedUrl: String,
        pageReferer: String,
        qualityHint: Int,
        seen: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        depth: Int = 0
    ): Int {
        if (isHumanVerificationHost(embedUrl)) return 0
        val lower: String = embedUrl.lowercase()
        if (lower.contains(".m3u8") || lower.contains(".mp4")) {
            return StreamEmit.emitStream(label, embedUrl, pageReferer, qualityHint, seen, callback)
        }

        val html: String? = try {
            app.get(
                embedUrl,
                headers = StreamEmit.browserHeaders(pageReferer, Utils.originOf(embedUrl))
            ).text
        } catch (e: Exception) {
            null
        }
        var emitted = 0
        if (!html.isNullOrBlank()) {
            val texts: List<String> = PackedJs.unpackAll(html) + html
            val streams = LinkedHashSet<String>()
            for (text in texts) {
                for (m in streamRegex.findAll(text)) {
                    streams.add(m.value.replace("\\/", "/").trimEnd('\\', '"', '\'', ',', ')'))
                }
            }
            if (streams.isNotEmpty()) {
                emitSubtitles(texts, embedUrl, subtitleCallback)
                val hint: Int = if (qualityHint > 0) qualityHint
                    else Utils.qualityHintFromText(html) ?: 0
                for (stream in streams) {
                    emitted += StreamEmit.emitStream(
                        label, stream, embedUrl, hint, seen, callback,
                        headers = StreamEmit.browserHeaders(embedUrl, Utils.originOf(embedUrl))
                    )
                    // One HLS master per server is enough; extra mp4s add noise.
                    if (emitted > 0 && stream.lowercase().contains(".m3u8")) break
                }
            }
            if (emitted == 0 && depth < 1) {
                // Nested iframe embed inside the embed page.
                val nested: List<String> = iframeRegex.findAll(html)
                    .map { Utils.resolveUrl(embedUrl, it.groupValues[1]) }
                    .filter { it.startsWith("http") && it != embedUrl }
                    .distinct().toList()
                for (n in nested) {
                    emitted += resolve(
                        Utils.hostLabel(n), n, embedUrl, qualityHint, seen,
                        subtitleCallback, callback, depth + 1
                    )
                    if (emitted > 0) break
                }
            }
        }
        if (emitted > 0) return emitted

        // Built-in extractors last; their links are re-bucketed by emitStream
        // (HLS) or relabeled here (mp4), so Auto/>720 cannot leak past the
        // global filter in StreamEmit.selectLinks.
        val extracted = mutableListOf<ExtractorLink>()
        try {
            loadExtractor(embedUrl, Utils.encodeUrl(pageReferer), subtitleCallback) {
                extracted.add(it)
            }
        } catch (e: Exception) {
            // extractor failure is not fatal; other servers may still work
        }
        for (link in extracted) {
            val linkReferer: String = link.referer.ifBlank { embedUrl }
            val hint: Int = if (link.quality > 0) link.quality else qualityHint
            if (link.url.lowercase().contains(".m3u8") || link.isM3u8) {
                emitted += StreamEmit.emitStream(
                    label, link.url, linkReferer, hint, seen, callback,
                    headers = link.headers.ifEmpty {
                        StreamEmit.browserHeaders(linkReferer, Utils.originOf(link.url))
                    }
                )
            } else if (seen.add(link.url)) {
                val bucket: Int? = StreamEmit.bucketOf(hint)
                val linkName: String = when {
                    bucket != null -> "$label ${bucket}p"
                    hint > 0 -> "$label ${hint}p (fallback)"
                    else -> "$label (fallback)"
                }
                callback(
                    newExtractorLink("wecima_abdo", linkName, link.url, ExtractorLinkType.VIDEO) {
                        this.referer = Utils.encodeUrl(linkReferer)
                        if (bucket != null) this.quality = bucket
                        else if (hint > 0) this.quality = hint
                        val safeHeaders: Map<String, String> = link.headers.mapValues { (k, v) ->
                            if (k.equals("Referer", ignoreCase = true)) Utils.encodeUrl(v) else v
                        }
                        if (safeHeaders.isNotEmpty()) this.headers = safeHeaders
                        this.extractorData = link.extractorData
                        if (link.audioTracks.isNotEmpty()) this.audioTracks = link.audioTracks
                    }
                )
                emitted++
            }
        }
        return emitted
    }
}

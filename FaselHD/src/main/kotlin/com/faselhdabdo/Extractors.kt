package com.faselhdabdo

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import java.net.URLEncoder

/** Dean Edwards packed-JS unpacking by positional token substitution (no generic regex extraction). */
object PackedJs {
    private val packedRegex = Regex(
        """eval\(function\(p,a,c,k,e,[dr]\)\{.*?\}\('((?:[^'\\]|\\.)*)',(\d+),(\d+),'((?:[^'\\]|\\.)*)'\.split\('\|'\)""",
        RegexOption.DOT_MATCHES_ALL
    )

    private fun baseToken(index: Int, radix: Int): String {
        val digits = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        if (index < radix) return digits[index].toString()
        return baseToken(index / radix, radix) + digits[index % radix]
    }

    private fun unescapeJs(s: String): String {
        return s.replace("\\'", "'").replace("\\\"", "\"").replace("\\/", "/").replace("\\\\", "\\")
    }

    fun unpackAll(html: String): List<String> {
        val results = mutableListOf<String>()
        for (m in packedRegex.findAll(html)) {
            try {
                val payload = unescapeJs(m.groupValues[1])
                val radix = m.groupValues[2].toInt()
                val count = m.groupValues[3].toInt()
                val words = unescapeJs(m.groupValues[4]).split('|')
                val map = HashMap<String, String>()
                for (i in 0 until count) {
                    val key = baseToken(i, radix)
                    val word = words.getOrNull(i)
                    map[key] = if (!word.isNullOrEmpty()) word else key
                }
                val unpacked = Regex("""\b\w+\b""").replace(payload) { match ->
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

object StreamEmit {
    fun browserHeaders(referer: String, origin: String? = null): Map<String, String> {
        val headers = mutableMapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to Utils.encodeUrl(referer)
        )
        if (!origin.isNullOrBlank()) headers["Origin"] = origin
        return headers
    }

    private fun bucketForHeight(height: Int): Int? = when {
        height <= 0 -> null
        height <= 360 -> Qualities.P360.value
        height <= 480 -> Qualities.P480.value
        height <= 720 -> Qualities.P720.value
        else -> null
    }

    private fun aboveBucket(height: Int): Int = when {
        height <= 1080 -> Qualities.P1080.value
        height <= 1440 -> Qualities.P1440.value
        else -> Qualities.P2160.value
    }

    private data class Variant(val url: String, val height: Int, val bandwidth: Int)

    private fun parseVariants(playlist: String, playlistUrl: String): List<Variant> {
        val variants = mutableListOf<Variant>()
        val lines = playlist.lines()
        var pendingHeight = 0
        var pendingBandwidth = 0
        var hasPending = false
        for (raw in lines) {
            val line = raw.trim()
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                val res = Regex("""RESOLUTION=(\d+)x(\d+)""").find(line)
                pendingHeight = res?.groupValues?.get(2)?.toIntOrNull() ?: 0
                pendingBandwidth = Regex("""BANDWIDTH=(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                hasPending = true
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                if (hasPending) {
                    variants.add(Variant(Utils.resolveUrl(playlistUrl, line), pendingHeight, pendingBandwidth))
                    hasPending = false
                    pendingHeight = 0
                    pendingBandwidth = 0
                }
            }
        }
        return variants
    }

    /**
     * Quality rule: only 360, then 480, then 720 are shown (no Auto, nothing higher).
     * Sole exception: if no variant is <=720, emit the lowest available variant as a
     * single link whose name ends with "(fallback)".
     */
    suspend fun emitHls(
        masterUrl: String,
        headers: Map<String, String>,
        sourceName: String,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val playlist = try {
            app.get(masterUrl, headers = headers).text
        } catch (e: Exception) {
            return 0
        }
        if (!playlist.contains("#EXTM3U")) return 0
        val referer = headers["Referer"] ?: ""
        val variants = parseVariants(playlist, masterUrl)
        if (variants.isEmpty()) {
            // Media playlist directly: single stream of unknown height.
            callback(
                newExtractorLink(sourceName, "$sourceName (fallback)", masterUrl, ExtractorLinkType.M3U8) {
                    this.referer = referer
                    this.quality = Qualities.Unknown.value
                    this.headers = headers
                }
            )
            return 1
        }
        val byBucket = mutableMapOf<Int, Variant>()
        for (v in variants) {
            val bucket = bucketForHeight(v.height) ?: continue
            val existing = byBucket[bucket]
            if (existing == null || v.bandwidth > existing.bandwidth) byBucket[bucket] = v
        }
        if (byBucket.isEmpty()) {
            val lowest = variants.minWithOrNull(compareBy<Variant> { if (it.height <= 0) Int.MAX_VALUE else it.height }.thenBy { it.bandwidth })
                ?: return 0
            callback(
                newExtractorLink(sourceName, "$sourceName (fallback)", lowest.url, ExtractorLinkType.M3U8) {
                    this.referer = referer
                    this.quality = if (lowest.height > 0) aboveBucket(lowest.height) else Qualities.Unknown.value
                    this.headers = headers
                }
            )
            return 1
        }
        var emitted = 0
        for (bucket in listOf(Qualities.P360.value, Qualities.P480.value, Qualities.P720.value)) {
            val v = byBucket[bucket] ?: continue
            callback(
                newExtractorLink(sourceName, sourceName, v.url, ExtractorLinkType.M3U8) {
                    this.referer = referer
                    this.quality = bucket
                    this.headers = headers
                }
            )
            emitted++
        }
        return emitted
    }

    suspend fun emitMp4(
        url: String,
        headers: Map<String, String>,
        sourceName: String,
        qualityHint: Int?,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val referer = headers["Referer"] ?: ""
        val bucket = qualityHint?.let { bucketForHeight(it) }
        if (bucket != null) {
            callback(
                newExtractorLink(sourceName, sourceName, url, ExtractorLinkType.VIDEO) {
                    this.referer = referer
                    this.quality = bucket
                    this.headers = headers
                }
            )
        } else {
            callback(
                newExtractorLink(sourceName, "$sourceName (fallback)", url, ExtractorLinkType.VIDEO) {
                    this.referer = referer
                    this.quality = qualityHint?.let { aboveBucket(it) } ?: Qualities.Unknown.value
                    this.headers = headers
                }
            )
        }
        return 1
    }

    suspend fun emitStream(
        url: String,
        headers: Map<String, String>,
        sourceName: String,
        qualityHint: Int?,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val lower = url.lowercase()
        return if (lower.contains(".m3u8")) {
            emitHls(url, headers, sourceName, callback)
        } else {
            emitMp4(url, headers, sourceName, qualityHint, callback)
        }
    }
}

object VinovoExtractor {
    suspend fun extract(
        embedUrl: String,
        pageReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val code = embedUrl.substringAfter("/e/").substringBefore('?').substringBefore('/')
        if (code.isBlank()) return 0
        val embedHeaders = StreamEmit.browserHeaders(pageReferer, Utils.originOf(embedUrl))
        val response = try {
            app.get(embedUrl, headers = embedHeaders)
        } catch (e: Exception) {
            return 0
        }
        val doc = Jsoup.parse(response.text, embedUrl)
        val token = doc.selectFirst("meta[name=token]")?.attr("content")?.trim().orEmpty()
        val fileCode = doc.selectFirst("meta[name=file_code]")?.attr("content")?.trim().orEmpty().ifBlank { code }
        val video = doc.selectFirst("video#video, video")
        val base = video?.attr("data-base")?.trim().orEmpty()
        val titleHint = Utils.qualityHintFromText(video?.attr("data-title")) ?: Utils.qualityHintFromText(doc.title())
        if (token.isBlank() || base.isBlank()) return 0

        // Subtitles passed as c{i}_file / c{i}_label embed URL params.
        try {
            val params = embedUrl.substringAfter('?', "")
                .split('&').mapNotNull {
                    val parts = it.split('=', limit = 2)
                    if (parts.size == 2) parts[0] to java.net.URLDecoder.decode(parts[1], "UTF-8") else null
                }.toMap()
            for ((key, value) in params) {
                val m = Regex("""^c(\d+)_file$""").find(key) ?: continue
                val label = params["c${m.groupValues[1]}_label"] ?: "Subtitle"
                val subUrl = "https://vinovo.to/loadsub?u=" + URLEncoder.encode(value, "UTF-8") +
                    "&_t=" + System.currentTimeMillis()
                val sub = SubtitleFile(label, subUrl)
                sub.headers = StreamEmit.browserHeaders(embedUrl, "https://vinovo.to")
                subtitleCallback(sub)
            }
        } catch (e: Exception) {
            // subtitles are best-effort
        }

        val apiHeaders = StreamEmit.browserHeaders(embedUrl, "https://vinovo.to").toMutableMap()
        apiHeaders["X-Requested-With"] = "XMLHttpRequest"
        val apiResponse = try {
            app.post(
                "https://vinovo.to/api/file/url/$fileCode",
                data = mapOf("recaptcha" to "", "token" to token),
                headers = apiHeaders
            ).text
        } catch (e: Exception) {
            return 0
        }
        val streamToken = Regex(""""token"\s*:\s*"([^"]+)"""").find(apiResponse)?.groupValues?.get(1) ?: return 0
        val streamUrl = base.trimEnd('/') + "/stream/" + streamToken
        val streamHeaders = StreamEmit.browserHeaders(embedUrl, "https://vinovo.to")

        // Determine HLS vs progressive from the actual response head.
        val head = try {
            val rangeHeaders = streamHeaders.toMutableMap()
            rangeHeaders["Range"] = "bytes=0-2047"
            app.get(streamUrl, headers = rangeHeaders).text
        } catch (e: Exception) {
            ""
        }
        return if (head.contains("#EXTM3U")) {
            StreamEmit.emitHls(streamUrl, streamHeaders, "Vinovo", callback)
        } else {
            StreamEmit.emitMp4(streamUrl, streamHeaders, "Vinovo", titleHint, callback)
        }
    }
}

object XfsExtractor {
    private val streamRegex = Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
    private val fileRegex = Regex("""file\s*:\s*["'](https?://[^"']+)["']""")
    private val trackRegex = Regex("""\{\s*file\s*:\s*["']([^"']+)["']\s*,\s*label\s*:\s*["']([^"']*)["']""")

    private fun findStreams(texts: List<String>): List<String> {
        val found = LinkedHashSet<String>()
        for (text in texts) {
            for (m in fileRegex.findAll(text)) {
                val u = m.groupValues[1]
                if (u.contains(".m3u8") || u.contains(".mp4")) found.add(u)
            }
            for (m in streamRegex.findAll(text)) found.add(m.value)
        }
        return found.toList()
    }

    private fun emitSubtitles(
        texts: List<String>,
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val seen = HashSet<String>()
        for (text in texts) {
            for (m in trackRegex.findAll(text)) {
                val file = m.groupValues[1].trim()
                val label = m.groupValues[2].trim()
                if (file.isBlank() || file.contains("empty.srt")) continue
                if (!file.contains(".srt") && !file.contains(".vtt")) continue
                val url = Utils.resolveUrl(embedUrl, file)
                if (!seen.add(url)) continue
                val sub = SubtitleFile(label.ifBlank { "Subtitle" }, Utils.encodeUrl(url))
                sub.headers = StreamEmit.browserHeaders(embedUrl, Utils.originOf(embedUrl))
                subtitleCallback(sub)
            }
        }
    }

    suspend fun extract(
        embedUrl: String,
        pageReferer: String,
        sourceName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val headers = StreamEmit.browserHeaders(pageReferer, Utils.originOf(embedUrl))
        var html = try {
            app.get(embedUrl, headers = headers).text
        } catch (e: Exception) {
            return 0
        }
        var texts = PackedJs.unpackAll(html) + html
        var streams = findStreams(texts)
        if (streams.isEmpty()) {
            // Classic XFileSharing flow: submit the hidden form (op/id/hash...) once.
            try {
                val doc = Jsoup.parse(html, embedUrl)
                val form = doc.selectFirst("form")
                if (form != null) {
                    val data = mutableMapOf<String, String>()
                    for (input in form.select("input[name]")) {
                        data[input.attr("name")] = input.attr("value")
                    }
                    val action = form.attr("abs:action").ifBlank { embedUrl }
                    val method = form.attr("method").lowercase()
                    val postHeaders = StreamEmit.browserHeaders(embedUrl, Utils.originOf(embedUrl))
                    html = if (method == "get") {
                        app.get(action, params = data, headers = postHeaders).text
                    } else {
                        app.post(action, data = data, headers = postHeaders).text
                    }
                    texts = PackedJs.unpackAll(html) + html
                    streams = findStreams(texts)
                }
            } catch (e: Exception) {
                // fall through with whatever we have
            }
        }
        if (streams.isEmpty()) return 0
        emitSubtitles(texts, embedUrl, subtitleCallback)
        val hint = Utils.qualityHintFromText(sourceName) ?: Utils.qualityHintFromText(html)
        val streamHeaders = StreamEmit.browserHeaders(embedUrl, Utils.originOf(embedUrl))
        var emitted = 0
        for (stream in streams) {
            emitted += StreamEmit.emitStream(stream, streamHeaders, sourceName, hint, callback)
            if (emitted > 0 && stream.contains(".m3u8")) break
        }
        return emitted
    }
}

object VidaraExtractor {
    suspend fun extract(
        embedUrl: String,
        pageReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val code = embedUrl.substringAfter("/e/").substringBefore('?').substringBefore('/')
        val headers = StreamEmit.browserHeaders(pageReferer, Utils.originOf(embedUrl))
        val html = try {
            app.get(embedUrl, headers = headers).text
        } catch (e: Exception) {
            return 0
        }
        val texts = PackedJs.unpackAll(html) + html
        val streamHeaders = StreamEmit.browserHeaders(embedUrl, Utils.originOf(embedUrl))
        for (text in texts) {
            for (m in Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE).findAll(text)) {
                val emitted = StreamEmit.emitStream(m.value, streamHeaders, "Vidara", Utils.qualityHintFromText(html), callback)
                if (emitted > 0) return emitted
            }
        }
        // Secondary: POST /api/stream (no captcha or fingerprint bypass involved).
        if (code.isBlank()) return 0
        val apiHeaders = StreamEmit.browserHeaders(embedUrl, "https://vidara.so").toMutableMap()
        apiHeaders["X-Requested-With"] = "XMLHttpRequest"
        for (data in listOf(mapOf("id" to code), mapOf("file" to code), mapOf("code" to code))) {
            try {
                val resp = app.post("https://vidara.so/api/stream", data = data, headers = apiHeaders).text
                val url = Regex(""""(?:url|file|stream|src)"\s*:\s*"(https?://[^"]+)"""").find(resp)?.groupValues?.get(1)
                    ?: Regex("""https?://[^\s"'<>\\]+\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE).find(resp)?.value
                if (!url.isNullOrBlank()) {
                    val clean = url.replace("\\/", "/")
                    return StreamEmit.emitStream(clean, streamHeaders, "Vidara", Utils.qualityHintFromText(html), callback)
                }
            } catch (e: Exception) {
                // try next payload shape
            }
        }
        return 0
    }
}

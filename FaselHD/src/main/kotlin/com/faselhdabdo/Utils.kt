package com.faselhdabdo

import java.net.URLDecoder
import java.net.URLEncoder

object Utils {
    const val MAIN_URL = "https://faselhd.online"

    private val mirrorRegex = Regex("""https?://[^/]*fasel4hdx\.space""", RegexOption.IGNORE_CASE)

    /** Normalize any site URL onto the canonical faselhd.online host (never hardcode the vd#### mirror). */
    fun normalizeUrl(url: String?): String {
        if (url.isNullOrBlank()) return MAIN_URL
        var u = url.trim()
        if (u.startsWith("//")) u = "https:$u"
        u = mirrorRegex.replace(u, MAIN_URL)
        if (u.startsWith("/")) u = MAIN_URL + u
        return u
    }

    fun originOf(url: String): String {
        val m = Regex("""^(https?://[^/]+)""").find(url)
        return m?.groupValues?.get(1) ?: MAIN_URL
    }

    /**
     * Percent-encode every non-ASCII (e.g. Arabic) character and unsafe ASCII in a URL.
     * Required before putting a URL into a Referer header: raw Arabic in a header
     * throws IllegalArgumentException and kills the request.
     */
    fun encodeUrl(url: String): String {
        val sb = StringBuilder()
        for (ch in url) {
            val code = ch.code
            if (code > 127 || ch == ' ' || ch == '"' || ch == '<' || ch == '>' || ch == '\\' ||
                ch == '^' || ch == '`' || ch == '{' || ch == '|' || ch == '}'
            ) {
                for (b in ch.toString().toByteArray(Charsets.UTF_8)) {
                    sb.append('%').append(String.format("%02X", b.toInt() and 0xFF))
                }
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun encodeQuery(query: String): String {
        return URLEncoder.encode(query, "UTF-8").replace("+", "%20")
    }

    fun decodeUrl(url: String): String {
        return try {
            URLDecoder.decode(url, "UTF-8")
        } catch (e: Exception) {
            url
        }
    }

    fun resolveUrl(base: String, relative: String): String {
        val rel = relative.trim()
        if (rel.startsWith("http://") || rel.startsWith("https://")) return rel
        if (rel.startsWith("//")) return "https:$rel"
        val origin = originOf(base)
        if (rel.startsWith("/")) return origin + rel
        val basePath = base.substringBefore('?').substringBefore('#')
        val dir = basePath.substringBeforeLast('/', basePath)
        return "$dir/$rel"
    }

    fun yearFromText(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        return Regex("""\b(19\d{2}|20\d{2})\b""").find(text)?.groupValues?.get(1)?.toIntOrNull()
    }

    fun qualityHintFromText(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val m = Regex("""(\d{3,4})\s*p\b""", RegexOption.IGNORE_CASE).find(text)
        return m?.groupValues?.get(1)?.toIntOrNull()
    }
}

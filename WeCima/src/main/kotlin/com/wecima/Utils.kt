package com.wecima

import java.net.URLDecoder
import java.net.URLEncoder

object Utils {
    /**
     * Working WeCima host. https://weciema.net 301-redirects through
     * wecima.meme to weciema.name, which serves a Cloudflare interactive
     * challenge (403 "Just a moment...", Cf-Mitigated: challenge) to every
     * non-browser request — verified 2026-12-15 with desktop/mobile/
     * Googlebot UAs, http and https, and alternate paths. wecima.beauty
     * serves the live WeCima catalog (same branding/categories) over plain
     * HTTP, so it is the mainUrl; gated hosts are mapped onto it below.
     */
    const val MAIN_URL = "https://wecima.beauty"

    private val gatedHostRegex = Regex(
        """https?://(?:www\.)?(?:weciema\.net|wecima\.meme|weciema\.name|wecima\.name|wecima\.onl|wecima\.mobile)""",
        RegexOption.IGNORE_CASE
    )

    /** Map gated/rotating WeCima hosts onto the working mirror; absolutize relatives. */
    fun normalizeUrl(url: String?): String {
        if (url.isNullOrBlank()) return MAIN_URL
        var u: String = url.trim()
        if (u.startsWith("//")) u = "https:$u"
        u = gatedHostRegex.replace(u, MAIN_URL)
        if (u.startsWith("/")) u = MAIN_URL + u
        return u
    }

    fun originOf(url: String): String {
        val m = Regex("""^(https?://[^/]+)""").find(url)
        return m?.groupValues?.get(1) ?: MAIN_URL
    }

    /**
     * Percent-encode every non-ASCII (e.g. Arabic) character and unsafe ASCII
     * in a URL. Required before putting a URL into a Referer header: raw
     * Arabic in a header throws IllegalArgumentException and silently kills
     * the whole loadLinks chain (the EgyDead lesson).
     */
    fun encodeUrl(url: String): String {
        val sb = StringBuilder()
        for (ch in url) {
            val code: Int = ch.code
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
        val rel: String = relative.trim()
        if (rel.startsWith("http://") || rel.startsWith("https://")) return rel
        if (rel.startsWith("//")) return "https:$rel"
        val origin: String = originOf(base)
        if (rel.startsWith("/")) return origin + rel
        val basePath: String = base.substringBefore('?').substringBefore('#')
        val dir: String = basePath.substringBeforeLast('/', basePath)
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

    /** Short server label from a URL host, e.g. vidspeeds.org -> Vidspeeds. */
    fun hostLabel(url: String): String {
        val host: String = url.substringAfter("://").substringBefore('/').substringBefore(':')
            .removePrefix("www.").removePrefix("player.").removePrefix("v.")
        val name: String = host.substringBefore('.').ifBlank { "Server" }
        return name.replaceFirstChar { it.uppercaseChar() }
    }
}

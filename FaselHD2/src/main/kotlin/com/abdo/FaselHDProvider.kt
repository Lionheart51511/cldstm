package com.abdo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

class FaselHDProvider : MainAPI() {
    override var mainUrl = "https://faselhd.online"
    override var name = "faselhd2_abdo"
    override var lang = "ar"
    override val hasMainPage = true
    override val usesWebView = true
    override val loadLinksTimeoutMs = 70_000L
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    override val mainPage = mainPageOf(
        mainUrl to "الرئيسية",
        "$mainUrl/movies" to "أحدث الأفلام",
        "$mainUrl/series" to "أحدث المسلسلات",
        "$mainUrl/recent" to "المضاف حديثًا",
        "$mainUrl/trends" to "الأكثر مشاهدة",
        "$mainUrl/category/%D8%A3%D9%81%D9%84%D8%A7%D9%85-%D8%A3%D8%AC%D9%86%D8%A8%D9%8A%D8%A9/" to "أفلام أجنبية",
        "$mainUrl/category/%D8%A3%D9%81%D9%84%D8%A7%D9%85-%D8%A2%D8%B3%D9%8A%D9%88%D9%8A%D8%A9/" to "أفلام آسيوية",
        "$mainUrl/category/%D8%A3%D9%81%D9%84%D8%A7%D9%85-%D8%A3%D9%86%D9%85%D9%8A/" to "أفلام أنمي",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A3%D9%86%D9%85%D9%8A/" to "مسلسلات أنمي",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A3%D8%AC%D9%86%D8%A8%D9%8A%D8%A9/" to "مسلسلات أجنبية",
        "$mainUrl/category/%D9%85%D8%B3%D9%84%D8%B3%D9%84%D8%A7%D8%AA-%D8%A2%D8%B3%D9%8A%D9%88%D9%8A%D8%A9/" to "مسلسلات آسيوية"
    )

    private data class CardData(
        val title: String,
        val url: String,
        val poster: String?,
        val pageText: String
    )

    private data class StreamVariant(val url: String, val height: Int?)

    private fun encodeUrlCharacters(raw: String): String = buildString {
        raw.forEach { ch ->
            if (ch.code in 0x21..0x7E) append(ch)
            else ch.toString().toByteArray(Charsets.UTF_8).forEach { byte ->
                append("%")
                append("%02X".format(Locale.ROOT, byte.toInt() and 0xFF))
            }
        }
    }

    private fun absolute(raw: String?, base: String = mainUrl): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (value.startsWith("javascript:", true) || value == "#") return null
        return try {
            URI(encodeUrlCharacters(base)).resolve(URI(encodeUrlCharacters(value))).toASCIIString()
        } catch (_: Exception) {
            val encoded = encodeUrlCharacters(value)
            when {
                encoded.startsWith("//") -> "https:$encoded"
                encoded.startsWith("/") -> mainUrl.trimEnd('/') + encoded
                encoded.startsWith("http://", true) || encoded.startsWith("https://", true) -> encoded
                else -> null
            }
        }
    }

    /** Percent-encode non-ASCII characters before putting a URL in an HTTP Referer header. */
    private fun headerSafeUrl(raw: String): String = encodeUrlCharacters(raw)

    private fun firstNonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.trim()

    private fun cardTitle(node: Element, anchor: Element): String {
        val image: Element? = node.selectFirst("img") ?: anchor.selectFirst("img")
        return firstNonBlank(
            node.selectFirst(".h5, .h4, .h3, .entry-title, .title, [class*=title]")?.text(),
            anchor.attr("title"),
            image?.attr("alt"),
            anchor.text(),
            node.text()
        ).orEmpty().trim()
    }

    private fun cardPoster(node: Element, anchor: Element): String? {
        val image: Element? = node.selectFirst("img") ?: anchor.selectFirst("img") ?: anchor.parent()?.selectFirst("img")
        val raw = image?.let {
            firstNonBlank(
                it.attr("data-src"),
                it.attr("data-lazy-src"),
                it.attr("data-original"),
                it.attr("data-image"),
                it.attr("srcset").substringBefore(',').substringBefore(' ').takeIf { src -> src.isNotBlank() },
                it.attr("src")
            )
        }
        return absolute(raw)
    }

    private fun toSearchResponse(card: CardData): SearchResponse {
        val lower = (card.title + " " + card.url + " " + card.pageText).lowercase()
        val isEpisode = lower.contains("الحلقة") || lower.contains("الحلقه")
        val isSeries = !isEpisode && (
            lower.contains("مسلسل") || lower.contains("tv series") ||
                lower.contains("series") || card.url.contains("/series")
            )
        val isAnime = lower.contains("أنمي") || lower.contains("انمي") || lower.contains("anime")
        return if (isSeries) {
            newTvSeriesSearchResponse(card.title, card.url) { posterUrl = card.poster }
        } else {
            newMovieSearchResponse(
                card.title,
                card.url,
                if (isAnime) TvType.Anime else TvType.Movie
            ) { posterUrl = card.poster }
        }
    }

    /** Parses the card anchor itself; never searches for a nested <a> inside an <a>. */
    private fun parseCards(html: String, base: String = mainUrl): List<SearchResponse> {
        val document = Jsoup.parse(html, base)
        val seen = linkedSetOf<String>()
        val results = mutableListOf<SearchResponse>()

        fun addCard(node: Element, anchor: Element) {
            val url = absolute(anchor.attr("href"), base) ?: return
            if (!url.startsWith(mainUrl, ignoreCase = true)) return
            if (url == mainUrl || url.contains("/category/") || url.contains("/tag/")) return
            if (!seen.add(url)) return

            val title = cardTitle(node, anchor)
            if (title.length < 2 || title.length > 240) return
            val poster = cardPoster(node, anchor)
            // A real content tile normally has a poster. Permit text-only cards only when
            // its parent has a recognizable movie/series card class.
            val classText = (node.className() + " " + node.id()).lowercase()
            if (poster == null && !classText.contains("movie") && !classText.contains("series") && !classText.contains("episode")) return

            results += toSearchResponse(CardData(title, url, poster, node.text()))
        }

        val cardSelectors = listOf(
            "section#blockList .blockMovie", ".blockMovie", ".postDiv", "article",
            ".movie-item", ".series-item", ".episode-item", ".content-item", ".item"
        )
        for (selector in cardSelectors) {
            document.select(selector).forEach { node ->
                val anchor = if (node.tagName().equals("a", true)) node else node.selectFirst("a[href]")
                if (anchor != null) addCard(node, anchor)
            }
        }

        // Current faselhd.online cards may not use the legacy .blockMovie class.
        // Fallback to anchors with images, using the anchor itself as the card.
        if (results.isEmpty()) {
            document.select("a[href]").forEach { anchor ->
                val container = anchor.parent() ?: anchor
                if (anchor.selectFirst("img") != null || container.selectFirst("img") != null) {
                    addCard(container, anchor)
                }
            }
        }
        return results
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = request.data.trimEnd('/')
        val separator = if (base.contains('?')) "&" else "?"
        val url = if (page <= 1) request.data else "$base${separator}page=$page"
        val response = app.get(url, headers = mapOf("User-Agent" to USER_AGENT))
        val document = Jsoup.parse(response.text, url)
        val cards = parseCards(response.text, url)
        val hasNext = document.select(
            "a[rel=next], a.next, .next.page-numbers, .pagination .next"
        ).isNotEmpty() || document.select("a[href*=page]").any { anchor ->
            val nextPage = Regex("""[?&]page=(\d+)""")
                .find(anchor.attr("href"))?.groupValues?.getOrNull(1)?.toIntOrNull()
            nextPage != null && nextPage > page
        }
        return newHomePageResponse(request.name, cards, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()
        val baseHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to headerSafeUrl(mainUrl)
        )
        val home = app.get(mainUrl, headers = baseHeaders)
        val document = home.document
        val form = document.select("form").firstOrNull { candidate ->
            candidate.select("input").any { input ->
                input.attr("type").equals("search", true) ||
                    input.attr("placeholder").contains("ابحث") ||
                    input.attr("aria-label").contains("ابحث") ||
                    input.attr("name").equals("s", true) ||
                    input.attr("name").contains("search", true)
            }
        }
        val searchInput = form?.select("input[name]")?.firstOrNull { input ->
            input.attr("type").equals("search", true) ||
                input.attr("placeholder").contains("ابحث") ||
                input.attr("aria-label").contains("ابحث") ||
                input.attr("name").equals("s", true) ||
                input.attr("name").contains("search", true)
        }
        val action = absolute(form?.attr("action")?.takeIf { it.isNotBlank() }, mainUrl) ?: mainUrl
        val response = if (form != null && searchInput != null) {
            val values = linkedMapOf<String, String>()
            form.select("input[name]").forEach { input ->
                val fieldName = input.attr("name")
                if (fieldName.isNotBlank() && fieldName != searchInput.attr("name")) {
                    values[fieldName] = input.attr("value")
                }
            }
            values[searchInput.attr("name")] = cleanQuery
            if (form.attr("method").equals("post", true)) {
                app.post(action, data = values, headers = baseHeaders)
            } else {
                app.get(action, params = values, headers = baseHeaders)
            }
        } else {
            // WordPress-style search fallback; query is encoded exactly once.
            val encodedQuery = URLEncoder.encode(cleanQuery, "UTF-8").replace("+", "%20")
            app.get("$mainUrl/?s=$encodedQuery", headers = baseHeaders)
        }
        return parseCards(response.text, response.url)
    }

    private fun episodeNumber(text: String, url: String): Int? {
        val source = "$text $url"
        return Regex("""(?:الحلقة|الحلقه|episode)[^0-9]{0,8}(\d{1,3})""", RegexOption.IGNORE_CASE)
            .find(source)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""(?:episode|ep)[-_/ ]?(\d{1,3})""", RegexOption.IGNORE_CASE)
                .find(source)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun seasonNumber(text: String, url: String): Int? {
        val source = "$text $url"
        return Regex("""(?:الموسم|موسم|season)[^0-9]{0,8}(\d{1,2})""", RegexOption.IGNORE_CASE)
            .find(source)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun parseEpisodes(document: org.jsoup.nodes.Document, poster: String?): List<Episode> {
        val candidates = linkedMapOf<String, Triple<String, Int, Int?>>()
        val selectors = listOf(
            "#epAll a[href]", ".epAll a[href]", "#episodeList a[href]",
            ".episode-list a[href]", ".episodes-list a[href]", ".episode-item a[href]",
            ".epDiv a[href]", ".episodeDiv a[href]"
        )

        selectors.forEach { selector ->
            document.select(selector).forEach { anchor ->
                val title = anchor.text().trim().ifBlank { anchor.attr("title") }
                val url = absolute(anchor.attr("href")) ?: return@forEach
                val number = episodeNumber(title, url) ?: return@forEach
                val season = seasonNumber(title, url)
                candidates[url] = Triple(title.ifBlank { "الحلقة $number" }, number, season)
            }
        }

        if (candidates.isEmpty()) {
            document.select("a[href]").forEach { anchor ->
                val title = anchor.text().trim().ifBlank { anchor.attr("title") }
                val url = absolute(anchor.attr("href")) ?: return@forEach
                if (!url.startsWith(mainUrl, ignoreCase = true)) return@forEach
                val number = episodeNumber(title, url) ?: return@forEach
                val season = seasonNumber(title, url)
                candidates[url] = Triple(title.ifBlank { "الحلقة $number" }, number, season)
            }
        }

        return candidates.map { (url, item) ->
            newEpisode(url) {
                name = item.first
                episode = item.second
                season = item.third ?: 1
                posterUrl = poster
            }
        }.sortedWith(compareBy<Episode> { it.season ?: 1 }.thenBy { it.episode ?: 0 })
    }

    private fun isEpisodePage(url: String, title: String): Boolean =
        Regex("""(?:الحلقة|الحلقه|episode)[-_/ ]*\d+""", RegexOption.IGNORE_CASE)
            .containsMatchIn("$url $title")

    override suspend fun load(url: String): LoadResponse {
        val safeUrl = absolute(url) ?: throw ErrorLoadingException("Invalid content URL")
        val response = app.get(
            safeUrl,
            headers = mapOf("User-Agent" to USER_AGENT, "Referer" to headerSafeUrl(mainUrl))
        )
        val document = Jsoup.parse(response.text, safeUrl)
        val title = firstNonBlank(
            document.selectFirst("h1")?.text(),
            document.selectFirst("meta[property=og:title]")?.attr("content"),
            document.title()
        ) ?: throw ErrorLoadingException("Could not read the title from the page")

        val poster = absolute(firstNonBlank(
            document.selectFirst("meta[property=og:image]")?.attr("content"),
            document.selectFirst("meta[name=twitter:image]")?.attr("content"),
            (document.selectFirst("img") as Element?)?.let {
                firstNonBlank(it.attr("data-src"), it.attr("data-lazy-src"), it.attr("src"))
            }
        ), safeUrl)
        val plot = firstNonBlank(
            document.selectFirst("meta[name=description]")?.attr("content"),
            document.selectFirst("[class*=description], [class*=story], [class*=plot]")?.text()
        )
        val text = document.text()
        val year = Regex("""\b(?:19|20)\d{2}\b""").find(text)?.value?.toIntOrNull()
        val rating = Regex("""IMDb Rating\s*★?\s*([0-9.]+)""", RegexOption.IGNORE_CASE)
            .find(text)?.groupValues?.getOrNull(1)?.toDoubleOrNull()

        val episodes = parseEpisodes(document, poster)
        val lower = (title + " " + safeUrl + " " + text.take(1200)).lowercase()
        val looksLikeSeries = !isEpisodePage(safeUrl, title) && (
            episodes.isNotEmpty() || lower.contains("مسلسل") || lower.contains("tv series")
            )
        val isAnime = lower.contains("أنمي") || lower.contains("انمي") || lower.contains("anime")

        if (looksLikeSeries) {
            return newTvSeriesLoadResponse(
                title,
                safeUrl,
                if (isAnime) TvType.Anime else TvType.TvSeries,
                episodes
            ) {
                posterUrl = poster
                this.plot = plot
                this.year = year
                this.score = rating?.takeIf { it in 0.1..10.0 }?.let { Score.from10(it) }
            }
        }

        // Episode pages and movie pages both keep their own page URL as the link data.
        // loadLinks() resolves the actual server/player and never returns an embed page.
        return newMovieLoadResponse(title, safeUrl, TvType.Movie, safeUrl) {
            posterUrl = poster
            this.plot = plot
            this.year = year
            this.score = rating?.takeIf { it in 0.1..10.0 }?.let { Score.from10(it) }
        }
    }

    private fun unpackQuotedJsString(source: String, start: Int): Pair<String, Int>? {
        if (start !in source.indices) return null
        val quote = source[start]
        if (quote != '\'' && quote != '"') return null
        val out = StringBuilder()
        var i = start + 1
        while (i < source.length) {
            val c = source[i]
            if (c == quote) return out.toString() to (i + 1)
            if (c == '\\' && i + 1 < source.length) {
                val next = source[i + 1]
                when (next) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    '\\', '\'', '"', '/' -> out.append(next)
                    'x' -> {
                        val hex = source.substring(i + 2, (i + 4).coerceAtMost(source.length))
                        hex.toIntOrNull(16)?.let { out.append(it.toChar()) }
                        i += 2
                    }
                    'u' -> {
                        val hex = source.substring(i + 2, (i + 6).coerceAtMost(source.length))
                        hex.toIntOrNull(16)?.let { out.append(it.toChar()) }
                        i += 4
                    }
                    else -> out.append(next)
                }
                i += 2
            } else {
                out.append(c)
                i++
            }
        }
        return null
    }

    private fun splitTopLevelArguments(source: String, openParen: Int): List<String> {
        val args = mutableListOf<String>()
        var start = openParen + 1
        var depth = 0
        var quote: Char? = null
        var escaped = false
        for (i in start until source.length) {
            val c = source[i]
            if (quote != null) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == quote) quote = null
                continue
            }
            when (c) {
                '\'', '"', '`' -> quote = c
                '(', '[', '{' -> depth++
                ')', ']', '}' -> {
                    if (c == ')' && depth == 0) {
                        args += source.substring(start, i).trim()
                        return args
                    }
                    depth--
                }
                ',' -> if (depth == 0) {
                    args += source.substring(start, i).trim()
                    start = i + 1
                }
            }
        }
        return emptyList()
    }

    /**
     * Decode the classic Dean Edwards packer by locating its argument positions and token table.
     * This avoids a broad regex that can accidentally match unrelated JavaScript strings.
     */
    private fun unpackDeanEdwards(script: String): String? {
        val marker = "eval(function(p,a,c,k,e,d)"
        val markerAt = script.indexOf(marker)
        if (markerAt < 0) return null
        val open = script.indexOf('(', markerAt + marker.length - 1)
        if (open < 0) return null
        val args = splitTopLevelArguments(script, open)
        if (args.size < 4) return null

        val payloadStart = args[0].indexOfFirst { it == '\'' || it == '"' }
        val payload = unpackQuotedJsString(args[0], payloadStart)?.first ?: return null
        val radix = args[1].trim().toIntOrNull()?.takeIf { it in 2..62 } ?: return null
        val count = args[2].trim().toIntOrNull()?.coerceIn(0, 50000) ?: return null
        val tableTokenStart = args[3].indexOfFirst { it == '\'' || it == '"' }
        val packedTable = unpackQuotedJsString(args[3], tableTokenStart)?.first ?: return null
        val words = packedTable.split('|')
        if (words.isEmpty()) return payload

        val radixDigits = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        fun encodeIndex(value: Int): String {
            if (value == 0) return "0"
            var n = value
            val out = StringBuilder()
            while (n > 0) {
                out.append(radixDigits[n % radix])
                n /= radix
            }
            return out.reverse().toString()
        }

        val replacements = HashMap<String, String>()
        for (index in 0 until minOf(count, words.size)) {
            if (words[index].isNotEmpty()) replacements[encodeIndex(index)] = words[index]
        }

        val result = StringBuilder(payload.length * 2)
        var i = 0
        while (i < payload.length) {
            val c = payload[i]
            if (c.isLetterOrDigit() || c == '_') {
                val start = i
                while (i < payload.length && (payload[i].isLetterOrDigit() || payload[i] == '_')) i++
                val token = payload.substring(start, i)
                result.append(replacements[token] ?: token)
            } else {
                result.append(c)
                i++
            }
        }
        return result.toString()
    }

    private fun directMediaUrls(html: String, base: String): List<String> {
        val document = Jsoup.parse(html, base)
        val found = linkedSetOf<String>()
        document.select("video[src], video source[src], source[src], a[href]").forEach { element ->
            val raw = if (element.hasAttr("src")) element.attr("src") else element.attr("href")
            val url = absolute(raw, base) ?: return@forEach
            if (url.contains(".m3u8", true) || url.substringBefore('?').endsWith(".mp4", true)) found += url
        }
        document.select("script").forEach { element ->
            val raw = element.data().ifBlank { element.html() }
            val decoded = unpackDeanEdwards(raw) ?: raw
            val mediaPatterns = listOf(
                Regex("""(?i)(?:https?:)?//[^\s"'<>]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>]*)?"""),
                Regex("""(?i)[\"']([^\"']+\.(?:m3u8|mp4)(?:\?[^\"']*)?)[\"']""")
            )
            mediaPatterns.forEach { pattern ->
                pattern.findAll(decoded).forEach { match ->
                    val rawValue = if (match.groupValues.size > 1 && match.groupValues[1].isNotBlank()) {
                        match.groupValues[1]
                    } else match.value
                    val value = rawValue.replace("\\/", "/").replace("&amp;", "&")
                    absolute(value, base)?.let { found += it }
                }
            }
        }
        return found.toList()
    }

    private fun externalPlayerUrls(html: String, base: String): List<String> {
        val document = Jsoup.parse(html, base)
        val urls = linkedSetOf<String>()
        val elements = document.select(
            ".tabs-ul li, .tabs-ul a[href], .servers a[href], .server-list a[href], " +
                "[onclick*=player_iframe], [data-server], [data-embed], [data-url], iframe[src], iframe[data-src]"
        )
        elements.forEach { element ->
            val onclick = element.attr("onclick")
            val jsTarget = Regex(
                """(?:player_iframe\.location\.href|location\.href)\s*=\s*['"]([^'"]+)['"]"""
            ).find(onclick)?.groupValues?.getOrNull(1)
            val nested = element.selectFirst("a[href], iframe[src], iframe[data-src], [data-src], [data-url]")
            val onclickUrl = Regex("""['"]((?:https?:)?//[^'"]+|/(?!/)[^'"]+)['"]""")
                .findAll(onclick).mapNotNull { it.groupValues.getOrNull(1) }
                .lastOrNull()
            val raw = firstNonBlank(
                jsTarget,
                onclickUrl,
                element.attr("data-src"),
                element.attr("data-url"),
                element.attr("src"),
                element.attr("href"),
                nested?.attr("data-src"),
                nested?.attr("data-url"),
                nested?.attr("src"),
                nested?.attr("href")
            ) ?: return@forEach
            val candidate = absolute(raw, base) ?: return@forEach
            val lower = candidate.lowercase()
            if (Regex("\\.(?:jpg|jpeg|png|gif|webp|svg|css|js|woff2?)(?:[?#].*)?$")
                    .containsMatchIn(lower)) return@forEach
            val classText = (element.className() + " " + element.id()).lowercase()
            val serverContext = element.tagName() == "iframe" || onclick.contains("player_iframe", true) ||
                element.closest(".tabs-ul, .servers, .server-list, .server, .player, .embed") != null ||
                classText.contains("server") || classText.contains("player") || classText.contains("embed") ||
                element.hasAttr("data-server") || element.hasAttr("data-embed")
            if (serverContext) urls += candidate
        }
        return urls.toList()
    }

    private fun qualityHeight(url: String): Int? {
        return Regex("""(?i)(?:^|[^0-9])(2160|1440|1080|720|576|540|480|360|240)p?(?:[^0-9]|$)""")
            .find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
            ?: Regex("""(?i)(?:resolution=|height=)(2160|1440|1080|720|576|540|480|360|240)""")
                .find(url)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun parseMasterPlaylist(masterUrl: String, body: String): List<StreamVariant> {
        val lines = body.lines()
        val variants = mutableListOf<StreamVariant>()
        for (index in lines.indices) {
            val line = lines[index].trim()
            if (!line.startsWith("#EXT-X-STREAM-INF", true)) continue
            val height = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
            var next = index + 1
            while (next < lines.size && (lines[next].isBlank() || lines[next].trim().startsWith("#"))) next++
            if (next >= lines.size) continue
            val child = lines[next].trim()
            val childUrl = try { URI(masterUrl).resolve(URI(child)).toASCIIString() } catch (_: Exception) { absolute(child, masterUrl) }
            if (childUrl != null) variants += StreamVariant(childUrl, height ?: qualityHeight(child))
        }
        return variants.distinctBy { it.url }
    }

    private fun selectAllowedQualities(variants: List<StreamVariant>): List<StreamVariant> {
        if (variants.isEmpty()) return emptyList()
        val withHeight = variants.filter { it.height != null }
        val regular = withHeight.mapNotNull { variant ->
            val bucket = when (variant.height ?: return@mapNotNull null) {
                in 1..420 -> 360
                in 421..600 -> 480
                in 601..760 -> 720
                else -> return@mapNotNull null
            }
            StreamVariant(variant.url, bucket)
        }
            .distinctBy { it.height }
            .sortedBy { it.height ?: Int.MAX_VALUE }
        if (regular.isNotEmpty()) return regular

        // Explicit fallback: only when no 360/480/720 rendition exists, retain the lowest
        // actual rendition above 720p as a single link.
        val highOnly = if (withHeight.size == variants.size && withHeight.all { (it.height ?: 0) > 720 }) {
            withHeight.minByOrNull { it.height ?: Int.MAX_VALUE }
        } else null
        if (highOnly != null) return listOf(highOnly)

        // Do not expose Auto/Unknown quality: only the user's approved qualities,
        // or the single lowest rendition when every available rendition is above 720p.
        return emptyList()
    }

    private fun qualityValue(height: Int?): Int = when (height) {
        360 -> Qualities.P360.value
        480 -> Qualities.P480.value
        720 -> Qualities.P720.value
        else -> height ?: Qualities.Unknown.value
    }

    private suspend fun emitStreamVariants(
        streamUrl: String,
        referer: String,
        requestHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val safeReferer = headerSafeUrl(referer)
        if (streamUrl.contains(".m3u8", true)) {
            val body = try {
                app.get(
                    streamUrl,
                    headers = requestHeaders + mapOf("Referer" to safeReferer, "User-Agent" to USER_AGENT)
                ).text
            } catch (_: Exception) {
                ""
            }
            val variants = if (body.contains("#EXT-X-STREAM-INF", true)) {
                parseMasterPlaylist(streamUrl, body)
            } else {
                listOf(StreamVariant(streamUrl, qualityHeight(streamUrl)))
            }
            val selected = selectAllowedQualities(variants)
            selected.forEach { variant ->
                val linkUrl = variant.url
                callback(newExtractorLink(name, "FaselHD", linkUrl, ExtractorLinkType.M3U8) {
                    this.referer = safeReferer
                    quality = qualityValue(variant.height)
                    headers = requestHeaders + mapOf("Referer" to safeReferer, "User-Agent" to USER_AGENT)
                })
            }
            return selected.isNotEmpty()
        }

        val height = qualityHeight(streamUrl)
        val variant = selectAllowedQualities(listOf(StreamVariant(streamUrl, height)))
        if (variant.isEmpty()) return false
        variant.forEach { item ->
            callback(newExtractorLink(name, "FaselHD", item.url, ExtractorLinkType.VIDEO) {
                this.referer = safeReferer
                quality = qualityValue(item.height)
                headers = requestHeaders + mapOf("Referer" to safeReferer, "User-Agent" to USER_AGENT)
            })
        }
        return true
    }

    /** Apply the same strict quality policy to links returned by third-party extractors. */
    private suspend fun loadFilteredExtractor(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val extracted = mutableListOf<ExtractorLink>()
        loadExtractor(url, headerSafeUrl(referer), subtitleCallback) { extracted += it }
        val variants = extracted.map { link ->
            val height = qualityHeight(link.url) ?: link.quality.takeIf { it > 0 }
            StreamVariant(link.url, height)
        }
        val allowed = selectAllowedQualities(variants)
        val byUrl = extracted.associateBy { it.url }
        allowed.forEach { variant ->
            val link = byUrl[variant.url] ?: return@forEach
            link.quality = qualityValue(variant.height)
            callback(link)
        }
        return allowed.isNotEmpty()
    }

    /** JavaScript only selects the site's own public server tabs and presses the player's play button. */
    private val playerKickScript = """
        (() => {
          if (window.__faselAbdoKickStarted) return;
          window.__faselAbdoKickStarted = true;
          const selectors = [
            '.tabs-ul li[onclick]', '.tabs-ul li', '[onclick*=player_iframe]',
            '.server-tabs button', '.servers button', '[data-server]'
          ];
          const getTabs = () => {
            for (const selector of selectors) {
              const found = Array.from(document.querySelectorAll(selector));
              if (found.length) return found;
            }
            return [];
          };
          const clickPlay = () => {
            const playSelectors = [
              '.jw-icon-display', '.jw-display-icon-container',
              'video', '[class*=play][class*=button]', '[class*=play][class*=btn]'
            ];
            for (const selector of playSelectors) {
              const node = document.querySelector(selector);
              if (node) { try { node.click(); } catch (_) {} }
            }
            const frames = Array.from(document.querySelectorAll('iframe'));
            for (const frame of frames) {
              try {
                const doc = frame.contentDocument;
                if (!doc) continue;
                const play = doc.querySelector('.jw-icon-display, .jw-display-icon-container, video, [class*=play][class*=button]');
                if (play) play.click();
                const video = doc.querySelector('video');
                if (video) { video.muted = true; const promise = video.play(); if (promise && promise.catch) promise.catch(() => {}); }
              } catch (_) {}
            }
          };
          setTimeout(() => {
            const tabs = getTabs();
            let index = 0;
            const tryNext = () => {
              if (index < tabs.length) {
                try { tabs[index].click(); } catch (_) {}
                index += 1;
              }
              setTimeout(clickPlay, 900);
              if (index < tabs.length) setTimeout(tryNext, 6500);
            };
            if (tabs.length) tryNext(); else clickPlay();
          }, 1000);
        })();
    """.trimIndent()

    private fun requestHeaders(request: Request): Map<String, String> {
        val names = request.headers.names()
        return names.associateWith { key -> request.header(key).orEmpty() }
            .filterValues { it.isNotBlank() }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageUrl = absolute(data) ?: return false
        val safeReferer = headerSafeUrl(pageUrl)
        val collected = mutableListOf<ExtractorLink>()
        val collect: (ExtractorLink) -> Unit = { collected += it }

        val pageHtml = try {
            app.get(pageUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to headerSafeUrl(mainUrl))).text
        } catch (_: Exception) {
            ""
        }

        // First pass: process any direct media URL or server iframe already present in HTML.
        val direct = directMediaUrls(pageHtml, pageUrl)
        for (media in direct) {
            emitStreamVariants(media, pageUrl, mapOf("Referer" to safeReferer), collect)
        }

        val playerUrls = externalPlayerUrls(pageHtml, pageUrl)
        for (playerUrl in playerUrls) {
            if (playerUrl.contains(".m3u8", true) || playerUrl.substringBefore('?').endsWith(".mp4", true)) {
                emitStreamVariants(playerUrl, pageUrl, mapOf("Referer" to safeReferer), collect)
            } else {
                val host = try { URI(playerUrl).host.orEmpty() } catch (_: Exception) { "" }
                if (host.equals(URI(mainUrl).host, true)) {
                    val nestedHtml = try {
                        app.get(playerUrl, headers = mapOf("User-Agent" to USER_AGENT, "Referer" to safeReferer)).text
                    } catch (_: Exception) { "" }
                    directMediaUrls(nestedHtml, playerUrl).forEach { media ->
                        emitStreamVariants(media, playerUrl, mapOf("Referer" to headerSafeUrl(playerUrl)), collect)
                    }
                    externalPlayerUrls(nestedHtml, playerUrl).filter { it != playerUrl }.forEach { nested ->
                        if (!nested.contains(URI(mainUrl).host.orEmpty(), true)) {
                            loadFilteredExtractor(nested, playerUrl, subtitleCallback, collect)
                        }
                    }
                } else {
                    // Hand only the third-party server URL to its registered CloudStream extractor.
                    loadFilteredExtractor(playerUrl, pageUrl, subtitleCallback, collect)
                }
            }
        }

        // Second pass: WebView runs the site's JavaScript, selects its server buttons, and
        // captures the actual network request for an HLS/MP4 asset. It never returns an embed page.
        if (collected.none { it.quality in 1..760 }) {
            try {
                val resolver = WebViewResolver(
                    interceptUrl = Regex("""(?i)https?://[^\s"'<>]+\.(?:m3u8|mp4)(?:[?#][^\s"'<>]*)?$"""),
                    userAgent = USER_AGENT,
                    useOkhttp = false,
                    script = playerKickScript,
                    timeout = 65_000L
                )
                val (captured, extraRequests) = resolver.resolveUsingWebView(
                    pageUrl,
                    referer = headerSafeUrl(mainUrl),
                    headers = mapOf("User-Agent" to USER_AGENT)
                )
                val requests = (listOfNotNull(captured) + extraRequests)
                    .distinctBy { it.url.toString() }
                for (request in requests) {
                    val stream = request.url.toString()
                    if (!stream.contains(".m3u8", true) && !stream.substringBefore('?').endsWith(".mp4", true)) continue
                    val headers = requestHeaders(request).toMutableMap()
                    headers["Referer"] = headerSafeUrl(request.header("Referer") ?: pageUrl)
                    headers.putIfAbsent("User-Agent", USER_AGENT)
                    emitStreamVariants(stream, pageUrl, headers, collect)
                }
            } catch (_: Exception) {
                // Preserve the no-fake-link behavior: failed extraction returns false.
            }
        }

        // Global title-level quality filter: per-server fallback must not leak
        // when another server already gave a quality at or below 720p.
        val unique = collected.distinctBy { it.url }
        unique.forEach { link ->
            link.referer = headerSafeUrl(link.referer)
            link.headers = link.headers.mapValues { (key, value) ->
                if (key.equals("Referer", true)) headerSafeUrl(value) else value
            }
        }
        fun bucket(quality: Int): Int? = when (quality) {
            in 1..420 -> 360
            in 421..600 -> 480
            in 601..760 -> 720
            else -> null
        }
        val regular = unique.mapNotNull { link -> bucket(link.quality)?.let { link to it } }
            .sortedBy { it.second }
        if (regular.isNotEmpty()) {
            regular.forEach { (link, quality) ->
                val label = if (link.name.contains("${quality}p")) link.name else "${link.name} ${quality}p"
                callback(newExtractorLink(link.source, label, link.url, link.type) {
                    this.referer = link.referer
                    this.quality = quality
                    this.headers = link.headers
                    this.extractorData = link.extractorData
                    if (link.audioTracks.isNotEmpty()) this.audioTracks = link.audioTracks
                })
            }
            return true
        }
        val fallback = unique.filter { it.quality > 760 }.minByOrNull { it.quality }
        if (fallback != null) {
            val label = if (fallback.name.contains("(fallback)")) fallback.name
                else "${fallback.name} ${fallback.quality}p (fallback)"
            callback(newExtractorLink(fallback.source, label, fallback.url, fallback.type) {
                this.referer = fallback.referer
                this.quality = fallback.quality
                this.headers = fallback.headers
                this.extractorData = fallback.extractorData
                if (fallback.audioTracks.isNotEmpty()) this.audioTracks = fallback.audioTracks
            })
            return true
        }
        return false
    }
}

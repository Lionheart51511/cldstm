package com.tuktukcinemas

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URL
import java.net.URLEncoder

/**
 * TukTukCinemas (https://tuktukcinemas.com) — WordPress, inspected
 * live 2026-12-15; domain moved to tuktukcinemas.com, re-verified 2026-12-18 (REST open, same category ids, HTML still CF-challenged).
 *
 * - HTML pages sit behind a Cloudflare challenge (403 "Just a moment...",
 *   Cf-Mitigated: challenge) for plain HTTP clients, in every www/non-www
 *   and http/https variant. Old domains tuktukcinma.com, tuktukcima.com
 *   and tuktukhd.com redirected to the old www.tuktukcinemas.com.
 * - The WP REST API is NOT challenged: /wp-json/wp/v2/posts,
 *   /categories, search and tags all return 200 JSON. Browsing, search,
 *   detail and episode grouping therefore run on REST (category ids and
 *   counts verified live; episodes of one series share the first tag).
 * - Playback: watch page is /<arabic-slug>/watch/ (verified live; the
 *   simplified REST "link" slug + /watch/ is 404). Server items are
 *   li.server--item[data-link] and downloads a.download--item[data-down]
 *   (raw HTML verified on the archived same-theme watch page; current
 *   page text shows "سيرفرات المشاهدة ⭐ TukTuk Vip / سيرفرات التحميل").
 *   data-link decodes as: take the part before '&', reverse it, drop the
 *   first 6 chars, base64-decode -> embed URL (e.g. megaxmax.click/iframe,
 *   vidbom/vidshare/govid embeds). The watch fetch goes through
 *   CloudflareKiller so the phone's WebView can pass the challenge.
 * - Quality rule: collect every candidate from every server first, then
 *   emit only 360p, 480p, 720p (in that order). Single labeled fallback
 *   only when the whole title has nothing at or below 720p.
 * - No +18 section exists in the verified category list; none is exposed.
 */
class TukTukCinemasProvider : MainAPI() {
    override var mainUrl = "https://tuktukcinemas.com"
    override var name = "tuktukcinemas_abdo"
    override var lang = "ar"
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)
    override val hasMainPage = true
    override val hasDownloadSupport = true

    private val interceptor = CloudflareKiller()
    private val mapper = ObjectMapper()

    // Category ids verified live via /wp-json/wp/v2/categories.
    override val mainPage = mainPageOf(
        "3,5,6,7,8,1521566,221258,221316,225978,283152,221271,238759" to "المضاف حديثًا",
        "3" to "أفلام أجنبي",
        "5" to "أفلام هندي",
        "6" to "أفلام أسيوي",
        "7" to "أفلام تركي",
        "1521566" to "أفلام مدبلجة",
        "8" to "أفلام أنمي",
        "221258" to "حلقات أجنبي",
        "221316" to "حلقات تركي",
        "225978" to "حلقات أسيوي",
        "283152" to "حلقات هندي",
        "221271" to "أنمي مترجم",
        "238759" to "برامج تلفزيونية",
        "1558902" to "مسلسلات قصيرة",
    )

    // ---------------------------------------------------------------- REST

    private suspend fun restJson(path: String): JsonNode? {
        val response = runCatching {
            app.get(
                "$mainUrl/wp-json/wp/v2/$path",
                headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "application/json"),
                referer = enc("$mainUrl/"),
            )
        }.getOrNull() ?: return null
        if (response.code !in 200..299) return null
        return runCatching { mapper.readTree(response.text) }.getOrNull()
    }

    private suspend fun restPosts(query: String): List<JsonNode> {
        val root: JsonNode = restJson("posts?$query&_fields=$POST_FIELDS") ?: return emptyList()
        if (!root.isArray) return emptyList()
        val posts = mutableListOf<JsonNode>()
        for (node: JsonNode in root) posts.add(node)
        return posts
    }

    private suspend fun restPost(id: Int): JsonNode? {
        val node: JsonNode = restJson("posts/$id?_fields=$POST_FIELDS") ?: return null
        return node.takeIf { it.has("id") }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val posts = restPosts(
            "per_page=30&page=${page.coerceAtLeast(1)}&categories=${request.data}" +
                "&orderby=date&order=desc"
        )
        val home = posts.mapNotNull { it.toSearchResponse() }.distinctBy { it.url }
        return newHomePageResponse(request.name, home, hasNext = posts.size >= 30)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        return restPosts("per_page=30&search=$encoded")
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
    }

    // -------------------------------------------------------------- detail

    override suspend fun load(url: String): LoadResponse? {
        val post: JsonNode = resolvePost(url) ?: return null
        val id: Int = post.path("id").asInt(0)
        val rawTitle: String = htmlText(post.path("title").path("rendered").asText(""))
        if (id <= 0 || rawTitle.isBlank()) return null
        val link: String = post.path("link").asText("$mainUrl/?p=$id")
        val poster: String? = post.path("featured_image_src").asText("")
            .takeIf { it.startsWith("http") }
        val plot: String? = htmlText(post.path("content").path("rendered").asText(""))
            .takeIf { it.isNotBlank() }
        val year: Int? = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        val categories: List<Int> = post.intList("categories")
        val tags: List<String> = categories.mapNotNull { CATEGORY_NAMES[it] }
        val type: TvType = typeOf(categories, rawTitle)
        val loadUrl = "$link#tt-$id"

        val recommendations: List<SearchResponse> = categories.firstOrNull()?.let { cat ->
            restPosts("per_page=15&categories=$cat&exclude=$id")
                .mapNotNull { it.toSearchResponse() }
                .take(15)
        } ?: emptyList()

        if (type == TvType.Movie) {
            return newMovieLoadResponse(cleanTitle(rawTitle), loadUrl, TvType.Movie, id.toString()) {
                this.posterUrl = poster
                this.year = year
                this.plot = plot
                this.tags = tags
                this.recommendations = recommendations
            }
        }

        // Episodes of one series share the first tag (verified live).
        val episodes = mutableListOf<Episode>()
        val tagId: Int = post.intList("tags").firstOrNull() ?: 0
        if (tagId > 0) {
            var page = 1
            while (page <= 10) {
                val batch = restPosts(
                    "per_page=100&page=$page&tags=$tagId&orderby=date&order=asc"
                )
                if (batch.isEmpty()) break
                for (ep: JsonNode in batch) {
                    if (!isEpisode(ep)) continue
                    episodes += ep.toEpisode() ?: continue
                }
                if (batch.size < 100) break
                page++
            }
        }
        val episodeList: List<Episode> = episodes
            .distinctBy { it.season to it.episode }
            .sortedWith(compareBy({ it.season ?: 1 }, { it.episode ?: 0 }))
            .ifEmpty {
                listOf(
                    newEpisode(id.toString()) {
                        this.name = cleanTitle(rawTitle)
                        this.season = seasonOf(rawTitle, link)
                        this.episode = episodeOf(rawTitle, link) ?: 1
                        this.posterUrl = poster
                    }
                )
            }

        return newTvSeriesLoadResponse(seriesTitle(rawTitle), loadUrl, type, episodeList) {
            this.posterUrl = poster
            this.year = year
            this.plot = plot
            this.tags = tags
            this.recommendations = recommendations
        }
    }

    /** Accept our "#tt-<id>" urls, plain ?p=<id>, or a raw site slug url. */
    private suspend fun resolvePost(url: String): JsonNode? {
        val id: Int? = Regex("""#tt-(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""[?&]p=(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull()
            ?: url.trim().toIntOrNull()
        if (id != null) return restPost(id)

        val slug: String = url.substringBefore('#').trimEnd('/')
            .substringAfterLast('/').substringBefore('?')
        if (slug.isBlank()) return null
        val bySlug = restPosts("per_page=1&slug=${URLEncoder.encode(slug, "UTF-8")}")
        if (bySlug.isNotEmpty()) return bySlug.first()
        // Simplified REST link slug (e.g. proxies-2026) is not the post slug;
        // search its words and match the canonical link exactly.
        val words = slug.replace('-', ' ')
        val found = restPosts("per_page=20&search=${URLEncoder.encode(words, "UTF-8")}")
        return found.firstOrNull {
            it.path("link").asText("").trimEnd('/').endsWith("/$slug")
        } ?: found.firstOrNull()
    }

    // ------------------------------------------------------------ playback

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val debug = mutableListOf<String>()
        val candidates = mutableListOf<Candidate>()
        var watchUrl = "$mainUrl/"
        try {
            val post: JsonNode? = resolvePost(data)
            val slug: String = post?.path("slug")?.asText("") ?: ""
            val link: String = post?.path("link")?.asText("") ?: ""
            watchUrl = when {
                slug.isNotBlank() -> "$mainUrl/$slug/watch/"
                link.startsWith("http") -> link.trimEnd('/') + "/watch/"
                data.startsWith("http") -> data.substringBefore('#').trimEnd('/') + "/watch/"
                else -> "$mainUrl/"
            }
            debug += "watch=${watchUrl.substringAfter(mainUrl)}"

            val servers = linkedMapOf<String, String>() // embed url -> label
            for (pageUrl in listOf(watchUrl, link).filter { it.startsWith("http") }.distinct()) {
                val document: Document? = fetchWatch(pageUrl, debug)
                if (document == null) continue
                collectServers(document, servers)
                debug += "servers=${servers.size}"
                if (servers.isNotEmpty()) break
            }

            for ((embed, label) in servers) {
                collectFromEmbed(embed, label, watchUrl, candidates, subtitleCallback, debug)
            }
        } catch (e: Exception) {
            debug += "EXC ${e.javaClass.simpleName}:${e.message?.take(80)}"
        }

        val emitted = emitGlobal(candidates, callback)
        debug += "links=$emitted"
        if (emitted == 0) {
            // DEBUG link only when the title produced zero playable links.
            callback(
                newExtractorLink(
                    name,
                    "DEBUG tuktukcinemas_abdo ${debug.joinToString(" ").take(400)}",
                    watchUrl, ExtractorLinkType.VIDEO
                ) { this.referer = enc("$mainUrl/") }
            )
        }
        return true
    }

    private suspend fun fetchWatch(url: String, debug: MutableList<String>): Document? {
        // CloudflareKiller first (WebView can pass the challenge), plain second.
        for (useKiller in listOf(true, false)) {
            val response = runCatching {
                if (useKiller) {
                    app.get(url, referer = enc("$mainUrl/"), interceptor = interceptor)
                } else {
                    app.get(url, referer = enc("$mainUrl/"))
                }
            }.getOrNull()
            if (response == null) {
                debug += "fetch${if (useKiller) "CF" else ""}=null"
                continue
            }
            debug += "fetch${if (useKiller) "CF" else ""}=${response.code}"
            val document: Document = response.document
            val challenged = document.title().contains("Just a moment", ignoreCase = true)
            if (!challenged && response.code in 200..299) return document
        }
        return null
    }

    private fun collectServers(document: Document, servers: MutableMap<String, String>) {
        val items: Elements = document.select("li.server--item[data-link]")
        for (item: Element in items) {
            val label: String = item.text().replace("⭐", "").trim().ifBlank { "TukTuk" }
            decodeDataLink(item.attr("data-link"))?.let { embed ->
                if (!servers.containsKey(embed)) servers[embed] = label
            }
        }
        val iframes: Elements = document.select(".player--iframe iframe[src], iframe[src]")
        for (frame: Element in iframes) {
            val src: String = frame.attr("src").trim()
            if (src.startsWith("http") && !isJunkHost(src) && !servers.containsKey(src)) {
                servers[src] = hostLabel(src)
            }
        }
        // Download servers as extra candidates (often direct files).
        val downloads: Elements = document.select("a.download--item[data-down]")
        for (item: Element in downloads) {
            val label: String = item.selectFirst("span")?.text()?.trim()
                ?.ifBlank { null } ?: item.text().trim().ifBlank { "تحميل" }
            decodeDataLink(item.attr("data-down"))?.let { embed ->
                if (!servers.containsKey(embed)) servers[embed] = "$label تحميل"
            }
        }
    }

    /**
     * data-link obfuscation verified on raw watch HTML: reverse the part
     * before '&', drop the first 6 chars, base64-decode the rest.
     */
    private fun decodeDataLink(value: String): String? {
        val main: String = value.trim().substringBefore('&')
        if (main.length < 12) return null
        val reversed: String = main.reversed().drop(6)
        val decoded: String = runCatching {
            String(
                android.util.Base64.decode(reversed, android.util.Base64.DEFAULT),
                Charsets.UTF_8
            )
        }.getOrNull() ?: return null
        return decoded.trim().takeIf { it.startsWith("http") }
    }

    private data class ReadyLink(val bucket: Int, val order: Int, val link: ExtractorLink)

    private data class Candidate(
        val label: String,
        val url: String,
        val referer: String,
        val qualityHint: Int = 0,
        val headers: Map<String, String> = emptyMap(),
    )

    /** Scrape the embed ourselves first; built-in extractors only as fallback. */
    private suspend fun collectFromEmbed(
        embed: String,
        label: String,
        referer: String,
        candidates: MutableList<Candidate>,
        subtitleCallback: (SubtitleFile) -> Unit,
        debug: MutableList<String>,
    ) {
        if (embed.contains(".m3u8") || embed.contains(".mp4")) {
            candidates += Candidate(label, embed, referer, qualityFromText(embed))
            return
        }
        val before = candidates.size
        val response = runCatching {
            app.get(
                embed,
                headers = mapOf("User-Agent" to USER_AGENT),
                referer = enc(referer),
            )
        }.getOrNull()
        debug += "$label=${response?.code ?: "null"}"
        if (response != null && response.code in 200..299) {
            val html: String = response.text
            val texts = mutableListOf(html)
            texts += PackedJs.unpackAll(html)
            val seen = mutableSetOf<String>()
            for (text: String in texts) {
                for (match in STREAM_REGEX.findAll(text.replace("\\/", "/"))) {
                    val stream: String = match.value.trimEnd('"', '\'', ',', ')', ']')
                    if (seen.add(stream)) {
                        candidates += Candidate(
                            label, stream, embed, qualityFromText(stream),
                            mapOf("Referer" to enc(embed), "User-Agent" to USER_AGENT),
                        )
                    }
                }
                for (match in SUBTITLE_REGEX.findAll(text.replace("\\/", "/"))) {
                    val sub: String = match.value
                    if (seen.add(sub)) {
                        runCatching {
                            subtitleCallback(SubtitleFile("Arabic", sub))
                        }
                    }
                }
            }
            // Nested iframe inside the embed page: one level deep.
            if (candidates.size == before) {
                val document: Document = response.document
                val frames: Elements = document.select("iframe[src]")
                for (frame: Element in frames) {
                    val src: String = frame.attr("src").trim()
                    if (src.startsWith("http") && src != embed && !isJunkHost(src)) {
                        collectFromEmbed(src, label, embed, candidates, subtitleCallback, debug)
                        if (candidates.size > before) break
                    }
                }
            }
        }
        if (candidates.size == before) {
            val collected = mutableListOf<ExtractorLink>()
            runCatching {
                loadExtractor(embed, enc(referer), subtitleCallback) { collected += it }
            }
            for (link: ExtractorLink in collected) {
                if (link.url.contains(".m3u8") || link.url.contains(".mp4") || link.isM3u8) {
                    candidates += Candidate(
                        label, link.url,
                        link.referer.ifBlank { embed },
                        if (link.quality > 0) link.quality else qualityFromText(link.name),
                        link.headers,
                    )
                }
            }
            debug += "$label:ext=${collected.size}"
        }
    }

    /**
     * Global 360/480/720 filter over ALL servers: expand HLS masters,
     * bucket every candidate, emit ordered 360, 480, 720 (one per bucket
     * per server label). Exactly one labeled fallback, only when nothing
     * at or below 720p exists for the whole title.
     */
    private suspend fun emitGlobal(
        candidates: List<Candidate>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val ready = mutableListOf<ReadyLink>()
        val seenUrls = mutableSetOf<String>()
        val seenBuckets = mutableSetOf<String>()
        var fallback: ExtractorLink? = null
        var fallbackRank = Int.MAX_VALUE
        var order = 0

        suspend fun build(
            label: String, url: String, referer: String,
            quality: Int, headers: Map<String, String>
        ): ExtractorLink = newExtractorLink(
            name, label, url,
            if (url.lowercase().contains(".m3u8")) ExtractorLinkType.M3U8
            else ExtractorLinkType.VIDEO
        ) {
            this.referer = enc(referer)
            if (quality > 0) this.quality = quality
            val safe = headers.mapValues { (k, v) ->
                if (k.equals("Referer", ignoreCase = true)) enc(v) else v
            }
            if (safe.isNotEmpty()) this.headers = safe
        }

        fun offer(
            label: String, url: String, referer: String,
            height: Int, headers: Map<String, String>, link: ExtractorLink
        ) {
            val bucket: Int? = bucketOf(height)
            if (bucket != null) {
                if (!seenBuckets.add("$label|$bucket")) return
                ready += ReadyLink(bucket, order++, link)
            } else {
                // Unknown quality ranks just above 720; known >720 by height.
                val rank = if (height > 720) height else 761
                if (rank < fallbackRank) {
                    fallbackRank = rank
                    fallback = link
                }
            }
        }

        for (candidate: Candidate in candidates.distinctBy { it.url }) {
            val isHls = candidate.url.lowercase().contains(".m3u8")
            var expanded = false
            if (isHls) {
                val playlist: String? = runCatching {
                    app.get(
                        candidate.url,
                        headers = candidate.headers,
                        referer = enc(candidate.referer),
                    ).text
                }.getOrNull()
                if (playlist != null && playlist.contains("#EXT-X-STREAM-INF")) {
                    val variants = parseVariants(playlist, candidate.url)
                    if (variants.isNotEmpty()) {
                        expanded = true
                        for ((height, variantUrl) in variants) {
                            if (!seenUrls.add(variantUrl)) continue
                            val bucket: Int? = bucketOf(height)
                            val linkName = if (bucket != null) {
                                "${candidate.label} ${bucket}p"
                            } else {
                                "${candidate.label} ${height}p (fallback)"
                            }
                            offer(
                                candidate.label, variantUrl, candidate.referer, height,
                                candidate.headers,
                                build(linkName, variantUrl, candidate.referer, height, candidate.headers)
                            )
                        }
                    }
                }
            }
            if (!expanded) {
                if (!seenUrls.add(candidate.url)) continue
                val height: Int = candidate.qualityHint
                val bucket: Int? = bucketOf(height)
                val linkName = when {
                    bucket != null -> "${candidate.label} ${bucket}p"
                    height > 720 -> "${candidate.label} ${height}p (fallback)"
                    else -> "${candidate.label} Auto (fallback)"
                }
                offer(
                    candidate.label, candidate.url, candidate.referer, height,
                    candidate.headers,
                    build(linkName, candidate.url, candidate.referer, height, candidate.headers)
                )
            }
        }

        val ordered = ready.sortedWith(compareBy({ it.bucket }, { it.order }))
        ordered.forEach { callback(it.link) }
        if (ordered.isNotEmpty()) return ordered.size
        val single: ExtractorLink = fallback ?: return 0
        callback(single)
        return 1
    }

    private fun parseVariants(playlist: String, playlistUrl: String): List<Pair<Int, String>> {
        val variants = mutableListOf<Pair<Int, String>>()
        val lines: List<String> = playlist.lines()
        for (i in lines.indices) {
            val line: String = lines[i].trim()
            if (!line.startsWith("#EXT-X-STREAM-INF")) continue
            val uri: String = lines.drop(i + 1)
                .firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim() ?: continue
            val height: Int = Regex("""RESOLUTION=\d+x(\d+)""").find(line)
                ?.groupValues?.get(1)?.toIntOrNull()
                ?: qualityFromText(uri).takeIf { it > 0 }
                ?: continue
            val resolved: String = runCatching {
                URL(URL(playlistUrl), uri).toString()
            }.getOrNull() ?: continue
            variants += height to resolved
        }
        return variants.distinctBy { it.second }
    }

    private fun bucketOf(height: Int): Int? = when {
        height <= 0 -> null
        height <= 420 -> 360
        height <= 600 -> 480
        height <= 760 -> 720
        else -> null
    }

    // -------------------------------------------------------------- mapping

    private fun JsonNode.intList(field: String): List<Int> {
        val node: JsonNode = path(field)
        if (!node.isArray) return emptyList()
        val values = mutableListOf<Int>()
        for (item: JsonNode in node) values += item.asInt(0)
        return values.filter { it > 0 }
    }

    private fun JsonNode.toSearchResponse(): SearchResponse? {
        val id: Int = path("id").asInt(0)
        val rawTitle: String = htmlText(path("title").path("rendered").asText(""))
        val link: String = path("link").asText("")
        if (id <= 0 || rawTitle.isBlank() || !link.startsWith("http")) return null
        val poster: String? = path("featured_image_src").asText("")
            .takeIf { it.startsWith("http") }
        val year: Int? = YEAR_REGEX.find(rawTitle)?.value?.toIntOrNull()
        val url = "$link#tt-$id"
        return when (typeOf(intList("categories"), rawTitle)) {
            TvType.Movie -> newMovieSearchResponse(
                cleanTitle(rawTitle), url, TvType.Movie
            ) {
                this.posterUrl = poster
                this.year = year
            }
            TvType.Anime -> newTvSeriesSearchResponse(
                seriesTitle(rawTitle), url, TvType.Anime
            ) {
                this.posterUrl = poster
                this.year = year
            }
            else -> newTvSeriesSearchResponse(
                seriesTitle(rawTitle), url, TvType.TvSeries
            ) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    private fun JsonNode.toEpisode(): Episode? {
        val id: Int = path("id").asInt(0)
        if (id <= 0) return null
        val rawTitle: String = htmlText(path("title").path("rendered").asText(""))
        val link: String = path("link").asText("")
        val poster: String? = path("featured_image_src").asText("")
            .takeIf { it.startsWith("http") }
        val episodeNumber: Int = episodeOf(rawTitle, link) ?: return null
        return newEpisode(id.toString()) {
            this.name = "الحلقة $episodeNumber"
            this.season = seasonOf(rawTitle, link)
            this.episode = episodeNumber
            this.posterUrl = poster
        }
    }

    private fun isEpisode(post: JsonNode): Boolean {
        val categories: List<Int> = post.intList("categories")
        if (categories.any { it in EPISODE_CATEGORIES }) return true
        val title: String = htmlText(post.path("title").path("rendered").asText(""))
        return title.contains("الحلقة")
    }

    private fun typeOf(categories: List<Int>, rawTitle: String): TvType = when {
        categories.any { it in ANIME_CATEGORIES } -> TvType.Anime
        categories.any { it in EPISODE_CATEGORIES } -> TvType.TvSeries
        rawTitle.startsWith("مسلسل") || rawTitle.startsWith("برنامج") ||
            rawTitle.contains("الحلقة") -> TvType.TvSeries
        else -> TvType.Movie
    }

    private fun seasonOf(rawTitle: String, link: String): Int {
        Regex("""-s(\d+)-e\d+""").find(link)?.groupValues?.get(1)?.toIntOrNull()
            ?.let { return it }
        val match = Regex("""الموسم\s+(\S+)""").find(rawTitle) ?: return 1
        val word: String = match.groupValues[1]
        return word.toIntOrNull() ?: ARABIC_ORDINALS[word] ?: 1
    }

    private fun episodeOf(rawTitle: String, link: String): Int? {
        Regex("""-s\d+-e(\d+)""").find(link)?.groupValues?.get(1)?.toIntOrNull()
            ?.let { return it }
        return Regex("""الحلقة\s+(\d+)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
    }

    /** "فيلم Proxies 2026 مترجم اون لاين" -> "Proxies 2026" */
    private fun cleanTitle(raw: String): String = raw
        .replace(Regex("""^(فيلم|مسلسل|برنامج|انمي|أنمي)\s+"""), "")
        .replace(Regex("""\s+(مترجم|مترجمة|مدبلج|مدبلجة)(\s+اون\s+لاين)?\s*$"""), "")
        .replace(Regex("""\s+اون\s+لاين\s*$"""), "")
        .trim()
        .ifEmpty { raw.trim() }

    /** Episode title -> series title (drop season/episode tail). */
    private fun seriesTitle(raw: String): String {
        var title: String = cleanTitle(raw)
        title = title.replace(Regex("""\s+الموسم\s+\S+.*$"""), "")
        title = title.replace(Regex("""\s+الحلقة\s+\d+.*$"""), "")
        title = title.replace(Regex("""\s+(مترجم|مترجمة|كامل|كاملة)\s*$"""), "")
        return title.trim().ifEmpty { cleanTitle(raw) }
    }

    // -------------------------------------------------------------- helpers

    private fun htmlText(html: String): String {
        if (html.isBlank()) return ""
        val document: Document = Jsoup.parse(html)
        val text: String = document.text()
        return text.replace(Regex("""\s+"""), " ").trim()
    }

    private fun qualityFromText(text: String): Int =
        Regex("""(\d{3,4})\s*p\b""", RegexOption.IGNORE_CASE).find(text)
            ?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun hostLabel(url: String): String =
        url.substringAfter("://").substringBefore("/").substringBefore(":")
            .removePrefix("www.").substringBefore(".")
            .ifBlank { name }

    private fun isJunkHost(url: String): Boolean {
        val lower = url.lowercase()
        return listOf(
            "imdb.com", "youtube.com", "youtu.be", "facebook.com",
            "twitter.com", "t.me", "google.com", "doubleclick",
            "wp-content/uploads",
        ).any { lower.contains(it) }
    }

    /** Percent-encode non-ASCII so Arabic slugs are legal in headers. */
    private fun enc(url: String): String {
        val sb = StringBuilder()
        for (ch in url) {
            val code = ch.code
            if (code > 127 || ch == ' ' || ch == '"' || ch == '<' || ch == '>' ||
                ch == '\\' || ch == '^' || ch == '`' || ch == '{' || ch == '|' || ch == '}'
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

    companion object {
        private const val POST_FIELDS =
            "id,date,slug,link,title,content,categories,tags,featured_image_src,class_list"
        private val YEAR_REGEX = Regex("""\b(19\d{2}|20\d{2})\b""")
        private val STREAM_REGEX =
            Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""")
        private val SUBTITLE_REGEX =
            Regex("""https?://[^\s"'<>\\]+?\.(?:vtt|srt)(?:\?[^\s"'<>\\]*)?""")
        private val EPISODE_CATEGORIES = setOf(221258, 221316, 225978, 283152, 238759, 1558902)
        // 221271 = anime episodes; 8 = anime movies (treated as Movie).
        private val ANIME_CATEGORIES = setOf(221271)
        private val CATEGORY_NAMES = mapOf(
            3 to "افلام اجنبي", 5 to "افلام هندي", 6 to "افلام اسيوي",
            7 to "افلام تركي", 8 to "افلام انمي", 1521566 to "افلام مدبلجة",
            221258 to "حلقات أجنبي", 221316 to "حلقات تركي",
            225978 to "حلقات أسيوي", 283152 to "حلقات هندي",
            221271 to "حلقات الأنميات", 238759 to "برامج تلفزيونية",
            1558902 to "مسلسلات قصيرة",
        )
        private val ARABIC_ORDINALS = mapOf(
            "الاول" to 1, "الأول" to 1, "الثاني" to 2, "الثالث" to 3,
            "الرابع" to 4, "الخامس" to 5, "السادس" to 6, "السابع" to 7,
            "الثامن" to 8, "التاسع" to 9, "العاشر" to 10,
        )
    }
}

/**
 * Dean Edwards packed-JS unpacking by index parsing (find the
 * .split('|') marker, then the last ',<radix>,<count>,' marker before it,
 * payload between "}('" and that marker) — a single regex over the whole
 * block stops early on escaped quotes.
 */
object PackedJs {
    private fun baseToken(index: Int, radix: Int): String {
        val digits = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        if (index < radix) return digits[index].toString()
        return baseToken(index / radix, radix) + digits[index % radix]
    }

    private fun unescapeJs(s: String): String = s
        .replace("\\'", "'").replace("\\\"", "\"")
        .replace("\\/", "/").replace("\\\\", "\\")

    fun unpackAll(html: String): List<String> {
        val results = mutableListOf<String>()
        var searchFrom = 0
        while (true) {
            val splitIdx = html.indexOf(".split('|')", searchFrom)
            if (splitIdx < 0) break
            searchFrom = splitIdx + 1
            runCatching {
                // Words list is the quoted string right before .split('|')
                val wordsEnd = html.lastIndexOf('\'', splitIdx - 1)
                if (wordsEnd < 0) return@runCatching
                val beforeWords = html.lastIndexOf(",'", wordsEnd - 1)
                if (beforeWords < 0) return@runCatching
                val wordsRaw = html.substring(beforeWords + 2, wordsEnd)
                // ',<radix>,<count>' sits right before the words quote.
                val marker = Regex(""",(\d+),(\d+)$""")
                    .find(html.substring(maxOf(0, beforeWords - 16), beforeWords))
                    ?: return@runCatching
                val radix = marker.groupValues[1].toInt()
                val count = marker.groupValues[2].toInt()
                // Payload starts after the last "}('" before the marker.
                val payloadStart = html.lastIndexOf("}('", beforeWords)
                if (payloadStart < 0) return@runCatching
                val payloadEnd = html.lastIndexOf("',", beforeWords)
                if (payloadEnd <= payloadStart) return@runCatching
                val payload = unescapeJs(html.substring(payloadStart + 3, payloadEnd))
                val words = unescapeJs(wordsRaw).split('|')
                val map = HashMap<String, String>()
                for (i in 0 until count) {
                    val key = baseToken(i, radix)
                    val word = words.getOrNull(i)
                    map[key] = if (!word.isNullOrEmpty()) word else key
                }
                val unpacked = Regex("""\b\w+\b""").replace(payload) { match ->
                    map[match.value] ?: match.value
                }
                results += unpacked
            }
        }
        return results
    }
}

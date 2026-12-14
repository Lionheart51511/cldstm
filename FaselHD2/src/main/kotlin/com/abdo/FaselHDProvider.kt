package com.abdo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder

class FaselHDProvider : MainAPI() {
    override var name = "faselhd2_abdo"
    override var mainUrl = "https://faselhd.online"
    override var lang = "ar"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    // Categories are based on the site's visible navigation and home-page sections.
    override val mainPage = mainPageOf(
        "$mainUrl/movies" to "أحدث الأفلام",
        "$mainUrl/series" to "أحدث المسلسلات",
        "$mainUrl/recent" to "المضاف حديثًا",
        "$mainUrl/trends" to "الأكثر مشاهدة"
    )

    private fun abs(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return when {
            url.startsWith("//") -> "https:$url"
            url.startsWith("/") -> mainUrl + url
            url.startsWith("http://") || url.startsWith("https://") -> url
            else -> null
        }
    }

    private fun Element.toCard(): SearchResponse? {
        val a: Element = selectFirst("a[href]") ?: return null
        val href = abs(a.attr("href")) ?: return null
        if (!href.startsWith(mainUrl)) return null
        val img: Element? = selectFirst("img")
        val title = (img?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: a.attr("title").takeIf { it.isNotBlank() }
            ?: a.text()).trim()
        if (title.isBlank()) return null
        val poster = abs(img?.let { it.attr("data-src").ifBlank { it.attr("src") } })
        val isSeries = title.contains("مسلسل") || href.contains("مسلسل") || href.contains("/series")
        val isAnime = title.contains("انمي") || title.contains("أنمي")
        return if (isSeries) newTvSeriesSearchResponse(title, href) {
            this.posterUrl = poster
        } else newMovieSearchResponse(title, href, if (isAnime) TvType.Anime else TvType.Movie) {
            this.posterUrl = poster
        }
    }

    private fun cards(html: String): List<SearchResponse> {
        val doc = Jsoup.parse(html, mainUrl)
        val seen = HashSet<String>()
        return doc.select("a[href]").mapNotNull { a ->
            val href = abs(a.attr("href")) ?: return@mapNotNull null
            if (!href.startsWith(mainUrl) || href == mainUrl || !seen.add(href)) return@mapNotNull null
            val img = a.selectFirst("img")
            val title = (img?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: a.attr("title").takeIf { it.isNotBlank() }
                ?: a.text()).trim()
            if (title.isBlank() || img == null) return@mapNotNull null
            a.toCard()
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) request.data else request.data.trimEnd('/') + "/page/$page"
        val response = app.get(url, headers = mapOf("User-Agent" to USER_AGENT))
        return newHomePageResponse(request.name, cards(response.text), hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val doc = app.get(mainUrl).document
        val form = doc.select("form").firstOrNull { it.select("input").any { input ->
            val n = input.attr("name").lowercase()
            n.contains("search") || n == "s" || input.attr("placeholder").contains("ابحث")
        } } ?: throw ErrorLoadingException("Search form not found; site search needs inspection")
        val action = abs(form.attr("action")) ?: mainUrl
        val field = form.select("input[name]").firstOrNull { input ->
            val n = input.attr("name").lowercase()
            n.contains("search") || n == "s" || input.attr("placeholder").contains("ابحث")
        } ?: throw ErrorLoadingException("Search field not found")
        val key = field.attr("name")
        val encoded = URLEncoder.encode(query, "UTF-8")
        val target = if (form.attr("method").equals("post", true)) {
            app.post(action, data = mapOf(key to query), headers = mapOf("User-Agent" to USER_AGENT)).text
        } else {
            app.get(action, params = mapOf(key to encoded), headers = mapOf("User-Agent" to USER_AGENT)).text
        }
        return cards(target)
    }

    override suspend fun load(url: String): LoadResponse {
        val response = app.get(url, headers = mapOf("User-Agent" to USER_AGENT))
        val doc = response.document
        val title = doc.selectFirst("h1")?.text()?.trim()
            ?: throw ErrorLoadingException("Title not found")
        val ogImage: Element? = doc.selectFirst("meta[property=og:image]")
        val firstImg: Element? = doc.selectFirst("img")
        val poster = abs(ogImage?.attr("content") ?: firstImg?.attr("src"))
        val plot = doc.selectFirst("[class*=description], [class*=story], [class*=plot]")?.text()?.trim()
        val year = Regex("""\b(19|20)\d{2}\b""").find(doc.text())?.value?.toIntOrNull()
        val rating = Regex("""IMDb\s*Rating\s*★?\s*([0-9.]+)""", RegexOption.IGNORE_CASE)
            .find(doc.text())?.groupValues?.getOrNull(1)?.toDoubleOrNull()

        val episodeLinks = doc.select("a[href]").mapNotNull { a ->
            val href = abs(a.attr("href")) ?: return@mapNotNull null
            val text = a.text().trim()
            val match = Regex("""الحلقة\s*(\d+)""").find(text) ?: return@mapNotNull null
            Triple(href, text, match.groupValues[1].toIntOrNull() ?: return@mapNotNull null)
        }.distinctBy { it.first }

        val isEpisode = url.contains("الحلقة") || url.contains("الحلقه")
        val isSeries = episodeLinks.isNotEmpty() || title.contains("مسلسل")
        if (isEpisode) {
            val epNum = Regex("""الحلقة[- ]?(\d+)""").find(title)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            return newEpisode(url) {
                name = title
                episode = epNum
                this.posterUrl = poster
            }.let { episode ->
                newMovieLoadResponse(title, url, TvType.Movie, url) {
                    this.posterUrl = poster
                    this.plot = plot
                    this.year = year
                }
            }
        }

        if (isSeries) {
            val eps = episodeLinks.map { (href, epTitle, number) ->
                newEpisode(href) {
                    name = epTitle
                    episode = number
                    this.posterUrl = poster
                }
            }
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, eps) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.score = rating?.let { Score.from10(it) }
            }
        }

        return newMovieLoadResponse(title, url, TvType.Movie, url) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.score = rating?.let { Score.from10(it) }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // Deliberately do not send embed-page URLs to the player.
        // The live page currently exposes server buttons via JavaScript; a direct media URL
        // has not yet been verified, so return false rather than inventing a playable link.
        val doc = app.get(data, headers = mapOf("User-Agent" to USER_AGENT)).document
        val candidates = linkedSetOf<String>()
        doc.select("video source[src], video[src], source[src]").forEach {
            val candidate = abs(it.attr("src"))
            if (candidate != null && (candidate.contains(".m3u8") || candidate.contains(".mp4"))) candidates.add(candidate)
        }
        doc.select("script").forEach { script ->
            Regex("""https?[^"'\\s<>]+\.(?:m3u8|mp4)(?:\?[^"'\\s<>]*)?""", RegexOption.IGNORE_CASE)
                .findAll(script.data()).forEach { candidates.add(it.value.replace("&amp;", "&")) }
        }
        val ordered = candidates.toList()
        val preferred = ordered.filter { it.contains("360") || it.contains("480") || it.contains("720") }
        val chosen = preferred.ifEmpty { ordered }
        val sorted = chosen.sortedBy { url ->
            when {
                url.contains("360") -> 0
                url.contains("480") -> 1
                url.contains("720") -> 2
                else -> 3
            }
        }
        sorted.forEachIndexed { index, stream ->
            val quality = when {
                stream.contains("360") -> Qualities.P360.value
                stream.contains("480") -> Qualities.P480.value
                stream.contains("720") -> Qualities.P720.value
                else -> Qualities.Unknown.value
            }
            callback(
                newExtractorLink(
                    source = name,
                    name = "faselhd2_abdo",
                    url = stream,
                    type = if (stream.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.quality = quality
                    this.referer = mainUrl
                }
            )
        }
        return sorted.isNotEmpty()
    }
}

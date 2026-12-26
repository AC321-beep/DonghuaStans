package com.donghuaworld

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap


class DonghuaWorldProvider : MainAPI() {
    override var mainUrl = "https://donghuaworld.com"
    override var name = "DonghuaWorld"
    override val hasMainPage = true
    override var lang = "zh"
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.Movie, TvType.Anime, TvType.TvSeries)

    private companion object {
        const val FETCH_TIMEOUT_MS = 15_000L
        val mainPageSemaphore = Semaphore(4)

        val scopedClient by lazy {
            app.baseClient.newBuilder()
                .cookieJar(DonghuaWorldCF.HostCookieJar())
                .addInterceptor(DonghuaWorldCF.UaInterceptor())
                .build()
        }
        val scopedApp by lazy { Requests(scopedClient) }

        val RE_BASE64_WS = Regex("\\s+")
        val RE_IFRAME_SRC = Regex("""src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val RE_DIRECT_MEDIA = Regex("""(https?://[^\s"'<>]+\.(?:m3u8|mp4)[^\s"'<>]*)""", RegexOption.IGNORE_CASE)
        val RE_EP_EXPLICIT = Regex("""\b(?:Episode|Ep\.?|E)\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        val RE_EP_HREF = Regex("""\b(?:episode|ep)-(\d+(?:-\d+)?)""", RegexOption.IGNORE_CASE)
        val RE_NUM = Regex("""(\d+(?:\.\d+)?)""")
    }

    override val mainPage = mainPageOf(
        "" to "Recently Updated",
        "anime/?status=ongoing&order=latest" to "Ongoing",
        "anime/?status=completed&order=update" to "Completed",
        "anime/?type=movie&order=update" to "Movies",
        "anime/?type=ona&order=update" to "Donghua (ONA)",
        "anime/?type=comic&order=update" to "Comic",
        "anime/?order=popular" to "Popular"
    )

    private suspend fun executeGet(url: String): NiceResponse? = try {
        val resp = withTimeoutOrNull(FETCH_TIMEOUT_MS) { scopedApp.get(url) }
        if (resp == null) {
            DonghuaWorldLog.e("HTTP", "TIMEOUT after ${FETCH_TIMEOUT_MS}ms: $url")
        } else {
            DonghuaWorldLog.d("HTTP", "GET $url -> code=${resp.code} len=${resp.text.length} cf=${resp.headers["cf-mitigated"]}")
        }
        resp
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        DonghuaWorldLog.e("HTTP", "GET FAILED: $url (${e::class.simpleName}: ${e.message})", e)
        null
    }

    private suspend fun fetchDocument(url: String): Document? {
        val host = DonghuaWorldCF.hostOf(url)
        if (!DonghuaWorldCF.isTargetHost(host)) return null

        DonghuaWorldCF.getCachedHtml(url)?.let { return Jsoup.parse(it, url) }
        withTimeoutOrNull(90_000L) { DonghuaWorldCF.awaitOngoing(host) }
        DonghuaWorldCF.getCachedHtml(url)?.let { return Jsoup.parse(it, url) }

        var response = executeGet(url)
        var code = response?.code ?: 0
        var text = response?.text.orEmpty()

        if (response != null && code in 200..299 && DonghuaWorldCF.isRealSiteHtml(text)) {
            DonghuaWorldLog.d("FETCH", "OK real HTML: $url (len=${text.length})")
            return response.document
        }

        val cfMitigated = response?.headers?.get("cf-mitigated")
            ?.contains("challenge", ignoreCase = true) == true
        val needsVerification = cfMitigated ||
            DonghuaWorldCF.isChallengeHtml(text) ||
            (code in listOf(403, 503) && !DonghuaWorldCF.isRealSiteHtml(text))

        if (!needsVerification) {
            DonghuaWorldLog.d("FETCH", "No CF challenge, returning doc=${response != null && code in 200..299 && text.isNotBlank()} for $url (code=$code, len=${text.length})")
            return if (response != null && code in 200..299 && text.isNotBlank()) response.document else null
        }

        DonghuaWorldLog.d("FETCH", "CF challenge detected for $url (code=$code, cfMitigated=$cfMitigated, len=${text.length})")
        val verified = DonghuaWorldCF.resolveInteractively(url)
        DonghuaWorldLog.d("FETCH", "resolveInteractively($url) -> $verified")
        if (!verified) return null

        DonghuaWorldCF.getCachedHtml(url)?.let { return Jsoup.parse(it, url) }

        response = executeGet(url)
        code = response?.code ?: 0
        text = response?.text.orEmpty()
        return if (response != null && code in 200..299 && text.isNotBlank() && !DonghuaWorldCF.isChallengeHtml(text)) {
            response.document
        } else null
    }

        private fun Document.selectGridCards(): List<Element> {
        val cards = select("article.bs").filter { element ->
            element.parents().none { parent ->
                parent.id() == "sidebar" ||
                    parent.hasClass("popularslider") ||
                    parent.hasClass("widget") ||
                    parent.hasClass("ts-wpop-series-gen") ||
                    parent.hasClass("series-gen") ||
                    parent.tagName() == "aside"
            }
        }
        DonghuaWorldLog.d("GRID", "title='${title()}' article.bs=${select("article.bs").size} filtered=${cards.size}")
        if (cards.isEmpty()) {
            val classes = select("[class]").map { it.className() }.distinct().take(12).joinToString(",")
            DonghuaWorldLog.dump("GRID", "EMPTY cards! sampleClasses=[$classes]")
        }
        return cards
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val basePath = request.data.substringBefore("?")
        val query = if (request.data.contains("?")) "?" + request.data.substringAfter("?") else ""
        val cleanBasePath = basePath.trimEnd('/')

        val url = if (page == 1) {
            if (request.data.isBlank()) mainUrl else "$mainUrl/$cleanBasePath/$query"
        } else {
            if (request.data.isBlank()) {
                "$mainUrl/page/$page/"
            } else if (cleanBasePath.isEmpty()) {
                "$mainUrl/page/$page/$query"
            } else {
                "$mainUrl/$cleanBasePath/page/$page/$query"
            }
        }

        val home = mainPageSemaphore.withPermit {
            fetchDocument(url)
                ?.selectGridCards()
                ?.mapNotNull { it.toSearchResult() }
                ?.distinctBy { getCanonicalSlug(it.url) }
                ?: emptyList()
        }

        return newHomePageResponse(request.name, home, hasNext = home.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val page1Doc = fetchDocument("$mainUrl/page/1/?s=$encoded") ?: return emptyList()
        val page1Results = page1Doc.selectGridCards().mapNotNull { it.toSearchResult() }
        val hasNextPage = page1Doc.selectFirst(".pagination .next, a.next.page-numbers, .hpage a.r") != null

        val page2Results = if (hasNextPage && page1Results.size >= 10) {
            fetchDocument("$mainUrl/page/2/?s=$encoded")
                ?.selectGridCards()
                ?.mapNotNull { it.toSearchResult() }
                ?: emptyList()
        } else emptyList()

        return (page1Results + page2Results).distinctBy { it.url.trimEnd('/') }
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val linkElement = this.selectFirst("a[href*=/anime/], a[href*=/donghua/], a[href*=/movie/], a[href*=/comic/]")
            ?: this.selectFirst("a") ?: return null
        val title = linkElement.attr("title")
            .ifEmpty { this.selectFirst(".eggtitle")?.text() ?: "" }
            .ifEmpty { this.selectFirst(".tt")?.text() ?: "" }
            .ifEmpty { linkElement.text() }
            .trim()
            .takeIf { it.isNotBlank() } ?: return null
        val href = fixUrlNull(linkElement.attr("href")) ?: return null
        val posterUrl = fixUrlNull(
            this.selectFirst("img")?.let { img ->
                img.attr("data-src")
                    .ifEmpty { img.attr("data-lazy-src") }
                    .ifEmpty { img.attr("src") }
            }
        )
        return newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = posterUrl }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = fetchDocument(url) ?: throw ErrorLoadingException("Failed to load $url")
        val title = document.selectFirst("h1.entry-title, h1.title")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: throw ErrorLoadingException("Failed to parse title from $url")
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst(".thumbook .thumb img, .thumb img, img.wp-post-image")?.let { img ->
                fixUrlNull(
                    img.attr("data-src")
                        .ifEmpty { img.attr("data-lazy-src") }
                        .ifEmpty { img.attr("src") }
                )
            }
            ?: ""
        val description = document.selectFirst("div.entry-content, div.description, div.summary")?.text()?.trim()

        val typeText = document.selectFirst(".spe")?.text()
        val hasEpisodeList = document.selectFirst(".eplister, .episodelist, .episodes-list, .eplist") != null ||
            document.selectFirst("a[href*=/episode-]") != null
        val isMovie = typeText?.contains("Movie", ignoreCase = true) == true || !hasEpisodeList

        if (isMovie) {
            val href = document.selectFirst(".eplister li > a, .episodelist li > a, a[href*=/watch], a[href*=/episode-]")
                ?.attr("href")?.let { fixUrlNull(it) } ?: url
            return newMovieLoadResponse(title, url, TvType.Movie, href) {
                this.posterUrl = poster
                this.plot = description
            }
        } else {
            var epListElements: List<Element> = document.select(".episodelist li, .eplister li, .episodes-list li, .eplist li")
            if (epListElements.isEmpty()) {
                val epPage = document.selectFirst(
                    ".nvsc a[href*='/anime/'], .allc a[href*='/anime/'], .breadcrumb a[href*='/anime/'], " +
                        ".ts-breadcrumb a[href*='/anime/'], .nvsc a[href*='/donghua/'], .allc a[href*='/donghua/']"
                )?.attr("href")?.let { fixUrlNull(it) }.orEmpty()
                if (epPage.isNotBlank() && epPage.trimEnd('/') != url.trimEnd('/')) {
                    epListElements = fetchDocument(epPage)
                        ?.select(".episodelist li, .eplister li, .episodes-list li, .eplist li")
                        ?: emptyList()
                }
            }

            val episodes = epListElements.mapNotNull { info ->
                val href = info.selectFirst("a")?.attr("href")?.let { fixUrlNull(it) } ?: return@mapNotNull null
                val episodeText = info.selectFirst(".epl-title, .ep-title, a span")?.text()?.trim()
                    ?: info.selectFirst("a")?.text()?.trim().orEmpty()
                val epNumText = info.selectFirst(".epl-num")?.text()?.trim().orEmpty()
                val epNum = RE_NUM.find(epNumText)?.groupValues?.get(1)?.toDoubleOrNull()
                    ?: RE_EP_EXPLICIT.find(episodeText)?.groupValues?.get(1)?.toDoubleOrNull()
                    ?: RE_EP_HREF.find(href)?.groupValues?.get(1)?.replace('-', '.')?.toDoubleOrNull()
                    ?: RE_NUM.findAll(episodeText).lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull()

                newEpisode(href) {
                    this.name = episodeText.takeIf { it.isNotBlank() } ?: epNum?.let { "Episode $it" } ?: "Episode"
                    this.posterUrl = poster
                    this.episode = epNum?.toInt()
                }
            }.distinctBy { it.data }.reversed().ifEmpty {
                val looksPlayable = url.contains("/episode-", ignoreCase = true) ||
                    document.selectFirst("div.server-item a, #embed_holder iframe, iframe[src]") != null
                if (looksPlayable) {
                    listOf(
                        newEpisode(url) {
                            this.name = title
                            this.posterUrl = poster
                        }
                    )
                } else emptyList()
            }

            return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
                this.posterUrl = poster
                this.plot = description
            }
        }
    }

    private fun decodeEmbedAttr(input: String): String {
        val trimmed = input.trim()
        if (trimmed.startsWith("http", ignoreCase = true) ||
            trimmed.startsWith("//") ||
            trimmed.startsWith("<")
        ) return trimmed
        return try {
            val normalized = trimmed.replace(RE_BASE64_WS, "").replace('-', '+').replace('_', '/')
            val padded = when (normalized.length % 4) {
                2 -> "$normalized=="
                3 -> "$normalized="
                else -> normalized
            }
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).trim()
        } catch (_: Exception) {
            trimmed
        }
    }

    private fun Element.extractIframeSrc(): String? {
        return listOf(attr("data-lazy-src"), attr("data-src"), attr("src"))
            .firstOrNull { src ->
                src.isNotBlank() &&
                    !src.equals("about:blank", ignoreCase = true) &&
                    !src.startsWith("data:", ignoreCase = true) &&
                    !src.startsWith("javascript:", ignoreCase = true)
            }?.trim()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = fetchDocument(data) ?: return false

        val seenEmbedUrls = ConcurrentHashMap.newKeySet<String>()
        val emittedStreamUrls = ConcurrentHashMap.newKeySet<String>()
        val emittedSubUrls = ConcurrentHashMap.newKeySet<String>()

        val trackingCallback: (ExtractorLink) -> Unit = { link ->
            if (emittedStreamUrls.add(link.url)) callback(link)
        }
        val trackingSubCallback: (SubtitleFile) -> Unit = { sub ->
            if (emittedSubUrls.add(sub.url)) subtitleCallback(sub)
        }

        val embedUrls = mutableListOf<String>()
        val serverItems = document.select("div.server-item a")
        serverItems.forEach { item ->
            val rawHash = item.attr("data-hash").trim()
            if (rawHash.isBlank()) return@forEach
            val decoded = decodeEmbedAttr(rawHash)
            val iframeSrc = when {
                decoded.startsWith("http", ignoreCase = true) || decoded.startsWith("//") -> decoded
                else -> RE_IFRAME_SRC.find(decoded)?.groupValues?.get(1)
            }
            if (!iframeSrc.isNullOrBlank()) {
                val finalUrl = fixUrl(iframeSrc)
                if (seenEmbedUrls.add(finalUrl)) embedUrls.add(finalUrl)
            }
        }

        if (serverItems.isEmpty()) {
            document.select("iframe").forEach { iframe ->
                val raw = iframe.extractIframeSrc() ?: return@forEach
                val src = fixUrl(raw)
                if (!src.contains("youtube", true) && !src.contains("disqus", true) && seenEmbedUrls.add(src)) {
                    embedUrls.add(src)
                }
            }
        }

        coroutineScope {
            embedUrls.map { finalUrl ->
                async {
                    try {
                        when {
                            finalUrl.contains("rumble.com", ignoreCase = true) ->
                                Rumble().getUrl(finalUrl, mainUrl, trackingSubCallback, trackingCallback)
                            finalUrl.contains("player.donghuaplanet.com", ignoreCase = true) ->
                                Donghuaplanet().getUrl(finalUrl, mainUrl, trackingSubCallback, trackingCallback)
                            finalUrl.contains("player.donghuaworld.in", ignoreCase = true) ->
                                PlayerDonghuaworld().getUrl(finalUrl, mainUrl, trackingSubCallback, trackingCallback)
                            finalUrl.contains("playi.donghuaworld.com", ignoreCase = true) ->
                                PlayiDonghuaworld().getUrl(finalUrl, mainUrl, trackingSubCallback, trackingCallback)
                            finalUrl.contains("dailymotion.com", ignoreCase = true) ||
                                finalUrl.contains("dai.ly", ignoreCase = true) ->
                                DailymotionCustom().getUrl(finalUrl, data, trackingSubCallback, trackingCallback)
                            else ->
                                loadExtractor(finalUrl, referer = mainUrl, trackingSubCallback, trackingCallback)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Ignore failing mirror so remaining servers still resolve
                    }
                }
            }.awaitAll()
        }

        if (emittedStreamUrls.isEmpty()) {
            val pageHtml = document.toString()
            val directMatches = RE_DIRECT_MEDIA.findAll(pageHtml).map { it.groupValues[1] }.distinct()
            for (directUrl in directMatches) {
                try {
                    if (directUrl.contains(".m3u8", ignoreCase = true)) {
                        withTimeoutOrNull(6_000L) {
                            M3u8Helper.generateM3u8(name, directUrl, data)
                        }?.forEach(trackingCallback)
                    } else {
                        trackingCallback(
                            newExtractorLink(name = name, source = name, url = directUrl, type = INFER_TYPE) {
                                this.referer = data
                            }
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Try next fallback URL
                }
            }
        }

        return emittedStreamUrls.isNotEmpty()
    }

    private fun getCanonicalSlug(url: String): String {
        return try {
            val path = url.substringAfter("://").substringAfter("/").substringBefore("?").substringBefore("#")
            val segments = path.split("/").filter { it.isNotBlank() }
            segments.lastOrNull() ?: url
        } catch (_: Exception) {
            url
        }
    }
}

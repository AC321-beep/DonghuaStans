package com.anime4i

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class Anime4iProvider : MainAPI() {
    override var mainUrl = "https://anime4i.com"
    override var name = "Anime4i"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.Movie, TvType.AsianDrama)

    private companion object {
        const val PAGE_FETCH_TIMEOUT_MS = 15_000L
    }

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl
    )

    private val cardSelector = "article.bs"

    override val mainPage = mainPageOf(
        "anime/?status=&type=&order=update" to "Latest Releases",
        "anime/?status=&type=&order=popular" to "Popular Today"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page == 1) {
            "$mainUrl/${request.data}"
        } else {
            if (request.data.contains("?")) {
                val parts = request.data.split("?", limit = 2)
                "$mainUrl/${parts[0]}?page=$page&${parts[1]}"
            } else {
                val path = if (request.data.isNotBlank()) "${request.data.trimEnd('/')}/" else ""
                "$mainUrl/${path}page/$page/"
            }
        }

        val document = try {
            withTimeoutOrNull(PAGE_FETCH_TIMEOUT_MS) {
                app.get(url, headers = defaultHeaders).document
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        } ?: return newHomePageResponse(request.name, emptyList())

        val items = document.select(cardSelector)
            .mapNotNull { it.toSearchResult() }
            .distinctBy { 
                if (it.url.contains("-episode-")) {
                    it.url.substringBefore("-episode-")
                } else {
                    it.url
                }
            }

        return newHomePageResponse(request.name, items)
    }

    private fun Element.toSearchResult(): AnimeSearchResponse? {
        val a = this.selectFirst("a") ?: return null
        val rawTitle = a.attr("title").ifEmpty { 
            this.selectFirst(".tt h2, .tt")?.text()?.trim() ?: "" 
        }.ifBlank { return null }

        val title = rawTitle.replace(Regex("(?i)\\s+Episode\\s+\\d.*"), "").trim()

        val href = fixUrlNull(a.attr("href")) ?: return null
        val posterUrl = fixUrlNull(
            this.selectFirst("img")?.let { img ->
                img.attr("data-src").ifEmpty { 
                    img.attr("src").ifEmpty { 
                        img.attr("data-lazy-src") 
                    } 
                }
            }
        )

        val epString = this.selectFirst(".epx")?.text()?.replace(Regex("[^0-9]"), "")
        val epNum = epString?.toIntOrNull()

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = posterUrl
            addSub(epNum)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val results = coroutineScope {
            (1..2).map { page ->
                async {
                    try {
                        val url = if (page == 1) "$mainUrl/?s=$encoded" else "$mainUrl/page/$page/?s=$encoded"
                        val document = app.get(url, headers = defaultHeaders).document
                        document.select(cardSelector).mapNotNull { it.toSearchResult() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        emptyList()
                    }
                }
            }.awaitAll().flatten()
        }
        
        return results.distinctBy { 
            if (it.url.contains("-episode-")) {
                it.url.substringBefore("-episode-")
            } else {
                it.url
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        var document = app.get(url, headers = defaultHeaders).document

        if (url.contains("-episode-")) {
            val slug = url.substringAfter("$mainUrl/").substringBefore("-episode-").trimEnd('/')
            val seriesUrl = "$mainUrl/anime/$slug"
            
            if (seriesUrl != url) {
                try {
                    document = app.get(seriesUrl, headers = defaultHeaders).document
                } catch (e: Exception) {
                    val seriesHref = document.selectFirst(".ts-breadcrumb a[href*='/anime/']")?.attr("href")
                        ?: document.selectFirst(".infox a[href*='/anime/']")?.attr("href")
                    
                    if (!seriesHref.isNullOrBlank() && seriesHref != url) {
                        document = app.get(seriesHref, headers = defaultHeaders).document
                    }
                }
            }
        }

        val title = document.selectFirst("h1.entry-title, .infox h1")?.text()?.trim() ?: ""
        val poster = fixUrlNull(
            document.selectFirst("meta[property=og:image]")?.attr("content")
                ?: document.selectFirst(".thumb img, .infox .thumb img")?.attr("src")
        )
        val description = document.selectFirst(".entry-content, .infox .desc, .mindes")?.text()?.trim()
        
        var epElements = document.select(".episodelist li, .eplister li, .episode-numbers a.episode-number")
        if (epElements.isEmpty()) {
            val epPage = document.selectFirst(".episodelist li > a, .eplister li > a")?.attr("href") ?: ""
            if (epPage.isNotBlank() && epPage != url) {
                try {
                    val doc = app.get(epPage, headers = defaultHeaders).document
                    epElements = doc.select(".episodelist li, .eplister li, .episode-numbers a.episode-number")
                } catch (_: Exception) {}
            }
        }

        val episodes = epElements.mapNotNull { info ->
            val isNewLayout = info.tagName() == "a"
            val aTag = if (isNewLayout) info else info.selectFirst("a")
            val href = aTag?.attr("href") ?: return@mapNotNull null
            
            val episodeText = if (isNewLayout) {
                aTag.attr("title").ifBlank { "Episode ${aTag.text()}" }
            } else {
                info.selectFirst(".epl-num")?.text()
                    ?: info.selectFirst(".epl-title")?.text()
                    ?: info.selectFirst("a span")?.text()
                    ?: "Episode"
            }
            
            val dateText = if (!isNewLayout) info.selectFirst(".epl-date, .date, .time")?.text()?.trim() else null

            val epNum = if (isNewLayout && info.hasAttr("data-num")) {
                info.attr("data-num").toFloatOrNull()?.toInt()
            } else {
                Regex("""\d+(?:\.\d+)?""").findAll(episodeText).lastOrNull()?.value?.toFloatOrNull()?.toInt()
            }

            val cleanName = if (epNum != null) "Episode $epNum" else episodeText.trim()

            newEpisode(href) {
                this.name = cleanName
                this.episode = epNum
                this.posterUrl = poster
                if (!dateText.isNullOrBlank()) {
                    this.description = dateText
                }
            }
        }.distinctBy { it.data }
         .reversed()
         .sortedBy { it.episode ?: Int.MAX_VALUE }

        val finalEpisodes = episodes.ifEmpty {
            listOf(
                newEpisode(url) {
                    this.name = title
                    this.posterUrl = poster
                }
            )
        }

        return newAnimeLoadResponse(title, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = description
            addEpisodes(DubStatus.Subbed, finalEpisodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = try {
            withTimeoutOrNull(PAGE_FETCH_TIMEOUT_MS) {
                app.get(data, headers = defaultHeaders).document
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        } ?: return false

        val extractedIframeUrls = ConcurrentHashMap.newKeySet<String>()
        val yieldedStreamUrls = ConcurrentHashMap.newKeySet<String>()
        val yieldedSubtitleUrls = ConcurrentHashMap.newKeySet<String>()

        val trackingCallback: (ExtractorLink) -> Unit = { link ->
            if (yieldedStreamUrls.add(link.url)) {
                callback(link)
            }
        }

        val trackingSubtitleCallback: (SubtitleFile) -> Unit = { sub ->
            if (yieldedSubtitleUrls.add(sub.url)) {
                subtitleCallback(sub)
            }
        }

        suspend fun invokeExtractor(iframeUrl: String, label: String) {
            var finalUrl = iframeUrl.trim()

            if (finalUrl.startsWith("//")) {
                finalUrl = "https:$finalUrl"
            } else if (finalUrl.startsWith("/")) {
                finalUrl = "$mainUrl$finalUrl"
            } else if (!finalUrl.startsWith("http")) {
                finalUrl = "https://$finalUrl"
            }

            if (finalUrl.contains("dailymotion.com") || finalUrl.contains("dai.ly")) {
                var videoId = Regex("""[?&]video=([a-zA-Z0-9_-]+)""").find(finalUrl)?.groupValues?.get(1)
                if (videoId == null) videoId = Regex("""/video/([a-zA-Z0-9_-]+)""").find(finalUrl)?.groupValues?.get(1)
                if (videoId == null) videoId = Regex("""dai\.ly/([a-zA-Z0-9_-]+)""").find(finalUrl)?.groupValues?.get(1)

                if (videoId != null && videoId != "geo" && videoId != "player") {
                    finalUrl = "https://www.dailymotion.com/video/$videoId"
                } else return
            }

            if (finalUrl.contains("ok.ru") || finalUrl.contains("odnoklassniki.ru")) {
                val okId = Regex("""/video(?:embed)?/(\d+)""").find(finalUrl)?.groupValues?.get(1)
                    ?: finalUrl.substringAfterLast("/")
                finalUrl = "https://ok.ru/videoembed/$okId"
            }

            val dedupUrl = finalUrl.substringBefore("?")
            if (!extractedIframeUrls.add(dedupUrl)) return

            try {
                if ("ok.ru" in finalUrl || "odnoklassniki.ru" in finalUrl) {
                    OkRuCustom().getUrl(finalUrl, mainUrl, trackingSubtitleCallback, trackingCallback)
                } else if ("dailymotion.com" in finalUrl) {
                    DailymotionCustom().getUrl(finalUrl, mainUrl, trackingSubtitleCallback, trackingCallback)
                } else {
                    loadExtractor(finalUrl, referer = mainUrl, trackingSubtitleCallback, trackingCallback)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {}
        }

        val rawHtml = document.html()
        val globalUrlRegex = Regex("""https?://(?:www\.|geo\.)?(?:ok\.ru|odnoklassniki\.ru|dailymotion\.com|dai\.ly)[^"'\s<>]+""")
        val rawMatches = globalUrlRegex.findAll(rawHtml).map { it.value.replace("\\/", "/") }.toList()

        val serverElements = document.select(
            "select.mirror option, .mobius option, .server-list li a[data-embed], .server-list li a[data-em], select[name='server'] option"
        )

        val directIframeSrcs = document
            .select("#pembed iframe, #embed_holder iframe, .playerx iframe, .video-content iframe, .player-embed iframe, iframe")
            .mapNotNull { iframe ->
                val src = iframe.attr("src")
                if (src.isNotBlank() && !src.contains("youtube", true) && !src.contains("disqus", true)) src else null
            }
            
        val defaultEmbedBase64 = document.selectFirst(".agn-player-shell")?.attr("data-default-embed")

        coroutineScope {
            if (!defaultEmbedBase64.isNullOrBlank()) {
                async {
                    try {
                        val decoded = String(Base64.decode(defaultEmbedBase64, Base64.DEFAULT))
                        val iframeSrc = Jsoup.parse(decoded).selectFirst("iframe")?.attr("src")
                        if (!iframeSrc.isNullOrBlank()) invokeExtractor(iframeSrc, "Default Player")
                    } catch (e: Exception) {}
                }
            }

            rawMatches.map { cleanUrl ->
                async { invokeExtractor(cleanUrl, "Raw Source") }
            }.awaitAll()

            serverElements.map { server ->
                async {
                    val rawData = server.attr("value")
                        .ifBlank { server.attr("data-em").ifBlank { server.attr("data-embed") } }
                        .trim()
                    if (rawData.isBlank()) return@async

                    val iframeSrc = when {
                        rawData.startsWith("http") || rawData.startsWith("//") -> rawData
                        rawData.startsWith("<iframe", ignoreCase = true) ->
                            Jsoup.parse(rawData).selectFirst("iframe")?.attr("src") ?: ""
                        else -> try {
                            val decoded = String(Base64.decode(rawData, Base64.DEFAULT))
                            if (decoded.contains("<iframe", ignoreCase = true)) {
                                Jsoup.parse(decoded).selectFirst("iframe")?.attr("src") ?: decoded
                            } else decoded
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) { "" }
                    }

                    if (iframeSrc.isNotBlank()) invokeExtractor(iframeSrc, server.text().trim())
                }
            }.awaitAll()

            directIframeSrcs.map { src ->
                async { invokeExtractor(src, "Direct Server") }
            }.awaitAll()
        }
        return true
    }
}

// ---------------------------------------------------------
// CUSTOM EXTRACTORS
// ---------------------------------------------------------

class DailymotionCustom : ExtractorApi() {
    override val name = "Dailymotion"
    override val mainUrl = "https://www.dailymotion.com"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val videoId = url.substringAfterLast("/").substringBefore("?")
        if (videoId.isBlank()) return
        
        try {
            val metadataUrl = "https://www.dailymotion.com/player/metadata/video/$videoId"
            val response = app.get(metadataUrl).parsedSafe<DailymotionResponse>()
            val autoUrl = response?.qualities?.auto?.firstOrNull()?.url
            
            if (!autoUrl.isNullOrBlank()) {
                callback(
                    newExtractorLink(
                        name = name,
                        source = "$name Auto",
                        url = autoUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = mainUrl
                    }
                )
            } else {
                val html = app.get("https://www.dailymotion.com/embed/video/$videoId").text
                val m3u8Regex = Regex(""""url":"([^"]+\.m3u8[^"]*)"""").find(html)?.groupValues?.get(1)
                
                if (m3u8Regex != null) {
                    val cleanM3u8 = m3u8Regex.replace("\\/", "/")
                    callback(
                        newExtractorLink(
                            name = name,
                            source = "$name Auto",
                            url = cleanM3u8,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = mainUrl
                        }
                    )
                }
            }
        } catch (e: Exception) {}
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionResponse(val qualities: DailymotionQualities? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionQualities(val auto: List<DailymotionStream>? = null)

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionStream(val type: String? = null, val url: String? = null)
}

class OkRuCustom : ExtractorApi() {
    override val name = "OkRu"
    override val mainUrl = "https://ok.ru"
    override val requiresReferer = false

    companion object {
        private val RE_VIDEO_ID = Regex("""/video(?:embed)?/(\d+)""")
        private val RE_MID_PARAM = Regex("""[?&]mid=(\d+)""")

        private val QUALITY_MAP = mapOf(
            "mobile" to Qualities.P144.value,
            "lowest" to Qualities.P240.value,
            "low"    to Qualities.P360.value,
            "sd"     to Qualities.P480.value,
            "hd"     to Qualities.P720.value,
            "full"   to Qualities.P1080.value,
            "quad"   to Qualities.P1440.value,
            "ultra"  to Qualities.P2160.value,
        )
    }

    override suspend fun getUrl(url: String, referer: String?, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit) {
        try {
            val id = RE_VIDEO_ID.find(url)?.groupValues?.get(1)
                ?: RE_MID_PARAM.find(url)?.groupValues?.get(1)
                ?: url.substringAfterLast("/").substringBefore("?")
            if (id.isBlank() || !id.all { it.isDigit() }) return

            val apiUrl = "https://ok.ru/dk?cmd=videoPlayerMetadata&mid=$id"
            val json = app.post(apiUrl).parsedSafe<OkRuResponse>() ?: return

            json.videos?.forEach { video ->
                val qName = video.name?.lowercase().orEmpty()
                val vidUrl = video.url.orEmpty()
                if (vidUrl.isBlank() || vidUrl.contains("usr_login")) return@forEach

                val qualityValue = QUALITY_MAP[qName] ?: Qualities.Unknown.value
                val displayLabel = if (qualityValue != Qualities.Unknown.value) "MP4 ${qualityValue}p" else "MP4 $qName"

                callback(
                    newExtractorLink(
                        name = "${this.name} MP4",
                        source = "${this.name} $displayLabel",
                        url = vidUrl.replace("\\u0026", "&").replace("\\/", "/"),
                        type = INFER_TYPE
                    ) {
                        this.referer = "https://ok.ru/"
                        this.quality = qualityValue
                    }
                )
            }

            val hlsUrl = json.hlsManifestUrl.orEmpty()
            if (hlsUrl.isNotBlank() && !hlsUrl.contains("usr_login")) {
                M3u8Helper.generateM3u8(
                    "$name HLS",
                    hlsUrl.replace("\\u0026", "&").replace("\\/", "/"),
                    url
                ).forEach(callback)
            } else {
                val dashUrl = json.dashManifestUrl.orEmpty()
                if (dashUrl.isNotBlank() && !dashUrl.contains("usr_login")) {
                    callback(
                        newExtractorLink(
                            name = "$name DASH",
                            source = "$name DASH",
                            url = dashUrl.replace("\\u0026", "&").replace("\\/", "/"),
                            type = ExtractorLinkType.DASH
                        ) { this.referer = "https://ok.ru/" }
                    )
                }
            }
        } catch (e: Exception) {}
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkRuResponse(
        val videos: List<OkRuVideo>? = null,
        val hlsManifestUrl: String? = null,
        val dashManifestUrl: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class OkRuVideo(
        val name: String? = null,
        val url: String? = null,
    )
}

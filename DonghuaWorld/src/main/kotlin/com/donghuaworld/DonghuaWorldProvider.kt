package com.donghuaworld

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.nicehttp.NiceResponse
import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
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

        val RE_IFRAME_SRC = Regex("""src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val RE_EP_FROM_URL = Regex("""/episode[-/](\d+)""", RegexOption.IGNORE_CASE)
    }

    override val mainPage = mainPageOf(
        "api/series/latest-updates?limit=30" to "Latest Updates",
        "api/series/latest-updates?type=AI&limit=30" to "AI Series",
        "api/series/hot?limit=12" to "Hot Series",
        "api/series/popular?tab=weekly&limit=20" to "Popular",
        "api/series/completed?limit=20" to "Completed"
    )

    private fun apiHeaders() = mapOf(
        "Accept" to "application/json, */*",
        "Referer" to "$mainUrl/"
    )

    private suspend fun executeGet(url: String): NiceResponse? = try {
        val resp = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            scopedApp.get(url, headers = apiHeaders())
        }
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

    private suspend fun fetchJson(url: String): String? {
        val host = DonghuaWorldCF.hostOf(url)
        if (!DonghuaWorldCF.isTargetHost(host)) return null

        withTimeoutOrNull(90_000L) { DonghuaWorldCF.awaitOngoing(host) }

        var response = executeGet(url)
        var code = response?.code ?: 0
        var text = response?.text.orEmpty()

        val looksJson = text.trimStart().let { it.startsWith("{") || it.startsWith("[") }
        if (response != null && code in 200..299 && looksJson) return text

        val cfMitigated = response?.headers?.get("cf-mitigated")
            ?.contains("challenge", ignoreCase = true) == true
        val needsVerification = cfMitigated ||
            DonghuaWorldCF.isChallengeHtml(text) ||
            (code in listOf(403, 503) && !looksJson)

        if (!needsVerification) return null

        DonghuaWorldLog.d("FETCH", "CF challenge on API $url (code=$code, cfMitigated=$cfMitigated)")
        val verified = DonghuaWorldCF.resolveInteractively(url)
        if (!verified) return null

        response = executeGet(url)
        code = response?.code ?: 0
        text = response?.text.orEmpty()
        return if (response != null && code in 200..299 && text.trimStart().let { it.startsWith("{") || it.startsWith("[") }) {
            text
        } else null
    }

    private fun JSONObject.optMediaUrl(vararg keys: String): String? {
        for (key in keys) {
            val raw = optString(key).trim()
            if (raw.isNotBlank() && raw != "null") return fixUrlNull(raw)
        }
        return null
    }

    private fun extractSeriesArray(rawJson: String): Pair<JSONArray, Boolean> {
        val trimmed = rawJson.trimStart()
        return if (trimmed.startsWith("[")) {
            JSONArray(trimmed) to false
        } else {
            val root = JSONObject(trimmed)
            val arr = root.optJSONArray("data")
                ?: root.optJSONArray("series")
                ?: root.optJSONArray("items")
                ?: JSONArray()
            val hasNext = root.optJSONObject("pagination")?.optBoolean("hasNext", false) ?: false
            arr to hasNext
        }
    }

    private fun JSONObject.toSeriesSearchResponse(): SearchResponse? {
        val slug = optString("series_slug").ifBlank { optString("slug") }.trim()
        val title = optString("series_title").ifBlank { optString("title") }.trim()
        if (slug.isBlank() || title.isBlank()) return null

        val href = "$mainUrl/series/$slug"
        val poster = optMediaUrl(
            "series_poster", "poster_url", "series_cover",
            "cover_url", "episode_thumbnail", "thumbnail_url"
        )
        val typeStr = optString("series_type").ifBlank { optString("type") }
        val tvType = if (typeStr.equals("Movie", ignoreCase = true)) TvType.Movie else TvType.Anime
        val epNum = optInt("episode_number", -1).takeIf { it > 0 }

        return newAnimeSearchResponse(title, href, tvType) {
            this.posterUrl = poster
            if (epNum != null) addSub(epNum)
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val isPaginated = request.data.contains("latest-updates")
        if (!isPaginated && page > 1) {
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }

        val url = if (isPaginated) {
            val sep = if (request.data.contains("?")) "&" else "?"
            "$mainUrl/${request.data}${sep}page=$page"
        } else {
            "$mainUrl/${request.data}"
        }

        val (items, hasNext) = mainPageSemaphore.withPermit {
            val raw = fetchJson(url) ?: return@withPermit emptyList<SearchResponse>() to false
            runCatching {
                val (arr, next) = extractSeriesArray(raw)
                val list = mutableListOf<SearchResponse>()
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.toSeriesSearchResponse()?.let(list::add)
                }
                list.distinctBy { it.url } to (isPaginated && next)
            }.getOrElse {
                DonghuaWorldLog.e("JSON", "Failed parsing $url", it)
                emptyList<SearchResponse>() to false
            }
        }

        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        if (encoded.isBlank()) return emptyList()

        val raw = fetchJson("$mainUrl/api/series/search?q=$encoded") ?: return emptyList()
        return runCatching {
            val (arr, _) = extractSeriesArray(raw)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.toSeriesSearchResponse() }
                .distinctBy { it.url }
        }.getOrElse { emptyList() }
    }

    private fun extractSlug(url: String): String {
        val path = url.substringAfter("://").substringAfter("/").substringBefore("?").substringBefore("#")
        val afterSeries = path.substringAfter("series/", missingDelimiterValue = "")
        return if (afterSeries.isNotBlank()) {
            afterSeries.substringBefore("/")
        } else {
            path.split("/").lastOrNull { it.isNotBlank() }.orEmpty()
        }
    }

    private suspend fun fetchAllEpisodes(slug: String, fallbackPoster: String?): List<Episode> {
        val initialRaw = fetchJson("$mainUrl/api/series/$slug/episodes?sort=asc&rangeStart=1&rangeEnd=100")
            ?: return emptyList()

        val initialRoot = runCatching { JSONObject(initialRaw) }.getOrNull() ?: return emptyList()
        val initialEps = initialRoot.optJSONArray("episodes") ?: JSONArray()
        val meta = initialRoot.optJSONObject("meta")
        val minEp = meta?.optInt("minEpisode", 1) ?: 1
        val maxEp = meta?.optInt("maxEpisode", initialEps.length()) ?: initialEps.length()

        val finalEps = if (initialEps.length() == 0 || maxEp > 100 || minEp > 100) {
            val rangedRaw = fetchJson("$mainUrl/api/series/$slug/episodes?sort=asc&rangeStart=$minEp&rangeEnd=$maxEp")
            rangedRaw?.let { runCatching { JSONObject(it).optJSONArray("episodes") }.getOrNull() } ?: initialEps
        } else {
            initialEps
        }

        val episodes = mutableListOf<Episode>()
        for (i in 0 until finalEps.length()) {
            val ep = finalEps.optJSONObject(i) ?: continue
            val epNum = ep.optInt("episode_number", -1).takeIf { it > 0 } ?: continue
            val epTitle = ep.optString("title").trim().ifBlank { "Episode $epNum" }
            val epThumb = ep.optMediaUrl("thumbnail_url") ?: fallbackPoster
            val epDate = ep.optString("release_date").trim()
                .takeIf { it.isNotBlank() && it != "null" }
            episodes.add(
                newEpisode("$mainUrl/api/series/$slug/episode/$epNum") {
                    this.name = epTitle
                    this.episode = epNum
                    this.posterUrl = epThumb
                    if (epDate != null) {
                        runCatching { this.addDate(epDate, format = "yyyy-MM-dd") }
                        this.description = epDate
                    }
                }
            )
        }
        return episodes
    }

    override suspend fun load(url: String): LoadResponse {
        val slug = extractSlug(url)
        if (slug.isBlank()) throw ErrorLoadingException("Invalid series URL: $url")

        val raw = fetchJson("$mainUrl/api/series/$slug")
            ?: throw ErrorLoadingException("Failed to load $url")
        val root = runCatching { JSONObject(raw) }.getOrElse {
            throw ErrorLoadingException("Invalid JSON for $url")
        }

        val title = root.optString("title").trim().takeIf { it.isNotBlank() }
            ?: throw ErrorLoadingException("Missing title for $slug")
        val poster = root.optMediaUrl("poster_url", "cover_url", "thumbnail_url")
        val plot = root.optString("synopsis").takeIf { it.isNotBlank() && it != "null" }
        val year = root.optInt("release_year", 0).takeIf { it > 1900 }
        val rating = root.optDouble("rating", 0.0).takeIf { it > 0.0 }?.toFloat()?.let { Score.from10(it) }
        val genres = root.optJSONArray("genres")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("name")?.takeIf(String::isNotBlank) }
        }
        val status = when (root.optString("release_status").trim().lowercase()) {
            "completed" -> ShowStatus.Completed
            "ongoing" -> ShowStatus.Ongoing
            else -> null
        }
        val isMovie = root.optString("series_type").equals("Movie", ignoreCase = true)

        val recommendations = root.optJSONArray("relatedSeries")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.toSeriesSearchResponse() }
        }

        val episodes = fetchAllEpisodes(slug, poster).ifEmpty {
            val latestNum = root.optJSONObject("latestEpisode")?.optInt("episode_number", -1) ?: -1
            if (latestNum > 0) {
                listOf(
                    newEpisode("$mainUrl/api/series/$slug/episode/$latestNum") {
                        this.name = "Episode $latestNum"
                        this.episode = latestNum
                        this.posterUrl = poster
                    }
                )
            } else emptyList()
        }

        val canonicalUrl = "$mainUrl/series/$slug"
        return if (isMovie && episodes.size <= 1) {
            val movieData = episodes.firstOrNull()?.data ?: canonicalUrl
            newMovieLoadResponse(title, canonicalUrl, TvType.Movie, movieData) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = genres
                this.score = rating
                this.recommendations = recommendations
            }
        } else {
            newTvSeriesLoadResponse(title, canonicalUrl, TvType.Anime, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = genres
                this.score = rating
                this.showStatus = status
                this.recommendations = recommendations
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val episodeApiUrl = if (data.contains("/api/series/")) {
            data
        } else {
            val slug = extractSlug(data)
            val epNum = RE_EP_FROM_URL.find(data)?.groupValues?.get(1) ?: return false
            "$mainUrl/api/series/$slug/episode/$epNum"
        }

        val raw = fetchJson(episodeApiUrl) ?: return false
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        val servers = root.optJSONArray("servers") ?: return false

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
        for (i in 0 until servers.length()) {
            val server = servers.optJSONObject(i) ?: continue
            val rawEmbed = server.optString("embed_url").trim()
            val iframeSrc = when {
                rawEmbed.startsWith("http", ignoreCase = true) || rawEmbed.startsWith("//") -> rawEmbed
                else -> RE_IFRAME_SRC.find(rawEmbed)?.groupValues?.get(1)
            } ?: continue
            val finalUrl = fixUrl(iframeSrc)
            if (seenEmbedUrls.add(finalUrl)) embedUrls.add(finalUrl)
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
                                DailymotionCustom().getUrl(finalUrl, episodeApiUrl, trackingSubCallback, trackingCallback)
                            else ->
                                loadExtractor(finalUrl, referer = mainUrl, trackingSubCallback, trackingCallback)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        DonghuaWorldLog.e("Provider", "Mirror failed: $finalUrl", e)
                    }
                }
            }.awaitAll()
        }

        return emittedStreamUrls.isNotEmpty()
    }
}

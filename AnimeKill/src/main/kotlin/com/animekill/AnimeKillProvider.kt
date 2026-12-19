package com.animekill

import android.webkit.CookieManager
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class AnimeListApiResponse(
    @JsonProperty("data") val data: AnimeListPageData? = null
)

data class AnimeListPageData(
    @JsonProperty("category") val category: String? = null,
    @JsonProperty("page") val page: Int? = null,
    @JsonProperty("limit") val limit: Int? = null,
    @JsonProperty("total") val total: Int? = null,
    @JsonProperty("total_pages") val totalPages: Int? = null,
    @JsonProperty("has_next") val hasNext: Boolean? = null,
    @JsonProperty("results") val results: List<AnimeListItem>? = null
)

data class AnimeListItem(
    @JsonProperty("anime_id") val animeId: String? = null,
    @JsonProperty("slug") val slug: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("small_poster") val smallPoster: String? = null,
    @JsonProperty("large_poster") val largePoster: String? = null,
    @JsonProperty("poster_proxy") val posterProxy: String? = null,
    @JsonProperty("anime_type") val animeType: String? = null,
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    @JsonProperty("episode_url") val episodeUrl: String? = null
)

data class ParserApiResponse(
    @JsonProperty("data") val data: List<ParserServerItem>? = null
)

data class ParserServerItem(
    @JsonProperty("serverName") val serverName: String? = null,
    @JsonProperty("decodeUrl") val decodeUrl: String? = null
)

class AnimeKillProvider : MainAPI() {
    override var mainUrl = "https://animekill.com"
    override var name = "AnimeKill"
    override var lang = "zh"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
        private const val NETWORK_TIMEOUT_MS = 14_000L
        private const val EXTRACTOR_TIMEOUT_MS = 15_000L
        private const val MAX_CONCURRENT_SOURCES = 4
        private const val PAGE_LIMIT = 24

        private val RE_EP_SLUG = Regex("""^(.*?)-episode-(\d+)(?:[/?#].*)?$""", RegexOption.IGNORE_CASE)
        private val RE_ANIME_PATH = Regex("""^anime/([^/?#]+)(?:[/?#].*)?$""", RegexOption.IGNORE_CASE)
        private val RE_EP_BADGE = Regex("""(?:ep|episode)\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val RE_RSC_CHUNKS = Regex("""self\.__next_f\.push\(\[1,"(.*?)"\]\)""")
        private val RE_RSC_ITEM = Regex("""\{[^{}]*"(?:slug|anime_id)"\s*:\s*"([^"]+)"[^{}]*\}""")
        private val RE_DM_ID = Regex("""(?:[?&]video=|/(?:embed/)?video/|dai\.ly/)([a-zA-Z0-9]+)""", RegexOption.IGNORE_CASE)
        private val RE_DOOD_ID = Regex("""/[ed]/([a-zA-Z0-9]+)""", RegexOption.IGNORE_CASE)

        private val RE_LANG_INDO = Regex("""\b(indonesia|indo|bahasa)\b""", RegexOption.IGNORE_CASE)
        private val RE_LANG_ENG = Regex("""\b(english|eng)\b""", RegexOption.IGNORE_CASE)
        private val RE_LANG_MULTI = Regex("""\b(multi\s*sub|all\s*sub)\b""", RegexOption.IGNORE_CASE)
        private val RE_HARDSUB = Regex("""\bhard\s*sub\b""", RegexOption.IGNORE_CASE)
        private val RE_SOFTSUB = Regex("""\b(soft\s*sub|all\s*sub|multi\s*sub)\b""", RegexOption.IGNORE_CASE)

        private val RE_RES_CLEAN = Regex("""\b\d{3,4}p\b""", RegexOption.IGNORE_CASE)
        private val RE_4K_CLEAN = Regex("""\b4k\b""", RegexOption.IGNORE_CASE)
        private val RE_SQUARE_CLEAN = Regex("""\[.*?]""")
        private val RE_ROUND_CLEAN = Regex("""\(.*?\)""")
        private val RE_ANGLE_CLEAN = Regex("""《.*?》""")

        private val DEAD_HOST_MARKERS = listOf(
            "gdriveplayer.to",
            "fembed.com",
            "feurl.com",
            "play.d.tube",
            "playi.donghuaworld.com"
        )

        private val DOOD_HOST_MARKERS = listOf(
            "dood.",
            "d000d.",
            "d0000d.",
            "ds2play.",
            "my3cloud."
        )
    }

    override val mainPage = mainPageOf(
        "latest_release" to "Latest",
        "popular_today" to "Popular",
        "popular_movies" to "Movies",
        "short_drama" to "Short Drama",
        "hindi_stories" to "Hindi Stories",
        "english_stories" to "English Stories"
    )

    private fun categoryReferer(category: String): String = when (category) {
        "latest_release" -> "$mainUrl/latest"
        "popular_today" -> "$mainUrl/popular"
        "popular_movies" -> "$mainUrl/movies"
        "hindi_stories" -> "$mainUrl/hindi-stories"
        "english_stories" -> "$mainUrl/english-stories"
        else -> "$mainUrl/"
    }

    private fun webViewCookies(): String =
        runCatching { CookieManager.getInstance()?.getCookie(mainUrl) }.getOrNull().orEmpty()

    private fun htmlHeaders(referer: String = "$mainUrl/"): Map<String, String> = buildMap {
        put("User-Agent", USER_AGENT)
        put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        put("Accept-Language", "en-US,en;q=0.9")
        put("Referer", referer)
        val ck = webViewCookies()
        if (ck.isNotBlank()) put("Cookie", ck)
    }

    private fun apiHeaders(referer: String): Map<String, String> = buildMap {
        put("User-Agent", USER_AGENT)
        put("Accept", "*/*")
        put("Accept-Language", "en-US,en;q=0.9")
        put("Cache-Control", "no-cache")
        put("Pragma", "no-cache")
        put("Referer", referer)
        put("sec-fetch-dest", "empty")
        put("sec-fetch-mode", "cors")
        put("sec-fetch-site", "same-origin")
        val ck = webViewCookies()
        if (ck.isNotBlank()) put("Cookie", ck)
    }

    private fun cleanHtmlText(raw: String?): String =
        raw?.let { Jsoup.parse(it).text() }.orEmpty().trim()

    private fun normalizePoster(raw: String?): String? {
        val src = raw?.trim().orEmpty()
        if (src.isEmpty() || src.startsWith("data:")) return null
        if (src.contains("/_next/image")) {
            val encoded = src.substringAfter("url=", "").substringBefore("&")
            if (encoded.isNotEmpty()) {
                val decoded = runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(encoded)
                return fixUrl(decoded)
            }
        }
        return fixUrl(src)
    }

    private fun extractSlugAndEp(url: String): Pair<String, Int> {
        val path = url.substringAfter("://", url)
            .substringAfter("/", "")
            .substringBefore("?")
            .substringBefore("#")
            .trim('/')
        RE_ANIME_PATH.find(path)?.let { m ->
            return m.groupValues[1].trim() to 1
        }
        RE_EP_SLUG.find(path)?.let { m ->
            val slug = m.groupValues[1].trim()
            val ep = m.groupValues[2].toIntOrNull() ?: 1
            return slug to ep
        }
        return path to 1
    }

    private fun AnimeListItem.toSearchResponse(): SearchResponse? {
        val cleanTitle = cleanHtmlText(title)
        if (cleanTitle.isEmpty()) return null

        val itemSlug = slug?.trim().orEmpty().ifEmpty { animeId?.trim().orEmpty() }
        val epNum = episodeNumber?.takeIf { it > 0 }
        val rawHref = episodeUrl?.trim().orEmpty().ifEmpty {
            when {
                itemSlug.isNotEmpty() && epNum != null -> "/$itemSlug-episode-$epNum"
                itemSlug.isNotEmpty() -> "/anime/$itemSlug"
                else -> ""
            }
        }
        val href = fixUrl(rawHref)
        if (href.isBlank()) return null

        val rawPoster = posterProxy?.takeIf { it.isNotBlank() }
            ?: smallPoster?.takeIf { it.isNotBlank() }
            ?: largePoster?.takeIf { it.isNotBlank() }

        return newAnimeSearchResponse(cleanTitle, href, TvType.Anime) {
            this.posterUrl = normalizePoster(rawPoster)
            if (epNum != null) addSub(epNum)
        }
    }

    private fun parseCard(a: Element): SearchResponse? {
        val href = fixUrl(a.attr("href"))
        if (href.isBlank()) return null

        val rawTitle = a.selectFirst("h3")?.text()?.trim()
            ?.ifEmpty {
                a.selectFirst("img")?.attr("alt")
                    ?.removePrefix("Watch ")
                    ?.substringBefore(" English Subbed")
                    ?.substringBefore(" on AnimeKill")
                    ?.trim()
            }
            ?: a.attr("title").trim()
        val title = cleanHtmlText(rawTitle)
        if (title.isEmpty()) return null

        val img = a.selectFirst("img")
        val poster = normalizePoster(img?.attr("src")?.ifEmpty { img.attr("data-src") })
        val epText = a.selectFirst("div.top-2.left-2")?.text().orEmpty()
        val epNum = RE_EP_BADGE.find(epText)?.groupValues?.get(1)?.toIntOrNull()

        return newAnimeSearchResponse(title, href, TvType.Anime) {
            this.posterUrl = poster
            if (epNum != null && epNum > 0) addSub(epNum)
        }
    }

    private fun parseCardsFromSection(doc: Document, sectionTitle: String): List<SearchResponse> {
        val heading = doc.select("h2").firstOrNull {
            it.text().trim().equals(sectionTitle, ignoreCase = true)
        } ?: return emptyList()

        var container: Element? = heading.parent()
        while (container != null && container.select("a.group[href*='-episode-']").isEmpty()) {
            container = container.parent()
        }
        return container?.select("a.group[href*='-episode-']")
            ?.distinctBy { it.attr("href") }
            ?.mapNotNull { parseCard(it) }
            .orEmpty()
    }

    private fun parseAllCards(doc: Document): List<SearchResponse> {
        val cards = doc.select("a.group[href*='-episode-'], a.group[href^='/anime/']")
            .ifEmpty {
                doc.select("a[href*='-episode-'], a[href^='/anime/']")
                    .filter { it.selectFirst("h3") != null || it.selectFirst("img") != null }
            }
        return cards
            .distinctBy { it.attr("href") }
            .mapNotNull { parseCard(it) }
    }

    private fun parseRscCards(html: String, queryFilter: String? = null): List<SearchResponse> {
        val rsc = extractRscStream(html)
        if (rsc.isEmpty()) return emptyList()

        val hits = mutableListOf<SearchResponse>()
        for (m in RE_RSC_ITEM.findAll(rsc)) {
            val rawObj = m.value
            val slug = m.groupValues[1]
            val title = cleanHtmlText(Regex(""""(?:title|name)"\s*:\s*"([^"]+)"""").find(rawObj)?.groupValues?.get(1))
            if (title.isEmpty()) continue
            if (!queryFilter.isNullOrBlank() && !title.contains(queryFilter, ignoreCase = true)) continue

            val epNum = Regex(""""episode_number"\s*:\s*(\d+)""").find(rawObj)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            val poster = Regex(""""(?:poster_proxy|small_poster|large_poster)"\s*:\s*"([^"]+)"""").find(rawObj)?.groupValues?.get(1)
            val epUrl = Regex(""""episode_url"\s*:\s*"([^"]+)"""").find(rawObj)?.groupValues?.get(1)
                ?.takeIf { it.isNotBlank() }
                ?.let { fixUrl(it) }
                ?: fixUrl("/$slug-episode-$epNum")

            hits += newAnimeSearchResponse(title, epUrl, TvType.Anime) {
                this.posterUrl = normalizePoster(poster)
                if (epNum > 0) addSub(epNum)
            }
        }
        return hits.distinctBy { it.url }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val category = request.data.trim()

        if (category == "short_drama") {
            if (page > 1) {
                return newHomePageResponse(request.name, emptyList(), false)
            }
            val homeUrl = "$mainUrl/"
            AnimeKillLogger.d("[MainPage] Fetching '${request.name}' page=$page url=$homeUrl")
            val homeRes = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
                runCatching { app.get(homeUrl, headers = htmlHeaders()) }.getOrNull()
            }
            val items = homeRes?.document?.let { parseCardsFromSection(it, "Short Drama") }.orEmpty()
            AnimeKillLogger.d("[MainPage] '${request.name}' page=$page -> ${items.size} items, hasNext=false")
            return newHomePageResponse(request.name, items, false)
        }

        val refererUrl = categoryReferer(category)
        val encodedCat = URLEncoder.encode(category, "UTF-8")
        val apiUrl = "$mainUrl/api/data/anime-list?category=$encodedCat&page=$page&limit=$PAGE_LIMIT"
        AnimeKillLogger.d("[MainPage] Fetching '${request.name}' page=$page url=$apiUrl")

        val rawJson = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
            runCatching { app.get(apiUrl, headers = apiHeaders(refererUrl)).text }.getOrNull()
        }.orEmpty()

        val pageData = tryParseJson<AnimeListApiResponse>(rawJson)?.data
        var items = pageData?.results.orEmpty()
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }

        var hasNext = when {
            items.isEmpty() -> false
            pageData?.hasNext != null -> pageData.hasNext
            pageData?.totalPages != null -> page < pageData.totalPages
            else -> items.size >= PAGE_LIMIT
        }

        if (items.isEmpty() && page == 1) {
            AnimeKillLogger.w("[MainPage] API returned 0 items for '${request.name}', falling back to HTML: $refererUrl")
            val htmlRes = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
                runCatching { app.get(refererUrl, headers = htmlHeaders()) }.getOrNull()
            }
            if (htmlRes != null) {
                items = parseAllCards(htmlRes.document).ifEmpty { parseRscCards(htmlRes.text) }
                if (items.isEmpty() && category == "latest_release") {
                    val homeRes = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
                        runCatching { app.get("$mainUrl/", headers = htmlHeaders()) }.getOrNull()
                    }
                    if (homeRes != null) {
                        items = parseCardsFromSection(homeRes.document, "Latest Releases")
                            .ifEmpty { parseAllCards(homeRes.document) }
                            .ifEmpty { parseRscCards(homeRes.text) }
                    }
                }
                val totalPagesMatch = Regex(""""totalPages"\s*:\s*(\d+)""").find(extractRscStream(htmlRes.text))
                    ?.groupValues?.get(1)?.toIntOrNull()
                hasNext = totalPagesMatch != null && page < totalPagesMatch && items.isNotEmpty()
            }
        }

        AnimeKillLogger.d(
            "[MainPage] '${request.name}' page=$page -> ${items.size} items, hasNext=$hasNext (totalPages=${pageData?.totalPages})"
        )
        return newHomePageResponse(request.name, items, hasNext)
    }

    private fun extractRscStream(html: String): String {
        val chunks = RE_RSC_CHUNKS.findAll(html).map { it.groupValues[1] }.joinToString("")
        if (chunks.isEmpty()) return ""
        return chunks
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .replace("\\n", "\n")
    }

    private fun extractJsonObjectForKey(source: String, key: String): String? {
        val token = "\"$key\":{"
        val startIndex = source.indexOf(token)
        if (startIndex == -1) return null

        val objectStart = startIndex + token.length - 1
        var braceCount = 0
        var isString = false
        var isEscaped = false

        for (i in objectStart until source.length) {
            val ch = source[i]
            if (isEscaped) { isEscaped = false; continue }
            if (ch == '\\') { isEscaped = true; continue }
            if (ch == '"') { isString = !isString; continue }
            if (!isString) {
                if (ch == '{') braceCount++
                else if (ch == '}') {
                    braceCount--
                    if (braceCount == 0) return source.substring(objectStart, i + 1)
                }
            }
        }
        return null
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")

        val searchUrl = "$mainUrl/search?q=$encoded"
        AnimeKillLogger.d("[Search] Fetching $searchUrl")
        val res = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
            runCatching { app.get(searchUrl, headers = htmlHeaders()) }.getOrNull()
        }

        if (res != null && res.code == 200 && res.text.isNotEmpty()) {
            val domHits = parseAllCards(res.document).filter {
                it.name.contains(q, ignoreCase = true)
            }
            if (domHits.isNotEmpty()) {
                AnimeKillLogger.d("[Search] DOM hits=${domHits.size}")
                return domHits.distinctBy { it.url }
            }

            val rscHits = parseRscCards(res.text, q)
            if (rscHits.isNotEmpty()) {
                AnimeKillLogger.d("[Search] RSC hits=${rscHits.size}")
                return rscHits
            }
        }

        AnimeKillLogger.d("[Search] Falling back to /latest + /popular scan for '$q'")
        return coroutineScope {
            listOf("$mainUrl/latest", "$mainUrl/popular").map { url ->
                async {
                    val doc = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
                        runCatching { app.get(url, headers = htmlHeaders()).document }.getOrNull()
                    } ?: return@async emptyList()
                    parseAllCards(doc).filter { it.name.contains(q, ignoreCase = true) }
                }
            }.awaitAll().flatten().distinctBy { it.url }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val fullUrl = fixUrl(url)
        val (slug, currentEp) = extractSlugAndEp(fullUrl)
        AnimeKillLogger.d("[Load] url=$fullUrl slug=$slug currentEp=$currentEp")

        val response = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
            runCatching { app.get(fullUrl, headers = htmlHeaders()) }.getOrNull()
        } ?: throw ErrorLoadingException("Failed to load $fullUrl")

        val html = response.text
        val doc = response.document
        val rsc = extractRscStream(html)

        val animeJson = extractJsonObjectForKey(rsc, "anime")?.let { raw ->
            runCatching { JSONObject(raw) }.getOrNull()
        }

        val resolvedSlug = animeJson?.optString("anime_id", "")?.takeIf { it.isNotBlank() } ?: slug

        val rawTitle = animeJson?.optString("name", "")?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("#anime-info-title")?.text()?.trim()
            ?: doc.selectFirst("h1")?.text()?.trim()
            ?: resolvedSlug.replace('-', ' ')
        val title = cleanHtmlText(rawTitle)
            .replace(Regex("""\s+(?:Episode|Ep)\s+\d+.*$""", RegexOption.IGNORE_CASE), "")
            .trim()

        val poster = normalizePoster(
            animeJson?.optString("small_poster", "")?.takeIf { it.isNotBlank() }
                ?: animeJson?.optString("large_poster", "")?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("meta[property='og:image']")?.attr("content")
                ?: "/poster/$resolvedSlug.webp"
        )

        val description = cleanHtmlText(
            animeJson?.optString("description", "")?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("#synopsis-block p")?.text()?.trim()
                ?: doc.selectFirst("meta[name='description']")?.attr("content")?.trim()
        ).ifEmpty { null }

        val genres = buildList {
            val gArr = animeJson?.optJSONArray("genres")
            if (gArr != null) {
                for (i in 0 until gArr.length()) {
                    gArr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }
            if (isEmpty()) {
                doc.select("#genres-list span, a[href*='/genre/']").forEach { el ->
                    el.text().trim().takeIf { it.isNotEmpty() }?.let { add(it) }
                }
            }
        }.distinct()

        val statusText = animeJson?.optString("status", "").orEmpty().ifEmpty {
            doc.select("#metadata-grid div").firstOrNull { it.text().startsWith("Status:") }
                ?.text()?.substringAfter("Status:")?.trim().orEmpty()
        }
        val showStatus = when {
            statusText.equals("Completed", ignoreCase = true) -> ShowStatus.Completed
            statusText.equals("Ongoing", ignoreCase = true) -> ShowStatus.Ongoing
            else -> null
        }

        val episodesMap = sortedMapOf<Int, Episode>()
        val epArray = animeJson?.optJSONArray("episodeList")
        if (epArray != null) {
            for (i in 0 until epArray.length()) {
                val epObj = epArray.optJSONObject(i) ?: continue
                val epNum = epObj.optInt("number", i + 1).takeIf { it > 0 } ?: (i + 1)
                val epTitle = cleanHtmlText(epObj.optString("title", "Episode $epNum")).ifBlank { "Episode $epNum" }
                val epPath = epObj.optString("url", "/$resolvedSlug-episode-$epNum")
                val epPageUrl = fixUrl(epPath)
                val host = epObj.optString("video_host", "").trim()
                val vPath = epObj.optString("video_path", "").trim()
                val directEmbed = if (host.isNotEmpty() && vPath.isNotEmpty()) "https://$host$vPath" else ""

                episodesMap[epNum] = newEpisode("$resolvedSlug||$epNum||$epPageUrl||$directEmbed") {
                    this.name = epTitle
                    this.episode = epNum
                }
            }
        }

        if (episodesMap.isEmpty()) {
            val epNumbers = sortedSetOf<Int>()
            if (currentEp > 0) epNumbers.add(currentEp)

            val epHrefRegex = Regex("""/${Regex.escape(resolvedSlug)}-episode-(\d+)\b""", RegexOption.IGNORE_CASE)
            doc.select("div[data-episode-list='true'] a, a[href*='$resolvedSlug-episode-']").forEach { a ->
                epHrefRegex.find(a.attr("href"))?.groupValues?.get(1)?.toIntOrNull()?.let {
                    if (it > 0) epNumbers.add(it)
                }
            }
            val maxEpJson = animeJson?.optInt("max_episode_number", 0) ?: 0
            val highestEp = maxOf(epNumbers.maxOrNull() ?: 0, maxEpJson, currentEp)
            for (n in 1..highestEp) epNumbers.add(n)

            for (epNum in epNumbers) {
                val epPageUrl = "$mainUrl/$resolvedSlug-episode-$epNum"
                episodesMap[epNum] = newEpisode("$resolvedSlug||$epNum||$epPageUrl||") {
                    this.name = "Episode $epNum"
                    this.episode = epNum
                }
            }
        }

        val recommendations = doc.select("a[href^='/anime/']").mapNotNull { a ->
            val recTitle = cleanHtmlText(a.selectFirst("div.text-xs.font-semibold")?.text())
            if (recTitle.isEmpty()) return@mapNotNull null
            val recHref = fixUrl(a.attr("href"))
            if (recHref.endsWith("/$resolvedSlug")) return@mapNotNull null
            val recPoster = normalizePoster(a.selectFirst("img")?.attr("src"))
            newAnimeSearchResponse(recTitle, recHref, TvType.Anime) {
                this.posterUrl = recPoster
            }
        }.distinctBy { it.url }

        AnimeKillLogger.d("[Load] title='$title' episodes=${episodesMap.size} status=$showStatus")
        return newAnimeLoadResponse(title, fullUrl, TvType.Anime) {
            this.posterUrl = poster
            this.plot = description
            if (genres.isNotEmpty()) this.tags = genres
            showStatus?.let { this.showStatus = it }
            if (recommendations.isNotEmpty()) this.recommendations = recommendations
            addEpisodes(DubStatus.None, episodesMap.values.toList())
        }
    }

    private fun buildCleanServerName(link: ExtractorLink, rawServerName: String): String {
        val providerSuffix = when {
            rawServerName.contains("animekhor", ignoreCase = true) -> "AK"
            else -> ""
        }

        val langTag = when {
            RE_LANG_INDO.containsMatchIn(rawServerName) -> "Indo"
            RE_LANG_ENG.containsMatchIn(rawServerName) -> "Eng"
            RE_LANG_MULTI.containsMatchIn(rawServerName) -> "Multi"
            else -> ""
        }

        val subTypeTag = when {
            RE_HARDSUB.containsMatchIn(rawServerName) -> "Hardsub"
            RE_SOFTSUB.containsMatchIn(rawServerName) -> "Softsub"
            else -> ""
        }

        var hostLabel = link.source
            .replace("GeoDailymotion", "Dailymotion", ignoreCase = true)
            .replace("OkRu", "Ok.ru", ignoreCase = true)
            .replace(RE_RES_CLEAN, "")
            .replace(RE_4K_CLEAN, "")
            .replace(RE_SQUARE_CLEAN, "")
            .replace(RE_ROUND_CLEAN, "")
            .replace(RE_ANGLE_CLEAN, "")
            .replace(Regex("""\bAX\b""", RegexOption.IGNORE_CASE), "")
            .trim()

        if (hostLabel.isEmpty() || hostLabel.equals(this.name, ignoreCase = true)) {
            hostLabel = rawServerName
                .substringAfter(" - ", rawServerName)
                .replace(RE_SQUARE_CLEAN, "")
                .replace(RE_ANGLE_CLEAN, "")
                .replace(Regex("""\b(?:Hardsub|Softsub|All\s*Sub|Multi\s*Sub|Indonesia|English|Player|AX|AK)\b""", RegexOption.IGNORE_CASE), "")
                .trim()
                .ifEmpty { "Server" }
        }

        val badgeParts = listOf(langTag, subTypeTag).filter { it.isNotEmpty() }
        return buildString {
            append(hostLabel)
            if (badgeParts.isNotEmpty()) {
                append(" [")
                append(badgeParts.joinToString(" • "))
                append("]")
            }
            if (providerSuffix.isNotEmpty() && !hostLabel.contains(providerSuffix, ignoreCase = true)) {
                append(" ($providerSuffix)")
            }
        }.trim()
    }

    private inner class LinkCollector(
        val scope: CoroutineScope,
        private val subtitleCallback: (SubtitleFile) -> Unit,
        private val callback: (ExtractorLink) -> Unit
    ) {
        val linkFound = AtomicBoolean(false)
        private val seenLinks = ConcurrentHashMap.newKeySet<String>()
        private val seenSubs = ConcurrentHashMap.newKeySet<String>()
        private val linkLock = Any()
        private val subLock = Any()

        fun emitSubtitle(sub: SubtitleFile) {
            if (!seenSubs.add(sub.url)) return
            synchronized(subLock) { subtitleCallback.invoke(sub) }
        }

        fun emit(link: ExtractorLink, rawServerName: String) {
            val cleanName = buildCleanServerName(link, rawServerName)
            val dedupeKey = "$cleanName|${link.quality}|${link.url}"
            if (!seenLinks.add(dedupeKey)) return

            linkFound.set(true)
            AnimeKillLogger.d("[Collector] Emitting '$cleanName' (${link.quality}p) -> ${link.url}")

            scope.launch {
                val renamed = newExtractorLink(
                    link.source,
                    cleanName,
                    link.url,
                    link.type
                ) {
                    this.referer = link.referer
                    this.quality = link.quality
                    this.headers = link.headers
                    this.extractorData = link.extractorData
                }
                synchronized(linkLock) {
                    callback.invoke(renamed)
                }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanData = data.removePrefix("$mainUrl/")
        val parts = cleanData.split("||")
        val slug = parts.getOrNull(0).orEmpty()
        val epNum = parts.getOrNull(1)?.toIntOrNull() ?: extractSlugAndEp(cleanData).second
        val refererUrl = parts.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "$mainUrl/$slug-episode-$epNum"
        val fallbackEmbed = parts.getOrNull(3).orEmpty().trim()

        if (slug.isEmpty()) return false

        val parserApiUrl = "$mainUrl/api/data/parser/$slug/$epNum"
        AnimeKillLogger.d("[LoadLinks] GET $parserApiUrl (referer=$refererUrl)")

        val rawJson = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
            runCatching { app.get(parserApiUrl, headers = apiHeaders(refererUrl)).text }.getOrNull()
        }.orEmpty()

        val parsed = tryParseJson<ParserApiResponse>(rawJson)
        fun serverDedupeKey(rawUrl: String): String {
            val cleaned = rawUrl.trim().replace("\\/", "/").replace("&amp;", "&")
            if (cleaned.contains("dailymotion.com", ignoreCase = true) ||
                cleaned.contains("dai.ly/", ignoreCase = true)
            ) {
                val dmId = RE_DM_ID.find(cleaned)?.groupValues?.get(1)
                if (!dmId.isNullOrEmpty()) return "dm:$dmId"
            }
            return cleaned.lowercase()
        }

        val rawServers = parsed?.data.orEmpty()
            .filter { !it.decodeUrl.isNullOrBlank() }
            .distinctBy { serverDedupeKey(it.decodeUrl!!) }

        val servers = rawServers.filterNot { item ->
            val u = item.decodeUrl!!.trim().lowercase()
            val isDead = DEAD_HOST_MARKERS.any { u.contains(it) } &&
                !u.contains(".m3u8") && !u.contains(".mp4")
            if (isDead) {
                AnimeKillLogger.d("[LoadLinks] Skipping unsupported/dead host: ${item.serverName} -> $u")
            }
            isDead
        }.toMutableList()

        val fallbackKey = if (fallbackEmbed.isNotEmpty()) serverDedupeKey(fallbackEmbed) else ""
        if (fallbackEmbed.isNotEmpty() &&
            servers.none { serverDedupeKey(it.decodeUrl.orEmpty()) == fallbackKey }
        ) {
            AnimeKillLogger.d("[LoadLinks] Adding RSC default embed: $fallbackEmbed")
            servers.add(0, ParserServerItem(serverName = "Default", decodeUrl = fallbackEmbed))
        }

        if (servers.isEmpty()) {
            AnimeKillLogger.w("[LoadLinks] Parser returned 0 servers (raw=${rawServers.size}, bodyLen=${rawJson.length}), checking episode page: $refererUrl")
            val epHtml = withTimeoutOrNull(NETWORK_TIMEOUT_MS) {
                runCatching { app.get(refererUrl, headers = htmlHeaders()).text }.getOrNull()
            }.orEmpty()

            val recoveredUrls = linkedSetOf<String>()
            val rsc = extractRscStream(epHtml)
            val host = Regex(""""video_host"\s*:\s*"([^"]+)"""").find(rsc)?.groupValues?.get(1).orEmpty().trim()
            val vPath = Regex(""""video_path"\s*:\s*"([^"]+)"""").find(rsc)?.groupValues?.get(1).orEmpty().trim()
            if (host.isNotEmpty() && vPath.isNotEmpty()) {
                recoveredUrls += "https://$host$vPath"
            }

            val embedRegex = Regex(
                """https?://(?:geo\.dailymotion\.com|www\.dailymotion\.com|dailymotion\.com|www\.youtube\.com/embed|ok\.ru/videoembed|rumble\.com/embed|odysee\.com/\$/embed)[^"'\s<>\\]+""",
                RegexOption.IGNORE_CASE
            )
            embedRegex.findAll(rsc + "\n" + epHtml).forEach { m ->
                recoveredUrls += m.value.replace("\\/", "/")
            }

            recoveredUrls.forEach { u ->
                servers += ParserServerItem(serverName = "Episode Embed", decodeUrl = u)
            }
            if (recoveredUrls.isNotEmpty()) {
                AnimeKillLogger.d("[LoadLinks] Recovered ${recoveredUrls.size} embed(s) from episode page")
            }
        }

        val semaphore = Semaphore(MAX_CONCURRENT_SOURCES)

        return coroutineScope {
            val collector = LinkCollector(this, subtitleCallback, callback)

            servers.map { item ->
                async {
                    semaphore.withPermit {
                        val serverName = item.serverName.orEmpty()
                        val embedUrl = item.decodeUrl!!.trim().replace("\\/", "/")
                        resolveServerEmbed(serverName, embedUrl, refererUrl, collector)
                    }
                }
            }.awaitAll()

            collector.linkFound.get()
        }
    }

    private suspend fun resolveServerEmbed(
        serverName: String,
        embedUrl: String,
        refererUrl: String,
        collector: LinkCollector
    ) {
        val emittedForServer = AtomicBoolean(false)
        val subCallback: (SubtitleFile) -> Unit = { collector.emitSubtitle(it) }
        val linkCallback: (ExtractorLink) -> Unit = { link ->
            emittedForServer.set(true)
            collector.emit(link, serverName)
        }

        try {
            when {
                embedUrl.contains("ok.ru", ignoreCase = true) ||
                    embedUrl.contains("odnoklassniki.ru", ignoreCase = true) -> {
                    AnimeKillLogger.d("[Resolve] Ok.ru ($serverName) -> $embedUrl")
                    withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                        AnimeKillOkRuExtractor().getUrl(embedUrl, refererUrl, subCallback, linkCallback)
                    }
                }

                embedUrl.contains("rumble.com", ignoreCase = true) -> {
                    AnimeKillLogger.d("[Resolve] Rumble ($serverName) -> $embedUrl")
                    withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                        AnimeKillRumbleExtractor().getUrl(embedUrl, refererUrl, subCallback, linkCallback)
                    }
                }

                embedUrl.contains("odysee.com", ignoreCase = true) -> {
                    AnimeKillLogger.d("[Resolve] Odysee ($serverName) -> $embedUrl")
                    withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                        AnimeKillOdyseeExtractor().getUrl(embedUrl, refererUrl, subCallback, linkCallback)
                    }
                }

                embedUrl.contains("dailymotion.com", ignoreCase = true) ||
                    embedUrl.contains("dai.ly/", ignoreCase = true) -> {
                    AnimeKillLogger.d("[Resolve] Dailymotion ($serverName) -> $embedUrl")
                    withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                        AnimeKillGeoDailymotionExtractor().resolveWithServerHint(
                            embedUrl,
                            serverName,
                            refererUrl,
                            subCallback,
                            linkCallback
                        )
                    }
                    if (!emittedForServer.get()) {
                        val dmId = RE_DM_ID.find(embedUrl)?.groupValues?.get(1)
                        val fallbackDm = if (dmId != null) {
                            "https://www.dailymotion.com/video/$dmId"
                        } else {
                            embedUrl.replace("/embed/video/", "/video/")
                        }
                        AnimeKillLogger.d("[Resolve] Dailymotion built-in fallback -> $fallbackDm")
                        withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                            loadExtractor(fallbackDm, mainUrl, subCallback, linkCallback)
                        }
                    }
                }

                DOOD_HOST_MARKERS.any { embedUrl.contains(it, ignoreCase = true) } -> {
                    AnimeKillLogger.d("[Resolve] Dood ($serverName) -> $embedUrl")
                    withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                        loadExtractor(embedUrl, refererUrl, subCallback, linkCallback)
                    }
                    if (!emittedForServer.get()) {
                        val doodId = RE_DOOD_ID.find(embedUrl)?.groupValues?.get(1)
                        if (doodId != null) {
                            val normalizedDood = "https://dood.la/e/$doodId"
                            AnimeKillLogger.d("[Resolve] Dood mirror fallback -> $normalizedDood")
                            withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                                loadExtractor(normalizedDood, refererUrl, subCallback, linkCallback)
                            }
                        }
                    }
                }

                embedUrl.startsWith("http") -> {
                    AnimeKillLogger.d("[Resolve] Generic Extractor ($serverName) -> $embedUrl")
                    withTimeoutOrNull(EXTRACTOR_TIMEOUT_MS) {
                        loadExtractor(embedUrl, refererUrl, subCallback, linkCallback)
                    }
                }
            }

            if (!emittedForServer.get()) {
                AnimeKillLogger.w("[Resolve] 0 links from '$serverName' -> $embedUrl")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            AnimeKillLogger.e("[Resolve] Failed for '$serverName' ($embedUrl): ${e.message}", e)
        }
    }
}

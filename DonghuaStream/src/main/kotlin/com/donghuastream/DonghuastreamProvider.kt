package com.donghuastream

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.select.Elements
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

open class DonghuastreamProvider : MainAPI() {
    override var mainUrl = "https://donghuastream.org"
    override var name = "DonghuaStream"
    override val hasMainPage = true
    override var lang = "zh"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
        "Referer" to mainUrl,
        "Origin" to mainUrl
    )

    // PRE-COMPILED REGEXES
    private val junkRegex = Regex("(?i)(English Sub|Multiple Subtitles|Multiple Subtitle|Subtitles|Good Sub|Download Link|Download Linl|\\(4K\\)|\\[4K\\]|\\(1080p\\)|\\[1080p\\]|4K|1080p|720p|Full Movie|Eps Full|Movie)")
    private val epJunkRegex = Regex("(?i)(Episode|Ep\\.?|Part|SP|Special|OVA|ONA)\\s*\\d+.*")
    private val nonAlphaNumericRegex = Regex("[^a-zA-Z0-9]")
    private val trailingDigitsRegex = Regex("""\d+$""")
    private val fullMovieRegex = Regex("""(?i)\bfull\b""")
    private val previewTagRegex = Regex("""(?i)\b(preview|pv|trailer|teaser)\b""")
    private val primaryEpRegex = Regex("""(?i)(?:Episode|Eps?|Ep\.)\s*(\d+(?:\s*[-~]\s*\d+)?)""")
    private val secondaryEpRegex = Regex("""(?i)\b(Part|SP|Special|OVA|ONA)\s*(\d+(?:\s*[-~]\s*\d+)?)""")
    private val rangeRegex = Regex("""\b(\d+[-~]\d+)\b""")
    private val digitsRegex = Regex("""\d+""")
    private val legacyAnimeUrlRegex = Regex("""^https?://(?:www\.)?donghuastream\.[a-z.]+(/anime/[^/?#]+/?)$""", RegexOption.IGNORE_CASE)
    private val videoIdRegex = Regex("""[?&]video=([a-zA-Z0-9_-]+)""")
    private val dmPathIdRegex = Regex("""(?:dailymotion\.com/(?:video|embed/video)/|geo\.dailymotion\.com/player\.html\?video=)([a-zA-Z0-9]+)""", RegexOption.IGNORE_CASE)
    private val okVideoIdRegex = Regex("""/video(?:embed)?/(\d+)""", RegexOption.IGNORE_CASE)
    private val okMidParamRegex = Regex("""[?&]mid=(\d+)""", RegexOption.IGNORE_CASE)
    private val qualityRegex = Regex("""(?i)(4K|1080p|720p|2160p|HD|SD)""")
    private val titleCleanRegex = Regex("(?i)\\s*(Episode|Eps?\\.?|Movie).*")

    // Robust Date Regexes
    private val dateRegex = Regex("""([a-zA-Z]{3,}\s+\d{1,2},\s+\d{4}|\d{1,2}\s+[a-zA-Z]{3,}\s+\d{4}|\d{4}-\d{2}-\d{2})""")
    private val isoDateRegex = Regex("""^\d{4}-\d{2}-\d{2}$""")
    private val shortMonthDateRegex = Regex("""^[A-Za-z]{3}\s+\d{1,2},\s+\d{4}$""")
    private val relativeDateRegex = Regex("""(?i)\d+\s+(mins?|hours?|days?|weeks?|months?|years?)\s+ago""")

    private enum class SourceOrigin {
        OPTION_MIRROR,
        FALLBACK_IFRAME
    }

    private data class StreamCandidate(
        val url: String,
        val label: String,
        val origin: SourceOrigin
    )

    private data class ParsedCard(
        val response: SearchResponse,
        val postId: String?,
        val isSeriesUrl: Boolean,
        val rawEpisodeTitle: String
    )

    private data class CachedLatestEpisode(
        val url: String,
        val rawTitle: String,
        val posterUrl: String?,
        val postId: String?,
        val seriesTitleKey: String
    )

    private data class PreFetchedSidebar(
        val target: CachedLatestEpisode,
        val episodes: List<Episode>
    )

    // Layer 1 + Option B in-memory latest-episode cache
    private val latestEpByPostId = ConcurrentHashMap<String, CachedLatestEpisode>()
    private val latestEpBySeriesUrl = ConcurrentHashMap<String, CachedLatestEpisode>()
    private val latestEpByTitleKey = ConcurrentHashMap<String, CachedLatestEpisode>()
    private val homeSyncMutex = Mutex()
    @Volatile
    private var lastHomeSyncMs = 0L
    private val homeSyncTtlMs = 5 * 60 * 1000L

    private fun normalizeUrl(rawUrl: String): String {
        val fixed = httpsify(fixUrl(rawUrl)).trim().substringBefore('#')
        return if (fixed.contains('?')) fixed else fixed.trimEnd('/') + "/"
    }

    private fun isSeriesUrl(url: String): Boolean {
        return url.contains("/anime/") && !url.endsWith("/anime/") && !url.contains("?")
    }

    private fun normalizeTitleKey(name: String): String {
        return name.replace(junkRegex, "")
            .replace(epJunkRegex, "")
            .replace(nonAlphaNumericRegex, "")
            .lowercase()
    }

    private fun cleanSeriesTitle(raw: String): String {
        return raw.replace(junkRegex, "")
            .replace(titleCleanRegex, "")
            .trim()
    }

    private fun extractPreviewTag(text: String): String? {
        val raw = previewTagRegex.find(text)?.groupValues?.get(1) ?: return null
        return when (raw.lowercase()) {
            "pv" -> "PV"
            "preview" -> "Preview"
            "trailer" -> "Trailer"
            "teaser" -> "Teaser"
            else -> raw.replaceFirstChar { it.uppercase() }
        }
    }

    private fun isPreviewEpisode(ep: Episode): Boolean {
        return ep.name?.let { previewTagRegex.containsMatchIn(it) } == true
    }

    private fun formatEpSummary(ep: Episode): String {
        return "ep=${ep.episode} name='${ep.name}' date='${ep.description}' url='${ep.data}'"
    }

    private fun cacheHomeDocument(homeDoc: Document) {
        val latestContainer = homeDoc.selectFirst("div.bixbox:has(.releases.latesthome)")
            ?: homeDoc.select(".bixbox").find {
                val headerTitle = it.selectFirst("h2, h3, .moxhead, .sec-title")?.text() ?: ""
                headerTitle.contains("Latest", ignoreCase = true) || headerTitle.contains("Recent", ignoreCase = true)
            }
        val hotContainer = homeDoc.selectFirst("div.bixbox:has(.releases.hothome)")

        val articles = buildList {
            latestContainer?.select("article")?.let { addAll(it) }
            hotContainer?.select("article")?.let { addAll(it) }
        }

        val seenPostIds = HashSet<String>()
        val seenTitleKeys = HashSet<String>()

        for (article in articles) {
            val card = article.toParsedCard() ?: continue
            if (card.isSeriesUrl) continue

            val titleKey = normalizeTitleKey(card.response.name)
            val cached = CachedLatestEpisode(
                url = card.response.url,
                rawTitle = card.rawEpisodeTitle,
                posterUrl = card.response.posterUrl,
                postId = card.postId,
                seriesTitleKey = titleKey
            )

            if (card.postId != null && seenPostIds.add(card.postId)) {
                latestEpByPostId[card.postId] = cached
            }
            if (titleKey.isNotBlank() && seenTitleKeys.add(titleKey)) {
                latestEpByTitleKey[titleKey] = cached
            }
        }

        lastHomeSyncMs = System.currentTimeMillis()
        DonghuastreamLogger.d(
            "[HOME_CACHE] synced latestContainer=${latestContainer != null} hotContainer=${hotContainer != null} " +
                "articles=${articles.size} cachedPostIds=${seenPostIds.size} cachedTitles=${seenTitleKeys.size}"
        )
    }

    private suspend fun ensureFreshHomeCache() {
        val now = System.currentTimeMillis()
        val ageMs = now - lastHomeSyncMs
        if (ageMs < homeSyncTtlMs && latestEpByPostId.isNotEmpty()) {
            DonghuastreamLogger.d("[HOME_CACHE] hit ageMs=$ageMs postIds=${latestEpByPostId.size}")
            return
        }

        homeSyncMutex.withLock {
            val lockedAge = System.currentTimeMillis() - lastHomeSyncMs
            if (lockedAge < homeSyncTtlMs && latestEpByPostId.isNotEmpty()) {
                return
            }
            DonghuastreamLogger.d("[HOME_CACHE] fetching $mainUrl/ (stale ageMs=$lockedAge)")
            val homeDoc = withTimeoutOrNull(12_000L) {
                try {
                    val headers = defaultHeaders + mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache")
                    app.get("$mainUrl/", headers = headers, cacheTime = 0).document
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DonghuastreamLogger.e("[HOME_CACHE] fetch failed: ${e.javaClass.simpleName}: ${e.message}", e)
                    null
                }
            }
            if (homeDoc != null) {
                cacheHomeDocument(homeDoc)
            } else {
                DonghuastreamLogger.w("[HOME_CACHE] homeDoc null/timeout")
            }
        }
    }

    override val mainPage = mainPageOf(
        "anime/?status=&type=&order=update&page=" to "Recently Updated",
        "special_edition" to "Special Edition"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        DonghuastreamLogger.d("[MAIN_PAGE] page=$page name='${request.name}' data='${request.data}'")
        if (request.name == "Special Edition") {
            val combinedResults = coroutineScope {
                val movieDeferred = async {
                    try {
                        app.get("$mainUrl${if (page == 1) "" else "/pagg/$page"}/?s=movie", headers = defaultHeaders, cacheTime = 0).document
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        DonghuastreamLogger.e("[MAIN_PAGE] special movie fetch failed", e)
                        null
                    }
                }
                val specialDeferred = async {
                    try {
                        app.get("$mainUrl${if (page == 1) "" else "/pagg/$page"}/?s=special", headers = defaultHeaders, cacheTime = 0).document
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        DonghuastreamLogger.e("[MAIN_PAGE] special query fetch failed", e)
                        null
                    }
                }

                val movieResults = movieDeferred.await()?.select("div.listupd article")?.mapNotNull { it.toSearchResult() } ?: emptyList()
                val specialResults = specialDeferred.await()?.select("div.listupd article")?.mapNotNull { it.toSearchResult() } ?: emptyList()

                (movieResults + specialResults).distinctBy { it.url }
            }

            return newHomePageResponse(
                list = HomePageList(request.name, combinedResults, isHorizontalImages = false),
                hasNext = combinedResults.isNotEmpty()
            )
        }

        val home = if (page == 1) {
            coroutineScope {
                val headers = defaultHeaders + mapOf("Cache-Control" to "no-cache", "Pragma" to "no-cache")
                val homeDocDeferred = async {
                    try {
                        app.get("$mainUrl/", headers = headers, cacheTime = 0).document
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        DonghuastreamLogger.e("[MAIN_PAGE] home fetch failed", e)
                        null
                    }
                }
                val dirDocDeferred = async {
                    try {
                        app.get("$mainUrl/${request.data}1", headers = headers, cacheTime = 0).document
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        DonghuastreamLogger.e("[MAIN_PAGE] dir page 1 fetch failed", e)
                        null
                    }
                }

                val homeDoc = homeDocDeferred.await()
                val dirDoc = dirDocDeferred.await()

                if (homeDoc != null) {
                    cacheHomeDocument(homeDoc)
                }

                val latestContainer = homeDoc?.selectFirst("div.bixbox:has(.releases.latesthome)")
                    ?: homeDoc?.select(".bixbox")?.find {
                        val headerTitle = it.selectFirst("h2, h3, .moxhead, .sec-title")?.text() ?: ""
                        headerTitle.contains("Latest", ignoreCase = true) || headerTitle.contains("Recent", ignoreCase = true)
                    }

                val homeCards = latestContainer?.select("article")?.mapNotNull { it.toParsedCard() } ?: emptyList()
                val dirCards = dirDoc?.select("div.listupd article")?.mapNotNull { it.toParsedCard() } ?: emptyList()

                val dirByPostId = dirCards.filter { it.isSeriesUrl && it.postId != null }.associateBy { it.postId!! }
                val dirByTitle = dirCards.filter { it.isSeriesUrl }.associateBy { normalizeTitleKey(it.response.name) }

                val resolvedHome = homeCards.map { card ->
                    if (card.isSeriesUrl) {
                        card
                    } else {
                        val matchedSeries = card.postId?.let { dirByPostId[it] }
                            ?: dirByTitle[normalizeTitleKey(card.response.name)]

                        if (matchedSeries != null) {
                            latestEpBySeriesUrl[matchedSeries.response.url] = CachedLatestEpisode(
                                url = card.response.url,
                                rawTitle = card.rawEpisodeTitle,
                                posterUrl = card.response.posterUrl,
                                postId = card.postId,
                                seriesTitleKey = normalizeTitleKey(card.response.name)
                            )
                            matchedSeries
                        } else {
                            card
                        }
                    }
                }

                val finalList = (resolvedHome + dirCards)
                    .distinctBy { it.postId ?: normalizeTitleKey(it.response.name) }
                    .map { it.response }

                DonghuastreamLogger.d(
                    "[MAIN_PAGE] p1 homeCards=${homeCards.size} dirCards=${dirCards.size} " +
                        "mappedSeriesUrls=${latestEpBySeriesUrl.size} final=${finalList.size}"
                )
                finalList
            }
        } else {
            try {
                app.get("$mainUrl/${request.data}$page", headers = defaultHeaders, cacheTime = 0)
                    .document.select("div.listupd article")
                    .mapNotNull { it.toSearchResult() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DonghuastreamLogger.e("[MAIN_PAGE] page $page fetch failed", e)
                emptyList()
            }
        }

        return newHomePageResponse(
            list = HomePageList(request.name, home, isHorizontalImages = false),
            hasNext = home.isNotEmpty()
        )
    }

    private fun Element.toParsedCard(): ParsedCard? {
        val aTag = this.selectFirst("div.bsx > a, a[href]") ?: return null

        val seriesTitle = this.selectFirst(".tt")?.ownText()?.trim()?.takeIf { it.isNotBlank() }
            ?: aTag.attr("title").trim().takeIf { it.isNotBlank() }
            ?: this.selectFirst(".tt h2, h2, h3, h4")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: aTag.text().trim().takeIf { it.isNotBlank() }
            ?: return null

        val rawEpisodeTitle = aTag.attr("title").trim().takeIf { it.isNotBlank() }
            ?: this.selectFirst(".tt h2, h2, h3, h4")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: seriesTitle

        val rawHref = fixUrlNull(aTag.attr("href")) ?: return null
        val href = normalizeUrl(rawHref)
        val posterUrl = fixUrlNull(this.getImageAttr())
        val postId = aTag.attr("rel").trim().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }

        val response = newMovieSearchResponse(seriesTitle, href, TvType.Anime) {
            this.posterUrl = posterUrl
        }

        return ParsedCard(
            response = response,
            postId = postId,
            isSeriesUrl = isSeriesUrl(href),
            rawEpisodeTitle = rawEpisodeTitle
        )
    }

    private fun Element.toSearchResult(): SearchResponse? = toParsedCard()?.response

    private fun Element.getImageAttr(): String? {
        val img = if (this.tagName() == "img") this else selectFirst("img")
        val candidates = listOfNotNull(
            attr("data-src"),
            attr("data-lazy-src"),
            img?.attr("data-src"),
            img?.attr("data-lazy-src"),
            attr("src"),
            img?.attr("src")
        )
        return candidates
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() && !it.startsWith("data:", ignoreCase = true) }
    }

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val results = (1..3).map { page ->
            async {
                try {
                    val url = "$mainUrl/pagg/$page/?s=$encoded"
                    app.get(url, headers = defaultHeaders).document
                        .select("div.listupd article")
                        .mapNotNull { it.toSearchResult() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DonghuastreamLogger.e("[SEARCH] query='$query' page=$page failed", e)
                    emptyList()
                }
            }
        }.awaitAll().flatten().distinctBy { it.url }

        DonghuastreamLogger.d("[SEARCH] query='$query' total=${results.size} urls=${results.take(3).map { it.url }}")
        results
    }

    private fun getEpisodesElements(document: Document): Elements {
        return document.select("table tbody tr:not(:has(th)), div.episodelist ul li, div.eplister ul li, ul.eplister li, .ep_list li, .episodelist li, .eplister li, #episodelist li, .lsteps li, .list1 li").takeIf { it.isNotEmpty() }
            ?: document.select("div.episodelist a[href], div.eplister a[href], .ep_list a[href], .episodelist a[href], .eplister a[href], #episodelist a[href], .lsteps a[href], .list1 a[href]")
    }

    private fun isEpisodePage(document: Document): Boolean {
        return document.selectFirst(
            "article[itemtype$=Episode], div.megavid, div.video-content, select.mirror, div.naveps, div.single-info, #singlepisode"
        ) != null
    }

    private fun extractSeriesPostId(document: Document): String? {
        return listOfNotNull(
            document.selectFirst(".bookmark[data-id]")?.attr("data-id"),
            document.selectFirst("input#comment_post_ID")?.attr("value"),
            document.selectFirst("article[id^=post-]")?.id()?.removePrefix("post-")
        ).map { it.trim() }
            .firstOrNull { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun extractEpisodePageDate(document: Document): String? {
        val visibleDate = document.selectFirst(".lm .year .updated, .updated, time[itemprop=datePublished]")?.text()?.trim()
        if (!visibleDate.isNullOrBlank()) return visibleDate

        val metaPublished = document.selectFirst("meta[property=article:published_time]")?.attr("content")?.trim()
        if (!metaPublished.isNullOrBlank()) {
            dateRegex.find(metaPublished)?.value?.trim()?.let { return it }
        }

        val yearText = document.selectFirst(".lm .year")?.text().orEmpty()
        return dateRegex.find(yearText)?.value?.trim()
            ?: relativeDateRegex.find(yearText)?.value?.trim()
    }

    // NOTE: Preview pages often self-link "All Episodes"/breadcrumbs and only link `/anime/<slug>/` on
    // legacy `.co.in`; rewritten slugs may still 404 if `.org` added a suffix (e.g. `renegade-immortal1`).
    private fun extractSeriesUrl(document: Document, currentUrl: String): String? {
        val rootUrl = normalizeUrl(mainUrl)
        val candidates = buildList {
            addAll(document.select(".naveps .nvsc a[href]"))
            addAll(document.select("#singlepisode .headlist a[href]"))
            addAll(document.select(".lm .year a[href*=/anime/]"))
            addAll(document.select("div.ts-breadcrumb a[href]"))
        }

        val canonicalAnime = candidates.firstNotNullOfOrNull { el ->
            val h = el.attr("href").trim()
            if (h.isBlank()) return@firstNotNullOfOrNull null
            val norm = normalizeUrl(h)
            if (norm != currentUrl && norm.startsWith(rootUrl) && isSeriesUrl(norm)) norm else null
        }
        if (canonicalAnime != null) return canonicalAnime

        val legacyRewrittenAnime = document.select("a[href*=/anime/]").firstNotNullOfOrNull { el ->
            val h = el.attr("href").trim()
            val match = legacyAnimeUrlRegex.find(h) ?: return@firstNotNullOfOrNull null
            val rewritten = normalizeUrl(rootUrl.trimEnd('/') + match.groupValues[1])
            if (rewritten != currentUrl && isSeriesUrl(rewritten)) rewritten else null
        }
        if (legacyRewrittenAnime != null) return legacyRewrittenAnime

        return document.select("div.ts-breadcrumb a[href]").asReversed().firstNotNullOfOrNull { el ->
            val h = el.attr("href").trim()
            if (h.isBlank()) return@firstNotNullOfOrNull null
            val norm = normalizeUrl(h)
            if (norm != currentUrl &&
                norm != rootUrl &&
                norm.startsWith(rootUrl) &&
                !norm.endsWith("/anime/") &&
                !norm.endsWith("/movie/") &&
                !norm.endsWith("/series/")
            ) norm else null
        }
    }

    // NOTE: Resolves cached latest episode by seriesUrl or slug key (`renegade-immortal1` -> `renegadeimmortal`)
    // so `loadInternal` can fetch the series page and latest episode sidebar concurrently.
    private fun findPreFetchCachedLatest(seriesUrl: String): CachedLatestEpisode? {
        latestEpBySeriesUrl[seriesUrl]?.let { return it }
        val slug = seriesUrl.substringAfter("/anime/", "").substringBefore('/').trim()
        if (slug.isBlank()) return null

        val slugKey = normalizeTitleKey(slug)
        latestEpByTitleKey[slugKey]?.let { return it }

        val trimmedSlugKey = slugKey.replace(trailingDigitsRegex, "")
        if (trimmedSlugKey.isNotBlank() && trimmedSlugKey != slugKey) {
            latestEpByTitleKey[trimmedSlugKey]?.let { return it }
        }
        return null
    }

    private fun findCachedLatestEntry(
        seriesPostId: String?,
        canonicalUrl: String,
        title: String
    ): CachedLatestEpisode? {
        return seriesPostId?.let { latestEpByPostId[it] }
            ?: latestEpBySeriesUrl[canonicalUrl]
            ?: normalizeTitleKey(title).takeIf { it.isNotBlank() }?.let { key ->
                latestEpByTitleKey[key]?.takeIf { candidate ->
                    seriesPostId == null || candidate.postId == null || candidate.postId == seriesPostId
                }
            }
    }

    private suspend fun fetchStandaloneEpisodeExtras(cached: CachedLatestEpisode): List<Episode> {
        DonghuastreamLogger.d(
            "[SIDEBAR_PROBE] start url='${cached.url}' postId=${cached.postId} rawTitle='${cached.rawTitle}'"
        )
        val fallbackEp = buildEpisode(
            href = cached.url,
            rawTitle = cached.rawTitle,
            posterUrl = cached.posterUrl ?: "",
            extractedDate = null
        )

        var fetchError: Throwable? = null
        val startMs = System.currentTimeMillis()
        val epDoc = withTimeoutOrNull(15_000L) {
            try {
                app.get(cached.url, headers = defaultHeaders, cacheTime = 0).document
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fetchError = e
                null
            }
        }
        val elapsedMs = System.currentTimeMillis() - startMs

        if (epDoc == null) {
            if (fetchError != null) {
                DonghuastreamLogger.e(
                    "[SIDEBAR_PROBE] FAILED in ${elapsedMs}ms for '${cached.url}': ${fetchError?.javaClass?.simpleName}: ${fetchError?.message}",
                    fetchError
                )
            } else {
                DonghuastreamLogger.w("[SIDEBAR_PROBE] TIMEOUT (>15000ms) for '${cached.url}'")
            }
            return listOf(fallbackEp)
        }

        val rawElements = getEpisodesElements(epDoc)
        val sidebarEpisodes = parseEpisodes(rawElements)
        DonghuastreamLogger.d(
            "[SIDEBAR_PROBE] fetched in ${elapsedMs}ms htmlLen=${epDoc.html().length} " +
                "rawElements=${rawElements.size} parsedSidebar=${sidebarEpisodes.size} " +
                "top3=${sidebarEpisodes.takeLast(3).map(::formatEpSummary)}"
        )

        val epBadge = epDoc.selectFirst(".lm .year, .single-info .spe")?.text()?.trim().orEmpty()
        val epRawTitle = listOf(
            epBadge,
            epDoc.selectFirst("h1.entry-title")?.text()?.trim().orEmpty().ifBlank { cached.rawTitle }
        ).filter { it.isNotBlank() }.joinToString(" — ")

        val epPoster = epDoc.selectFirst(".tb img, .single-info .thumb img")?.getImageAttr()?.let(::fixUrlNull)
            ?: epDoc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?: cached.posterUrl
            ?: ""
        val epDate = extractEpisodePageDate(epDoc)

        val currentEp = buildEpisode(
            href = cached.url,
            rawTitle = epRawTitle,
            posterUrl = epPoster,
            extractedDate = epDate
        )

        val merged = mergeEpisodes(sidebarEpisodes, listOf(currentEp), preferExtrasMetadata = false)
        DonghuastreamLogger.d(
            "[SIDEBAR_PROBE] done merged=${merged.size} last3=${merged.takeLast(3).map(::formatEpSummary)}"
        )
        return merged
    }

    // NOTE: `preferExtrasMetadata = true` upgrades stale series `Preview` entries when the full episode
    // releases; deduplication keys on `(episode, isPreview)` so separate PV and episode URLs coexist.
    private fun mergeEpisodes(
        primary: List<Episode>,
        extras: List<Episode>,
        preferExtrasMetadata: Boolean = false
    ): List<Episode> {
        if (extras.isEmpty()) return primary

        val merged = primary.toMutableList()
        val indexByUrl = HashMap<String, Int>(merged.size)
        val seenEpisodeKeys = HashSet<Pair<Int, Boolean>>(merged.size)

        merged.forEachIndexed { idx, ep ->
            indexByUrl[normalizeUrl(ep.data)] = idx
            ep.episode?.let { seenEpisodeKeys.add(it to isPreviewEpisode(ep)) }
        }

        val missing = mutableListOf<Episode>()
        var upgradedCount = 0
        var skippedDupCount = 0

        for (ep in extras) {
            val normUrl = normalizeUrl(ep.data)
            val existingIdx = indexByUrl[normUrl]
            if (existingIdx != null) {
                if (preferExtrasMetadata && existingIdx >= 0) {
                    val oldEp = merged[existingIdx]
                    merged[existingIdx] = ep
                    oldEp.episode?.let { seenEpisodeKeys.remove(it to isPreviewEpisode(oldEp)) }
                    ep.episode?.let { seenEpisodeKeys.add(it to isPreviewEpisode(ep)) }
                    upgradedCount++
                } else {
                    skippedDupCount++
                }
                continue
            }

            val epKey = ep.episode?.let { it to isPreviewEpisode(ep) }
            if (epKey != null && epKey in seenEpisodeKeys) {
                skippedDupCount++
                DonghuastreamLogger.d("[MERGE] skipped duplicate key=$epKey (${formatEpSummary(ep)})")
                continue
            }

            indexByUrl[normUrl] = -1
            if (epKey != null) seenEpisodeKeys.add(epKey)
            missing.add(ep)
        }

        if (missing.isNotEmpty()) {
            missing.sortBy { it.episode ?: Int.MAX_VALUE }
            merged.addAll(missing)
        }

        DonghuastreamLogger.d(
            "[MERGE] primary=${primary.size} extras=${extras.size} preferExtras=$preferExtrasMetadata " +
                "added=${missing.size} upgraded=$upgradedCount skipped=$skippedDupCount total=${merged.size}"
        )
        return merged
    }

    override suspend fun load(url: String): LoadResponse {
        return loadInternal(normalizeUrl(url), allowRedirect = true, extraEpisodes = emptyList())
    }

    private suspend fun tryLoadSeriesFromCandidate(
        candidateUrl: String,
        combinedExtras: List<Episode>
    ): LoadResponse? {
        return try {
            DonghuastreamLogger.d("[REDIRECT] probing candidate seriesUrl='$candidateUrl'")
            val candidateDoc = app.get(candidateUrl, headers = defaultHeaders, cacheTime = 0).document
            if (isEpisodePage(candidateDoc)) {
                DonghuastreamLogger.w("[REDIRECT] candidate '$candidateUrl' resolved to episode page; skipping")
                return null
            }

            val docTitle = candidateDoc.selectFirst("h1.entry-title")?.text()?.trim().orEmpty()
            val seriesEpisodes = parseEpisodes(getEpisodesElements(candidateDoc))
            DonghuastreamLogger.d(
                "[REDIRECT] candidate '$candidateUrl' docTitle='$docTitle' seriesEpisodes=${seriesEpisodes.size}"
            )
            if (docTitle.isBlank() && seriesEpisodes.isEmpty()) return null

            buildSeriesResponseFromDocument(
                document = candidateDoc,
                requestedUrl = candidateUrl,
                extraEpisodes = combinedExtras,
                alreadyProbedEpisodeUrls = combinedExtras.mapTo(HashSet()) { normalizeUrl(it.data) },
                preFetchedSidebar = null
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            DonghuastreamLogger.w(
                "[REDIRECT] candidate '$candidateUrl' failed: ${e.javaClass.simpleName}: ${e.message}"
            )
            null
        }
    }

    private suspend fun loadInternal(
        url: String,
        allowRedirect: Boolean,
        extraEpisodes: List<Episode>
    ): LoadResponse {
        val isTargetSeries = isSeriesUrl(url)
        DonghuastreamLogger.d(
            "[LOAD] start url='$url' isTargetSeries=$isTargetSeries allowRedirect=$allowRedirect extraEpisodes=${extraEpisodes.size}"
        )

        if (!allowRedirect || isTargetSeries) {
            ensureFreshHomeCache()
        }

        val preCachedLatest = if (isTargetSeries && extraEpisodes.isEmpty()) {
            findPreFetchCachedLatest(url)
        } else {
            null
        }
        DonghuastreamLogger.d(
            "[LOAD] preCachedLatest=${preCachedLatest?.let { "HIT(url='${it.url}', postId=${it.postId}, key='${it.seriesTitleKey}')" } ?: "MISS"}"
        )

        val (document, preFetchedSidebar) = coroutineScope {
            val docDeferred = async {
                app.get(url, headers = defaultHeaders, cacheTime = 0).document
            }
            val preProbeDeferred = if (preCachedLatest != null) {
                async {
                    PreFetchedSidebar(
                        target = preCachedLatest,
                        episodes = fetchStandaloneEpisodeExtras(preCachedLatest)
                    )
                }
            } else {
                null
            }

            docDeferred.await() to preProbeDeferred?.await()
        }

        val epPageMatch = isEpisodePage(document)
        DonghuastreamLogger.d(
            "[LOAD] fetched '$url' htmlLen=${document.html().length} isEpisodePage=$epPageMatch " +
                "h1='${document.selectFirst("h1.entry-title")?.text()?.trim()}'"
        )

        if (epPageMatch) {
            val epBadge = document.selectFirst(".lm .year, .single-info .spe")?.text()?.trim().orEmpty()
            val rawH1 = document.selectFirst("h1.entry-title")?.text()?.trim() ?: ""
            val epRawTitle = listOf(epBadge, rawH1).filter { it.isNotBlank() }.joinToString(" — ")
            val epPoster = document.selectFirst(".tb img, .single-info .thumb img")?.getImageAttr()?.let(::fixUrlNull)
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
                ?: ""
            val epDate = extractEpisodePageDate(document)

            val currentEpisode = buildEpisode(
                href = url,
                rawTitle = epRawTitle,
                posterUrl = epPoster,
                extractedDate = epDate
            )
            val rawSidebarEls = getEpisodesElements(document)
            val sidebarEpisodes = parseEpisodes(rawSidebarEls)
            val combinedExtras = mergeEpisodes(
                sidebarEpisodes,
                listOf(currentEpisode) + extraEpisodes,
                preferExtrasMetadata = false
            )

            // NOTE: `partOfSeries` on preview pages holds the full episode string; fall back to `search`
            // then `combinedExtras` directly if the rewritten series slug 404s.
            val rawPartOfSeries = document.selectFirst(".single-info .infox h2[itemprop=partOfSeries]")?.text()?.trim().orEmpty()
            val title = cleanSeriesTitle(rawPartOfSeries).ifBlank {
                cleanSeriesTitle(rawH1).ifBlank { rawH1 }
            }
            val description = document.selectFirst(".single-info .desc")?.text()?.trim()

            DonghuastreamLogger.d(
                "[LOAD_EP] title='$title' rawPartOfSeries='$rawPartOfSeries' currentEp=(${formatEpSummary(currentEpisode)}) " +
                    "rawSidebarEls=${rawSidebarEls.size} combinedExtras=${combinedExtras.size} " +
                    "last3=${combinedExtras.takeLast(3).map(::formatEpSummary)}"
            )

            if (allowRedirect) {
                val triedSeriesUrls = HashSet<String>()
                val primarySeriesUrl = extractSeriesUrl(document, url)
                DonghuastreamLogger.d("[LOAD_EP] extractSeriesUrl='$primarySeriesUrl'")
                if (!primarySeriesUrl.isNullOrBlank() && primarySeriesUrl != url && triedSeriesUrls.add(primarySeriesUrl)) {
                    tryLoadSeriesFromCandidate(primarySeriesUrl, combinedExtras)?.let { return it }
                }

                val targetTitleKey = normalizeTitleKey(title)
                if (targetTitleKey.isNotBlank()) {
                    val searchedSeriesUrl = withTimeoutOrNull(10_000L) {
                        try {
                            search(title).firstOrNull { result ->
                                val norm = normalizeUrl(result.url)
                                isSeriesUrl(norm) && normalizeTitleKey(result.name) == targetTitleKey
                            }?.url?.let(::normalizeUrl)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            DonghuastreamLogger.e("[LOAD_EP] search fallback failed for '$title'", e)
                            null
                        }
                    }
                    DonghuastreamLogger.d("[LOAD_EP] search fallback seriesUrl='$searchedSeriesUrl'")
                    if (!searchedSeriesUrl.isNullOrBlank() &&
                        searchedSeriesUrl != url &&
                        triedSeriesUrls.add(searchedSeriesUrl)
                    ) {
                        tryLoadSeriesFromCandidate(searchedSeriesUrl, combinedExtras)?.let { return it }
                    }
                }
            }

            if (combinedExtras.size > 1 || sidebarEpisodes.isNotEmpty()) {
                DonghuastreamLogger.d(
                    "[LOAD_EP] returning TvSeriesLoadResponse url='$url' episodes=${combinedExtras.size} " +
                        "last2=${combinedExtras.takeLast(2).map(::formatEpSummary)}"
                )
                return newTvSeriesLoadResponse(title, url, TvType.Anime, combinedExtras) {
                    this.posterUrl = epPoster
                    this.plot = description
                }
            }

            DonghuastreamLogger.w("[LOAD_EP] returning single AnimeMovie fallback url='$url'")
            return newMovieLoadResponse(title, url, TvType.AnimeMovie, url) {
                this.posterUrl = epPoster
                this.plot = description
            }
        }

        val alreadyProbedUrls = extraEpisodes.mapTo(HashSet()) { normalizeUrl(it.data) }
        return buildSeriesResponseFromDocument(
            document = document,
            requestedUrl = url,
            extraEpisodes = extraEpisodes,
            alreadyProbedEpisodeUrls = alreadyProbedUrls,
            preFetchedSidebar = preFetchedSidebar
        )
    }

    private suspend fun buildSeriesResponseFromDocument(
        document: Document,
        requestedUrl: String,
        extraEpisodes: List<Episode>,
        alreadyProbedEpisodeUrls: Set<String>,
        preFetchedSidebar: PreFetchedSidebar?
    ): LoadResponse {
        val rootUrl = normalizeUrl(mainUrl)
        val canonicalUrl = document.selectFirst("link[rel=canonical]")
            ?.attr("href")
            ?.takeIf { it.isNotBlank() }
            ?.let(::normalizeUrl)
            ?.takeIf { it.startsWith(rootUrl) && isSeriesUrl(it) }
            ?: requestedUrl

        val title = document.selectFirst("h1.entry-title")?.text()?.trim() ?: ""
        val poster = document.selectFirst("div.ime img, div.thumb img")?.getImageAttr()?.let(::fixUrlNull)
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?: ""
        val description = document.selectFirst("div.synp div.entry-content, div.entry-content")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("div.desc")?.text()?.trim()?.takeIf { it.isNotBlank() }
        val type = document.selectFirst(".spe")?.text() ?: ""
        val isMovieType = type.contains("Movie", ignoreCase = true)

        val seriesPostId = extractSeriesPostId(document)
        val rawSeriesEls = getEpisodesElements(document)
        val seriesEpisodes = parseEpisodes(rawSeriesEls)

        DonghuastreamLogger.d(
            "[SERIES] title='$title' canonical='$canonicalUrl' postId=$seriesPostId " +
                "rawSeriesEls=${rawSeriesEls.size} parsedSeriesEps=${seriesEpisodes.size} " +
                "last2Series=${seriesEpisodes.takeLast(2).map(::formatEpSummary)}"
        )

        var episodes = mergeEpisodes(seriesEpisodes, extraEpisodes, preferExtrasMetadata = true)

        // NOTE: Series `div.eplister` caches lag behind episode `#singlepisode` sidebars, so always
        // merge the latest episode's live sidebar (via parallel pre-fetch or cold-cache fallback) to
        // catch unindexed next-episode previews.
        val cachedLatest = findCachedLatestEntry(seriesPostId, canonicalUrl, title)
        val verifiedPreFetched = preFetchedSidebar?.takeIf { pref ->
            val hasBothPostIds = seriesPostId != null && pref.target.postId != null
            if (hasBothPostIds) {
                seriesPostId == pref.target.postId
            } else {
                normalizeTitleKey(title) == pref.target.seriesTitleKey ||
                    latestEpBySeriesUrl[canonicalUrl]?.url == pref.target.url
            }
        }

        DonghuastreamLogger.d(
            "[SERIES] cachedLatest=${cachedLatest?.url} preFetched=${preFetchedSidebar?.target?.url} " +
                "verifiedPreFetched=${verifiedPreFetched != null}"
        )

        if (verifiedPreFetched != null) {
            episodes = mergeEpisodes(episodes, verifiedPreFetched.episodes, preferExtrasMetadata = true)
        } else {
            val probeUrl = cachedLatest?.url ?: episodes.lastOrNull()?.data
            val alreadyProbed = probeUrl != null && normalizeUrl(probeUrl) in alreadyProbedEpisodeUrls
            DonghuastreamLogger.d("[SERIES] sequential probeUrl='$probeUrl' alreadyProbed=$alreadyProbed")

            if (probeUrl != null && !alreadyProbed) {
                val probeTarget = cachedLatest ?: CachedLatestEpisode(
                    url = probeUrl,
                    rawTitle = episodes.lastOrNull()?.name ?: title,
                    posterUrl = episodes.lastOrNull()?.posterUrl ?: poster,
                    postId = seriesPostId,
                    seriesTitleKey = normalizeTitleKey(title)
                )
                val standaloneExtras = fetchStandaloneEpisodeExtras(probeTarget)
                episodes = mergeEpisodes(episodes, standaloneExtras, preferExtrasMetadata = true)
            }
        }

        DonghuastreamLogger.d(
            "[SERIES] FINAL title='$title' canonical='$canonicalUrl' totalEpisodes=${episodes.size} " +
                "last3=${episodes.takeLast(3).map(::formatEpSummary)}"
        )

        return if (!isMovieType || episodes.size > 1) {
            newTvSeriesLoadResponse(title, canonicalUrl, TvType.Anime, episodes) {
                this.posterUrl = poster
                this.plot = description
            }
        } else {
            val href = episodes.firstOrNull()?.data ?: canonicalUrl
            newMovieLoadResponse(title, canonicalUrl, TvType.AnimeMovie, href) {
                this.posterUrl = poster
                this.plot = description
            }
        }
    }

    private fun buildEpisode(
        href: String,
        rawTitle: String,
        posterUrl: String,
        extractedDate: String?
    ): Episode {
        val previewTag = extractPreviewTag(rawTitle)
        val isFullMovie = rawTitle.contains("Full Movie", ignoreCase = true) ||
            rawTitle.contains("Eps Full", ignoreCase = true) ||
            fullMovieRegex.containsMatchIn(rawTitle)

        val primaryMatch = primaryEpRegex.find(rawTitle)?.groupValues?.get(1)?.trim()
        val secondaryMatch = if (primaryMatch == null) secondaryEpRegex.find(rawTitle) else null

        var episodeNum: Int? = null
        val epName: String

        if (isFullMovie && primaryMatch == null && secondaryMatch == null) {
            episodeNum = 0
            epName = if (previewTag != null) "Full Movie ($previewTag)" else "Full Movie"
        } else if (primaryMatch != null) {
            episodeNum = digitsRegex.find(primaryMatch)?.value?.toIntOrNull()
            epName = if (previewTag != null) "Episode $primaryMatch ($previewTag)" else "Episode $primaryMatch"
        } else if (secondaryMatch != null) {
            val rawLabel = secondaryMatch.groupValues[1].trim()
            val numStr = secondaryMatch.groupValues[2].trim()
            val normalizedLabel = when (rawLabel.lowercase()) {
                "sp" -> "SP"
                "ova" -> "OVA"
                "ona" -> "ONA"
                else -> rawLabel.replaceFirstChar { it.uppercase() }
            }
            episodeNum = digitsRegex.find(numStr)?.value?.toIntOrNull()
            val baseLabel = "$normalizedLabel $numStr"
            epName = if (previewTag != null) "$baseLabel ($previewTag)" else baseLabel
        } else {
            val rangeMatch = rangeRegex.find(rawTitle)
            if (rangeMatch != null) {
                val rawRange = rangeMatch.groupValues[1]
                episodeNum = digitsRegex.find(rawRange)?.value?.toIntOrNull()
                epName = if (previewTag != null) "Episode $rawRange ($previewTag)" else "Episode $rawRange"
            } else {
                val cleanedTitle = rawTitle.replace(qualityRegex, "")
                val numbers = digitsRegex.findAll(cleanedTitle).map { it.value }.toList()

                episodeNum = numbers.lastOrNull { num ->
                    !(num.length == 4 && num.startsWith("20"))
                }?.toIntOrNull()

                epName = when {
                    episodeNum != null && previewTag != null -> "Episode $episodeNum ($previewTag)"
                    episodeNum != null -> "Episode $episodeNum"
                    previewTag != null -> previewTag
                    else -> "Episode"
                }
            }
        }

        return newEpisode(normalizeUrl(href)) {
            this.name = epName
            this.episode = episodeNum
            this.posterUrl = posterUrl

            if (!extractedDate.isNullOrBlank()) {
                val format = when {
                    isoDateRegex.matches(extractedDate) -> "yyyy-MM-dd"
                    shortMonthDateRegex.matches(extractedDate) -> "MMM d, yyyy"
                    else -> "MMMM d, yyyy"
                }
                try {
                    this.addDate(extractedDate, format = format)
                } catch (_: Exception) {
                    // Ignore unparseable non-standard date strings
                }
                this.description = extractedDate
            }
        }
    }

    // NOTE: Preview/PV/Trailer tags live in `.epl-num` and `.playinfo span`, never in `.epl-title` or `.playinfo h4`.
    private fun parseEpisodes(epElements: Elements): List<Episode> {
        return epElements.mapNotNull { info ->
            val aTag = info.selectFirst("a[href]") ?: info.takeIf { it.tagName() == "a" && it.hasAttr("href") }
            val href1 = aTag?.attr("href") ?: return@mapNotNull null

            val badgeText = info.selectFirst(".epl-num, .playinfo span")?.text()?.trim().orEmpty()
            val titleText = info.selectFirst(".epl-title, .ep-title, .playinfo h4, .title, h2, h3, h4")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: aTag.attr("title").trim().takeIf { it.isNotBlank() }
                ?: aTag.text().trim().takeIf { it.isNotBlank() }
                ?: info.text().trim()

            val rawTitle = listOf(badgeText, titleText)
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString(" — ")

            val posterr = info.selectFirst("img")?.getImageAttr()?.let { fixUrlNull(it) } ?: ""

            val cssDate = info.selectFirst(".epl-date, .date, .time, .rightoff, .epdate, .published, .released")?.text()?.trim()
            val fullText = info.text()

            val extractedDate = cssDate.takeIf { !it.isNullOrBlank() }
                ?: dateRegex.find(fullText)?.value?.trim()
                ?: relativeDateRegex.find(fullText)?.value?.trim()

            buildEpisode(
                href = href1,
                rawTitle = rawTitle,
                posterUrl = posterr,
                extractedDate = extractedDate
            )
        }.reversed()
    }

    private fun extractDailymotionId(url: String): String? {
        return videoIdRegex.find(url)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: dmPathIdRegex.find(url)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
    }

    private fun extractOkRuId(url: String): String? {
        return okVideoIdRegex.find(url)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: okMidParamRegex.find(url)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
            ?: url.substringAfterLast("/").substringBefore("?").substringBefore("#").takeIf { it.isNotBlank() && it.all(Char::isDigit) }
    }

    // NOTE: `OPTION_MIRROR` URLs are Base64-encoded in `<option value="...">`, so their raw IDs are absent from `pageHtml`.
    private fun isCandidateAllowedForEpisode(
        candidate: StreamCandidate,
        hasExplicitOptions: Boolean,
        pageHtml: String
    ): Boolean {
        if (hasExplicitOptions && candidate.origin == SourceOrigin.FALLBACK_IFRAME) {
            return false
        }

        if (candidate.origin == SourceOrigin.FALLBACK_IFRAME) {
            val urlLower = candidate.url.lowercase()

            if (urlLower.contains("dailymotion")) {
                val dmId = extractDailymotionId(candidate.url) ?: return false
                if (!pageHtml.contains(dmId, ignoreCase = true)) return false
            }

            if (urlLower.contains("ok.ru") || urlLower.contains("odnoklassniki.ru")) {
                val okId = extractOkRuId(candidate.url) ?: return false
                if (!pageHtml.contains(okId, ignoreCase = true)) return false
            }
        }

        return true
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        DonghuastreamLogger.d("[LINKS] start data='$data'")
        val doc = withTimeoutOrNull(15_000L) {
            try {
                app.get(data, headers = defaultHeaders).document
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DonghuastreamLogger.e("[LINKS] fetch failed for '$data'", e)
                null
            }
        } ?: return false

        val pageHtml = doc.html()
        val options = doc.select("option[data-index]")

        val found = AtomicBoolean(false)
        val callbackLock = Any()
        val subtitleLock = Any()
        val semaphore = Semaphore(4)

        fun emitLink(link: ExtractorLink) {
            found.set(true)
            DonghuastreamLogger.d("[LINKS] emitted name='${link.name}' url='${link.url}' quality=${link.quality}")
            synchronized(callbackLock) { callback(link) }
        }

        fun emitSubtitle(sub: SubtitleFile) {
            synchronized(subtitleLock) { subtitleCallback(sub) }
        }

        suspend fun invokeExtractor(candidate: StreamCandidate) {
            var finalUrl = candidate.url
            var extReferer = candidate.url

            if (!finalUrl.contains("ok.ru", ignoreCase = true) &&
                !finalUrl.contains("odnoklassniki.ru", ignoreCase = true) &&
                finalUrl.contains("dailymotion", ignoreCase = true)
            ) {
                val videoId = extractDailymotionId(finalUrl)
                if (videoId != null) {
                    finalUrl = "https://www.dailymotion.com/video/$videoId"
                    extReferer = mainUrl
                }
            }

            DonghuastreamLogger.d("[LINKS] invoking label='${candidate.label}' finalUrl='$finalUrl'")
            val wrappedCallback: (ExtractorLink) -> Unit = { emitLink(it) }
            val wrappedSubtitle: (SubtitleFile) -> Unit = { emitSubtitle(it) }

            when {
                finalUrl.contains("ok.ru", ignoreCase = true) ||
                    finalUrl.contains("odnoklassniki.ru", ignoreCase = true) ->
                    OkRuCustom().getUrl(finalUrl, extReferer, wrappedSubtitle, wrappedCallback)

                finalUrl.contains("rumble.com", ignoreCase = true) ->
                    Rumble().getUrl(finalUrl, finalUrl, wrappedSubtitle, wrappedCallback)

                finalUrl.contains("play.streamplay.co.in", ignoreCase = true) ->
                    PlayStreamplay().getUrl(finalUrl, finalUrl, wrappedSubtitle, wrappedCallback)

                finalUrl.substringBefore('?').endsWith(".mp4", ignoreCase = true) ->
                    wrappedCallback(
                        newExtractorLink(candidate.label, candidate.label, finalUrl, INFER_TYPE) {
                            this.referer = mainUrl
                            this.quality = getQualityFromName(candidate.label)
                        }
                    )

                else ->
                    loadExtractor(finalUrl, referer = extReferer, wrappedSubtitle, wrappedCallback)
            }
        }

        val decodedCandidates = options.mapNotNull { option ->
            val base64 = option.attr("value")
            if (base64.isBlank()) return@mapNotNull null
            val label = option.text().trim().ifBlank { "Server" }
            val src = try {
                Jsoup.parse(base64Decode(base64)).selectFirst("iframe")?.attr("src")
            } catch (_: Exception) {
                null
            }
            src?.trim()?.takeIf { it.isNotBlank() }?.let {
                StreamCandidate(
                    url = httpsify(it),
                    label = label,
                    origin = SourceOrigin.OPTION_MIRROR
                )
            }
        }

        // NOTE: LiteSpeed Cache sets `src="about:blank"` and puts the real URL in `data-litespeed-src`.
        val hasExplicitOptions = decodedCandidates.isNotEmpty()
        val rawSources = if (!hasExplicitOptions) {
            val fallbackIframe = doc.selectFirst("#pembed iframe, .player-embed iframe, #embed_holder iframe, .video-content iframe, .player-area iframe, .playcon iframe")
            listOfNotNull(
                fallbackIframe?.attr("data-litespeed-src"),
                fallbackIframe?.attr("data-src"),
                fallbackIframe?.attr("data-lazy-src"),
                fallbackIframe?.attr("src")
            ).map { it.trim() }
                .firstOrNull {
                    it.isNotBlank() &&
                        !it.equals("about:blank", ignoreCase = true) &&
                        !it.startsWith("javascript:", ignoreCase = true)
                }
                ?.let {
                    listOf(
                        StreamCandidate(
                            url = httpsify(it),
                            label = "Server",
                            origin = SourceOrigin.FALLBACK_IFRAME
                        )
                    )
                }
                ?: emptyList()
        } else {
            decodedCandidates
        }

        val finalSources = rawSources
            .filter { isCandidateAllowedForEpisode(it, hasExplicitOptions, pageHtml) }
            .distinctBy { it.url }

        DonghuastreamLogger.d(
            "[LINKS] options=${options.size} decoded=${decodedCandidates.size} finalSources=${finalSources.map { "${it.label}->${it.url}" }}"
        )

        coroutineScope {
            finalSources.map { candidate ->
                async {
                    semaphore.withPermit {
                        try {
                            withTimeoutOrNull(20_000L) {
                                invokeExtractor(candidate)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            DonghuastreamLogger.e("[LINKS] extractor failed for '${candidate.url}'", e)
                        }
                    }
                }
            }.awaitAll()
        }

        DonghuastreamLogger.d("[LINKS] done found=${found.get()} for '$data'")
        return found.get()
    }
}

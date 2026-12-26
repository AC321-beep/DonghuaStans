package com.reel

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

class ReelFrenProvider : MainAPI() {
    override var name = "ReelFren"
    override var mainUrl = ReelFrenConfig.REEL_SITE
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasChromecastSupport = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.AsianDrama, TvType.TvSeries, TvType.Movie)

    private data class SearchCache(
        val query: String,
        val results: List<SearchResponse>,
        val timestampMs: Long
    )

    companion object {
        private const val CACHE_EXPIRY_MS = 10 * 60 * 1000L
        private const val SEARCH_TIMEOUT_MS = 8_000L

        private val wordSplitRegex = Regex("[^a-z0-9]+")
        private val stopWords = setOf(
            "a", "an", "the", "is", "am", "are", "was", "were", "be", "been",
            "of", "in", "on", "at", "to", "for", "and", "or", "but", "by",
            "with", "from", "as", "it", "its", "my", "his", "her", "our", "your"
        )

        @Volatile private var searchCache: SearchCache? = null

        private val homeSemaphore = Semaphore(4)
        private val searchSemaphore = Semaphore(4)
    }

    override val mainPage
        get() = mainPageOf(
            "all_dramas" to "All Dramas",
            *ReelFrenStore.enabledProviders().map { it.value to it.key }.toTypedArray()
        )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val slug = request.data
        val isPageOne = page <= 1

        val items = homeSemaphore.withPermit {
            if (isPageOne) delay((60L..180L).random())
            ReelFrenClient.home(slug, page)
        }

        if (items.isEmpty()) {
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }

        return mapToHomePageResponse(request.name, slug, items, hasNext = true)
    }

    private fun mapToHomePageResponse(
        name: String,
        fallbackSlug: String,
        items: List<HomeItem>,
        hasNext: Boolean
    ): HomePageResponse {
        val mapped = items.mapNotNull { item ->
            if (item.id.isEmpty() || item.title.isEmpty()) return@mapNotNull null

            val actualSlug = if (item.provider.isNotEmpty()) item.provider else fallbackSlug
            val pageUrl = "${ReelFrenConfig.REEL_SITE}/drama/$actualSlug/${item.id}"

            newMovieSearchResponse(item.title, pageUrl, TvType.AsianDrama) {
                val rawCover = item.cover.trim()
                if (rawCover.isNotEmpty()) {
                    val finalCover = if (rawCover.startsWith("http", ignoreCase = true)) rawCover else ReelFrenClient.absUrl(rawCover)
                    this.posterUrl = finalCover
                    this.posterHeaders = ReelFrenClient.posterHeaders(finalCover)
                }
            }
        }
        return newHomePageResponse(name, mapped, hasNext = hasNext)
    }

    private fun tokenize(text: String): Set<String> =
        text.lowercase(Locale.ROOT)
            .split(wordSplitRegex)
            .filter { it.isNotEmpty() }
            .toSet()

    private fun matchesQuery(title: String, cleanQuery: String): Boolean {
        val lowerQuery = cleanQuery.lowercase(Locale.ROOT)
        val lowerTitle = title.lowercase(Locale.ROOT)
        if (lowerTitle.contains(lowerQuery)) return true

        val keyWords = lowerQuery
            .split(wordSplitRegex)
            .filter { it.length >= 3 && it !in stopWords }
            .distinct()

        if (keyWords.isEmpty()) {
            return lowerTitle.contains(lowerQuery)
        }

        val titleTokens = tokenize(title)
        val matchedCount = keyWords.count { kw -> kw in titleTokens || lowerTitle.contains(kw) }
        val minRequired = if (keyWords.size == 1) 1 else minOf(2, keyWords.size)
        return matchedCount >= minRequired
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()

        val now = System.currentTimeMillis()
        val cached = searchCache
        if (cached != null && cached.query == cleanQuery && cached.results.isNotEmpty() && (now - cached.timestampMs) < CACHE_EXPIRY_MS) {
            ReelFrenLog.d("Provider.search", "Cache hit for '$cleanQuery' (${cached.results.size} items)")
            return cached.results
        }

        val activeProviders = ReelFrenStore.enabledProviders().values.toList().filter { it != "all_dramas" }
        if (activeProviders.isEmpty()) {
            ReelFrenLog.d("Provider.search", "No enabled providers for query '$cleanQuery'")
            return emptyList()
        }

        searchCache = SearchCache(cleanQuery, emptyList(), now)
        val startedAtMs = System.currentTimeMillis()
        ReelFrenLog.d("Provider.search", "Searching '$cleanQuery' across ${activeProviders.size} providers")

        val collected = mutableListOf<SearchResponse>()
        var rawHitCount = 0

        withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
            coroutineScope {
                val jobs = activeProviders.map { slug ->
                    async {
                        searchSemaphore.withPermit {
                            val items = try {
                                ReelFrenClient.search(slug, cleanQuery)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                ReelFrenLog.t("Provider.search", e)
                                emptyList()
                            }
                            items.mapNotNull { item ->
                                if (item.id.isEmpty() || item.title.isEmpty()) return@mapNotNull null
                                if (!matchesQuery(item.title, cleanQuery)) return@mapNotNull null
                                val actualSlug = item.provider.ifEmpty { slug }
                                newMovieSearchResponse(item.title, ReelFrenUrl.page(actualSlug, item.id), TvType.AsianDrama) {
                                    this.posterUrl = ReelFrenClient.absUrl(item.cover).takeIf { it.isNotBlank() }
                                    this.posterHeaders = ReelFrenClient.posterHeaders(this.posterUrl)
                                }
                            }
                        }
                    }
                }

                for (job in jobs) {
                    val part = try {
                        job.await()
                    } catch (_: CancellationException) {
                        emptyList()
                    }
                    if (part.isNotEmpty()) {
                        synchronized(collected) {
                            rawHitCount += part.size
                            collected.addAll(part)
                        }
                    }
                }
            }
        }

        val uniqueResults = synchronized(collected) { collected.distinctBy { it.url } }
        if (uniqueResults.isNotEmpty()) {
            searchCache = SearchCache(cleanQuery, uniqueResults, System.currentTimeMillis())
        }

        ReelFrenLog.d(
            "Provider.search",
            "Finished search '$cleanQuery' in ${System.currentTimeMillis() - startedAtMs}ms -> ${uniqueResults.size} matched results (from $rawHitCount raw matches)"
        )
        return uniqueResults
    }

    override suspend fun load(url: String): LoadResponse? {
        val (slug, id, _) = ReelFrenUrl.parse(url)
        if (id.isEmpty() || slug.isEmpty()) throw ErrorLoadingException("Invalid URL or missing ID")

        val d: DetailInfo = ReelFrenClient.detail(slug, id) ?: throw ErrorLoadingException("Failed to load detail")
        val coverUrl = ReelFrenClient.absUrl(d.cover).takeIf { it.isNotBlank() }

        return if (d.videos.size > 1 || d.episodes > 1) {
            newTvSeriesLoadResponse(d.title, url, TvType.AsianDrama, d.videos.map { v ->
                newEpisode(ReelFrenUrl.episode(slug, id, v.episode)) {
                    this.name = "Episode ${v.episode}"
                    this.episode = v.episode
                    this.posterUrl = coverUrl
                }
            }) {
                this.posterUrl = coverUrl
                this.posterHeaders = ReelFrenClient.posterHeaders(coverUrl)
                this.plot = d.intro
            }
        } else {
            newMovieLoadResponse(d.title, url, TvType.Movie, ReelFrenUrl.episode(slug, id, d.videos.firstOrNull()?.episode ?: 1)) {
                this.posterUrl = coverUrl
                this.posterHeaders = ReelFrenClient.posterHeaders(coverUrl)
                this.plot = d.intro
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (com.lagradost.cloudstream3.utils.ExtractorLink) -> Unit
    ): Boolean = coroutineScope {
        val (slug, id, ep) = ReelFrenUrl.parse(data)
        if (id.isEmpty() || slug.isEmpty()) return@coroutineScope false

        val jobs = listOf(1, 2, 3).mapIndexed { index, serverId ->
            async {
                if (index > 0) delay(index * 150L)

                val p = runCatching { ReelFrenClient.playback(slug, id, ep, serverId) }.getOrNull() ?: return@async false
                var found = false

                p.qualities.forEach { q ->
                    val qUrl = ReelFrenClient.absUrl(q.url)
                    if (qUrl.isNotBlank() && qUrl.startsWith("http")) {
                        val headers = ReelFrenClient.videoHeaders(qUrl)
                        callback(
                            com.lagradost.cloudstream3.utils.newExtractorLink(
                                source = "ReelFren Server $serverId",
                                name = "Server $serverId",
                                url = qUrl,
                                type = ReelFrenQuality.linkType(qUrl, q.format)
                            ) {
                                this.referer = headers["Referer"] ?: ""
                                this.quality = ReelFrenQuality.of(q.label)
                                this.headers = headers
                            }
                        )
                        found = true
                    }
                }

                if (found) {
                    runCatching { ReelFrenSubtitles.emit(p.subtitles, p.qualities, subtitleCallback) }
                }
                found
            }
        }
        jobs.awaitAll().any { it }
    }
}

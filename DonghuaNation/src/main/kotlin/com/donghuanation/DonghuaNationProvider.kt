package com.donghuanation

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class DonghuaNationProvider : MainAPI() {
    override var mainUrl = "https://donghuanation.com"
    override var name = "DonghuaNation"
    override val hasMainPage = true
    override var lang = "zh"
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.Movie, TvType.Anime)

    private companion object {
        const val TIMEOUT_MS = 15_000L

        val RE_EP_NUM = Regex("""(?:episode|ep)[-/\s]*(\d+)""", RegexOption.IGNORE_CASE)
        val RE_ISO_DATE = Regex("""^\d{4}-\d{2}-\d{2}$""")
        val RE_SHORT_MONTH_DATE = Regex("""^[A-Za-z]{3}\s+\d{1,2},\s+\d{4}$""")
        val RE_LONG_MONTH_DATE = Regex("""^[A-Za-z]{4,}\s+\d{1,2},\s+\d{4}$""")
        val RE_EMBED_URL = Regex("""https?://[^"'\\\s]+""")
        val nextCursorBySection = ConcurrentHashMap<String, String>()
    }

    private fun defaultHeaders(referer: String = "$mainUrl/") = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9",
        "Referer" to referer
    )

    override val mainPage = mainPageOf(
        "home:recent" to "Recently Updated",
        "home:new" to "New Donghua",
        "search?status=Completed&sort=updated" to "Completed"
    )

    private suspend fun fetchDoc(url: String, referer: String = "$mainUrl/"): Document? = try {
        withTimeoutOrNull(TIMEOUT_MS) {
            app.get(url, headers = defaultHeaders(referer)).document
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun fetchText(url: String, referer: String = "$mainUrl/", accept: String = "application/json, */*"): String? = try {
        withTimeoutOrNull(TIMEOUT_MS) {
            app.get(
                url,
                headers = defaultHeaders(referer) + mapOf("Accept" to accept)
            ).text
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun normalizeSeriesHref(rawHref: String): String {
        val full = fixUrl(rawHref).substringBefore("?").substringBefore("#").trimEnd('/')
        if (!full.contains("/watch/")) return full
        val slugWithEp = full.substringAfter("/watch/")
        val baseSlug = slugWithEp.replace(Regex("""-episode-\d+.*$""", RegexOption.IGNORE_CASE), "")
        return if (baseSlug.isNotBlank()) "$mainUrl/anime/$baseSlug" else full
    }

    private fun Element.toAnimeSearchResponse(): SearchResponse? {
        val linkEl = selectFirst("a.card-link") ?: selectFirst("a[href]") ?: return null
        val rawHref = linkEl.attr("href").trim()
        if (rawHref.isBlank()) return null

        val title = selectFirst("h3.card-title")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: linkEl.attr("aria-label").trim().takeIf { it.isNotBlank() }
            ?: return null

        val img = selectFirst("img.dn-img") ?: selectFirst("img")
        val poster = img?.let {
            fixUrlNull(
                it.attr("src")
                    .ifBlank { it.attr("data-src") }
                    .ifBlank { it.attr("data-lazy-src") }
            )
        }

        val epBadge = selectFirst(".card-badge-episode")?.text()?.trim().orEmpty()
        val typeBadge = selectFirst(".card-badge-type")?.text()?.trim().orEmpty()
        val isMovie = typeBadge.equals("Movie", ignoreCase = true) || epBadge.equals("Movie", ignoreCase = true)
        val epNum = RE_EP_NUM.find(epBadge)?.groupValues?.get(1)?.toIntOrNull()

        val href = normalizeSeriesHref(rawHref)
        return newAnimeSearchResponse(title, href, if (isMovie) TvType.Movie else TvType.Anime) {
            this.posterUrl = poster
            if (epNum != null && !isMovie) addSub(epNum)
        }
    }

    private fun Element.toSearchGridResponse(): SearchResponse? {
        val linkEl = selectFirst("a.re-card-link") ?: selectFirst("a[href]") ?: return null
        val rawHref = linkEl.attr("href").trim()
        if (rawHref.isBlank()) return null

        val title = selectFirst("h3.re-card-title")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: selectFirst("img.re-card-img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null

        val img = selectFirst("img.re-card-img") ?: selectFirst("img")
        val poster = img?.let { fixUrlNull(it.attr("src").trim().takeIf(String::isNotBlank)) }

        val epBadge = selectFirst(".re-badge-ep")?.text()?.trim().orEmpty()
        val typeBadge = selectFirst(".re-badge-type")?.text()?.trim().orEmpty()
        val isMovie = typeBadge.equals("Movie", ignoreCase = true) || epBadge.equals("Movie", ignoreCase = true)
        val epNum = RE_EP_NUM.find(epBadge)?.groupValues?.get(1)?.toIntOrNull()

        val href = normalizeSeriesHref(rawHref)
        return newAnimeSearchResponse(title, href, if (isMovie) TvType.Movie else TvType.Anime) {
            this.posterUrl = poster
            if (epNum != null && !isMovie) addSub(epNum)
        }
    }

    private fun parseHomeSectionApiItems(sectionName: String, raw: String): Pair<List<SearchResponse>, Boolean> {
        val root = JSONObject(raw)

        val nextCursor = root.optString("next_cursor")
            .trim()
            .takeIf { it.isNotBlank() && it != "null" }
        if (nextCursor != null) {
            nextCursorBySection[sectionName] = nextCursor
        } else {
            nextCursorBySection.remove(sectionName)
        }

        val arr = root.optJSONArray("data") ?: return emptyList<SearchResponse>() to false
        val items = (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val slug = obj.optString("slug").trim()
            val title = obj.optString("title").trim()
            if (slug.isBlank() || title.isBlank()) return@mapNotNull null

            val rawCover = obj.optString("cover").trim()
                .ifBlank { obj.optString("cover_raw").trim() }
                .takeIf { it.isNotBlank() && it != "null" }
            val poster = fixUrlNull(rawCover)

            val epNum = obj.optInt("latest_ep", -1).takeIf { it > 0 }
            val isMovie = obj.optString("type").equals("Movie", ignoreCase = true)

            newAnimeSearchResponse(title, "$mainUrl/anime/$slug", if (isMovie) TvType.Movie else TvType.Anime) {
                this.posterUrl = poster
                if (epNum != null && !isMovie) addSub(epNum)
            }
        }.distinctBy { it.url }

        val hasMore = root.optBoolean("has_more", nextCursor != null)
        return items to hasMore
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data.startsWith("home:")) {
            val sectionName = request.data.substringAfter("home:")
            if (page == 1) {
                nextCursorBySection.remove(sectionName)
                val doc = fetchDoc("$mainUrl/") ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
                val sectionId = if (sectionName == "new") "#newDonghuaSection" else "#recentSection"
                val section = doc.selectFirst(sectionId)
                val initialCursor = section?.attr("data-next-cursor")?.trim().orEmpty()
                if (initialCursor.isNotBlank()) {
                    nextCursorBySection[sectionName] = initialCursor
                }
                val items = section?.select(".anime-card")?.mapNotNull { it.toAnimeSearchResponse() }
                    ?.distinctBy { it.url }
                    ?: emptyList()
                val hasMore = section?.attr("data-has-more") == "1" || initialCursor.isNotBlank()
                return newHomePageResponse(request.name, items, hasNext = hasMore)
            } else {
                val cursor = nextCursorBySection[sectionName]
                val apiUrl = if (!cursor.isNullOrBlank()) {
                    val encCursor = URLEncoder.encode(cursor, "UTF-8")
                    "$mainUrl/api/home-section?section=$sectionName&limit=12&cursor=$encCursor"
                } else {
                    "$mainUrl/api/home-section?section=$sectionName&page=$page&limit=12"
                }
                val raw = fetchText(apiUrl) ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
                val apiResult = runCatching { parseHomeSectionApiItems(sectionName, raw) }.getOrNull()
                if (apiResult != null && apiResult.first.isNotEmpty()) {
                    return newHomePageResponse(request.name, apiResult.first, hasNext = apiResult.second)
                }
                if (sectionName == "recent") {
                    val doc = fetchDoc("$mainUrl/page/$page") ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
                    val items = doc.select("#recentSection .anime-card, .anime-card")
                        .mapNotNull { it.toAnimeSearchResponse() }
                        .distinctBy { it.url }
                    val hasNext = doc.selectFirst(".pagination a[rel=next], .pagination .next, a.page-btn:contains(Next)") != null ||
                        items.size >= 12
                    return newHomePageResponse(request.name, items, hasNext = hasNext)
                }
                return newHomePageResponse(request.name, emptyList(), hasNext = false)
            }
        }

        val url = "$mainUrl/search?status=Completed&page=$page"
        val doc = fetchDoc(url) ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
        val items = doc.select(".re-card-grid .re-card-item")
            .mapNotNull { it.toSearchGridResponse() }
            .distinctBy { it.url }

        val pageInfo = doc.selectFirst(".re-results-page-info")?.text().orEmpty()
        val pageMatch = Regex("""Page\s+(\d+)\s+of\s+(\d+)""", RegexOption.IGNORE_CASE).find(pageInfo)
        val hasNext = if (pageMatch != null) {
            val cur = pageMatch.groupValues[1].toIntOrNull() ?: page
            val total = pageMatch.groupValues[2].toIntOrNull() ?: page
            cur < total
        } else {
            doc.selectFirst(".pagination a[rel=next], .pagination .next") != null
        }
        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        if (encoded.isBlank()) return emptyList()
        val doc = fetchDoc("$mainUrl/search?q=$encoded") ?: return emptyList()
        return doc.select(".re-card-grid .re-card-item")
            .mapNotNull { it.toSearchGridResponse() }
            .ifEmpty { doc.select(".anime-card").mapNotNull { it.toAnimeSearchResponse() } }
            .distinctBy { it.url }
    }

    private fun Episode.applyParsedDate(rawDate: String?) {
        val cleaned = rawDate?.trim()?.takeIf { it.isNotBlank() } ?: return
        val normalized = cleaned.replace(Regex("""\s+"""), " ")
        val titleCased = normalized.split(" ").joinToString(" ") { part ->
            if (part.any { it.isLetter() }) {
                part.lowercase(Locale.ENGLISH).replaceFirstChar { it.titlecase(Locale.ENGLISH) }
            } else {
                part
            }
        }
        val format = when {
            RE_ISO_DATE.matches(titleCased) -> "yyyy-MM-dd"
            RE_SHORT_MONTH_DATE.matches(titleCased) -> "MMM d, yyyy"
            RE_LONG_MONTH_DATE.matches(titleCased) -> "MMMM d, yyyy"
            else -> null
        }
        if (format != null) {
            runCatching { this.addDate(titleCased, format = format) }
        }
        this.description = titleCased
    }

    private fun parseEpisodesFromDoc(doc: Document, fallbackPoster: String?): List<Episode> {
        val pills = doc.select("#sidebarEpGrid a.sidebar-ep-pill, a.sidebar-ep-pill, .ep-grid a[href*=/watch/]")
        return pills.mapNotNull { el ->
            val href = fixUrlNull(el.attr("href")) ?: return@mapNotNull null
            val epNum = el.attr("data-ep").trim().toIntOrNull()
                ?: RE_EP_NUM.find(href)?.groupValues?.get(1)?.toIntOrNull()
            val rawTitle = el.attr("data-title").trim()
                .ifBlank { el.selectFirst(".wep-title")?.ownText()?.trim().orEmpty() }
            val epTitle = when {
                rawTitle.isBlank() && epNum != null -> "Episode $epNum"
                rawTitle.all { it.isDigit() } && epNum != null -> "Episode $epNum"
                rawTitle.isNotBlank() -> rawTitle
                else -> "Episode"
            }
            val thumb = el.selectFirst(".wep-thumb img, img")?.attr("src")?.let { fixUrlNull(it) } ?: fallbackPoster
            val dateText = el.selectFirst(".wep-date, .ep-date, .date")?.text()?.trim()

            newEpisode(href) {
                this.name = epTitle
                this.episode = epNum
                this.posterUrl = thumb
                applyParsedDate(dateText)
            }
        }.distinctBy { it.data }.sortedBy { it.episode ?: Int.MAX_VALUE }
    }

    override suspend fun load(url: String): LoadResponse {
        val cleanUrl = fixUrl(url).substringBefore("?").substringBefore("#").trimEnd('/')
        var doc = fetchDoc(cleanUrl) ?: throw ErrorLoadingException("Failed to load $cleanUrl")

        if (doc.selectFirst("#sidebarEpGrid a.sidebar-ep-pill") == null && !cleanUrl.contains("/watch/")) {
            val watchHref = doc.selectFirst("a[href*=/watch/]")?.attr("href")?.let { fixUrlNull(it) }
            if (!watchHref.isNullOrBlank()) {
                fetchDoc(watchHref, referer = cleanUrl)?.let { doc = it }
            }
        }

        val title = doc.selectFirst("h1.wli-title, h1.series-title, h1")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: throw ErrorLoadingException("Failed to parse title from $cleanUrl")

        val poster = doc.selectFirst(".wli-poster img, .series-poster img, meta[property=og:image]")?.let { el ->
            if (el.tagName().equals("meta", ignoreCase = true)) fixUrlNull(el.attr("content"))
            else fixUrlNull(el.attr("src").ifBlank { el.attr("data-src") })
        }

        val plot = doc.selectFirst("p.wli-desc, .series-desc, .synopsis")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }

        val year = doc.selectFirst(".wli-specs a[href*=year=]")?.text()?.trim()?.toIntOrNull()
        val score = doc.selectFirst("#wliSpecScore")?.text()?.trim()?.toFloatOrNull()?.let { Score.from10(it) }
        val statusText = doc.selectFirst(".wli-badge--status")?.text()?.trim()?.lowercase().orEmpty()
        val showStatus = when {
            statusText.contains("completed") -> ShowStatus.Completed
            statusText.contains("ongoing") -> ShowStatus.Ongoing
            else -> null
        }

        val genres = doc.select(".wli-specs a[href*=genre=], a[href*=/search?genre=]")
            .mapNotNull { it.text().trim().takeIf(String::isNotBlank) }
            .distinct()

        val episodes = parseEpisodesFromDoc(doc, poster).ifEmpty {
            if (cleanUrl.contains("/watch/")) {
                val epNum = RE_EP_NUM.find(cleanUrl)?.groupValues?.get(1)?.toIntOrNull()
                listOf(
                    newEpisode(cleanUrl) {
                        this.name = epNum?.let { "Episode $it" } ?: title
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                )
            } else emptyList()
        }

        val seriesCanonical = normalizeSeriesHref(cleanUrl)
        val isMovie = doc.selectFirst(".wli-specs")?.text()?.contains("Movie", ignoreCase = true) == true &&
            episodes.size <= 1

        return if (isMovie) {
            val movieData = episodes.firstOrNull()?.data ?: cleanUrl
            newMovieLoadResponse(title, seriesCanonical, TvType.Movie, movieData) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = genres
                this.score = score
            }
        } else {
            newTvSeriesLoadResponse(title, seriesCanonical, TvType.Anime, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = genres
                this.score = score
                this.showStatus = showStatus
            }
        }
    }

    private fun resolvePlayerConfigUrl(rawJson: String): String? {
        val cleaned = rawJson.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
        return runCatching {
            val root = JSONObject(cleaned)
            val data = root.optJSONObject("data") ?: root
            val provider = data.optString("provider").trim()
            val videoId = data.optString("video_id").trim()
            val playerId = data.optString("player_id").trim().ifBlank { "x1j18a" }

            if (provider.equals("dailymotion", ignoreCase = true) && videoId.isNotBlank()) {
                return "https://geo.dailymotion.com/player/$playerId.html?video=$videoId"
            }

            val directCandidate = listOf("embed_url", "embedUrl", "iframe_url", "iframeUrl", "url", "src")
                .firstNotNullOfOrNull { key ->
                    data.optString(key).trim().takeIf { it.isNotBlank() && it != "null" }
                }

            if (!directCandidate.isNullOrBlank()) {
                val fixed = fixUrl(directCandidate)
                return if (fixed.contains("/stream/embed/")) decodeStreamEmbedPayload(fixed) else fixed
            }

            RE_EMBED_URL.find(cleaned)?.value?.let { found ->
                val fixed = fixUrl(found)
                if (fixed.contains("/stream/embed/")) decodeStreamEmbedPayload(fixed) else fixed
            }
        }.getOrNull()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val watchUrl = fixUrl(data)
        val doc = fetchDoc(watchUrl) ?: return false

        val seenEmbedUrls = ConcurrentHashMap.newKeySet<String>()
        val embedToMode = ConcurrentHashMap<String, String>()
        val emittedStreamUrls = ConcurrentHashMap.newKeySet<String>()
        val emittedSubUrls = ConcurrentHashMap.newKeySet<String>()

        fun formatModeTag(rawMode: String?): String? = when (rawMode?.trim()?.lowercase()) {
            "hard_sub", "hardsub" -> "Hard Sub"
            "multi_sub", "multisub", "soft_sub", "softsub" -> "Multi Sub"
            else -> null
        }

        val trackingSubCallback: (SubtitleFile) -> Unit = { sub ->
            if (emittedSubUrls.add(sub.url)) subtitleCallback(sub)
        }

        fun makeTrackingCallback(modeTag: String?): (ExtractorLink) -> Unit = { link ->
            if (emittedStreamUrls.add(link.url)) {
                val finalLink = if (modeTag != null && !link.name.contains(modeTag, ignoreCase = true)) {
                    ExtractorLink(
                        source = link.source,
                        name = "${link.name} [$modeTag]",
                        url = link.url,
                        referer = link.referer,
                        quality = link.quality,
                        type = link.type,
                        headers = link.headers,
                        extractorData = link.extractorData
                    )
                } else {
                    link
                }
                callback(finalLink)
            }
        }

        val serverEntries = doc.select("button.server-btn[data-player-config-url], [data-player-config-url]")
            .mapNotNull { el ->
                val cfgUrl = el.attr("data-player-config-url").trim().takeIf(String::isNotBlank) ?: return@mapNotNull null
                val rawMode = el.closest(".watch-server-group")?.attr("data-mode")
                    ?: el.attr("data-mode").takeIf(String::isNotBlank)
                fixUrl(cfgUrl) to formatModeTag(rawMode)
            }
            .distinctBy { it.first }

        val configUrlToMode = serverEntries.toMap()

        doc.selectFirst("script[data-watch-initial-player-config]")?.let { scriptEl ->
            val inlineJson = scriptEl.data()
            val inlineCfgUrl = scriptEl.attr("data-player-config-url").trim()
                .takeIf(String::isNotBlank)?.let { fixUrl(it) }
            val inlineMode = inlineCfgUrl?.let { configUrlToMode[it] }
                ?: doc.selectFirst(".watch-server-group")?.attr("data-mode")?.let(::formatModeTag)
            resolvePlayerConfigUrl(inlineJson)?.let { resolved ->
                if (seenEmbedUrls.add(resolved) && inlineMode != null) {
                    embedToMode[resolved] = inlineMode
                }
            }
        }

        coroutineScope {
            serverEntries.map { (cfgUrl, modeTag) ->
                async {
                    val jsonText = fetchText(cfgUrl, referer = watchUrl, accept = "application/json")
                        ?: return@async
                    resolvePlayerConfigUrl(jsonText)?.let { resolved ->
                        if (modeTag != null) embedToMode.putIfAbsent(resolved, modeTag)
                        seenEmbedUrls.add(resolved)
                    }
                }
            }.awaitAll()
        }

        coroutineScope {
            seenEmbedUrls.map { finalUrl ->
                async {
                    val modeTag = embedToMode[finalUrl]
                    val trackingCallback = makeTrackingCallback(modeTag)
                    try {
                        when {
                            finalUrl.contains("xianxiaplayer.online", ignoreCase = true) ->
                                XianxiaPlayer().getUrl(finalUrl, watchUrl, trackingSubCallback, trackingCallback)
                            finalUrl.contains("dailymotion.com", ignoreCase = true) ||
                                finalUrl.contains("dai.ly", ignoreCase = true) ->
                                DailymotionNation().getUrl(finalUrl, watchUrl, trackingSubCallback, trackingCallback)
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

        return emittedStreamUrls.isNotEmpty()
    }
}

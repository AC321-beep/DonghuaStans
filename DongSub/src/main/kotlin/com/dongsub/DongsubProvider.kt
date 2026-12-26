package com.dongsub

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class DongsubProvider : MainAPI() {
    override var mainUrl = "https://www.dongsub.net"
    override var name = "Dongsub"
    override val hasMainPage = true
    override var lang = "zh"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.Movie,
        TvType.AsianDrama
    )

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl
    )

    private companion object {
        const val FEED_LIMIT = 500
        val GENERIC_LABELS = setOf(
            "donghua", "anime", "episode", "episodes", "series",
            "movie", "movies", "ongoing", "completed", "ova", "ona"
        )
    }

    private val pageLock = Mutex()
    private val pageUrls = mutableMapOf<Int, String>()
    private val builtPages = mutableMapOf<Int, PageCache>()
    private var highestBuiltPage = 0
    private val globallySeenSeries = mutableSetOf<String>()

    private data class PageCache(
        val items: List<AnimeSearchResponse>,
        val hasNext: Boolean
    )

    // ═══════════════════════════════════════════════════════════════════
    //  Title parsing & Aggressive Deduplication
    // ═══════════════════════════════════════════════════════════════════

    private data class ParsedTitle(
        val base: String,
        val season: Int?,
        val episode: Int?
    )

    private fun parseTitle(raw: String): ParsedTitle {
        var s = raw.trim()

        s = s.replace(Regex("(?i)\\b(?:Subtitles?|Sub|Dub|Raw|480p|720p|1080p|2160p|4K|UHD|HD|SD|BluRay|WEB[- ]?DL|Good Sub)\\b"), "")
        s = s.replace(Regex("\\s*[\\[(][^\\])]*[\\])]\\s*$"), "")

        var episode: Int? = null
        Regex("(?i)(?:Episode|Eps?\\.?|Ep\\.?|#)\\s*(\\d+)(?:\\s*-\\s*\\d+)?(?:\\s*-\\s*(?:END|End))?").find(s)?.let { m ->
            episode = m.groupValues[1].toIntOrNull()
            s = s.removeRange(m.range.first, m.range.last + 1)
        }
        
        if (episode == null) {
            Regex("(?i)\\s+-\\s*(\\d+)(?:\\s*-\\s*\\d+)?\\s*$").find(s)?.let { m ->
                episode = m.groupValues[1].toIntOrNull()
                s = s.removeRange(m.range.first, m.range.last + 1)
            }
        }

        var season: Int? = null
        Regex("(?i)[(\\[]?\\s*(?:Final\\s+)?(?:Season|S)\\s*(\\d+)\\s*[)\\]]?").find(s)?.let { m ->
            season = m.groupValues[1].toIntOrNull()
            s = s.removeRange(m.range.first, m.range.last + 1)
        }

        val base = s.replace(Regex("\\s*[-–:,|]+\\s*$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

        return ParsedTitle(base.ifBlank { raw.trim() }, season, episode)
    }

    private fun seriesKey(name: String): String {
        return parseTitle(name).base.lowercase().replace(Regex("[^a-z0-9]"), "")
    }

    private fun canonicalUrl(url: String): String =
        url.trim()
            .substringBefore('#').substringBefore('?')
            .removePrefix("https://").removePrefix("http://")
            .removePrefix("www.")
            .removeSuffix("/")
            .lowercase()

    // ═══════════════════════════════════════════════════════════════════
    //  Main page
    // ═══════════════════════════════════════════════════════════════════

    override val mainPage = mainPageOf(
        "search/label/Episode?max-results=20" to "Latest Release"
    )

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        if (page < 1) return newHomePageResponse(request.name, emptyList())

        if (page == 1) {
            pageLock.withLock {
                globallySeenSeries.clear()
                pageUrls.clear()
                builtPages.clear()
                highestBuiltPage = 0
                pageUrls[1] = "$mainUrl/${request.data}"
            }
        }

        while (true) {
            val next = pageLock.withLock {
                if (highestBuiltPage >= page) return@withLock null
                highestBuiltPage + 1
            } ?: break

            val url = pageLock.withLock { pageUrls[next] }
                ?: return newHomePageResponse(request.name, emptyList())

            val doc = try {
                app.get(url, headers = defaultHeaders).document
            } catch (_: Exception) {
                return newHomePageResponse(request.name, emptyList())
            }

            val olderHref = doc.selectFirst("#blog-pager-older-link a[href]")?.attr("href")
            val nextUrl = olderHref?.takeIf { it.isNotBlank() }?.let { fixUrl(it) }

            pageLock.withLock {
                val items = parseCards(doc)
                    .filter { globallySeenSeries.add(seriesKey(it.name)) }
                    
                builtPages[next] = PageCache(items, !nextUrl.isNullOrBlank())
                if (!nextUrl.isNullOrBlank()) pageUrls[next + 1] = nextUrl
                highestBuiltPage = next
            }
        }

        val cached = pageLock.withLock { builtPages[page] }
            ?: return newHomePageResponse(request.name, emptyList())
        return newHomePageResponse(request.name, cached.items, cached.hasNext)
    }

    // ═══════════════════════════════════════════════════════════════════
    //  Card / feed parsing
    // ═══════════════════════════════════════════════════════════════════

    private fun parseCards(doc: Document): List<AnimeSearchResponse> {
        return doc.select("article.post-outer-container")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { canonicalUrl(it.url) }
    }

    private fun Element.toSearchResult(): AnimeSearchResponse? {
        val a = selectFirst("a.home-title, a.grid2-tt, div.series-title a")
            ?: selectFirst("h3.post-title a")
            ?: selectFirst("a.gbox")
            ?: return null

        val title = a.text().trim().ifBlank { return null }
        val href = fixUrlNull(a.attr("href")) ?: return null

        val img = selectFirst("img.gambar, img.lazyload, img")
        val poster = fixUrlNull(
            img?.attr("data-src")?.ifBlank { null }
                ?: img?.attr("data-original")?.ifBlank { null }
                ?: img?.attr("src")?.ifBlank { null }
        )

        val epText = selectFirst("span.epsid, span.tipeps span")?.text()
        val epNum = epText?.let { Regex("\\d+").find(it)?.value?.toIntOrNull() }

        val parsed = parseTitle(title)

        return newAnimeSearchResponse(parsed.base.ifBlank { title }, href, TvType.Anime) {
            this.posterUrl = poster
            addSub(epNum ?: parsed.episode)
        }
    }

    private fun parseFeed(text: String): List<AnimeSearchResponse> {
        return try {
            val root = JSONObject(text)
            val feed = root.optJSONObject("feed") ?: return emptyList()
            val entries = feed.optJSONArray("entry") ?: return emptyList()

            val out = mutableListOf<AnimeSearchResponse>()
            val seen = mutableSetOf<String>()
            for (i in 0 until entries.length()) {
                val e = entries.optJSONObject(i) ?: continue
                val title = e.optJSONObject("title")?.optString("\$t") ?: continue
                if (title.isBlank()) continue

                val links = e.optJSONArray("link") ?: continue
                var href: String? = null
                for (j in 0 until links.length()) {
                    val l = links.optJSONObject(j) ?: continue
                    if (l.optString("rel") == "alternate") {
                        href = l.optString("href"); break
                    }
                }
                if (href.isNullOrBlank() || !href.contains("dongsub.net")) continue
                if (!seen.add(canonicalUrl(href))) continue

                val thumb = e.optJSONObject("media\$thumbnail")?.optString("url")
                    ?.replace("s72-c", "s320")
                    ?.replace("s72", "s320")
                    ?.takeIf { it.isNotBlank() }

                val parsed = parseTitle(title)

                out.add(newAnimeSearchResponse(parsed.base.ifBlank { title }, href, TvType.Anime) {
                    this.posterUrl = thumb
                    addSub(parsed.episode)
                })
            }
            out
        } catch (_: Exception) { emptyList() }
    }

    // ═══════════════════════════════════════════════════════════════════
    //  Search
    // ═══════════════════════════════════════════════════════════════════

    override suspend fun search(query: String): List<SearchResponse> = coroutineScope {
        val q = query.trim()
        if (q.isBlank()) return@coroutineScope emptyList()
        val encoded = URLEncoder.encode(q, "UTF-8")

        val feedDeferred = async {
            try {
                val url = "$mainUrl/feeds/posts/default" +
                        "?alt=json&q=$encoded&max-results=60&orderby=published"
                parseFeed(app.get(url, headers = defaultHeaders).text)
                    .filter { it.name.contains(q, ignoreCase = true) }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
        }
        val htmlDeferred = async {
            try {
                val url = "$mainUrl/search?q=$encoded&max-results=60"
                val doc = app.get(url, headers = defaultHeaders).document
                parseCards(doc).filter { it.name.contains(q, ignoreCase = true) }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
        }

        (feedDeferred.await() + htmlDeferred.await())
            .distinctBy { canonicalUrl(it.url) }
            .distinctBy { seriesKey(it.name) }
            .sortedWith(compareBy(
                { !it.name.equals(q, ignoreCase = true) },
                { !it.name.startsWith(q, ignoreCase = true) },
                { !it.name.contains(q, ignoreCase = true) },
                { it.name.length }
            ))
    }

    // ═══════════════════════════════════════════════════════════════════
    //  Episode discovery helpers
    // ═══════════════════════════════════════════════════════════════════

    private fun extractSeriesAnchor(doc: Document): Pair<String, String?>? {
        val tagLinks = doc.select("span.info-stream a[rel=tag], span.info-stream a[data]")
        for (el in tagLinks.reversed()) {
            val label = el.text().trim()
            if (label.isBlank() || label.lowercase() in GENERIC_LABELS) continue
            return label to el.attr("href").ifBlank { null }
        }
        doc.selectFirst("a[href*=/search/label/][data]")?.let {
            val label = it.text().trim()
            if (label.isNotBlank() && label.lowercase() !in GENERIC_LABELS)
                return label to it.attr("href").ifBlank { null }
        }
        doc.select("script").forEach { s ->
            val m = Regex("""var\s+labelopt\s*=\s*['"]([^'"]+)['"]""").find(s.data())
            if (m != null && m.groupValues[1].lowercase() !in GENERIC_LABELS)
                return m.groupValues[1] to null
        }
        return null
    }

    private fun feedEntriesToPairs(text: String): List<Pair<String, String>> {
        return try {
            val root = JSONObject(text)
            val feed = root.optJSONObject("feed") ?: return emptyList()
            val entries = feed.optJSONArray("entry") ?: return emptyList()
            val result = mutableListOf<Pair<String, String>>()
            for (i in 0 until entries.length()) {
                val entry = entries.getJSONObject(i)
                val title = entry.optJSONObject("title")?.optString("\$t") ?: continue
                val links = entry.optJSONArray("link") ?: continue
                var href: String? = null
                for (j in 0 until links.length()) {
                    val link = links.getJSONObject(j)
                    if (link.optString("rel") == "alternate") {
                        href = link.optString("href"); break
                    }
                }
                if (!href.isNullOrBlank() && href.contains("dongsub.net")) {
                    result.add(title to href)
                }
            }
            result
        } catch (_: Exception) { emptyList() }
    }

    private suspend fun fetchLabelFeed(label: String): List<Pair<String, String>> {
        val encoded = label.replace(" ", "%20")
        val url = "$mainUrl/feeds/posts/default/-/$encoded" +
                "?alt=json&max-results=$FEED_LIMIT&orderby=published"
        return try {
            feedEntriesToPairs(app.get(url, headers = defaultHeaders).text)
        } catch (_: Exception) { emptyList() }
    }

    private suspend fun fetchSearchFeed(query: String): List<Pair<String, String>> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/feeds/posts/default" +
                "?alt=json&q=$encoded&max-results=$FEED_LIMIT&orderby=published"
        return try {
            feedEntriesToPairs(app.get(url, headers = defaultHeaders).text)
        } catch (_: Exception) { emptyList() }
    }

    // ═══════════════════════════════════════════════════════════════════
    //  load()
    // ═══════════════════════════════════════════════════════════════════

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = defaultHeaders).document

        val rawTitle = doc.selectFirst("h1.title-stream, h1.entry-title, h1")
            ?.text()?.trim().orEmpty()
        val parsedPage = parseTitle(rawTitle)
        val seriesBase = parsedPage.base.ifBlank { rawTitle }

        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")
                ?: doc.selectFirst(".thumbox img, .bigcover img, .ime img")?.attr("src")
        )
        val plot = doc.selectFirst("div.desc p, .descNime, .sinoposis, .entry-content p")
            ?.text()?.trim()

        val anchor = extractSeriesAnchor(doc)

        val (searchCandidates, labelCandidates) = coroutineScope {
            val sJob = async {
                if (seriesBase.isNotBlank()) fetchSearchFeed(seriesBase) else emptyList()
            }
            val lJob = async {
                anchor?.let { (label, _) -> fetchLabelFeed(label) } ?: emptyList()
            }
            sJob.await() to lJob.await()
        }
        
        val candidates = (searchCandidates + labelCandidates).toMutableList()
        val baseKey = seriesKey(seriesBase)

        val episodes = candidates.asSequence()
            .filter { (t, _) ->
                val candidateKey = seriesKey(t)
                candidateKey == baseKey || 
                (baseKey.length > 3 && (candidateKey.contains(baseKey) || baseKey.contains(candidateKey)))
            }
            .distinctBy { canonicalUrl(it.second) }
            .mapNotNull { (t, u) ->
                if (u.isBlank()) return@mapNotNull null
                val p = parseTitle(t)
                
                // CRITICAL FIX: Prevent the "Series Archive" page from acting as Episode 1
                // If it lacks an episode number and the title exactly matches the series name, skip it.
                if (p.episode == null && t.equals(seriesBase, ignoreCase = true) && candidates.size > 1) {
                    return@mapNotNull null
                }
                
                newEpisode(u) {
                    this.name = t
                    this.season = p.season
                    this.episode = p.episode
                }
            }
            .distinctBy { ep -> "${ep.season ?: 1}-${ep.episode ?: ep.name}" }
            .toMutableList()

        if (episodes.isEmpty()) {
            episodes.add(newEpisode(url) { 
                this.name = rawTitle 
                this.season = parsedPage.season
                this.episode = parsedPage.episode
            })
        }

        val sorted = episodes.sortedWith(
            compareBy<Episode> { it.season ?: 1 }.thenBy { it.episode ?: 0 }
        )

        return newAnimeLoadResponse(seriesBase, url, TvType.Anime) {
            this.posterUrl = poster
            this.plot = plot
            addEpisodes(DubStatus.Subbed, sorted)
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    //  loadLinks() & Extractor
    // ═══════════════════════════════════════════════════════════════════

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = try {
            app.get(data, headers = defaultHeaders).document
        } catch (_: Exception) { return false }

        var handled = false
        val seen = mutableSetOf<String>()

        suspend fun resolve(rawUrl: String) {
            var url = rawUrl.trim().replace("\\/", "/").replace("\\\"", "").replace("&amp;", "&").trim('"', '\'', ' ')
            if (url.isBlank() || url.startsWith("about:") || url.startsWith("data:") || url.startsWith("javascript:")) return
            
            if (url.startsWith("//")) url = "https:$url"
            else if (!url.startsWith("http")) return
            
            if (!seen.add(url)) return

            if (url.contains("dailymotion.com", true) || url.contains("dai.ly", true) || url.contains("geo.dailymotion.com", true)) {
                try {
                    DailymotionCustomDong().getUrl(url, mainUrl, subtitleCallback) {
                        callback(it)
                        handled = true
                    }
                } catch (e: Exception) {
                    loadExtractor(url, referer = mainUrl, subtitleCallback, callback)
                    handled = true
                }
            } else {
                try {
                    loadExtractor(url, referer = mainUrl, subtitleCallback, callback)
                    handled = true
                } catch (_: Exception) {}
            }
        }

        // 1. Visible iframes
        doc.select("iframe").forEach { iframe ->
            val src = iframe.attr("data-litespeed-src").ifBlank { iframe.attr("data-src") }.ifBlank { iframe.attr("src") }
            if (src.isNotBlank()) resolve(src)
        }

        // 2. Mirrors & Selectors
        doc.select("select#selectServ option[value], .mobius option[value], .mirror option[data-em]").forEach { opt ->
            val raw = opt.attr("value").ifBlank { opt.attr("data-em") }.trim()
            if (raw.isNotBlank()) {
                val dmId = Regex("""[?&]video=([a-zA-Z0-9_-]+)""", RegexOption.IGNORE_CASE).find(raw)?.groupValues?.getOrNull(1)
                if (dmId != null) {
                    resolve("https://www.dailymotion.com/video/$dmId")
                } else if (raw.matches(Regex("""(?i)^[kx][a-z0-9_-]{6,16}$"""))) {
                    resolve("https://www.dailymotion.com/video/$raw")
                } else {
                    resolve(raw)
                }
            }
        }

        // 3. The Hex-Decoder Pipeline (Finds the hidden Dailymotion array)
        val hexDecodedHtml = doc.html().replace(Regex("""\\x([0-9a-fA-F]{2})""")) {
            it.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: it.value
        }
        val htmlUnescaped = hexDecodedHtml.replace("\\/", "/").replace("\\\"", "\"").replace("&amp;", "&")

        val rawUrlRegex = Regex("""(?:https?:)?//[a-zA-Z0-9.-]+\.[a-zA-Z]{2,}/[^"'\s<>\\]+""")
        rawUrlRegex.findAll(htmlUnescaped)
            .map { it.value.trimEnd('"', '\'', ')', ';', ',') }
            .filter { u ->
                u.contains("dailymotion.com", true) || 
                u.contains("dai.ly", true) || 
                u.contains("ok.ru", true) || 
                u.contains("youtube.com", true) ||
                u.contains("youtu.be", true)
            }.distinct().forEach { u ->
                resolve(u)
            }

        return handled
    }
}

// ---------------------------------------------------------
// CUSTOM EXTRACTORS
// ---------------------------------------------------------

class DailymotionCustomDong : ExtractorApi() {
    override val name = "Dailymotion"
    override val mainUrl = "https://www.dailymotion.com"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        var videoId = Regex("""[?&]video=([a-zA-Z0-9_-]+)""").find(url)?.groupValues?.get(1)
        if (videoId == null) videoId = Regex("""/video/([a-zA-Z0-9_-]+)""").find(url)?.groupValues?.get(1)
        if (videoId == null) videoId = Regex("""dai\.ly/([a-zA-Z0-9_-]+)""").find(url)?.groupValues?.get(1)
        if (videoId == null) videoId = Regex("""(?:embed/)?(?:video|html|player)/([a-zA-Z0-9_-]+)""").find(url)?.groupValues?.get(1)
        
        if (videoId.isNullOrBlank()) return
        
        try {
            val encodedEmbedder = URLEncoder.encode("https://www.dongsub.net/", "UTF-8")
            val metadataUrl = "https://www.dailymotion.com/player/metadata/video/$videoId?embedder=$encodedEmbedder&app=com.dailymotion.neon&locale=en_US&is_native_app=0"
            
            // CRITICAL FIX: To bypass ExoPlayer 403 Forbidden (Error 2004) and age-restricted missing links
            val reqHeaders = mapOf(
                "Referer" to "https://geo.dailymotion.com/player/x110cm.html?video=$videoId",
                "Origin"  to "https://geo.dailymotion.com",
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
            )
            val reqCookies = mapOf(
                "ff" to "off",
                "family_filter" to "off"
            )
            
            val response = app.get(metadataUrl, headers = reqHeaders, cookies = reqCookies).parsedSafe<DailymotionResponseDong>()
            
            // Subtitle Extraction
            response?.subtitles?.data?.forEach { (key, subData) ->
                val label = subData.label?.takeIf { it.isNotBlank() } ?: key
                subData.urls?.forEach { subUrl ->
                    if (subUrl.isNotBlank()) {
                        subtitleCallback(SubtitleFile(label, subUrl))
                    }
                }
            }

            val autoUrl = response?.qualities?.auto?.firstOrNull()?.url
            
            if (!autoUrl.isNullOrBlank()) {
                callback(
                    newExtractorLink(
                        name = name,
                        source = "$name Auto",
                        url = autoUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        // CRITICAL FIX: Explicitly set Origin and Referer inside the ExtractorLink so ExoPlayer sends them
                        this.referer = "https://geo.dailymotion.com/"
                        this.headers = mapOf(
                            "Origin" to "https://geo.dailymotion.com",
                            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                        )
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
                            this.referer = "https://geo.dailymotion.com/"
                            this.headers = mapOf(
                                "Origin" to "https://geo.dailymotion.com",
                                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
                            )
                        }
                    )
                }
            }
        } catch (e: Exception) {}
    }

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionResponseDong(
        val qualities: DailymotionQualitiesDong? = null,
        val subtitles: DailymotionSubtitlesDong? = null
    )

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionSubtitlesDong(
        val data: Map<String, DailymotionSubtitleData>? = null
    )

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionSubtitleData(
        val label: String? = null,
        val urls: List<String>? = null
    )

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionQualitiesDong(
        val auto: List<DailymotionStreamDong>? = null
    )

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    private data class DailymotionStreamDong(
        val type: String? = null, 
        val url: String? = null
    )
}

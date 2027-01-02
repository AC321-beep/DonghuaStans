package com.luciferdonghua

import android.util.Base64
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class LuciferDonghuaProvider : MainAPI() {
    override var mainUrl = "https://luciferdonghua.in"
    override var name = "Lucifer Donghua"
    override val hasMainPage = true
    override var lang = "zh"
    override val hasQuickSearch = true

    private val defaultHeaders = mapOf(
        "User-Agent" to "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl
    )

    override val supportedTypes = setOf(TvType.Anime, TvType.AnimeMovie)

    override val mainPage = mainPageOf(
        "$mainUrl/anime/?order=update" to "Latest Release",
        "$mainUrl/anime/?status=&type=movie&sub=" to "Movies",
        "$mainUrl/network/tencent/" to "Tencent Anime",
        "$mainUrl/network/youku/" to "YouKu Anime",
        "$mainUrl/anime/?status=completed" to "Completed"
    )

    companion object {
        private val RE_EP_BADGE = Regex("""Ep\s*(\d+)""", RegexOption.IGNORE_CASE)
        private val RE_YEAR = Regex("""\b(19|20)\d{2}\b""")
        private val RE_SEASON = Regex("""\b(?:Season|S)\s*0*(\d+)\b""", RegexOption.IGNORE_CASE)
        private val RE_SEASON_META = Regex("""Season:\s*0*(\d+)\b""", RegexOption.IGNORE_CASE)
        private val RE_EPL_NUM_START = Regex("""^\s*(?:(?:PT|Part)\s*[-.]?\s*)?0*(\d+)\b""", RegexOption.IGNORE_CASE)
        private val RE_EXPLICIT_EP = Regex("""\b(?:Episodes?|Eps?|Part|PT)\s*[-.]?\s*0*(\d+)\b""", RegexOption.IGNORE_CASE)
        private val RE_BRACKET_EP = Regex("""[\[\(]\s*0*(\d+)\s*[\]\)]""")
        private val RE_ANY_NUM = Regex("""\d+""")

        private val RE_DM_URL = Regex(
            """(?:(?:geo|www)\.)?dailymotion\.com/(?:embed/video/|video/|player(?:\.html|/[^"'<>\s]*)?\?(?:[^"'<>\s&]*&)*video=)([kx][a-zA-Z0-9]+)""",
            RegexOption.IGNORE_CASE
        )
        private val RE_DM_QUERY_ID = Regex("""[?&]video=([kx][a-zA-Z0-9]+)""", RegexOption.IGNORE_CASE)
        private val RE_DM_TOKEN = Regex("""^[kx][a-zA-Z0-9]{5,}$""", RegexOption.IGNORE_CASE)
        private val RE_PLAYER_AAAA = Regex("""var\s+player_aaaa\s*=\s*(\{.*?\})\s*;""", RegexOption.DOT_MATCHES_ALL)
        private val RE_PLAYER_URL = Regex(""""url"\s*:\s*"([^"]+)"""")
        private val RE_PLAYER_ENCRYPT = Regex(""""encrypt"\s*:\s*(\d+)""")
        private val RE_VIDHIDE_HOST = Regex("""^(?:yurn\.online|vidhide[a-z0-9]*\.[a-z]+)$""", RegexOption.IGNORE_CASE)
        private val RE_VIDHIDE_REPLACE = Regex("""(://)(?:yurn\.online|vidhide[a-z0-9]*\.[a-z]+)""", RegexOption.IGNORE_CASE)
        private val RE_ARCHIVE_QUALITY = Regex("""(?i)\b(4k|2160p?|1440p?|1080p?|720p?|480p?)\b""")
        private val RE_AD_IFRAME_HOST = Regex("""^(?:t\.co|.*\.blogspot\.com)$""", RegexOption.IGNORE_CASE)
        private val RE_PAGE_PARAM = Regex("""(^|&)page=\d+""")
        private val RE_TITLE_SUFFIX = Regex("""\s*(?:\((?:19|20)\d{2}\)|\[Movie\])\s*$""", RegexOption.IGNORE_CASE)

        private val CLEAN_PATTERNS = listOf(
            Regex("""(?i)\bSeason\s*\d+\b"""),
            Regex("""(?i)\bS\d+\b"""),
            Regex("""(?i)\bEpisodes?\s*\d+\b"""),
            Regex("""(?i)\bEps?\s*\d+\b"""),
            Regex("""(?i)\bEnglish\s+Sub(?:title)?s?\b"""),
            Regex("""(?i)\bSub(?:title)?s?\b"""),
            Regex("""(?i)\[4K\]|\(4K\)|\b4K\b""")
        )

        private fun buildPagedUrl(baseData: String, page: Int): String {
            if (page <= 1) return baseData
            return if (baseData.contains("?")) {
                val base = baseData.substringBefore("?")
                val query = baseData.substringAfter("?")
                if (RE_PAGE_PARAM.containsMatchIn(query)) {
                    val updatedQuery = RE_PAGE_PARAM.replace(query) { "${it.groupValues[1]}page=$page" }
                    "$base?$updatedQuery"
                } else {
                    "$base?page=$page&$query"
                }
            } else {
                "${baseData.removeSuffix("/")}/page/$page/"
            }
        }

        private fun hasNextPage(document: Document, itemCount: Int, currentPage: Int): Boolean {
            if (itemCount == 0) return false
            val nextPage = currentPage + 1
            return document.selectFirst(
                ".hpage a.r, .pagination a.next, a.next.page-numbers, " +
                    ".hpage a[href*='page=$nextPage&'], .hpage a[href$='page=$nextPage']"
            ) != null
        }
    }

    private fun Element.extractPosterUrl(): String? {
        val img = this.selectFirst("img.ts-post-image, img") ?: return null
        val raw = listOf(
            img.attr("src"),
            img.attr("data-lazy-src"),
            img.attr("data-src")
        ).firstOrNull { src ->
            src.isNotBlank() && !src.startsWith("data:image", ignoreCase = true)
        }
        return fixUrlNull(raw)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = buildPagedUrl(request.data, page)
        val document = app.get(url, headers = defaultHeaders).document
        val home = document.select("article.bs").mapNotNull { it.toSearchResult() }

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = home,
                isHorizontalImages = false
            ),
            hasNext = hasNextPage(document, home.size, page)
        )
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val title = this.selectFirst(".tt h2")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: this.selectFirst(".tt")?.text()?.trim()
            ?: return null
        val href = fixUrlNull(this.selectFirst("a[itemprop=url], a")?.attr("href")) ?: return null
        val posterUrl = this.extractPosterUrl()
        val epText = this.selectFirst(".bt .epx")?.text()?.trim()
        val typeText = this.selectFirst(".typez")?.text()?.trim()
        val isMovie = typeText.equals("Movie", ignoreCase = true) || epText.equals("Movie", ignoreCase = true)
        val epCount = epText?.let {
            RE_EP_BADGE.find(it)?.groupValues?.get(1)?.toIntOrNull()
        }

        return if (isMovie) {
            newMovieSearchResponse(title, href, TvType.AnimeMovie) {
                this.posterUrl = posterUrl
            }
        } else {
            newAnimeSearchResponse(title, href, TvType.Anime) {
                this.posterUrl = posterUrl
                addDubStatus(dubExist = false, subExist = true, epCount)
            }
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val url = if (page == 1) "$mainUrl/?s=$encoded" else "$mainUrl/page/$page/?s=$encoded"
        val document = app.get(url, headers = defaultHeaders).document
        val results = document.select("article.bs").mapNotNull { it.toSearchResult() }
        val hasNext = results.isNotEmpty() && document.selectFirst(
            "a.next.page-numbers, .pagination a.next, .hpage a.r"
        ) != null
        return newSearchResponseList(results, hasNext = hasNext)
    }

    override suspend fun load(url: String): LoadResponse? {
        val document = app.get(url, headers = defaultHeaders).document

        val title = document.selectFirst("h1.entry-title, .title")?.text()?.trim() ?: return null
        val poster = document.selectFirst(".thumb, .poster")?.extractPosterUrl()
        val description = document.selectFirst(".desc, .entry-content p, .synopsis p")?.text()?.trim()
        val tags = document.select(".genxed a, .genx a, .genres a").map { it.text() }

        val yearText = document.selectFirst(
            ".spe span:contains(Released:), span.split:contains(Released:), span.year, .info-content span:contains(Year)"
        )?.text()
        val year = RE_YEAR.find(yearText ?: "")?.value?.toIntOrNull()

        val speText = document.select(".spe span").joinToString(" | ") { it.text() }
        val isMovie = document.select(".spe span").any {
            it.text().contains("Type:", ignoreCase = true) && it.text().contains("Movie", ignoreCase = true)
        }
        val titleSeasonNum = RE_SEASON.find(title)?.groupValues?.get(1)?.toIntOrNull()
            ?: RE_SEASON_META.find(speText)?.groupValues?.get(1)?.toIntOrNull()

        val episodes = mutableListOf<Episode>()
        val seenEpHrefs = LinkedHashSet<String>()
        val epDateRegex = Regex("""([a-zA-Z]{3,}\s+\d{1,2},\s+\d{4}|\d{1,2}\s+[a-zA-Z]{3,}\s+\d{4}|\d{4}-\d{2}-\d{2})""")
        val qualityBadgeRegex = Regex("""\b(4K|2160p|1080p|720p|480p)\b""", RegexOption.IGNORE_CASE)
        val rangeRegex = Regex("""\b0*(\d+)\s*(?:\[\d+\])?\s*(to|&|-|–)\s*0*(\d+)\b""", RegexOption.IGNORE_CASE)
        val bracketOverallRegex = Regex("""\[\s*0*(\d{2,4})\s*\]""")
        val epFromTitleRegex = Regex("""\b(?:episodes?|ep\.?)\s*0*(\d+)""", RegexOption.IGNORE_CASE)
        val epFromHrefRegex = Regex("""episode-0*(\d+)""", RegexOption.IGNORE_CASE)
        val seasonStripRegex = Regex("""(?i)\s*(?:season|s)\s*\d+.*$""")

        val baseTitle = title
            .replace(RE_TITLE_SUFFIX, "")
            .replace(seasonStripRegex, "")
            .trim()

        document.select(".episodelist ul li, .eplister ul li, #episode_list li, .bxcl ul li").forEach { ep ->
            val linkElement = ep.selectFirst("a") ?: return@forEach
            val epHref = fixUrlNull(linkElement.attr("href")) ?: return@forEach
            if (!seenEpHrefs.add(epHref)) return@forEach

            val playInfoH3 = ep.selectFirst(".playinfo h3")?.text()?.trim()
            val playInfoSpan = ep.selectFirst(".playinfo span")?.text()?.trim()
            val eplTitle = ep.selectFirst(".epl-title, .title")?.text()?.trim().orEmpty()
            val eplNum = ep.selectFirst(".epl-num, .epnum, .ts-chl-te")?.text()?.trim().orEmpty()
            val ownText = linkElement.ownText().trim()

            val fullTextToSearch = listOfNotNull(
                playInfoH3?.takeIf { it.isNotBlank() },
                eplTitle.takeIf { it.isNotBlank() },
                eplNum.takeIf { it.isNotBlank() },
                ownText.takeIf { it.isNotBlank() },
                playInfoSpan?.takeIf { it.isNotBlank() }
            ).joinToString(" ")

            // 1. Dynamic Season Extraction
            val seasonNum = RE_SEASON.find(fullTextToSearch)?.groupValues?.get(1)?.toIntOrNull()
                ?: titleSeasonNum

            // 2. 3-way consensus episode number (handles epl-num typos like 1117/1118 vs 117/118)
            val isTrailer = eplTitle.contains("trailer", ignoreCase = true) ||
                playInfoH3?.contains("trailer", ignoreCase = true) == true
            val has4k = qualityBadgeRegex.containsMatchIn(eplNum) ||
                qualityBadgeRegex.containsMatchIn(eplTitle)
            val cleanedEplNum = eplNum.replace(qualityBadgeRegex, "").trim()

            val fromEplNum = cleanedEplNum.takeIf { it.isNotBlank() }
                ?.let { RE_EPL_NUM_START.find(it)?.groupValues?.get(1)?.toIntOrNull() }
            val fromTitle = epFromTitleRegex
                .find(eplTitle.ifBlank { playInfoH3.orEmpty() })?.groupValues?.get(1)?.toIntOrNull()
            val fromHref = epFromHrefRegex.find(epHref)?.groupValues?.get(1)?.toIntOrNull()

            val epNum: Int? = when {
                isTrailer -> 0
                fromTitle != null && fromHref != null && fromTitle == fromHref -> fromTitle
                fromEplNum != null && fromHref != null && fromEplNum == fromHref -> fromEplNum
                fromTitle != null && fromEplNum != null && fromTitle == fromEplNum -> fromTitle
                fromTitle != null -> fromTitle
                fromHref != null -> fromHref
                fromEplNum != null -> fromEplNum
                else -> RE_EXPLICIT_EP.find(fullTextToSearch)?.groupValues?.get(1)?.toIntOrNull()
                    ?: RE_BRACKET_EP.find(fullTextToSearch)?.groupValues?.get(1)?.toIntOrNull()
                    ?: RE_ANY_NUM.findAll(fullTextToSearch)
                        .mapNotNull { it.value.toIntOrNull() }
                        .filter { it !in 1900..2099 }
                        .firstOrNull { it != seasonNum }
            }

            // 3. Build clean, uniform episode label (preserving ranges like 1–4 / 1 & 2 and [overall])
            val rangeMatch = rangeRegex.find(cleanedEplNum) ?: rangeRegex.find(eplTitle)
            val overallNum = bracketOverallRegex.find(eplTitle)?.groupValues?.get(1)
                ?: bracketOverallRegex.find(cleanedEplNum)?.groupValues?.get(1)
            val qualitySuffix = if (has4k) " [4K]" else ""

            val finalName: String? = when {
                isTrailer -> "Official Trailer"
                rangeMatch != null -> {
                    val startEp = rangeMatch.groupValues[1].toIntOrNull() ?: epNum
                    val sepRaw = rangeMatch.groupValues[2].trim()
                    val endEp = rangeMatch.groupValues[3].toIntOrNull()
                    val sep = if (sepRaw == "&") " & " else "–"
                    val overallTag = if (overallNum != null && rangeMatch.value.contains("[")) "" else ""
                    if (startEp != null && endEp != null && endEp > startEp) {
                        "Ep $startEp$sep$endEp$overallTag$qualitySuffix"
                    } else if (epNum != null) {
                        "Ep $epNum$qualitySuffix"
                    } else null
                }
                epNum != null -> {
                    val overallTag = if (overallNum != null && overallNum.toIntOrNull() != epNum) " [$overallNum]" else ""
                    "Ep $epNum$overallTag$qualitySuffix"
                }
                else -> {
                    var cleanName = (playInfoH3?.takeIf { it.isNotBlank() } ?: eplTitle.ifBlank { fullTextToSearch })
                        .replace(title, "", ignoreCase = true)
                    if (baseTitle.isNotBlank()) cleanName = cleanName.replace(baseTitle, "", ignoreCase = true)
                    for (pattern in CLEAN_PATTERNS) cleanName = cleanName.replace(pattern, "")
                    cleanName.trim(' ', '-', ':', '|', '_', '.', '/', '\\').takeIf { it.isNotBlank() }
                }
            }

            val rawDateText = ep.selectFirst(".epl-date, .ec-d, .updated, .date, .time, .epdate, .published, .released")
                ?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: epDateRegex.find(fullTextToSearch)?.value?.trim()

            episodes.add(newEpisode(epHref) {
                this.name = finalName
                this.episode = epNum
                this.season = seasonNum
                if (!rawDateText.isNullOrBlank()) {
                    val fmt = when {
                        rawDateText.matches(Regex("""\d{4}-\d{2}-\d{2}""")) -> "yyyy-MM-dd"
                        rawDateText.substringBefore(" ").length <= 3 -> "MMM d, yyyy"
                        else -> "MMMM d, yyyy"
                    }
                    runCatching { this.addDate(rawDateText, format = fmt) }
                    this.description = rawDateText
                }
            })
        }

        val finalEpisodes = episodes.sortedWith(
            compareBy<Episode>({ it.season ?: 0 }, { it.episode ?: Int.MAX_VALUE })
        )

        val episodeMap = mutableMapOf(
            DubStatus.Subbed to finalEpisodes
        )

        val responseType = if (isMovie) TvType.AnimeMovie else TvType.Anime
        return newAnimeLoadResponse(title, url, responseType) {
            this.posterUrl = poster
            this.plot = description
            this.tags = tags
            this.year = year
            this.episodes = episodeMap
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean = coroutineScope {
        val anyStreamFound = AtomicBoolean(false)
        val processedUrls = ConcurrentHashMap.newKeySet<String>()
        val processedDmIds = ConcurrentHashMap.newKeySet<String>()
        val emittedStreamUrls = ConcurrentHashMap.newKeySet<String>()

        val dedupCallback: (ExtractorLink) -> Unit = { link ->
            if (link.url.isNotBlank() && emittedStreamUrls.add(link.url)) {
                anyStreamFound.set(true)
                callback(link)
            }
        }

        suspend fun extractArchiveLinks(doc: Document) {
            doc.select(".video-nav a[href], .naveps a[href], .dlbox a[href]").forEach { anchor ->
                val rawHref = fixUrlNull(anchor.attr("href")) ?: return@forEach
                val host = extractUrlHost(rawHref).orEmpty()
                if (!host.endsWith("archive.org")) return@forEach

                val cleanPath = rawHref.substringBefore('?').substringBefore('#')
                if (!cleanPath.endsWith(".mp4", ignoreCase = true) &&
                    !cleanPath.endsWith(".mkv", ignoreCase = true) &&
                    !cleanPath.endsWith(".m3u8", ignoreCase = true)
                ) return@forEach

                val decodedForLabel = runCatching { URLDecoder.decode(rawHref, "UTF-8") }.getOrDefault(rawHref)
                val qToken = RE_ARCHIVE_QUALITY.find("${anchor.text()} $decodedForLabel")
                    ?.groupValues?.get(1)?.lowercase()
                val (qualityValue, qLabel) = when (qToken) {
                    "4k", "2160", "2160p" -> Qualities.P2160.value to "4K"
                    "1440", "1440p" -> Qualities.P1440.value to "1440p"
                    "1080", "1080p" -> Qualities.P1080.value to "1080p"
                    "720", "720p" -> Qualities.P720.value to "720p"
                    "480", "480p" -> Qualities.P480.value to "480p"
                    else -> Qualities.Unknown.value to ""
                }
                val linkType = if (cleanPath.endsWith(".m3u8", ignoreCase = true)) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                }
                val displayLabel = if (qLabel.isNotEmpty()) "Archive.org $qLabel" else "Archive.org"
                dedupCallback(
                    newExtractorLink(
                        source = "Archive.org",
                        name = displayLabel,
                        url = rawHref,
                        type = linkType
                    ) {
                        this.referer = "https://archive.org/"
                        this.quality = qualityValue
                    }
                )
            }
        }

        suspend fun runSafely(block: suspend () -> Unit) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // ignore individual failing mirror/extractor
            }
        }

        suspend fun invokeVidHide(rawUrl: String, host: String, refererUrl: String) {
            var emittedHere = false
            val trackingCallback: (ExtractorLink) -> Unit = { link ->
                emittedHere = true
                dedupCallback(link)
            }

            runSafely {
                when (host) {
                    "vidhideplus.com" -> VidhidePlus().getUrl(rawUrl, refererUrl, subtitleCallback, trackingCallback)
                    "vidhidehub.com" -> VidhideHub().getUrl(rawUrl, refererUrl, subtitleCallback, trackingCallback)
                    "dhtpre.com" -> Dhtpre().getUrl(rawUrl, refererUrl, subtitleCallback, trackingCallback)
                    "vidhidepro.com" -> VidhidePro().getUrl(rawUrl, refererUrl, subtitleCallback, trackingCallback)
                    else -> loadExtractor(rawUrl, refererUrl, subtitleCallback, trackingCallback)
                }
            }

            if (!emittedHere && RE_VIDHIDE_HOST.matches(host)) {
                val vhMatch = RE_VIDHIDE_REPLACE.find(rawUrl)
                val rewrittenUrl = if (vhMatch != null) {
                    rawUrl.replaceRange(vhMatch.range, "${vhMatch.groupValues[1]}vidhidepro.com")
                } else {
                    rawUrl
                }
                if (rewrittenUrl != rawUrl) {
                    runSafely {
                        VidhidePro().getUrl(rewrittenUrl, refererUrl, subtitleCallback, trackingCallback)
                    }
                    if (!emittedHere) {
                        runSafely {
                            loadExtractor(rewrittenUrl, refererUrl, subtitleCallback, trackingCallback)
                        }
                    }
                }
            }
        }

        suspend fun extractVideoLinks(html: String, doc: Document, refererUrl: String) {
            extractArchiveLinks(doc)

            val urlsToProcess = LinkedHashSet<String>()
            val selfHost = extractUrlHost(mainUrl).orEmpty()

            // Dailymotion IDs from [data-video] and raw HTML
            doc.select("[data-video]").forEach { el ->
                val token = el.attr("data-video").trim()
                if (RE_DM_TOKEN.matches(token) && processedDmIds.add(token)) {
                    urlsToProcess.add("https://www.dailymotion.com/video/$token")
                }
            }
            RE_DM_URL.findAll(html).forEach { match ->
                val token = match.groupValues[1]
                if (token.isNotBlank() && processedDmIds.add(token)) {
                    urlsToProcess.add("https://www.dailymotion.com/video/$token")
                }
            }

            // Scope iframe discovery to player containers to skip crypto/ad spam iframes
            val playerIframes = doc.select(
                "#embed_holder iframe, #pembed iframe, .player-embed iframe, .video-content iframe, .playcon iframe"
            ).ifEmpty { doc.select("iframe") }

            playerIframes.forEach { element ->
                if (element.closest(".lcfit-ad") != null) return@forEach
                var rawSrc = element.attr("src")
                if (rawSrc.isBlank() || rawSrc == "about:blank" || rawSrc.contains("data:image", ignoreCase = true)) {
                    rawSrc = element.attr("data-src").takeIf { it.isNotBlank() }
                        ?: element.attr("data-lazy-src").takeIf { it.isNotBlank() }
                        ?: ""
                }

                val cleanUrl = fixUrlNull(rawSrc) ?: return@forEach
                if (cleanUrl.contains("about:blank", ignoreCase = true)) return@forEach
                val iframeHost = extractUrlHost(cleanUrl).orEmpty()
                if (iframeHost.isEmpty() || iframeHost == selfHost || RE_AD_IFRAME_HOST.matches(iframeHost)) {
                    return@forEach
                }
                if (iframeHost.contains("dailymotion.com")) {
                    val dmId = RE_DM_URL.find(cleanUrl)?.groupValues?.get(1)
                        ?: RE_DM_QUERY_ID.find(cleanUrl)?.groupValues?.get(1)
                    if (dmId != null) {
                        if (processedDmIds.add(dmId)) {
                            urlsToProcess.add("https://www.dailymotion.com/video/$dmId")
                        }
                        return@forEach
                    }
                }
                urlsToProcess.add(cleanUrl)
            }

            val playerJson = RE_PLAYER_AAAA.find(html)?.groupValues?.get(1)
            if (playerJson != null) {
                var rawUrl = RE_PLAYER_URL.find(playerJson)?.groupValues?.get(1)?.replace("\\/", "/") ?: ""
                val encrypt = RE_PLAYER_ENCRYPT.find(playerJson)?.groupValues?.get(1)?.toIntOrNull() ?: 0

                rawUrl = runCatching {
                    when (encrypt) {
                        1 -> URLDecoder.decode(rawUrl, "UTF-8")
                        2 -> {
                            val decodedB64 = String(Base64.decode(rawUrl, Base64.DEFAULT), Charsets.UTF_8)
                            URLDecoder.decode(decodedB64, "UTF-8")
                        }
                        else -> rawUrl
                    }
                }.getOrDefault("")

                val cleanJsonUrl = fixUrlNull(rawUrl)
                if (!cleanJsonUrl.isNullOrBlank()) {
                    val jHost = extractUrlHost(cleanJsonUrl).orEmpty()
                    if (jHost.contains("dailymotion.com")) {
                        val dmId = RE_DM_URL.find(cleanJsonUrl)?.groupValues?.get(1)
                            ?: RE_DM_QUERY_ID.find(cleanJsonUrl)?.groupValues?.get(1)
                        if (dmId != null && processedDmIds.add(dmId)) {
                            urlsToProcess.add("https://www.dailymotion.com/video/$dmId")
                        }
                    } else {
                        urlsToProcess.add(cleanJsonUrl)
                    }
                }
            }

            urlsToProcess.forEach { clean ->
                if (!processedUrls.add(clean)) return@forEach
                val host = extractUrlHost(clean).orEmpty()

                when {
                    host == "rumble.com" || host.endsWith(".rumble.com") || host == "rmbl.ws" || host.endsWith(".rmbl.ws") -> {
                        runSafely { Rumble().getUrl(clean, refererUrl, subtitleCallback, dedupCallback) }
                    }
                    host == "ok.ru" || host.endsWith(".ok.ru") || host == "odnoklassniki.ru" || host.endsWith(".odnoklassniki.ru") -> {
                        runSafely { OkRuCustom().getUrl(clean, refererUrl, subtitleCallback, dedupCallback) }
                    }
                    host.contains("dailymotion.com") || host == "dai.ly" -> {
                        runSafely { DailymotionCustom().getUrl(clean, refererUrl, subtitleCallback, dedupCallback) }
                    }
                    RE_VIDHIDE_HOST.matches(host) || host == "dhtpre.com" -> {
                        invokeVidHide(clean, host, refererUrl)
                    }
                    else -> {
                        runSafely { loadExtractor(clean, refererUrl, subtitleCallback, dedupCallback) }
                    }
                }
            }
        }

        val baseHtml = try {
            app.get(data, headers = defaultHeaders, timeout = 15000).text
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@coroutineScope false
        }
        val baseDocument = Jsoup.parse(baseHtml)
        extractVideoLinks(baseHtml, baseDocument, data)

        val normalizedData = data.substringBefore('#').removeSuffix("/")
        val mirrorUrls = baseDocument.select("select.mirror option").mapNotNull { option ->
            val urlRaw = option.attr("value").trim()
            if (urlRaw.isBlank() || (!urlRaw.startsWith("http", ignoreCase = true) && !urlRaw.startsWith("/"))) {
                null
            } else {
                fixUrlNull(urlRaw)
            }
        }.filter { it.substringBefore('#').removeSuffix("/") != normalizedData }.distinct()

        mirrorUrls.mapIndexed { index, mirrorUrl ->
            async {
                delay(index * 300L)
                try {
                    val mirrorHtml = app.get(mirrorUrl, headers = defaultHeaders, timeout = 15000).text
                    val mirrorDoc = Jsoup.parse(mirrorHtml)
                    extractVideoLinks(mirrorHtml, mirrorDoc, mirrorUrl)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // ignore individual mirror failures
                }
            }
        }.awaitAll()

        return@coroutineScope anyStreamFound.get()
    }
}

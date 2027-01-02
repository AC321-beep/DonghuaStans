package com.animekill

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder

class AnimeKillGeoDailymotionExtractor : ExtractorApi() {
    override var name = "Dailymotion"
    override var mainUrl = "https://geo.dailymotion.com"
    override val requiresReferer = true

    companion object {
        private const val METADATA_TIMEOUT_MS = 6_000L
        private const val FETCH_TIMEOUT_MS = 10_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

        private val RE_DM_ID = Regex(
            """(?:[?&]video=|/(?:embed/)?video/|dai\.ly/)([a-zA-Z0-9]+)""",
            RegexOption.IGNORE_CASE
        )
        private val RE_DOMAIN_HINT = Regex(
            """^([a-z0-9-]+(?:\.[a-z0-9-]+)+)\s*-""",
            RegexOption.IGNORE_CASE
        )

        private fun cleanEmbedUrl(raw: String): String =
            raw.replace("\\/", "/").replace("&amp;", "&").trim()

        private fun extractOrigin(url: String): String? = runCatching {
            val uri = URI(url)
            if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                "${uri.scheme}://${uri.host}"
            } else {
                null
            }
        }.getOrNull()

        private fun extractPlayerConfigJson(html: String): String? {
            val marker = "window.__PLAYER_CONFIG__"
            val idx = html.indexOf(marker)
            if (idx == -1) return null
            val braceStart = html.indexOf('{', idx + marker.length)
            if (braceStart == -1) return null

            var depth = 0
            var inString = false
            var escaped = false

            for (i in braceStart until html.length) {
                val ch = html[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (ch == '\\') {
                    escaped = true
                    continue
                }
                if (ch == '"') {
                    inString = !inString
                    continue
                }
                if (!inString) {
                    if (ch == '{') depth++
                    else if (ch == '}') {
                        depth--
                        if (depth == 0) return html.substring(braceStart, i + 1)
                    }
                }
            }
            return null
        }
    }

    private fun buildCandidateEmbedders(serverName: String, referer: String?): List<String> =
        buildList {
            add("https://animekill.com/")
            add("https://animekill.com/dm-player.html")

            val upstreamDomain = RE_DOMAIN_HINT.find(serverName.trim())
                ?.groupValues?.get(1)
                ?.lowercase()
                ?.takeIf { it.isNotEmpty() }
            if (upstreamDomain != null) {
                add("https://$upstreamDomain/")
            }

            val refOrigin = referer?.let { extractOrigin(it) }
            if (!refOrigin.isNullOrBlank()) {
                add("$refOrigin/")
            }
        }.distinct()

    private suspend fun extractMetadataSubtitles(
        root: JSONObject,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val subsData = root.optJSONObject("subtitles")?.optJSONObject("data") ?: return
        val seenSubs = LinkedHashSet<String>()
        val langKeys = subsData.keys()

        while (langKeys.hasNext()) {
            val langCode = langKeys.next()
            val trackObj = subsData.optJSONObject(langCode) ?: continue
            val label = trackObj.optString("label", "")
                .trim()
                .ifEmpty { langCode.uppercase() }

            val urlsArr = trackObj.optJSONArray("urls") ?: continue
            var chosenUrl = ""
            for (i in 0 until urlsArr.length()) {
                val candidate = cleanEmbedUrl(urlsArr.optString(i, ""))
                if (!candidate.startsWith("http", ignoreCase = true)) continue
                if (chosenUrl.isEmpty() || candidate.contains(".srt", ignoreCase = true)) {
                    chosenUrl = candidate
                }
            }

            if (chosenUrl.isNotEmpty() && seenSubs.add(chosenUrl)) {
                AnimeKillLogger.d("[Extractor:DM] Emitting subtitle '$label' -> $chosenUrl")
                subtitleCallback(newSubtitleFile(label, chosenUrl))
            }
        }
    }

    private suspend fun resolveViaMetadataApi(
        dmId: String,
        serverName: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val embedders = buildCandidateEmbedders(serverName, referer)

        for (embedder in embedders) {
            val origin = extractOrigin(embedder) ?: "https://animekill.com"
            val encodedEmbedder = URLEncoder.encode(embedder, "UTF-8")
            val metaUrl = "https://www.dailymotion.com/player/metadata/video/$dmId?embedder=$encodedEmbedder"

            val reqHeaders = mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "application/json, text/plain, */*",
                "Accept-Language" to "en-US,en;q=0.9",
                "Referer" to embedder,
                "Origin" to origin
            )

            AnimeKillLogger.d("[Extractor:DM] Metadata lookup id=$dmId embedder=$embedder")
            val response = withTimeoutOrNull(METADATA_TIMEOUT_MS) {
                runCatching { app.get(metaUrl, headers = reqHeaders) }.getOrNull()
            } ?: continue

            val body = response.text.trim()
            if (!body.startsWith("{")) continue

            val root = runCatching { JSONObject(body) }.getOrNull() ?: continue
            if (root.has("error") && !root.isNull("error")) {
                AnimeKillLogger.w("[Extractor:DM] Metadata error for embedder=$embedder: ${root.opt("error")}")
                continue
            }

            val qualities = root.optJSONObject("qualities") ?: continue
            val setCookies = response.headers.toMultimap()["Set-Cookie"].orEmpty()
                .map { it.substringBefore(";").trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString("; ")

            val streamHeaders = buildMap {
                put("User-Agent", USER_AGENT)
                put("Referer", "https://www.dailymotion.com/")
                put("Origin", "https://www.dailymotion.com")
                if (setCookies.isNotEmpty()) put("Cookie", setCookies)
            }

            var emittedAny = false
            val qKeys = qualities.keys()
            while (qKeys.hasNext()) {
                val qKey = qKeys.next()
                val qArr = qualities.optJSONArray(qKey) ?: continue
                for (i in 0 until qArr.length()) {
                    val item = qArr.optJSONObject(i) ?: continue
                    val streamUrl = cleanEmbedUrl(item.optString("url", ""))
                    if (!streamUrl.startsWith("http", ignoreCase = true)) continue

                    val mimeType = item.optString("type", "")
                    val isHls = mimeType.contains("mpegURL", ignoreCase = true) ||
                        streamUrl.contains(".m3u8", ignoreCase = true)
                    val qualityVal = qKey.toIntOrNull() ?: Qualities.Unknown.value
                    val label = when {
                        qKey.equals("auto", ignoreCase = true) -> "$name (Auto)"
                        qualityVal != Qualities.Unknown.value -> "$name ${qualityVal}p"
                        else -> name
                    }

                    AnimeKillLogger.d("[Extractor:DM] Emitting $label (${if (isHls) "M3U8" else "VIDEO"}) -> $streamUrl")
                    callback(
                        newExtractorLink(
                            name,
                            label,
                            streamUrl,
                            if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                        ) {
                            this.referer = "https://www.dailymotion.com/"
                            this.headers = streamHeaders
                            this.quality = qualityVal
                        }
                    )
                    emittedAny = true
                }
            }

            if (emittedAny) {
                extractMetadataSubtitles(root, subtitleCallback)
                return true
            }
        }

        return false
    }

    private suspend fun resolveViaPlayerHtml(
        url: String,
        referer: String?,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val effectiveReferer = referer?.takeIf { it.isNotBlank() } ?: "https://animekill.com/"
        val reqHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9",
            "Referer" to effectiveReferer
        )

        AnimeKillLogger.d("[Extractor:DM] Player HTML fallback: $url")
        val response = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            runCatching { app.get(url, headers = reqHeaders) }.getOrNull()
        } ?: return false

        val configJson = extractPlayerConfigJson(response.text) ?: return false
        val root = runCatching { JSONObject(configJson) }.getOrNull() ?: return false
        val streamUrl = cleanEmbedUrl(
            root.optJSONObject("criticalMetadata")
                ?.optJSONObject("stream")
                ?.optString("url", "")
                .orEmpty()
        )
        if (!streamUrl.startsWith("http", ignoreCase = true)) return false

        val v1st = root.optJSONObject("dmInternalData")?.optString("v1st", "").orEmpty()
        val setCookies = response.headers.toMultimap()["Set-Cookie"].orEmpty()
            .map { it.substringBefore(";").trim() }
            .filter { it.isNotEmpty() }

        val cookieHeader = buildList {
            if (v1st.isNotEmpty() && setCookies.none { it.startsWith("v1st=") }) {
                add("v1st=$v1st")
            }
            addAll(setCookies)
        }.distinct().joinToString("; ")

        val streamHeaders = buildMap {
            put("User-Agent", USER_AGENT)
            put("Referer", "https://geo.dailymotion.com/")
            put("Origin", "https://geo.dailymotion.com")
            if (cookieHeader.isNotEmpty()) put("Cookie", cookieHeader)
        }

        val isHls = streamUrl.contains(".m3u8", ignoreCase = true)
        callback(
            newExtractorLink(
                name,
                if (isHls) "$name (Auto)" else name,
                streamUrl,
                if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = "https://geo.dailymotion.com/"
                this.headers = streamHeaders
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }

    suspend fun resolveWithServerHint(
        url: String,
        serverName: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val dmId = RE_DM_ID.find(url)?.groupValues?.get(1)
        if (dmId != null) {
            if (resolveViaMetadataApi(dmId, serverName, referer, subtitleCallback, callback)) {
                return
            }
        }

        if (url.contains("geo.dailymotion.com", ignoreCase = true)) {
            if (resolveViaPlayerHtml(url, referer, callback)) return
        }

        if (dmId != null) {
            resolveViaPlayerHtml("https://geo.dailymotion.com/player.html?video=$dmId", referer, callback)
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        resolveWithServerHint(url, "", referer, subtitleCallback, callback)
    }
}

class AnimeKillOkRuExtractor : ExtractorApi() {
    override var name = "Ok.ru"
    override var mainUrl = "https://ok.ru"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"

        private val OKRU_HEADERS = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "https://ok.ru/",
            "Origin" to "https://ok.ru"
        )

        private fun mapOkRuQuality(name: String): Int = when (name.lowercase()) {
            "mobile" -> Qualities.P144.value
            "lowest" -> Qualities.P240.value
            "low" -> Qualities.P360.value
            "sd" -> Qualities.P480.value
            "hd" -> Qualities.P720.value
            "full" -> Qualities.P1080.value
            "quad" -> Qualities.P1440.value
            "ultra" -> Qualities.P2160.value
            else -> Qualities.Unknown.value
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val embedUrl = if (url.contains("/video/")) {
            url.replace("/video/", "/videoembed/")
        } else {
            url
        }
        AnimeKillLogger.d("[Extractor:OkRu] Fetching: $embedUrl")

        val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            runCatching {
                app.get(embedUrl, headers = OKRU_HEADERS).text
            }.getOrNull()
        } ?: return

        val doc = Jsoup.parse(html)
        val dataOptions = doc.selectFirst("div[data-options]")?.attr("data-options").orEmpty()
        if (dataOptions.isBlank()) {
            AnimeKillLogger.w("[Extractor:OkRu] No data-options found on $embedUrl")
            return
        }

        val root = runCatching { JSONObject(dataOptions) }.getOrNull() ?: return
        val flashvars = root.optJSONObject("flashvars")
            ?: runCatching { JSONObject(root.optString("flashvars")) }.getOrNull()
            ?: return

        val metadataStr = flashvars.optString("metadata", "")
        if (metadataStr.isBlank()) return
        val metadata = runCatching { JSONObject(metadataStr) }.getOrNull() ?: return

        val hlsUrl = metadata.optString("hlsManifestUrl", "")
            .ifBlank { metadata.optString("hlsMasterPlaylistUrl", "") }
            .replace("\\/", "/")
        if (hlsUrl.startsWith("http")) {
            AnimeKillLogger.d("[Extractor:OkRu] Found HLS manifest")
            callback(
                newExtractorLink(name, "$name (Auto)", hlsUrl, ExtractorLinkType.M3U8) {
                    this.referer = "https://ok.ru/"
                    this.headers = OKRU_HEADERS
                    this.quality = Qualities.Unknown.value
                }
            )
        }

        val videos = metadata.optJSONArray("videos") ?: return
        for (i in 0 until videos.length()) {
            val v = videos.optJSONObject(i) ?: continue
            val videoUrl = v.optString("url", "").replace("\\/", "/")
            if (!videoUrl.startsWith("http")) continue
            val qName = v.optString("name", "")
            val qInt = mapOkRuQuality(qName)
            val label = if (qInt != Qualities.Unknown.value) "$name ${qInt}p" else name

            callback(
                newExtractorLink(name, label, videoUrl, ExtractorLinkType.VIDEO) {
                    this.referer = "https://ok.ru/"
                    this.headers = OKRU_HEADERS
                    this.quality = qInt
                }
            )
        }
    }
}

class AnimeKillRumbleExtractor : ExtractorApi() {
    override var name = "Rumble"
    override var mainUrl = "https://rumble.com"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private const val SPLIT_TIMEOUT_MS = 2_500L

        private val RE_VIDEO_URL = Regex(
            """https?:(?:\\/|/)(?:\\/|/)[^"'\s<>‘’“”]+\.(?:mp4|m3u8)[^"'\s<>‘’“”]*"""
        )
        private val RE_VTT_URL = Regex(
            """https?:(?:\\/|/)(?:\\/|/)[^"'\s<>‘’“”]+\.vtt[^"'\s<>‘’“”]*""",
            RegexOption.IGNORE_CASE
        )
        private val RE_CC_KEY = Regex(""""cc"\s*:\s*\{""")
        private val RE_QUALITY_H = Regex("""(?:\\"h\\"|"h")\s*:\s*(\d{3,4})""")
        private val RE_QUALITY_BRACE = Regex("""(?:\\"|")(\d{3,4})(?:\\"|")\s*:\s*\{""")
        private val RE_JSON_CONFIG =
            Regex("""Rumble\("play",\s*\{(.*?)\}\)""", RegexOption.DOT_MATCHES_ALL)
        private val RE_VIDEO_ID_FALLBACK = Regex(
            """"video"\s*:\s*(?:\{[^}]*?"id"\s*:\s*"([a-zA-Z0-9_-]+)"|"([a-zA-Z0-9_-]+)")"""
        )
        private val RE_EMBED_PATH_ID = Regex("""/embed/([a-zA-Z0-9_-]+)""", RegexOption.IGNORE_CASE)

        private val JUNK_KEYWORDS = listOf(
            "/assets/",
            "timeline",
            "storyboard",
            "loop",
            "preview",
            "tracker",
            "thumb",
            ".tar",
            "muted"
        )
        private val SKIP_NODE_KEYS = setOf(
            "timeline",
            "storyboard",
            "preview",
            "thumbs",
            "tracker",
            "evt",
            "ads",
            "cc"
        )

        private fun isRumbleHost(url: String): Boolean {
            val host = url.substringAfter("://", "")
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
                .substringBefore(':')
                .lowercase()
            return host == "rumble.com" || host.endsWith(".rumble.com") ||
                host == "rumble.cloud" || host.endsWith(".rumble.cloud")
        }

        private fun extractBalancedObject(source: String, openBraceIndex: Int): String? {
            if (openBraceIndex < 0 || openBraceIndex >= source.length || source[openBraceIndex] != '{') {
                return null
            }
            var depth = 0
            var inString = false
            var escaped = false

            for (i in openBraceIndex until source.length) {
                val ch = source[i]
                if (escaped) {
                    escaped = false
                    continue
                }
                if (ch == '\\') {
                    escaped = true
                    continue
                }
                if (ch == '"') {
                    inString = !inString
                    continue
                }
                if (!inString) {
                    if (ch == '{') depth++
                    else if (ch == '}') {
                        depth--
                        if (depth == 0) return source.substring(openBraceIndex, i + 1)
                    }
                }
            }
            return null
        }
    }

    private suspend fun extractSubtitles(
        rawSource: String,
        seenSubs: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val ccMatch = RE_CC_KEY.find(rawSource)
        if (ccMatch != null) {
            val braceStart = ccMatch.range.last
            val ccRawJson = extractBalancedObject(rawSource, braceStart)
            val ccObj = ccRawJson?.let { runCatching { JSONObject(it) }.getOrNull() }

            if (ccObj != null) {
                val keys = ccObj.keys()
                while (keys.hasNext()) {
                    val langCode = keys.next()
                    val trackObj = ccObj.optJSONObject(langCode) ?: continue
                    val rawPath = trackObj.optString("path", "")
                        .replace("\\/", "/")
                        .trim()
                    val vttUrl = when {
                        rawPath.startsWith("http", ignoreCase = true) -> rawPath
                        rawPath.startsWith("//") -> "https:$rawPath"
                        else -> ""
                    }
                    if (vttUrl.isEmpty() || !seenSubs.add(vttUrl)) continue

                    val langLabel = trackObj.optString("language", "")
                        .trim()
                        .ifEmpty { langCode.uppercase() }

                    AnimeKillLogger.d("[Extractor:Rumble] Emitting subtitle '$langLabel' -> $vttUrl")
                    subtitleCallback(newSubtitleFile(langLabel, vttUrl))
                }
            }
        }

        if (seenSubs.isEmpty()) {
            for (match in RE_VTT_URL.findAll(rawSource)) {
                val vttUrl = match.value.replace("\\/", "/").trim()
                if (vttUrl.startsWith("http", ignoreCase = true) && seenSubs.add(vttUrl)) {
                    AnimeKillLogger.d("[Extractor:Rumble] Emitting fallback VTT -> $vttUrl")
                    subtitleCallback(newSubtitleFile("English", vttUrl))
                }
            }
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        AnimeKillLogger.d("[Extractor:Rumble] Fetching: $url")
        val cleanPath = url.substringBefore('?').substringBefore('#')
        if (cleanPath.endsWith(".mp4", ignoreCase = true) || cleanPath.endsWith(".m3u8", ignoreCase = true)) {
            val linkType = if (cleanPath.endsWith(".m3u8", ignoreCase = true))
                ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback(newExtractorLink(name, name, url, linkType) {
                this.referer = referer ?: url
            })
            return
        }

        val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            runCatching { app.get(url, referer = referer ?: mainUrl).text }.getOrNull()
        } ?: return

        val seenSubs = LinkedHashSet<String>()
        extractSubtitles(html, seenSubs, subtitleCallback)

        val configMatch = RE_JSON_CONFIG.find(html)
        val rawConfig = configMatch?.groupValues?.get(1).orEmpty()
        val videoId = if (rawConfig.isNotEmpty()) {
            runCatching {
                val jsonObj = JSONObject("{$rawConfig}")
                jsonObj.optJSONObject("video")?.optString("id")?.takeIf { it.isNotBlank() }
                    ?: (jsonObj.opt("video") as? String)?.takeIf { it.isNotBlank() }
            }.getOrNull() ?: RE_VIDEO_ID_FALLBACK.find(rawConfig)?.let {
                it.groupValues[1].ifEmpty { it.groupValues[2] }
            }?.takeIf { it.isNotBlank() }
        } else {
            null
        } ?: RE_EMBED_PATH_ID.find(cleanPath)?.groupValues?.get(1)

        if (!videoId.isNullOrBlank()) {
            val apiUrls = listOf(
                "$mainUrl/embedJS/u4/?ifr=0&dref=&request=video&ver=2&v=$videoId",
                "$mainUrl/embedJS/u3/?request=video&v=$videoId"
            )
            for (apiUrl in apiUrls) {
                AnimeKillLogger.d("[Extractor:Rumble] Fetching embedJS: $apiUrl")
                val apiResponse = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                    runCatching { app.get(apiUrl, referer = url).text }.getOrNull()
                } ?: continue

                extractSubtitles(apiResponse, seenSubs, subtitleCallback)
                if (extractFromEmbedJson(apiResponse, url, callback)) return
            }
        }

        val afterMp4 = html.substringAfter("{\"mp4", "")
        val scriptData = if (afterMp4.isEmpty()) html else afterMp4.substringBefore("\"evt\":{")
        extractFromHtmlFallback(scriptData, url, callback)
    }

    private suspend fun extractFromEmbedJson(
        rawResponse: String,
        refererUrl: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val startIdx = rawResponse.indexOf('{')
        val endIdx = rawResponse.lastIndexOf('}')
        if (startIdx == -1 || endIdx <= startIdx) return false

        val root = runCatching {
            JSONObject(rawResponse.substring(startIdx, endIdx + 1))
        }.getOrNull() ?: return false

        val emittedUrls = LinkedHashSet<String>()
        val emittedHeights = HashSet<Int>()
        var emitted = false

        suspend fun emitStreamUrl(rawUrl: String, heightHint: Int, forceHls: Boolean) {
            val cleanUrl = rawUrl.replace("\\/", "/").trim()
            if (cleanUrl.isBlank()) return
            if (!isRumbleHost(cleanUrl)) return
            if (JUNK_KEYWORDS.any { cleanUrl.contains(it, ignoreCase = true) }) return

            val isHls = forceHls || cleanUrl.contains(".m3u8", ignoreCase = true)
            if (!isHls && heightHint > 0 && heightHint in emittedHeights) return
            if (!emittedUrls.add(cleanUrl)) return
            if (!isHls && heightHint > 0) emittedHeights.add(heightHint)

            emitted = true
            if (isHls) {
                AnimeKillLogger.d("[Extractor:Rumble] Emitting HLS -> $cleanUrl")
                callback(
                    newExtractorLink(name, "$name (Auto)", cleanUrl, ExtractorLinkType.M3U8) {
                        this.referer = refererUrl
                        this.quality = Qualities.Unknown.value
                    }
                )
                val variants = runCatching {
                    withTimeoutOrNull(SPLIT_TIMEOUT_MS) {
                        M3u8Helper.generateM3u8(name, cleanUrl, refererUrl)
                    }
                }.getOrNull()
                variants?.forEach(callback)
            } else {
                val displayLabel = if (heightHint > 0) "$name ${heightHint}p" else name
                AnimeKillLogger.d("[Extractor:Rumble] Emitting MP4 ($displayLabel) -> $cleanUrl")
                callback(
                    newExtractorLink(name, displayLabel, cleanUrl, ExtractorLinkType.VIDEO) {
                        this.referer = refererUrl
                        this.quality = if (heightHint > 0) heightHint else Qualities.Unknown.value
                    }
                )
            }
        }

        suspend fun parseMediaNode(node: JSONObject?, forceHls: Boolean) {
            if (node == null) return

            val directUrl = node.optString("url").trim()
            if (directUrl.isNotEmpty()) {
                val meta = node.optJSONObject("meta")
                if (meta?.optBoolean("audio", true) == false) return
                val h = meta?.optInt("h", 0)?.takeIf { it > 0 }
                    ?: node.optInt("h", 0).takeIf { it > 0 }
                    ?: 0
                emitStreamUrl(directUrl, h, forceHls)
                return
            }

            val keys = node.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key.lowercase() in SKIP_NODE_KEYS) continue
                val entry = node.optJSONObject(key) ?: continue
                val entryUrl = entry.optString("url").trim()
                if (entryUrl.isEmpty()) continue

                val meta = entry.optJSONObject("meta")
                if (meta?.optBoolean("audio", true) == false) continue

                val h = meta?.optInt("h", 0)?.takeIf { it > 0 }
                    ?: entry.optInt("h", 0).takeIf { it > 0 }
                    ?: key.toIntOrNull()?.takeIf { it > 0 }
                    ?: 0

                emitStreamUrl(entryUrl, h, forceHls)
            }
        }

        val containers = listOfNotNull(
            root.optJSONObject("ua"),
            root.optJSONObject("u"),
            root
        )

        for (container in containers) {
            parseMediaNode(container.optJSONObject("hls"), forceHls = true)
            parseMediaNode(container.optJSONObject("mp4"), forceHls = false)
        }

        return emitted
    }

    private suspend fun extractFromHtmlFallback(
        scriptData: String,
        url: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val scrapedUrls = LinkedHashSet<String>()
        val emittedHeights = HashSet<Int>()
        var emitted = false

        RE_VIDEO_URL.findAll(scriptData).forEach { match ->
            val cleanUrl = match.value.replace("\\/", "/")
            if (!isRumbleHost(cleanUrl)) return@forEach
            if (JUNK_KEYWORDS.any { cleanUrl.contains(it, ignoreCase = true) }) return@forEach

            if (cleanUrl.contains(".m3u8", ignoreCase = true)) {
                if (!scrapedUrls.add(cleanUrl)) return@forEach
                emitted = true
                callback.invoke(
                    newExtractorLink(name, "$name (Auto)", cleanUrl, ExtractorLinkType.M3U8) {
                        this.referer = url
                        this.quality = Qualities.Unknown.value
                    }
                )
                val variants = runCatching {
                    withTimeoutOrNull(SPLIT_TIMEOUT_MS) {
                        M3u8Helper.generateM3u8(name, cleanUrl, url)
                    }
                }.getOrNull()
                variants?.forEach(callback)
            } else if (cleanUrl.contains(".mp4", ignoreCase = true)) {
                val startIndex = maxOf(0, match.range.first - 150)
                val precedingText = scriptData.substring(startIndex, match.range.first)
                val qMatch = RE_QUALITY_H.findAll(precedingText).lastOrNull()
                    ?: RE_QUALITY_BRACE.findAll(precedingText).lastOrNull()
                val height = qMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0

                if (height > 0 && height in emittedHeights) return@forEach
                if (!scrapedUrls.add(cleanUrl)) return@forEach
                if (height > 0) emittedHeights.add(height)

                emitted = true
                val displayLabel = if (height > 0) "$name ${height}p" else name
                callback(
                    newExtractorLink(name, displayLabel, cleanUrl, ExtractorLinkType.VIDEO) {
                        this.referer = url
                        this.quality = if (height > 0) height else Qualities.Unknown.value
                    }
                )
            }
        }

        return emitted
    }
}

class AnimeKillOdyseeExtractor : ExtractorApi() {
    override var name = "Odysee"
    override var mainUrl = "https://odysee.com"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private val RE_CONTENT_URL = Regex(""""contentUrl"\s*:\s*"(https?:\\?/\\?/[^"]+)"""")
        private val RE_ODYCDN_STREAM = Regex("""(https?:\\?/\\?/player\.odycdn\.com/[^"'\s<>]+)""")
        private val RE_M3U8 = Regex("""(https?:\\?/\\?/[^"'\s<>]+?\.m3u8[^"'\s<>]*)""")
        private val RE_MP4 = Regex("""(https?:\\?/\\?/[^"'\s<>]+?\.mp4[^"'\s<>]*)""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        AnimeKillLogger.d("[Extractor:Odysee] Fetching: $url")
        val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            runCatching { app.get(url, referer = referer ?: mainUrl).text }.getOrNull()
        } ?: return

        val candidates = linkedSetOf<String>()
        RE_M3U8.findAll(html).forEach { candidates += it.groupValues[1].replace("\\/", "/") }
        RE_CONTENT_URL.findAll(html).forEach { candidates += it.groupValues[1].replace("\\/", "/") }
        RE_ODYCDN_STREAM.findAll(html).forEach { candidates += it.groupValues[1].replace("\\/", "/") }
        RE_MP4.findAll(html).forEach { candidates += it.groupValues[1].replace("\\/", "/") }

        for (streamUrl in candidates) {
            if (streamUrl.contains(".jpg", ignoreCase = true) || streamUrl.contains(".webp", ignoreCase = true)) continue
            val isHls = streamUrl.contains(".m3u8", ignoreCase = true)
            AnimeKillLogger.d("[Extractor:Odysee] Emitting (${if (isHls) "M3U8" else "VIDEO"}): $streamUrl")
            callback(
                newExtractorLink(
                    name,
                    name,
                    streamUrl,
                    if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = url
                    this.quality = Qualities.Unknown.value
                }
            )
            return
        }
    }
}

package com.luciferdonghua

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.extractors.StreamWishExtractor
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.unshortenLinkSafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI

// ==========================================
// VIDHIDE / STREAMWISH (from FootballReplays)
// ==========================================
class VidhidePro : StreamWishExtractor() {
    override val name = "VidHide"
    override val mainUrl = "https://vidhidepro.com"
}

class VidhidePlus : StreamWishExtractor() {
    override val name = "VidHide"
    override val mainUrl = "https://vidhideplus.com"
}

class VidhideHub : StreamWishExtractor() {
    override val name = "VidHide"
    override val mainUrl = "https://vidhidehub.com"
}

class Dhtpre : StreamWishExtractor() {
    override val name = "Dhtpre"
    override val mainUrl = "https://dhtpre.com"
}

// ==========================================
// RUMBLE (AnimeKill cc subtitles + DonghuaStream JSON node parser & CancellationException safety)
// ==========================================
class Rumble : ExtractorApi() {
    override var name = "Rumble"
    override var mainUrl = "https://rumble.com"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private const val SPLIT_TIMEOUT_MS = 2_500L

        private val DEFAULT_HEADERS = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36",
            "Accept-Language" to "en-US,en;q=0.9"
        )

        private val RE_VIDEO_URL = Regex(
            """https?:(?:\\/|/)(?:\\/|/)[^"'\s<>‘’“”]+\.(?:mp4|m3u8)[^"'\s<>‘’“”]*""",
            RegexOption.IGNORE_CASE
        )
        private val RE_VTT_URL = Regex(
            """https?:(?:\\/|/)(?:\\/|/)[^"'\s<>‘’“”]+\.vtt[^"'\s<>‘’“”]*""",
            RegexOption.IGNORE_CASE
        )
        private val RE_CC_KEY = Regex(""""cc"\s*:\s*\{""")
        private val RE_QUALITY_H = Regex("""(?:\\"h\\"|"h")\s*:\s*(\d{3,4})""")
        private val RE_QUALITY_BRACE = Regex("""(?:\\"|")(\d{3,4})(?:\\"|")\s*:\s*\{""")
        private val RE_JSON_CONFIG =
            Regex("""Rumble\(\s*['"]play['"]\s*,\s*\{(.*?)\}\s*\)""", RegexOption.DOT_MATCHES_ALL)
        private val RE_VIDEO_ID_FALLBACK = Regex(
            """"video"\s*:\s*(?:\{[^}]*?"id"\s*:\s*"([a-zA-Z0-9_-]+)"|"([a-zA-Z0-9_-]+)")"""
        )
        private val RE_EMBED_PATH_ID = Regex("""/embed/([a-zA-Z0-9_-]+)""", RegexOption.IGNORE_CASE)
        private val RE_PUB_PARAM = Regex("""[?&]pub=([a-zA-Z0-9._-]+)""", RegexOption.IGNORE_CASE)

        private val JUNK_KEYWORDS = listOf(
            "/assets/",
            "timeline",
            "storyboard",
            "loop",
            "preview",
            "tracker",
            "thumb",
            ".tar",
            ".faa.mp4",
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
            if (host.startsWith("a.ads.") || host.startsWith("ads.")) return false
            return host == "rumble.com" || host.endsWith(".rumble.com") ||
                host == "rumble.cloud" || host.endsWith(".rumble.cloud") ||
                host == "1a-1791.com" || host.endsWith(".1a-1791.com") ||
                host == "rmbl.ws" || host.endsWith(".rmbl.ws")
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

                    subtitleCallback(newSubtitleFile(langLabel, vttUrl))
                }
            }
        }

        if (seenSubs.isEmpty()) {
            for (match in RE_VTT_URL.findAll(rawSource)) {
                val vttUrl = match.value.replace("\\/", "/").trim()
                if (vttUrl.startsWith("http", ignoreCase = true) && seenSubs.add(vttUrl)) {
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
        val cleanPath = url.substringBefore('?').substringBefore('#')
        if (cleanPath.endsWith(".mp4", ignoreCase = true) || cleanPath.endsWith(".m3u8", ignoreCase = true)) {
            val linkType = if (cleanPath.endsWith(".m3u8", ignoreCase = true))
                ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback(newExtractorLink(name, name, url, linkType) {
                this.referer = referer ?: url
                this.headers = DEFAULT_HEADERS
            })
            return
        }

        val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            try {
                app.get(url, referer = referer ?: "$mainUrl/", headers = DEFAULT_HEADERS).text
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(name, "Failed fetching $url: ${e.message}")
                null
            }
        } ?: return

        val seenSubs = LinkedHashSet<String>()
        extractSubtitles(html, seenSubs, subtitleCallback)

        val configMatch = RE_JSON_CONFIG.find(html)
        val rawConfig = configMatch?.groupValues?.get(1).orEmpty()
        val videoId = if (rawConfig.isNotEmpty()) {
            try {
                val jsonObj = JSONObject("{$rawConfig}")
                jsonObj.optJSONObject("video")?.optString("id")?.takeIf { it.isNotBlank() }
                    ?: (jsonObj.opt("video") as? String)?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            } ?: RE_VIDEO_ID_FALLBACK.find(rawConfig)?.let {
                it.groupValues[1].ifEmpty { it.groupValues[2] }
            }?.takeIf { it.isNotBlank() }
        } else {
            null
        } ?: RE_EMBED_PATH_ID.find(cleanPath)?.groupValues?.get(1)

        val pub = RE_PUB_PARAM.find(url)?.groupValues?.get(1).orEmpty()
        val pubSuffix = if (pub.isNotEmpty()) "&pub=$pub" else ""

        if (!videoId.isNullOrBlank()) {
            val apiUrls = listOf(
                "$mainUrl/embedJS/u4/?ifr=0&dref=&request=video&ver=2&v=$videoId$pubSuffix",
                "$mainUrl/embedJS/u3/?request=video&v=$videoId$pubSuffix"
            )
            for (apiUrl in apiUrls) {
                val apiResponse = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                    try {
                        app.get(apiUrl, referer = url, headers = DEFAULT_HEADERS).text
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(name, "Rumble API failed ($apiUrl): ${e.message}")
                        null
                    }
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

        val root = try {
            JSONObject(rawResponse.substring(startIdx, endIdx + 1))
        } catch (_: Exception) {
            return false
        }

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
                callback(
                    newExtractorLink(name, "$name (Auto)", cleanUrl, ExtractorLinkType.M3U8) {
                        this.referer = refererUrl
                        this.headers = DEFAULT_HEADERS
                        this.quality = Qualities.Unknown.value
                    }
                )
                val variants = try {
                    withTimeoutOrNull(SPLIT_TIMEOUT_MS) {
                        M3u8Helper.generateM3u8(name, cleanUrl, refererUrl, headers = DEFAULT_HEADERS)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                variants?.forEach(callback)
            } else {
                val displayLabel = if (heightHint > 0) "$name ${heightHint}p" else name
                callback(
                    newExtractorLink(name, displayLabel, cleanUrl, ExtractorLinkType.VIDEO) {
                        this.referer = refererUrl
                        this.headers = DEFAULT_HEADERS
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
                callback(
                    newExtractorLink(name, "$name (Auto)", cleanUrl, ExtractorLinkType.M3U8) {
                        this.referer = url
                        this.headers = DEFAULT_HEADERS
                        this.quality = Qualities.Unknown.value
                    }
                )
                val variants = try {
                    withTimeoutOrNull(SPLIT_TIMEOUT_MS) {
                        M3u8Helper.generateM3u8(name, cleanUrl, url, headers = DEFAULT_HEADERS)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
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
                        this.headers = DEFAULT_HEADERS
                        this.quality = if (height > 0) height else Qualities.Unknown.value
                    }
                )
            }
        }

        return emitted
    }
}

// ==========================================
// OK.RU (DonghuaStream videoPlayerMetadata + AnimeKill data-options fallback)
// ==========================================
class OkRuCustom : ExtractorApi() {
    override var name = "OkRu"
    override var mainUrl = "https://ok.ru"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"

        private val OKRU_HEADERS = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "https://ok.ru/",
            "Origin" to "https://ok.ru"
        )

        private val RE_VIDEO_ID = Regex("""/video(?:embed)?/(\d+)""", RegexOption.IGNORE_CASE)
        private val RE_MID_PARAM = Regex("""[?&]mid=(\d+)""", RegexOption.IGNORE_CASE)
        private val QUALITY_MAP = mapOf(
            "mobile" to Qualities.P144.value,
            "lowest" to Qualities.P240.value,
            "low" to Qualities.P360.value,
            "sd" to Qualities.P480.value,
            "hd" to Qualities.P720.value,
            "full" to Qualities.P1080.value,
            "quad" to Qualities.P1440.value,
            "ultra" to Qualities.P2160.value,
        )

        private fun cleanUrl(raw: String): String =
            raw.replace("\\u0026", "&", ignoreCase = true)
                .replace("\\/", "/")
                .replace("&amp;", "&")
                .trim()
    }

    private suspend fun emitOkRuLinks(
        videos: List<Pair<String, String>>,
        hlsRaw: String,
        dashRaw: String,
        refererUrl: String,
        emittedUrls: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var emittedAny = false

        for ((qRaw, urlRaw) in videos) {
            val vidUrl = cleanUrl(urlRaw)
            if (vidUrl.isBlank() || !vidUrl.startsWith("http", ignoreCase = true) || vidUrl.contains("usr_login")) continue
            if (!emittedUrls.add(vidUrl)) continue

            val qName = qRaw.lowercase()
            val qualityValue = QUALITY_MAP[qName] ?: Qualities.Unknown.value
            val displayLabel = if (qualityValue != Qualities.Unknown.value) {
                "$name MP4 ${qualityValue}p"
            } else {
                "$name MP4 ${qName.ifBlank { "Auto" }}"
            }

            callback(
                newExtractorLink(
                    source = name,
                    name = displayLabel,
                    url = vidUrl,
                    type = INFER_TYPE
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = OKRU_HEADERS
                    this.quality = qualityValue
                }
            )
            emittedAny = true
        }

        val hlsUrl = cleanUrl(hlsRaw)
        var hlsSucceeded = false
        if (hlsUrl.startsWith("http", ignoreCase = true) && !hlsUrl.contains("usr_login")) {
            val hlsLinks = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                try {
                    M3u8Helper.generateM3u8("$name HLS", hlsUrl, refererUrl, headers = OKRU_HEADERS)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            } ?: emptyList()

            if (hlsLinks.isNotEmpty()) {
                hlsLinks.forEach { link ->
                    if (emittedUrls.add(link.url)) {
                        callback(link)
                        emittedAny = true
                    }
                }
                hlsSucceeded = true
            } else if (emittedUrls.add(hlsUrl)) {
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name HLS (Auto)",
                        url = hlsUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = OKRU_HEADERS
                        this.quality = Qualities.Unknown.value
                    }
                )
                hlsSucceeded = true
                emittedAny = true
            }
        }

        if (!hlsSucceeded) {
            val dashUrl = cleanUrl(dashRaw)
            if (dashUrl.startsWith("http", ignoreCase = true) && !dashUrl.contains("usr_login") && emittedUrls.add(dashUrl)) {
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name DASH",
                        url = dashUrl,
                        type = ExtractorLinkType.DASH
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = OKRU_HEADERS
                    }
                )
                emittedAny = true
            }
        }

        return emittedAny
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val emittedUrls = LinkedHashSet<String>()
        try {
            val id = RE_VIDEO_ID.find(url)?.groupValues?.get(1)
                ?: RE_MID_PARAM.find(url)?.groupValues?.get(1)
                ?: url.substringAfterLast("/").substringBefore("?").substringBefore("#")

            if (id.isBlank() || !id.all { it.isDigit() }) return

            // 1. Primary: DonghuaStream videoPlayerMetadata POST
            val apiUrl = "$mainUrl/dk?cmd=videoPlayerMetadata&mid=$id"
            val json = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                try {
                    app.post(
                        apiUrl,
                        referer = referer ?: url,
                        headers = OKRU_HEADERS
                    ).parsedSafe<OkRuResponse>()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }

            if (json != null) {
                val mp4s = json.videos.orEmpty().mapNotNull { v ->
                    val u = v.url ?: return@mapNotNull null
                    (v.name ?: "") to u
                }
                val ok = emitOkRuLinks(
                    videos = mp4s,
                    hlsRaw = json.hlsManifestUrl.orEmpty(),
                    dashRaw = json.dashManifestUrl.orEmpty(),
                    refererUrl = "$mainUrl/",
                    emittedUrls = emittedUrls,
                    callback = callback
                )
                if (ok) return
            }

            // 2. Fallback: AnimeKill embed HTML div[data-options] -> flashvars.metadata
            val embedUrl = "$mainUrl/videoembed/$id"
            val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                try {
                    app.get(embedUrl, headers = OKRU_HEADERS).text
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            } ?: return

            val dataOptions = Jsoup.parse(html).selectFirst("div[data-options]")?.attr("data-options").orEmpty()
            if (dataOptions.isBlank()) return

            val root = runCatching { JSONObject(dataOptions) }.getOrNull() ?: return
            val flashvars = root.optJSONObject("flashvars")
                ?: runCatching { JSONObject(root.optString("flashvars")) }.getOrNull()
                ?: return
            val metadataStr = flashvars.optString("metadata", "")
            if (metadataStr.isBlank()) return
            val metadata = runCatching { JSONObject(metadataStr) }.getOrNull() ?: return

            val mp4s = mutableListOf<Pair<String, String>>()
            val videosArr = metadata.optJSONArray("videos")
            if (videosArr != null) {
                for (i in 0 until videosArr.length()) {
                    val v = videosArr.optJSONObject(i) ?: continue
                    val u = v.optString("url", "")
                    if (u.isNotBlank()) mp4s.add(v.optString("name", "") to u)
                }
            }

            val hlsUrl = metadata.optString("hlsManifestUrl", "")
                .ifBlank { metadata.optString("hlsMasterPlaylistUrl", "") }
            val dashUrl = metadata.optString("dashManifestUrl", "")

            emitOkRuLinks(
                videos = mp4s,
                hlsRaw = hlsUrl,
                dashRaw = dashUrl,
                refererUrl = embedUrl,
                emittedUrls = emittedUrls,
                callback = callback
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(name, "OkRu extraction failed for $url: ${e.message}")
        }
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

// ==========================================
// DAILYMOTION (from DonghuaWorld — JSON metadata, .srt subtitles & separate-audio safe HLS)
// ==========================================
class DailymotionCustom : ExtractorApi() {
    override val name = "Dailymotion"
    override val mainUrl = "https://www.dailymotion.com"
    override val requiresReferer = false

    companion object {
        private const val METADATA_TIMEOUT_MS = 10_000L
        private const val MANIFEST_TIMEOUT_MS = 8_000L

        private val RE_DM_ID = Regex(
            """(?:[?&]video=|/(?:embed/)?video/|dai\.ly/)([kx][a-zA-Z0-9]+)""",
            RegexOption.IGNORE_CASE
        )

        private fun cleanUrl(raw: String): String =
            raw.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&").trim()
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val resolvedInput = if (url.contains("dai.ly", ignoreCase = true)) {
            try {
                withTimeoutOrNull(METADATA_TIMEOUT_MS) { unshortenLinkSafe(url) } ?: url
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                url
            }
        } else {
            url
        }

        val videoId = RE_DM_ID.find(resolvedInput)?.groupValues?.get(1) ?: return
        val embedOrigin = if (resolvedInput.contains("geo.dailymotion.com", ignoreCase = true)) {
            "https://geo.dailymotion.com"
        } else {
            "https://www.dailymotion.com"
        }
        val embedReferer = "$embedOrigin/embed/video/$videoId"

        val metadataUrl = "$mainUrl/player/metadata/video/$videoId"
        val reqHeaders = buildMap {
            put("Accept", "application/json, text/plain, */*")
            put("Referer", if (!referer.isNullOrBlank()) referer else embedReferer)
        }

        val responseText = try {
            withTimeoutOrNull(METADATA_TIMEOUT_MS) {
                app.get(metadataUrl, headers = reqHeaders).text
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return

        val root = try {
            JSONObject(responseText)
        } catch (_: Exception) {
            return
        }
        if (root.has("error") && !root.isNull("error")) return

        // 1. Subtitles (prefer .srt when available)
        root.optJSONObject("subtitles")?.optJSONObject("data")?.let { subsData ->
            val seenSubs = LinkedHashSet<String>()
            val langKeys = subsData.keys()
            while (langKeys.hasNext()) {
                val langCode = langKeys.next()
                val trackObj = subsData.optJSONObject(langCode) ?: continue
                val label = trackObj.optString("label").trim().ifEmpty { langCode.uppercase() }
                val urlsArr = trackObj.optJSONArray("urls") ?: continue

                var chosenUrl = ""
                for (i in 0 until urlsArr.length()) {
                    val candidate = cleanUrl(urlsArr.optString(i))
                    if (!candidate.startsWith("http", ignoreCase = true)) continue
                    if (chosenUrl.isEmpty() || candidate.contains(".srt", ignoreCase = true)) {
                        chosenUrl = candidate
                    }
                }
                if (chosenUrl.isNotEmpty() && seenSubs.add(chosenUrl)) {
                    subtitleCallback(newSubtitleFile(label, chosenUrl))
                }
            }
        }

        // 2. Streams: prefer "auto" HLS with separate-audio check
        val qualities = root.optJSONObject("qualities") ?: return
        val streamHeaders = mapOf(
            "Origin" to embedOrigin,
            "Referer" to "$embedOrigin/"
        )

        val autoArr = qualities.optJSONArray("auto")
        var masterUrl: String? = null
        if (autoArr != null) {
            for (i in 0 until autoArr.length()) {
                val candidate = cleanUrl(autoArr.optJSONObject(i)?.optString("url").orEmpty())
                if (candidate.startsWith("http", ignoreCase = true) &&
                    candidate.contains(".m3u8", ignoreCase = true)
                ) {
                    masterUrl = candidate
                    break
                }
            }
        }

        if (masterUrl != null) {
            val masterText = try {
                withTimeoutOrNull(MANIFEST_TIMEOUT_MS) {
                    app.get(masterUrl, headers = streamHeaders).text
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val hasSeparateAudio = masterText.isNullOrBlank() ||
                masterText.contains("EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)

            if (hasSeparateAudio) {
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name (Auto)",
                        url = masterUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$embedOrigin/"
                        this.headers = streamHeaders
                        this.quality = Qualities.Unknown.value
                    }
                )
                return
            }

            val splitLinks = try {
                withTimeoutOrNull(MANIFEST_TIMEOUT_MS) {
                    M3u8Helper.generateM3u8(
                        name,
                        masterUrl,
                        "$embedOrigin/",
                        headers = streamHeaders
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }.orEmpty()

            if (splitLinks.isNotEmpty()) {
                splitLinks.forEach(callback)
            } else {
                callback(
                    newExtractorLink(
                        source = name,
                        name = "$name (Auto)",
                        url = masterUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$embedOrigin/"
                        this.headers = streamHeaders
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
            return
        }

        // Fallback: explicit quality keys inside qualities JSON
        val qKeys = qualities.keys()
        while (qKeys.hasNext()) {
            val qKey = qKeys.next()
            if (qKey.equals("auto", ignoreCase = true)) continue
            val arr = qualities.optJSONArray(qKey) ?: continue
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val streamUrl = cleanUrl(obj.optString("url"))
                if (!streamUrl.startsWith("http", ignoreCase = true)) continue
                val isHls = streamUrl.contains(".m3u8", ignoreCase = true)
                val qVal = qKey.toIntOrNull() ?: Qualities.Unknown.value
                callback(
                    newExtractorLink(
                        source = name,
                        name = if (qVal != Qualities.Unknown.value) "$name ${qVal}p" else name,
                        url = streamUrl,
                        type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "$embedOrigin/"
                        this.headers = streamHeaders
                        this.quality = qVal
                    }
                )
            }
        }
    }
}

internal fun extractUrlHost(url: String): String? = try {
    URI(url).host?.lowercase()?.removePrefix("www.")
} catch (_: Exception) {
    null
}

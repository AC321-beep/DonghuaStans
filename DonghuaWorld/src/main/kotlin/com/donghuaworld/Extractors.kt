package com.donghuaworld

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.unshortenLinkSafe
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import java.util.Locale

open class Rumble : ExtractorApi() {
    override val name = "Rumble"
    override val mainUrl = "https://rumble.com"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private const val M3U8_TIMEOUT_MS = 6_000L

        private val RE_SUB_CANDIDATE = Regex(
            """(["'])([^"']*(?:\.(?:vtt|srt|ass)(?:[?#]|$)|/subtitles?/|/captions?/|/sub/|[?&]lang=)[^"']*)(\1)""",
            RegexOption.IGNORE_CASE
        )
        private val RE_SUB_EXT = Regex("""\.(?:vtt|srt|ass)(?:[?#]|$)""", RegexOption.IGNORE_CASE)
        private val RE_SUB_PATH = Regex("""(?:/subtitles?/|/captions?/|/sub/)""", RegexOption.IGNORE_CASE)
        private val RE_SUB_LANG_HINT = Regex("""(?:sub|caption|track|vtt|srt|ass)""", RegexOption.IGNORE_CASE)
        private val RE_NON_SUB_EXT = Regex(
            """\.(?:mp4|m3u8|ts|webm|jpg|jpeg|png|webp|gif|svg|js|css|html?|php|json|xml|woff2?|ttf|ico)(?:[?#]|$)""",
            RegexOption.IGNORE_CASE
        )
        private val RE_SUB_LABEL = Regex(
            """(?:label|name|title|language|lang)["']?\s*:\s*(["'])([^"']+)(\1)""",
            RegexOption.IGNORE_CASE
        )
        private val RE_MEDIA_URL = Regex("""https?://[^\s"'<>\\‘’“”]+\.(?:mp4|m3u8)[^\s"'<>\\‘’“”]*""")
        private val RE_QUALITY_H = Regex("\"?h\"?\\s*:\\s*(\\d{3,4})")
        private val RE_QUALITY_BRACE = Regex("\"(\\d{3,4})\"\\s*:\\s*\\{")
        private val RE_LANG_SHORT = Regex("""(?:/|_|-|\?lang=|&lang=)([a-zA-Z]{2,3})(?:\.(?:vtt|srt|ass)|\?|&|$)""")
        private val RE_LANG_FULL = Regex("""(?:/|_|-|\?lang=|&lang=)([a-zA-Z]{4,})(?:\.(?:vtt|srt|ass)|\?|&|$)""")
        private val RE_VTT_URL = Regex(
            """https?:(?:\/|/)(?:\/|/)[^"'\s<>‘’“”]+\.vtt[^"'\s<>‘’“”]*""",
            RegexOption.IGNORE_CASE
        )
        private val RE_CC_KEY = Regex(""""cc"\s*:\s*\{""")
        private val RE_JSON_CONFIG = Regex("""Rumble\(\s*['"]play['"]\s*,\s*\{(.*?)\}\s*\)""", RegexOption.DOT_MATCHES_ALL)
        private val RE_VIDEO_ID_FALLBACK = Regex(""""video"\s*:\s*(?:\{[^}]*?"id"\s*:\s*"([a-zA-Z0-9_-]+)"|"([a-zA-Z0-9_-]+)")""")
        private val RE_EMBED_PATH_ID = Regex("""/embed/([a-zA-Z0-9_-]+)""", RegexOption.IGNORE_CASE)
        private val RE_PUB_PARAM = Regex("""[?&]pub=([a-zA-Z0-9._-]+)""", RegexOption.IGNORE_CASE)
        private val JUNK_TOKENS = listOf("/assets/", "loop", "preview", "tracker", "thumb")

        private fun extractBalancedObject(source: String, openBraceIndex: Int): String? {
            if (openBraceIndex < 0 || openBraceIndex >= source.length || source[openBraceIndex] != '{') return null
            var depth = 0
            var inString = false
            var escaped = false
            for (i in openBraceIndex until source.length) {
                val ch = source[i]
                if (escaped) { escaped = false; continue }
                if (ch == '\\') { escaped = true; continue }
                if (ch == '"') { inString = !inString; continue }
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

    private suspend fun extractSubtitlesFromJson(
        rawSource: String,
        seenSubs: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit
    ) {
        val ccMatch = RE_CC_KEY.find(rawSource)
        if (ccMatch != null) {
            val ccRawJson = extractBalancedObject(rawSource, ccMatch.range.last)
            val ccObj = ccRawJson?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (ccObj != null) {
                val keys = ccObj.keys()
                while (keys.hasNext()) {
                    val langCode = keys.next()
                    val trackObj = ccObj.optJSONObject(langCode) ?: continue
                    val rawPath = trackObj.optString("path", "").replace("\\/", "/").trim()
                    val vttUrl = when {
                        rawPath.startsWith("http", ignoreCase = true) -> rawPath
                        rawPath.startsWith("//") -> "https:$rawPath"
                        else -> ""
                    }
                    if (vttUrl.isEmpty() || !seenSubs.add(vttUrl)) continue
                    val langLabel = trackObj.optString("language", "").trim().ifEmpty { langCode.uppercase() }
                    subtitleCallback(newSubtitleFile(guessLanguage(langLabel, vttUrl), vttUrl))
                }
            }
        }
        if (seenSubs.isEmpty()) {
            for (match in RE_VTT_URL.findAll(rawSource)) {
                val vttUrl = match.value.replace("\\/", "/").trim()
                if (vttUrl.startsWith("http", ignoreCase = true) && seenSubs.add(vttUrl)) {
                    subtitleCallback(newSubtitleFile(guessLanguage("English", vttUrl), vttUrl))
                }
            }
        }
    }

    private fun isSubtitleCandidate(raw: String): Boolean {
        if (!(raw.startsWith("http://", true) || raw.startsWith("https://", true) ||
                raw.startsWith("//") || raw.startsWith("/"))
        ) return false
        if (RE_SUB_EXT.containsMatchIn(raw)) return true
        if (RE_NON_SUB_EXT.containsMatchIn(raw) || raw.trimEnd().endsWith("/")) return false
        if (RE_SUB_PATH.containsMatchIn(raw)) return true
        return (raw.contains("?lang=", true) || raw.contains("&lang=", true)) &&
            RE_SUB_LANG_HINT.containsMatchIn(raw)
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val html = try {
            withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                app.get(url, referer = referer ?: mainUrl).text
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return

        val cleanHtml = html.replace("\\\"", "\"").replace("\\/", "/").replace("\\u0026", "&")
        val extractedSubs = mutableSetOf<String>()

        // 0. Parse Rumble JSON "cc" object from HTML and embedJS APIs (ported from LuciferDonghua)
        extractSubtitlesFromJson(html, extractedSubs, subtitleCallback)
        val cleanPath = url.substringBefore('?').substringBefore('#')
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
        } else null ?: RE_EMBED_PATH_ID.find(cleanPath)?.groupValues?.get(1)
        val pub = RE_PUB_PARAM.find(url)?.groupValues?.get(1).orEmpty()
        val pubSuffix = if (pub.isNotEmpty()) "&pub=$pub" else ""
        if (!videoId.isNullOrBlank() && url.contains("rumble.com", ignoreCase = true)) {
            val apiUrls = listOf(
                "$mainUrl/embedJS/u4/?ifr=0&dref=&request=video&ver=2&v=$videoId$pubSuffix",
                "$mainUrl/embedJS/u3/?request=video&v=$videoId$pubSuffix"
            )
            for (apiUrl in apiUrls) {
                val apiResponse = try {
                    withTimeoutOrNull(FETCH_TIMEOUT_MS) { app.get(apiUrl, referer = url).text }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) { null } ?: continue
                extractSubtitlesFromJson(apiResponse, extractedSubs, subtitleCallback)
                if (extractedSubs.isNotEmpty()) break
            }
        }

        // 1. Subtitles
        try {
            Jsoup.parse(cleanHtml).select("track").forEach { track ->
                val src = track.attr("src").trim()
                if (src.isNotBlank()) {
                    val subUrl = resolveUrl(src, url).replace("1a-1791.com", "hugh.cdn.rumble.cloud")
                    if (extractedSubs.add(subUrl)) {
                        val label = track.attr("label").ifEmpty { track.attr("srclang") }
                        subtitleCallback(newSubtitleFile(guessLanguage(label, subUrl), subUrl))
                    }
                }
            }
        } catch (_: Exception) {
            // Ignore Jsoup parse errors
        }

        RE_SUB_CANDIDATE.findAll(cleanHtml).forEach { subMatch ->
            val subRaw = subMatch.groupValues[2].trim()
            if (!isSubtitleCandidate(subRaw)) return@forEach

            val subUrl = resolveUrl(subRaw, url).replace("1a-1791.com", "hugh.cdn.rumble.cloud")
            if (extractedSubs.add(subUrl)) {
                val matchIndex = subMatch.range.first
                var startBrace = cleanHtml.lastIndexOf('{', matchIndex)
                if (startBrace == -1 || matchIndex - startBrace > 150) startBrace = maxOf(0, matchIndex - 100)

                var endBrace = cleanHtml.indexOf('}', matchIndex)
                if (endBrace == -1 || endBrace - matchIndex > 150) endBrace = minOf(cleanHtml.length, matchIndex + 100)

                val context = cleanHtml.substring(startBrace, endBrace + 1)
                val extractedLabel = RE_SUB_LABEL.find(context)?.groupValues?.get(2)?.trim().orEmpty()
                subtitleCallback(newSubtitleFile(guessLanguage(extractedLabel, subUrl), subUrl))
            }
        }

        // 2. Video streams (m3u8 & mp4)
        val scrapedUrls = mutableSetOf<String>()
        RE_MEDIA_URL.findAll(cleanHtml).forEach { match ->
            val cleanUrl = match.value
            if (JUNK_TOKENS.any { cleanUrl.contains(it, ignoreCase = true) }) return@forEach
            if (!scrapedUrls.add(cleanUrl)) return@forEach

            if (cleanUrl.contains(".m3u8", ignoreCase = true)) {
                val links = try {
                    withTimeoutOrNull(M3U8_TIMEOUT_MS) {
                        M3u8Helper.generateM3u8(name, cleanUrl, url)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                links?.forEach(callback)
            } else if (cleanUrl.contains(".mp4", ignoreCase = true)) {
                val startIndex = maxOf(0, match.range.first - 150)
                val precedingText = cleanHtml.substring(startIndex, match.range.first)

                val qMatch = RE_QUALITY_H.findAll(precedingText).lastOrNull()
                    ?: RE_QUALITY_BRACE.findAll(precedingText).lastOrNull()

                var displayLabel = name
                var qualityInt = Qualities.Unknown.value
                if (qMatch != null) {
                    val qStr = qMatch.groupValues[1]
                    displayLabel = "$name ${qStr}p"
                    qualityInt = qStr.toIntOrNull() ?: Qualities.Unknown.value
                }

                callback(
                    newExtractorLink(
                        name = name,
                        source = displayLabel,
                        url = cleanUrl,
                        type = INFER_TYPE
                    ) {
                        this.referer = url
                        this.quality = qualityInt
                    }
                )
            }
        }
    }

    private fun resolveUrl(path: String, currentUrl: String): String {
        if (path.startsWith("http")) return path
        if (path.startsWith("//")) return "https:$path"

        return try {
            val uri = java.net.URI(currentUrl)
            if (path.startsWith("/")) {
                "${uri.scheme}://${uri.host}$path"
            } else {
                val basePath = uri.path.substringBeforeLast("/")
                "${uri.scheme}://${uri.host}$basePath/$path"
            }
        } catch (_: Exception) {
            if (path.startsWith("/")) "$mainUrl$path" else "$mainUrl/$path"
        }
    }

    private fun guessLanguage(label: String, url: String): String {
        val cleanLabel = label.trim()

        fun resolveCode(code: String): String? {
            if (code.length !in 2..3) return null
            val display = Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH)
            return if (!display.equals(code, ignoreCase = true) && display.isNotBlank()) display else null
        }

        if (cleanLabel.isNotBlank() && !cleanLabel.equals("unknown", ignoreCase = true)) {
            resolveCode(cleanLabel)?.let { return it }
            if (cleanLabel.length > 3) {
                return cleanLabel.replaceFirstChar { it.uppercase() }
            }
        }

        RE_LANG_SHORT.find(url)?.groupValues?.get(1)?.let { resolveCode(it) }?.let { return it }

        val fullWordMatch = RE_LANG_FULL.find(url)?.groupValues?.get(1)
        if (fullWordMatch != null && !fullWordMatch.equals("unknown", ignoreCase = true)) {
            return fullWordMatch.replaceFirstChar { it.uppercase() }
        }

        return if (cleanLabel.isNotBlank()) {
            cleanLabel.replaceFirstChar { it.uppercase() }
        } else {
            "Unknown"
        }
    }
}

class Donghuaplanet : Rumble() {
    override val name = "DonghuaPlanet"
    override val mainUrl = "https://player.donghuaplanet.com"
    override val requiresReferer = true
}

class PlayerDonghuaworld : Rumble() {
    override val name = "DonghuaWorld Player"
    override val mainUrl = "https://player.donghuaworld.in"
    override val requiresReferer = true
}

class PlayiDonghuaworld : ExtractorApi() {
    override val name = "DonghuaWorld Playi"
    override val mainUrl = "https://playi.donghuaworld.com"
    override val requiresReferer = true

    companion object {
        private const val RELAY_URL = "https://playing.donghuaworld.com/"
        private const val FETCH_TIMEOUT_MS = 12_000L
        private const val M3U8_TIMEOUT_MS = 6_000L
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val videoId = url
            .substringBefore('?')
            .substringBefore('#')
            .trimEnd('/')
            .substringAfterLast('/')
        if (videoId.isBlank()) return

        val relayApi = "$RELAY_URL?json=1&id=$videoId"
        val responseText = try {
            withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                app.get(relayApi, referer = "$mainUrl/").text
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

        val emittedUrls = LinkedHashSet<String>()
        var emittedAny = false

        if (!responseText.isNullOrBlank() && responseText.trimStart().startsWith("{")) {
            val root = runCatching { JSONObject(responseText) }.getOrNull()
            val data = root?.takeIf { it.optBoolean("ok", false) }?.optJSONObject("data")
            if (data != null) {
                // 1. Subtitles
                data.optJSONObject("cc")?.let { ccObj ->
                    val seenSubs = LinkedHashSet<String>()
                    val keys = ccObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val track = ccObj.optJSONObject(k) ?: continue
                        val rawPath = track.optString("path", "")
                            .replace("\\/", "/")
                            .replace("1a-1791.com", "hugh.cdn.rumble.cloud")
                            .trim()
                        if (!rawPath.startsWith("http", ignoreCase = true) || !seenSubs.add(rawPath)) continue
                        val label = track.optString("language", "").trim().ifEmpty { "English" }
                        subtitleCallback(newSubtitleFile(label, rawPath))
                    }
                }

                // 2. Streams (prefer ua, fallback to u)
                val uaObj = data.optJSONObject("ua")?.takeIf { it.length() > 0 }
                    ?: data.optJSONObject("u")

                suspend fun collectNode(node: JSONObject?, labelHint: String) {
                    if (node == null) return
                    val directUrl = node.optString("url", "").replace("\\/", "/").trim()
                    if (directUrl.isNotEmpty() && directUrl.startsWith("http", ignoreCase = true)) {
                        if (!emittedUrls.add(directUrl)) return
                        val meta = node.optJSONObject("meta")
                        val h = meta?.optInt("h", 0)?.takeIf { it > 0 } ?: 0
                        val isMp4 = directUrl.contains(".mp4", ignoreCase = true) &&
                            !directUrl.contains("r_file", ignoreCase = true)
                        if (!isMp4 && directUrl.contains(".m3u8", ignoreCase = true)) {
                            val links = try {
                                withTimeoutOrNull(M3U8_TIMEOUT_MS) {
                                    M3u8Helper.generateM3u8(name, directUrl, "$mainUrl/")
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                            if (!links.isNullOrEmpty()) {
                                links.forEach(callback)
                                emittedAny = true
                            } else {
                                callback(
                                    newExtractorLink(
                                        source = name,
                                        name = "$name (Auto)",
                                        url = directUrl,
                                        type = ExtractorLinkType.M3U8
                                    ) {
                                        this.referer = "$mainUrl/"
                                        this.quality = Qualities.Unknown.value
                                    }
                                )
                                emittedAny = true
                            }
                        } else {
                            val displayLabel = if (h > 0) "$name ${h}p" else "$name $labelHint".trim()
                            callback(
                                newExtractorLink(
                                    source = name,
                                    name = displayLabel,
                                    url = directUrl,
                                    type = if (isMp4) ExtractorLinkType.VIDEO else INFER_TYPE
                                ) {
                                    this.referer = "$mainUrl/"
                                    this.quality = if (h > 0) h else Qualities.Unknown.value
                                }
                            )
                            emittedAny = true
                        }
                        return
                    }

                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val child = node.optJSONObject(key) ?: continue
                        val nextLabel = if (key.all(Char::isDigit)) "${key}p" else labelHint
                        collectNode(child, nextLabel)
                    }
                }

                if (uaObj != null) {
                    collectNode(uaObj.optJSONObject("hls"), "Auto")
                    collectNode(uaObj.optJSONObject("mp4"), "MP4")
                    collectNode(uaObj.optJSONObject("tar"), "HD")
                }
            }
        }

        // 3. Fallback to direct Rumble embed if relay failed or returned no sources
        if (!emittedAny) {
            Rumble().getUrl(
                "https://rumble.com/embed/$videoId/",
                "$mainUrl/",
                subtitleCallback,
                callback
            )
        }
    }
}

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

        val metadataUrl = "https://www.dailymotion.com/player/metadata/video/$videoId"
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

        // 1. Subtitles (newSubtitleFile is suspend; prefer .srt when available)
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

        // 2. Streams: prefer "auto" HLS with audio-awareness check, fall back to explicit quality keys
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
            // Default to raw master if fetch fails so separate-audio manifests don't lose audio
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

        // Fallback if "auto" is absent: emit explicit quality entries (e.g., "1080", "720", "480")
        val qKeys = qualities.keys()
        while (qKeys.hasNext()) {
            val qKey = qKeys.next()
            if (qKey.equals("auto", ignoreCase = true)) continue
            val qArr = qualities.optJSONArray(qKey) ?: continue
            val qualityVal = qKey.toIntOrNull() ?: Qualities.Unknown.value
            for (i in 0 until qArr.length()) {
                val item = qArr.optJSONObject(i) ?: continue
                val streamUrl = cleanUrl(item.optString("url"))
                if (!streamUrl.startsWith("http", ignoreCase = true)) continue
                val mimeType = item.optString("type")
                val isHls = mimeType.contains("mpegURL", ignoreCase = true) ||
                    streamUrl.contains(".m3u8", ignoreCase = true)
                val label = if (qualityVal != Qualities.Unknown.value) "$name ${qualityVal}p" else name

                callback(
                    newExtractorLink(
                        source = name,
                        name = label,
                        url = streamUrl,
                        type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "$embedOrigin/"
                        this.headers = streamHeaders
                        this.quality = qualityVal
                    }
                )
            }
        }
    }
}

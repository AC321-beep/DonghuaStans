package com.donghuastream

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

class Rumble : ExtractorApi() {
    override var name = "Rumble"
    override var mainUrl = "https://rumble.com"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private const val SPLIT_TIMEOUT_MS = 2_500L
        private val RE_VIDEO_URL = Regex(
            """https?(?:\\/|/)(?:\\/|/)[^"'\\s<>‘’“”]+\.(?:mp4|m3u8)[^"'\\s<>‘’“”]*"""
        )
        private val RE_QUALITY_H = Regex("""(?:\\"h\\"|"h")\s*:\s*(\d{3,4})""")
        private val RE_QUALITY_BRACE = Regex("""(?:\\"|")(\d{3,4})(?:\\"|")\s*:\s*\{""")
        private val RE_JSON_CONFIG =
            Regex("""Rumble\("play",\s*\{(.*?)\}\)""", RegexOption.DOT_MATCHES_ALL)
        private val RE_VIDEO_ID_FALLBACK = Regex(
            """"video"\s*:\s*(?:\{[^}]*?"id"\s*:\s*"([a-zA-Z0-9_-]+)"|"([a-zA-Z0-9_-]+)")"""
        )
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
            "ads"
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
            callback(newExtractorLink(name, name, url, linkType) { this.referer = referer ?: url })
            return
        }

        val html = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
            try {
                app.get(url, referer = referer ?: mainUrl).text
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } ?: return

        val configMatch = RE_JSON_CONFIG.find(html)
        if (configMatch != null) {
            val rawConfig = configMatch.groupValues[1]
            val videoId = try {
                val jsonObj = JSONObject("{$rawConfig}")
                jsonObj.optJSONObject("video")?.optString("id")?.takeIf { it.isNotBlank() }
                    ?: (jsonObj.opt("video") as? String)?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            } ?: RE_VIDEO_ID_FALLBACK.find(rawConfig)?.let {
                it.groupValues[1].ifEmpty { it.groupValues[2] }
            }?.takeIf { it.isNotBlank() }

            if (!videoId.isNullOrBlank()) {
                val apiUrls = listOf(
                    "https://rumble.com/embedJS/u4/?ifr=0&dref=&request=video&ver=2&v=$videoId",
                    "https://rumble.com/embedJS/u3/?request=video&v=$videoId"
                )
                for (apiUrl in apiUrls) {
                    val apiResponse = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                        try {
                            app.get(apiUrl, referer = url).text
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    } ?: continue
                    if (extractFromEmbedJson(apiResponse, url, callback)) return
                }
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
                        this.quality = Qualities.Unknown.value
                    }
                )
                val variants = try {
                    withTimeoutOrNull(SPLIT_TIMEOUT_MS) {
                        M3u8Helper.generateM3u8(name, cleanUrl, refererUrl)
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
                    newExtractorLink(name, displayLabel, cleanUrl, INFER_TYPE) {
                        this.referer = refererUrl
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        }

        suspend fun parseMediaNode(node: JSONObject?, forceHls: Boolean) {
            if (node == null) return

            // Direct single-stream object: { "url": "...", "meta": { "h": 358 } }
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

            // Quality-keyed map: { "auto": { "url": "..." }, "360": { "url": "...", "meta": { "h": 358 } }, "720": { ... } }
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

        // Prefer client-tailored `ua` playback streams first, then fallback `u` / root nodes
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
                        this.quality = Qualities.Unknown.value
                    }
                )
                val variants = try {
                    withTimeoutOrNull(SPLIT_TIMEOUT_MS) {
                        M3u8Helper.generateM3u8(name, cleanUrl, url)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                variants?.forEach(callback)
            } else if (cleanUrl.contains(".mp4", ignoreCase = true)) {
                val precedingText = scriptData.substring(
                    Math.max(0, match.range.first - 150),
                    match.range.first
                )
                val qMatch = RE_QUALITY_H.findAll(precedingText).lastOrNull()
                    ?: RE_QUALITY_BRACE.findAll(precedingText).lastOrNull()
                val height = qMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0

                if (height > 0 && height in emittedHeights) return@forEach
                if (!scrapedUrls.add(cleanUrl)) return@forEach
                if (height > 0) emittedHeights.add(height)

                emitted = true
                val displayLabel = if (height > 0) "$name ${height}p" else name
                callback(
                    newExtractorLink(name, displayLabel, cleanUrl, INFER_TYPE) {
                        this.referer = url
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        }

        return emitted
    }
}

open class PlayStreamplay : ExtractorApi() {
    override var name = "All sub player"
    override var mainUrl = "https://play.streamplay.co.in"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private val STREAMPLAY_HEADERS = mapOf(
            "pragma" to "no-cache",
            "priority" to "u=0, i",
            "sec-ch-ua" to "\"Not)A;Brand\";v=\"8\", \"Chromium\";v=\"138\", \"Google Chrome\";v=\"138\"",
            "sec-ch-ua-mobile" to "?0",
            "sec-ch-ua-platform" to "\"Windows\"",
            "sec-fetch-dest" to "document",
            "sec-fetch-mode" to "navigate",
            "sec-fetch-site" to "none",
            "sec-fetch-user" to "?1",
            "upgrade-insecure-requests" to "1",
            "user-agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Safari/537.36"
        )
        private val RE_EVAL_BLOCK = Regex("""eval\((.*?)\)\)\)""", RegexOption.DOT_MATCHES_ALL)
        private val RE_TOKEN = Regex("""kaken=["'](.*?)["']""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val fixedUrl = if (url.startsWith("//")) "https:$url" else url
            val doc = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                try {
                    app.get(fixedUrl, referer = referer ?: mainUrl, headers = STREAMPLAY_HEADERS, timeout = 10000).document
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            } ?: return

            val packedScript = doc.selectFirst("script:containsData(function(p,a,c,k,e,d))")?.data() ?: return
            val packedCode = RE_EVAL_BLOCK.find(packedScript)?.value ?: return
            val token = RE_TOKEN.find(packedCode)?.groupValues?.getOrNull(1)
                ?: run {
                    val unpackedJs = JsUnpacker(packedCode).unpack() ?: return
                    RE_TOKEN.find(unpackedJs)?.groupValues?.getOrNull(1) ?: return
                }

            val apiUrl = "$mainUrl/api/?$token"
            val response = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                try {
                    app.get(apiUrl, referer = fixedUrl, headers = STREAMPLAY_HEADERS, timeout = 10000).parsedSafe<Response>()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            } ?: return

            val m3u8Url = response.sources.firstOrNull { it.file.isNotBlank() }?.file
            if (!m3u8Url.isNullOrEmpty()) {
                M3u8Helper.generateM3u8(name, m3u8Url, mainUrl, headers = STREAMPLAY_HEADERS).forEach(callback)
            }

            response.tracks.forEach { subtitle ->
                if (subtitle.file.isNotBlank()) {
                    subtitleCallback(newSubtitleFile(lang = subtitle.label, url = subtitle.file))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // swallow
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Response(
        val query: Query? = null,
        val status: String? = null,
        val message: String? = null,
        @param:JsonProperty("embed_url")
        val embedUrl: String? = null,
        @param:JsonProperty("download_url")
        val downloadUrl: String? = null,
        val title: String? = null,
        val poster: String? = null,
        val filmstrip: String? = null,
        val sources: List<Source> = emptyList(),
        val tracks: List<Track> = emptyList(),
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Query(
        val source: String? = null,
        val id: String? = null,
        val download: String? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Source(
        val file: String = "",
        val type: String? = null,
        val label: String? = null,
        val default: Boolean? = null,
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Track(
        val file: String = "",
        val label: String = "Subtitle",
        val default: Boolean? = null,
    )
}

class OkRuCustom : ExtractorApi() {
    override var name = "OkRu"
    override var mainUrl = "https://ok.ru"
    override val requiresReferer = false

    companion object {
        private const val FETCH_TIMEOUT_MS = 12_000L
        private val RE_VIDEO_ID = Regex("""/video(?:embed)?/(\d+)""")
        private val RE_MID_PARAM = Regex("""[?&]mid=(\d+)""")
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
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val id = RE_VIDEO_ID.find(url)?.groupValues?.get(1)
                ?: RE_MID_PARAM.find(url)?.groupValues?.get(1)
                ?: url.substringAfterLast("/").substringBefore("?").substringBefore("#")

            if (id.isBlank() || !id.all { it.isDigit() }) return

            val apiUrl = "https://ok.ru/dk?cmd=videoPlayerMetadata&mid=$id"
            val json = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                try {
                    app.post(apiUrl, referer = referer ?: url).parsedSafe<OkRuResponse>()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            } ?: return

            json.videos?.forEach { video ->
                val qName = video.name?.lowercase() ?: ""
                val vidUrl = video.url ?: ""
                if (vidUrl.isBlank() || vidUrl.contains("usr_login")) return@forEach

                val qualityValue = QUALITY_MAP[qName] ?: Qualities.Unknown.value
                val displayLabel = if (qualityValue != Qualities.Unknown.value) "MP4 ${qualityValue}p" else "MP4 $qName"

                callback(
                    newExtractorLink(
                        name = "${this.name} MP4",
                        source = "${this.name} $displayLabel",
                        url = vidUrl.replace("\\u0026", "&").replace("\\/", "/"),
                        type = INFER_TYPE
                    ) {
                        this.referer = "https://ok.ru/"
                        this.quality = qualityValue
                    }
                )
            }

            val hlsUrl = json.hlsManifestUrl.orEmpty()
            var hlsSucceeded = false
            if (hlsUrl.isNotBlank() && !hlsUrl.contains("usr_login")) {
                val cleanHls = hlsUrl.replace("\\u0026", "&").replace("\\/", "/")
                val hlsLinks = withTimeoutOrNull(FETCH_TIMEOUT_MS) {
                    try {
                        M3u8Helper.generateM3u8("$name HLS", cleanHls, url)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                } ?: emptyList()

                if (hlsLinks.isNotEmpty()) {
                    hlsLinks.forEach(callback)
                    hlsSucceeded = true
                }
            }

            if (!hlsSucceeded) {
                val dashUrl = json.dashManifestUrl.orEmpty()
                if (dashUrl.isNotBlank() && !dashUrl.contains("usr_login")) {
                    callback(
                        newExtractorLink(
                            name = "$name DASH",
                            source = "$name DASH",
                            url = dashUrl.replace("\\u0026", "&").replace("\\/", "/"),
                            type = ExtractorLinkType.DASH
                        ) { this.referer = "https://ok.ru/" }
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // swallow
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

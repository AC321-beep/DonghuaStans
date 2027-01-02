package com.donghuanation

import android.util.Base64
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.utils.unshortenLinkSafe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

class XianxiaPlayer : ExtractorApi() {
    override val name = "Myplayer"
    override val mainUrl = "https://xianxiaplayer.online"
    override val requiresReferer = true

    companion object {
        private const val TIMEOUT_MS = 12_000L
        private val RE_UUID = Regex("""/embed/([a-f0-9-]{36})""", RegexOption.IGNORE_CASE)
        private val RE_TOKEN = Regex("""["'?&]token["'=: \t]+([A-Za-z0-9_-]{20,})""")
        private val RE_DELIVER = Regex("""https?://[^"'\\\s]+/api/v1/stream/deliver[^"'\\\s]*""")
        private val RE_SCRIPT_SRC = Regex("""<script[^>]+src=["']([^"']+/build/assets/[^"']+\.js)["']""", RegexOption.IGNORE_CASE)
    }

    private fun extractManifestUrl(text: String): String? {
        val cleaned = text.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
        RE_DELIVER.find(cleaned)?.value?.let { return it }
        return runCatching {
            val root = JSONObject(cleaned)
            val data = root.optJSONObject("data") ?: root
            listOf("manifest_url", "manifestUrl", "stream_url", "streamUrl", "hls", "url", "src", "file")
                .firstNotNullOfOrNull { key ->
                    data.optString(key).trim().takeIf { it.startsWith("http", ignoreCase = true) }
                }
        }.getOrNull()
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val uuid = RE_UUID.find(url)?.groupValues?.get(1) ?: return
        val embedUrl = "$mainUrl/embed/$uuid"
        val siteReferer = referer?.takeIf { it.startsWith("http") } ?: "https://donghuanation.com/"

        val embedHtml = try {
            withTimeoutOrNull(TIMEOUT_MS) {
                app.get(
                    embedUrl,
                    headers = mapOf(
                        "Referer" to siteReferer,
                        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                    )
                ).text
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return

        var token = RE_TOKEN.find(embedHtml)?.groupValues?.get(1)
        if (token.isNullOrBlank()) {
            for (match in RE_SCRIPT_SRC.findAll(embedHtml)) {
                val scriptPath = match.groupValues[1]
                val scriptUrl = if (scriptPath.startsWith("http")) scriptPath else "$mainUrl$scriptPath"
                val jsText = try {
                    withTimeoutOrNull(8_000L) {
                        app.get(scriptUrl, headers = mapOf("Referer" to embedUrl)).text
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }.orEmpty()
                token = RE_TOKEN.find(jsText)?.groupValues?.get(1)
                if (!token.isNullOrBlank()) break
            }
        }

        val configUrl = if (!token.isNullOrBlank()) {
            "$mainUrl/api/v1/embed/$uuid/config?token=$token"
        } else {
            "$mainUrl/api/v1/embed/$uuid/config"
        }

        val configText = try {
            withTimeoutOrNull(TIMEOUT_MS) {
                app.get(
                    configUrl,
                    headers = mapOf(
                        "Accept" to "application/json",
                        "Referer" to embedUrl
                    )
                ).text
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return

        val manifestUrl = extractManifestUrl(configText) ?: return
        val streamHeaders = mapOf(
            "Origin" to mainUrl,
            "Referer" to "$mainUrl/"
        )

        val generated = try {
            withTimeoutOrNull(TIMEOUT_MS) {
                M3u8Helper.generateM3u8(
                    name,
                    manifestUrl,
                    "$mainUrl/",
                    headers = streamHeaders
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }.orEmpty()

        if (generated.isNotEmpty()) {
            generated.forEach(callback)
        } else {
            callback(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = manifestUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = streamHeaders
                    this.quality = Qualities.Unknown.value
                }
            )
        }
    }
}

class DailymotionNation : ExtractorApi() {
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

internal fun decodeStreamEmbedPayload(url: String): String {
    val slug = url.substringAfter("/stream/embed/", missingDelimiterValue = "")
        .substringBefore("?")
        .substringBefore("#")
        .trim()
    if (slug.isBlank()) return url
    return try {
        val normalized = slug.replace('-', '+').replace('_', '/')
        val padded = when (normalized.length % 4) {
            2 -> "$normalized=="
            3 -> "$normalized="
            else -> normalized
        }
        val decoded = String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
        val target = JSONObject(decoded).optString("u").replace("\\/", "/").trim()
        if (target.startsWith("http", ignoreCase = true)) target else url
    } catch (_: Exception) {
        url
    }
}

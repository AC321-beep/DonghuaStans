package com.reel

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.CipherSuite
import okhttp3.ConnectionSpec
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Protocol
import okhttp3.TlsVersion
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

// ----------------------------------------------------------------------
// DATA MODELS
// ----------------------------------------------------------------------
data class DetailInfo(
    val id: String, val provider: String, val title: String,
    val cover: String, val intro: String, val episodes: Int,
    val videos: List<VideoEntry>
)
data class HomeItem(
    val id: String, val provider: String, val title: String,
    val cover: String, val intro: String, val episodes: Int
)
data class PlaybackInfo(
    val title: String, val episodeNumber: Int, val totalEpisodes: Int,
    val locked: Boolean, val qualities: List<QualityEntry>,
    val subtitles: List<SubtitleEntry>, val server: String
)
data class QualityEntry(val label: String, val url: String, val format: String)
data class SubtitleEntry(val label: String, val lang: String, val url: String)
data class VideoEntry(val episode: Int, val duration: Int, val vid: String, val available: Boolean)

// ----------------------------------------------------------------------
// LOGGER
// ----------------------------------------------------------------------
object ReelFrenLog {
    private const val TAG = "ReelFren/CF"
    var isVerbose: Boolean = true

    fun d(scope: String, msg: String) {
        if (!isVerbose) return
        Log.e(TAG, "[$scope][${Thread.currentThread().name}] $msg")
    }

    fun t(scope: String, e: Throwable) {
        if (!isVerbose) return
        Log.e(TAG, "[$scope][${Thread.currentThread().name}] ${e.javaClass.simpleName}: ${e.message}", e)
    }
}

// ----------------------------------------------------------------------
// CONFIG
// ----------------------------------------------------------------------
object ReelFrenConfig {
    const val REEL_SITE = "https://reelfren.net"
    const val DEFAULT_API_BASE = "https://api.reelfren.net"

    val DEFAULT_ENABLED_SLUGS = setOf(
        "dramabox", "reelshort", "cubetv", "happyshort", "shorten",
        "dramawave", "shortmax", "netshort", "pinedrama", "vigloo"
    )

    val PROVIDERS_MAP: LinkedHashMap<String, String> = linkedMapOf(
        "Anamana"         to "anamana",         "AniBoy"          to "aniboy",
        "AnyReel"         to "anyreel",         "BlinkDrama"      to "blinkdrama",
        "BonusTV"         to "bonustv",         "CandyJar"        to "candyjar",
        "CubeTV"          to "cubetv",          "DramaBox"        to "dramabox",
        "DramaNova"       to "dramanova",       "DramaWave"       to "dramawave",
        "FilmBox"         to "filmbox",         "FlareFlow"       to "flareflow",
        "FlexTV"          to "flextv",          "FlexTV 2"        to "flextv2",
        "FlickReels"      to "flickreels",      "FreeReels"       to "freereels",
        "GoodShort"       to "goodshort",       "HappyShort"      to "happyshort",
        "iDrama"          to "idrama",          "iQIYI"           to "iqiyi",
        "JoyReels"        to "joyreels",        "KalosTV"         to "kalostv",
        "LoveShots"       to "loveshots",       "Melolo"          to "melolo",
        "MiniShort"       to "minishort",       "MoboReels"       to "moboreels",
        "MomeShort"       to "momeshort",       "MoreShort"       to "moreshort",
        "MovieBox"        to "moviebox",        "MovieBox Shorts" to "movieboxshorts",
        "My Muse"         to "mymuse",          "MyDrama"         to "mydrama",
        "NetShort"        to "netshort",        "PineDrama"       to "pinedrama",
        "PlayLet"         to "playlet",         "RapidTV"         to "rapidtv",
        "RapidTV 2"       to "rapidtv2",        "RaptDrama"       to "raptdrama",
        "ReelAI"          to "reelai",          "Reelife"         to "reelife",
        "ReelShort"       to "reelshort",       "ReelShort 2"     to "reelshort2",
        "ReelyGO"         to "reelygo",         "SarosTV"         to "sarostv",
        "Sereal+"         to "sereal",          "Shorten"         to "shorten",
        "Shortical"       to "shortical",       "ShortMax"        to "shortmax",
        "SixthShort"      to "sixthshort",      "SoReel"          to "soreel",
        "StarDustTV"      to "stardusttv",      "StoReel"         to "storeel",
        "StoryGo"         to "storygo",         "StoryReel"       to "storyreel",
        "TallFlix"        to "tallflix",        "ToonShort"       to "toonshort",
        "VibeShort"       to "vibeshort",       "Vigloo"          to "vigloo",
        "Vigloo 2"        to "vigloo2",         "WeTV"            to "wetv",
        "WinkNovel"       to "winknovel"
    )
}

// ----------------------------------------------------------------------
// DATA STORE & UTILS
// ----------------------------------------------------------------------
object ReelFrenStore {
    @Volatile var appContext: Context? = null
        private set

    @Volatile var defaultSystemUa: String = ReelFrenClient.GLOBAL_MOBILE_UA
        private set

    @Volatile private var storePrefs: SharedPreferences? = null
    @Volatile private var providerPrefs: SharedPreferences? = null

    private val memoryUa = ConcurrentHashMap<String, String>()
    private val memoryCookies = ConcurrentHashMap<String, String>()
    private val wvVersionRegex = Regex("""Version/\d+\.\d+\s*""")
    private val rootDomain by lazy {
        runCatching { URI(ReelFrenConfig.REEL_SITE).host }.getOrNull()?.lowercase(Locale.ROOT) ?: ""
    }

    fun normalizeUa(rawUa: String): String = rawUa.replace("; wv", "").replace(wvVersionRegex, "").trim()

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
        storePrefs = appContext?.getSharedPreferences("reelfren_store", Context.MODE_PRIVATE)
        providerPrefs = appContext?.getSharedPreferences("reelfren_prefs", Context.MODE_PRIVATE)
        ReelFrenLog.isVerbose = providerPrefs?.getBoolean("verbose_logging", false) ?: false
    }

    fun setVerboseLogging(enabled: Boolean) {
        ReelFrenLog.isVerbose = enabled
        providerPrefs?.edit()?.putBoolean("verbose_logging", enabled)?.apply()
    }

    fun isProviderEnabled(slug: String): Boolean {
        val default = ReelFrenConfig.DEFAULT_ENABLED_SLUGS.contains(slug)
        return providerPrefs?.getBoolean("provider_$slug", default) ?: default
    }

    fun setProviderEnabled(editor: SharedPreferences.Editor, slug: String, enabled: Boolean) {
        editor.putBoolean("provider_$slug", enabled)
    }

    fun providerPrefsEditor(): SharedPreferences.Editor? = providerPrefs?.edit()

    fun enabledProviders(): Map<String, String> = ReelFrenConfig.PROVIDERS_MAP.filter { (_, slug) -> isProviderEnabled(slug) }

    fun apiBase(): String {
        val raw = storePrefs?.getString("api_base", ReelFrenConfig.DEFAULT_API_BASE).orEmpty()
        val clean = raw.trim().trimEnd('/')
        return if (clean.startsWith("https://") || clean.startsWith("http://")) clean else ReelFrenConfig.DEFAULT_API_BASE
    }

    fun cookie(host: String): String {
        if (host.isBlank()) return ""
        val norm = host.lowercase(Locale.ROOT)
        memoryCookies[norm]?.let { return it }
        val saved = storePrefs?.getString("cookie_$norm", "").orEmpty()
        if (saved.isNotEmpty()) { memoryCookies[norm] = saved; return saved }
        if (norm != rootDomain && norm.endsWith(".$rootDomain")) return cookie(rootDomain)
        return ""
    }

    fun saveCookie(host: String, cookie: String) {
        if (host.isBlank()) return
        val norm = host.lowercase(Locale.ROOT)
        if (cookie.isBlank()) { memoryCookies.remove(norm) } else { memoryCookies[norm] = cookie }
        storePrefs?.edit()?.putString("cookie_$norm", cookie)?.apply()
    }

    fun userAgent(host: String): String {
        if (host.isBlank()) return defaultSystemUa
        val norm = host.lowercase(Locale.ROOT)
        memoryUa[norm]?.let { return it }
        val saved = storePrefs?.getString("ua_$norm", null)?.takeIf { it.isNotBlank() }
        if (saved != null) { val cleaned = normalizeUa(saved); memoryUa[norm] = cleaned; return cleaned }
        if (norm != rootDomain && norm.endsWith(".$rootDomain")) return userAgent(rootDomain)
        return defaultSystemUa
    }

    fun setUserAgent(host: String, ua: String) {
        if (host.isBlank()) return
        val norm = host.lowercase(Locale.ROOT)
        val cleaned = normalizeUa(ua)
        memoryUa[norm] = cleaned
        storePrefs?.edit()?.putString("ua_$norm", cleaned)?.apply()
    }

    fun clearAll() {
        memoryCookies.clear()
        memoryUa.clear()
        storePrefs?.edit()?.clear()?.apply()
    }
}

object ReelFrenQuality {
    private val heavy = Regex("(?i)\\b(h\\.?26[56]|hevc|x\\.?26[56]|av1)\\b")
    private val resRegex = Regex("(?i)(\\d{3,4})\\s*p\\b")

    fun label(raw: String) = raw.trim().ifEmpty { "Auto" }

    fun inferFormat(url: String, explicitFormat: String = ""): String {
        val cleanFormat = explicitFormat.trim().lowercase(Locale.ROOT)
        if (cleanFormat.isNotEmpty()) {
            return cleanFormat
        }
        return when {
            url.contains(".m3u8", ignoreCase = true) -> "hls"
            url.contains(".mpd", ignoreCase = true)  -> "dash"
            url.contains(".mp4", ignoreCase = true) || url.contains("mime_type=video_mp4", ignoreCase = true) -> "mp4"
            else -> "video"
        }
    }

    fun linkType(url: String, format: String = ""): ExtractorLinkType {
        val f = inferFormat(url, format)
        return when (f) {
            "hls" -> ExtractorLinkType.M3U8
            "dash" -> ExtractorLinkType.DASH
            else -> ExtractorLinkType.VIDEO
        }
    }

    fun of(label: String): Int {
        val lower = label.lowercase(Locale.ROOT)
        val base = resRegex.find(label)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: when {
            lower.contains("2160") || lower.contains("4k") || lower.contains("uhd") -> 2160
            lower.contains("1080") -> 1080
            lower.contains("720")  -> 720
            lower.contains("480")  -> 480
            lower.contains("360")  -> 360
            else -> 400
        }
        return if (heavy.containsMatchIn(label)) demote(base) else base
    }

    private fun demote(q: Int) = when { q >= 2160 -> 1080; q >= 1080 -> 720; q >= 720 -> 480; else -> 360 }
}

object ReelFrenUrl {
    private val pathRegex = Regex("/(?:drama|watch)/([^/?#|]+)/([^/?#|]+)")
    private val epRegex = Regex("[?&]ep=(\\d+)")

    fun page(slug: String, id: String) = "${ReelFrenConfig.REEL_SITE}/drama/$slug/$id"
    fun episode(slug: String, id: String, ep: Int) = "${ReelFrenConfig.REEL_SITE}/watch/$slug/$id?ep=$ep"

    fun parse(raw: String?): Triple<String, String, Int> {
        val input = raw?.trim().orEmpty()
        if (input.isEmpty()) return Triple("", "", 1)
        pathRegex.find(input)?.let { m ->
            val slug = m.groupValues[1].trim().lowercase(Locale.ROOT)
            val id = m.groupValues[2].trim()
            val ep = epRegex.find(input)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            if (slug.isNotEmpty() && id.isNotEmpty()) return Triple(slug, id, ep)
        }
        val body = input.substringAfter("://", input).substringAfter("/", "").substringBefore("?").substringBefore("#")
        val parts = body.split("|")
        val slug = parts.getOrNull(0)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val id = parts.getOrNull(1)?.trim().orEmpty()
        val ep = parts.getOrNull(2)?.trim()?.toIntOrNull() ?: 1
        return if (slug.isNotEmpty() && id.isNotEmpty()) Triple(slug, id, ep) else Triple("", "", 1)
    }
}

// ----------------------------------------------------------------------
// NETWORK CLIENT
// ----------------------------------------------------------------------
class WebViewCookieJar : CookieJar {
    private fun manager(): CookieManager? = runCatching { CookieManager.getInstance() }.getOrNull()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val cm = manager() ?: return
        val urlString = url.toString()
        runCatching {
            for (cookie in cookies) cm.setCookie(urlString, cookie.toString())
            cm.flush()
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val host = url.host.lowercase(Locale.ROOT)
        if (host != "reelfren.net" && !host.endsWith(".reelfren.net")) return emptyList()

        val merged = LinkedHashMap<String, Cookie>()

        val cmStr = runCatching { manager()?.getCookie(url.toString()) }.getOrNull()
        if (!cmStr.isNullOrBlank()) {
            cmStr.split(";").forEach { raw ->
                val parsed = Cookie.parse(url, raw.trim())
                if (parsed != null) merged[parsed.name] = parsed
            }
        }

        val stored = ReelFrenStore.cookie(host)
        if (stored.isNotBlank()) {
            stored.split(";").forEach { raw ->
                val parsed = Cookie.parse(url, raw.trim())
                if (parsed != null && !merged.containsKey(parsed.name)) {
                    merged[parsed.name] = parsed
                }
            }
        }

        return merged.values.toList()
    }
}

object ReelFrenClient {
    const val GLOBAL_MOBILE_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private const val FEED_CACHE_VERSION = "new-feeds-v9"
    private const val EXPLORE_CACHE_VERSION = "shell-data-v1"

    private const val META_CACHE_TTL_MS = 30 * 60 * 1000L
    private const val CV_OMIT_TTL_MS = 15 * 60 * 1000L
    private const val CF_FAILURE_COOLDOWN_MS = 5_000L
    private const val MAX_SEEN_KEYS = 24
    private const val MAX_SEEN_IDS_PER_KEY = 2000
    private const val MAX_META_CACHE_ENTRIES = 128

    private val categoryTokenSplit = Regex("[^a-z0-9]+")
    private val categoryNewWords = setOf("new", "newest", "newly")
    private val categoryLatestWords = setOf("latest", "recent", "recently", "releases")
    private val categoryBrowseWords = setOf("browse", "catalog", "catalogue", "discover")

    private data class TimedEntry<T>(val value: T, val expiresAt: Long)

    private class BoundedIdSet(private val maxSize: Int) {
        private val set = LinkedHashSet<String>()
        @Volatile var lastAccessMs: Long = System.currentTimeMillis()

        @Synchronized
        fun contains(id: String): Boolean {
            lastAccessMs = System.currentTimeMillis()
            return set.contains(id)
        }

        @Synchronized
        fun addAll(ids: Collection<String>) {
            lastAccessMs = System.currentTimeMillis()
            for (id in ids) {
                set.add(id)
            }
            while (set.size > maxSize) {
                val it = set.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                } else {
                    break
                }
            }
        }
    }

    private val siteHost by lazy {
        runCatching { URI(ReelFrenConfig.REEL_SITE).host }.getOrNull()?.lowercase(Locale.ROOT) ?: ""
    }
    private val apiHost by lazy {
        runCatching { URI(ReelFrenConfig.DEFAULT_API_BASE).host }.getOrNull()?.lowercase(Locale.ROOT) ?: ""
    }
    private val apiMutex = Mutex()
    private val seenHomeIdsBySlug = ConcurrentHashMap<String, BoundedIdSet>()
    private val resolvedCategoryBySlug = ConcurrentHashMap<String, TimedEntry<String>>()
    private val latestFeedSupportedBySlug = ConcurrentHashMap<String, TimedEntry<Boolean>>()
    private val omitCvUntilByScope = ConcurrentHashMap<String, Long>()
    private val inFlightHome = ConcurrentHashMap<String, CompletableDeferred<List<HomeItem>>>()

    @Volatile private var currentApiVersion = "v21"
    @Volatile private var cfCooldownUntilMs: Long = 0L

    private val chromeSpec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
        .tlsVersions(TlsVersion.TLS_1_2, TlsVersion.TLS_1_3)
        .cipherSuites(
            CipherSuite.TLS_AES_128_GCM_SHA256, CipherSuite.TLS_AES_256_GCM_SHA384, CipherSuite.TLS_CHACHA20_POLY1305_SHA256,
            CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256, CipherSuite.TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256,
            CipherSuite.TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384, CipherSuite.TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384,
            CipherSuite.TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256, CipherSuite.TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256
        ).build()

    private val spoofedClient = app.baseClient.newBuilder().cookieJar(WebViewCookieJar())
        .connectionSpecs(listOf(chromeSpec, ConnectionSpec.CLEARTEXT))
        .protocols(listOf(Protocol.HTTP_1_1)).build()
    private val spoofedApp = com.lagradost.nicehttp.Requests(spoofedClient)

    private fun apiBase() = ReelFrenStore.apiBase()
    private fun query(v: String) = URLEncoder.encode(v, "UTF-8")

    private fun isCfCooldownActive(): Boolean = System.currentTimeMillis() < cfCooldownUntilMs

    fun clearRuntimeCaches() {
        seenHomeIdsBySlug.clear()
        resolvedCategoryBySlug.clear()
        latestFeedSupportedBySlug.clear()
        omitCvUntilByScope.clear()
        cfCooldownUntilMs = 0L
    }

    private fun isReelFrenDomain(host: String): Boolean =
        host.isNotEmpty() && (host == siteHost || host == apiHost || host == "reelfren.net" || host.endsWith(".reelfren.net"))

    private fun <T> getTimed(map: ConcurrentHashMap<String, TimedEntry<T>>, key: String): T? {
        val entry = map[key] ?: return null
        if (System.currentTimeMillis() >= entry.expiresAt) {
            map.remove(key)
            return null
        }
        return entry.value
    }

    private fun <T> putTimed(map: ConcurrentHashMap<String, TimedEntry<T>>, key: String, value: T) {
        if (map.size >= MAX_META_CACHE_ENTRIES && !map.containsKey(key)) {
            val now = System.currentTimeMillis()
            val expiredKeys = map.entries.filter { it.value.expiresAt <= now }.map { it.key }
            for (k in expiredKeys) map.remove(k)
            if (map.size >= MAX_META_CACHE_ENTRIES) {
                map.entries.minByOrNull { it.value.expiresAt }?.key?.let { map.remove(it) }
            }
        }
        map[key] = TimedEntry(value, System.currentTimeMillis() + META_CACHE_TTL_MS)
    }

    private fun getOrCreateSeenSet(cacheKey: String, reset: Boolean): BoundedIdSet {
        if (reset) {
            seenHomeIdsBySlug.remove(cacheKey)
        }
        if (seenHomeIdsBySlug.size >= MAX_SEEN_KEYS && !seenHomeIdsBySlug.containsKey(cacheKey)) {
            seenHomeIdsBySlug.entries.minByOrNull { it.value.lastAccessMs }?.key?.let {
                seenHomeIdsBySlug.remove(it)
            }
        }
        return seenHomeIdsBySlug.computeIfAbsent(cacheKey) { BoundedIdSet(MAX_SEEN_IDS_PER_KEY) }
    }

    private fun cvScopeForUrl(url: String): String = when {
        url.contains("/api/home") -> "home"
        url.contains("/api/video") -> "video"
        url.contains("/api/explore") -> "explore"
        else -> "default"
    }

    private fun shouldOmitCv(scope: String): Boolean {
        val until = omitCvUntilByScope[scope] ?: return false
        if (System.currentTimeMillis() >= until) {
            omitCvUntilByScope.remove(scope)
            return false
        }
        return true
    }

    private fun markOmitCv(scope: String) {
        omitCvUntilByScope[scope] = System.currentTimeMillis() + CV_OMIT_TTL_MS
    }

    fun exploreUrl(slug: String): String {
        val base = "${ReelFrenConfig.REEL_SITE}/api/explore?provider=${query(slug)}&lang=en"
        return if (shouldOmitCv("explore")) base else "$base&cv=$EXPLORE_CACHE_VERSION"
    }

    /**
     * Dynamically resolves the provider's best tab from /api/explore on reelfren.net.
     * Priority: Exact All -> All* (e.g. All Series, excluding All Time) -> Exact New -> New* -> Latest/Recent/Releases -> Browse/Catalog -> selectedCategory -> ""
     */
    private suspend fun resolveCategory(slug: String): String {
        if (slug.isBlank() || slug == "all_dramas") return ""
        getTimed(resolvedCategoryBySlug, slug)?.let { return it }

        val url = exploreUrl(slug)
        val body = get(url, isApiCall = true)
        if (body.isNullOrBlank()) {
            ReelFrenLog.d("Client.explore", "slug=$slug explore empty, defaulting to no category")
            return ""
        }

        val root = runCatching { JSONObject(body) }.getOrNull() ?: return ""
        val categories = root.optJSONArray("categories")
        val entries = mutableListOf<Pair<String, String>>()
        if (categories != null) {
            for (i in 0 until categories.length()) {
                val obj = categories.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val name = obj.optString("name", "").trim()
                if (id.isNotEmpty()) entries += id to name
            }
        }

        fun tokensOf(raw: String): List<String> =
            raw.lowercase(Locale.ROOT).split(categoryTokenSplit).filter { it.isNotEmpty() }

        fun isAllTime(tokens: List<String>): Boolean {
            if ("alltime" in tokens) return true
            for (i in 0 until tokens.size - 1) {
                if (tokens[i] == "all" && tokens[i + 1] == "time") return true
            }
            return false
        }

        fun findMatch(predicate: (id: String, name: String, idTokens: List<String>, nameTokens: List<String>) -> Boolean): String? {
            for ((id, name) in entries) {
                val idTokens = tokensOf(id)
                val nameTokens = tokensOf(name)
                if (predicate(id, name, idTokens, nameTokens)) return id
            }
            return null
        }

        val selected = root.optString("selectedCategory", "").trim().takeIf { it.isNotEmpty() }
        val resolved =
            findMatch { id, name, _, _ ->
                id.equals("all", ignoreCase = true) || name.equals("all", ignoreCase = true)
            }
            ?: findMatch { _, _, idTokens, nameTokens ->
                ("all" in idTokens && !isAllTime(idTokens)) ||
                ("all" in nameTokens && !isAllTime(nameTokens))
            }
            ?: findMatch { id, name, _, _ ->
                id.equals("new", ignoreCase = true) || name.equals("new", ignoreCase = true)
            }
            ?: findMatch { _, _, idTokens, nameTokens ->
                idTokens.any { it in categoryNewWords } || nameTokens.any { it in categoryNewWords }
            }
            ?: findMatch { _, _, idTokens, nameTokens ->
                idTokens.any { it in categoryLatestWords } || nameTokens.any { it in categoryLatestWords }
            }
            ?: findMatch { _, _, idTokens, nameTokens ->
                idTokens.any { it in categoryBrowseWords } || nameTokens.any { it in categoryBrowseWords }
            }
            ?: selected
            ?: ""

        putTimed(resolvedCategoryBySlug, slug, resolved)
        val available = entries.joinToString(", ") { (id, name) -> if (name.isNotEmpty()) "$id:$name" else id }
        ReelFrenLog.d("Client.explore", "slug=$slug -> category='${resolved.ifEmpty { "<none>" }}' (available=[$available])")
        return resolved
    }

    fun homeUrl(slug: String, category: String = "", page: Int = 1, useLatestFeed: Boolean = false): String {
        val offset = (page - 1).coerceAtLeast(0)
        val p = mutableListOf<String>()
        val isGlobal = slug.isBlank() || slug == "all_dramas"

        if (offset == 0) {
            p += "lang=en"
            p += "offset=0"
            if (!shouldOmitCv("home")) p += "cv=$FEED_CACHE_VERSION"
            if (isGlobal) p += "fast=1"
        } else {
            p += "offset=$offset"
            p += "lang=en"
        }

        if (!isGlobal) p += "provider=${query(slug)}"

        if (category.isNotEmpty()) {
            p += "category=${query(category)}"
        } else if (!isGlobal && useLatestFeed) {
            p += "feed=latest"
        }

        return "${ReelFrenConfig.REEL_SITE}/api/home?${p.joinToString("&")}"
    }

    fun homeHtmlUrl(slug: String, page: Int = 1, category: String = ""): String {
        val p = mutableListOf<String>()
        if (slug.isNotEmpty() && slug != "all_dramas") p += "provider=${query(slug)}"
        if (category.isNotEmpty()) p += "category=${query(category)}"
        p += "page=$page"
        p += "lang=en"
        return "${ReelFrenConfig.REEL_SITE}/explore?${p.joinToString("&")}"
    }

    fun detailHtmlUrl(slug: String, id: String) = "${ReelFrenConfig.REEL_SITE}/drama/${query(slug)}/${query(id)}?lang=en"

    fun videoUrl(slug: String, id: String, ep: Int, server: Int = 1): String {
        val base = "${apiBase()}/api/video?provider=${query(slug)}&id=${query(id)}&ep=$ep&lang=en&server=$server"
        return if (shouldOmitCv("video")) base else "$base&cv=$currentApiVersion"
    }

    fun searchUrl(slug: String, term: String): String {
        val p = mutableListOf<String>()
        p += "q=${query(term)}"
        p += "lang=en"
        if (slug.isNotEmpty() && slug != "all_dramas") p += "provider=${query(slug)}"
        return "${ReelFrenConfig.REEL_SITE}/api/search?${p.joinToString("&")}"
    }

    fun searchHtmlUrl(slug: String, term: String): String {
        val p = mutableListOf<String>()
        p += "q=${query(term)}"
        p += "lang=en"
        if (slug.isNotEmpty() && slug != "all_dramas") p += "provider=${query(slug)}"
        return "${ReelFrenConfig.REEL_SITE}/search?${p.joinToString("&")}"
    }

    fun apiHeaders(url: String): Map<String, String> {
        val targetHost = runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT) ?: ""
        val map = linkedMapOf<String, String>()

        map["User-Agent"] = ReelFrenStore.userAgent(targetHost)
        map["Accept"] = "*/*"
        map["Accept-Language"] = "en-US,en;q=0.9"
        map["Cache-Control"] = "no-cache"
        map["Pragma"] = "no-cache"
        map["Origin"] = ReelFrenConfig.REEL_SITE
        map["Referer"] = "${ReelFrenConfig.REEL_SITE}/"
        map["Connection"] = "keep-alive"
        map["sec-fetch-dest"] = "empty"
        map["sec-fetch-mode"] = "cors"
        map["sec-fetch-site"] = if (targetHost == siteHost) "same-origin" else "same-site"

        val cookie = if (isReelFrenDomain(targetHost)) {
            ReelFrenStore.cookie(targetHost).ifBlank { ReelFrenStore.cookie(siteHost) }
        } else {
            ReelFrenStore.cookie(targetHost)
        }
        if (cookie.isNotBlank()) map["Cookie"] = cookie

        return map
    }

    fun htmlHeaders(url: String): Map<String, String> {
        val targetHost = runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT) ?: ""
        val map = linkedMapOf<String, String>()

        map["User-Agent"] = ReelFrenStore.userAgent(targetHost)
        map["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8"
        map["Accept-Language"] = "en-US,en;q=0.9"
        map["Cache-Control"] = "no-cache"
        map["Pragma"] = "no-cache"
        map["Referer"] = "${ReelFrenConfig.REEL_SITE}/"

        val cookie = if (isReelFrenDomain(targetHost)) {
            ReelFrenStore.cookie(targetHost).ifBlank { ReelFrenStore.cookie(siteHost) }
        } else {
            ReelFrenStore.cookie(targetHost)
        }
        if (cookie.isNotBlank()) map["Cookie"] = cookie

        return map
    }

    fun videoHeaders(url: String): Map<String, String> {
        val targetHost = runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT) ?: ""
        val map = linkedMapOf<String, String>()

        map["User-Agent"] = ReelFrenStore.userAgent(targetHost)
        map["Accept"] = "*/*"

        // Only send ReelFren Origin/Referer/Cookie to ReelFren hosts (e.g. /api/proxy/*).
        // External CDNs (b-cdn.net, OSS, TikTokCDN, etc.) expect no-referrer per site policy.
        if (isReelFrenDomain(targetHost)) {
            map["Origin"] = ReelFrenConfig.REEL_SITE
            map["Referer"] = "${ReelFrenConfig.REEL_SITE}/"
            val cookie = ReelFrenStore.cookie(targetHost).ifBlank { ReelFrenStore.cookie(siteHost) }
            if (cookie.isNotBlank()) map["Cookie"] = cookie
        }

        return map
    }

    fun posterHeaders(url: String?): Map<String, String> {
        val headers = mutableMapOf("User-Agent" to GLOBAL_MOBILE_UA)
        if (url.isNullOrBlank()) return headers
        when {
            url.contains("volcengine-forward.storyreel.life", ignoreCase = true) -> {
                headers["Referer"] = "https://volcengine-forward.storyreel.life/"
                headers["Origin"] = "https://volcengine-forward.storyreel.life"
            }
            url.contains("api.reelfren.net", ignoreCase = true) ||
            url.contains("reelfren.net", ignoreCase = true) ||
            url.contains("tiktokcdn", ignoreCase = true) -> {
                headers["Referer"] = "${ReelFrenConfig.REEL_SITE}/"
                headers["Origin"] = ReelFrenConfig.REEL_SITE
            }
        }
        return headers
    }

    private fun isVersionError(json: String): Boolean {
        if (json.isEmpty() || json.length > 1000) return false
        val lower = json.lowercase(Locale.ROOT)
        return lower.contains("version") && (lower.contains("update") || lower.contains("invalid") || lower.contains("deprecated"))
    }

    class FetchResult(val code: Int, val text: String, val errorMsg: String = "")

    private suspend fun executeWithRetry(url: String, isApiCall: Boolean): FetchResult {
        val reqHeaders = if (isApiCall) apiHeaders(url) else htmlHeaders(url)
        return try {
            var r = spoofedApp.get(url, headers = reqHeaders, timeout = 25L)
            if (r.code in 502..504) {
                delay((300L..600L).random())
                r = spoofedApp.get(url, headers = reqHeaders, timeout = 25L)
            }
            FetchResult(r.code, r.text)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            FetchResult(0, "", e.message ?: "Unknown Exception")
        }
    }

    suspend fun getDetailed(url: String, isApiCall: Boolean = true): FetchResult {
        val targetHost = runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT) ?: ""

        if (!isReelFrenDomain(targetHost)) {
            val reqHeaders = if (isApiCall) apiHeaders(url) else htmlHeaders(url)
            return try {
                val r = spoofedApp.get(url, headers = reqHeaders, timeout = 25L)
                FetchResult(r.code, r.text)
            } catch (ce: CancellationException) { throw ce } catch (e: Exception) { FetchResult(0, "", e.message ?: "") }
        }

        var result = executeWithRetry(url, isApiCall)

        if (isApiCall && result.code in 502..504) return result

        var isChallenge = ReelFrenCloudflare.isChallengeResponse(result.text)
        if (!isChallenge && result.code == 0) {
            ReelFrenLog.d("Client.cf", "Transport error (code=0, err=${result.errorMsg}) - skipping CF solve for url=$url")
            return result
        }

        if (!isChallenge && result.code in listOf(400, 401, 403, 404, 405)) {
            return FetchResult(result.code, result.text, result.errorMsg.ifBlank { "HTTP ${result.code}" })
        }

        if (isApiCall && isVersionError(result.text) && url.contains("cv=")) {
            markOmitCv(cvScopeForUrl(url))
            val newUrl = url
                .replace(Regex("[?&]cv=[^&]+"), "")
                .replace("?&", "?")
                .replace("?provider=&", "?provider=")
            result = executeWithRetry(newUrl, true)
            if (result.code in 502..504) return result
            isChallenge = ReelFrenCloudflare.isChallengeResponse(result.text)
            if (!isChallenge && result.code == 0) {
                ReelFrenLog.d("Client.cf", "Transport error after cv-strip (code=0, err=${result.errorMsg}) - skipping CF solve for url=$newUrl")
                return result
            }
        }

        if (!isChallenge && (result.text.isNotEmpty() || result.code in 200..299)) return result

        val existingCookie = ReelFrenStore.cookie(targetHost).ifBlank { ReelFrenStore.cookie(siteHost) }
        if (!isChallenge && existingCookie.isNotBlank() && result.code > 0) {
            return FetchResult(result.code, result.text, "Empty response with existing clearance")
        }

        if (isCfCooldownActive()) {
            ReelFrenLog.d("Client.cf", "Skipping CF solve (cooldown active) for url=$url")
            return FetchResult(result.code, "", "Cloudflare Cooldown Active")
        }

        apiMutex.withLock {
            if (isCfCooldownActive()) {
                ReelFrenLog.d("Client.cf", "Skipping queued CF solve (cooldown active) for url=$url")
                return FetchResult(result.code, "", "Cloudflare Cooldown Active")
            }

            result = executeWithRetry(url, isApiCall)

            if (isApiCall && result.code in 502..504) return result
            val stillChallenge = ReelFrenCloudflare.isChallengeResponse(result.text)
            if (!stillChallenge && result.code == 0) {
                ReelFrenLog.d("Client.cf", "Queued transport error (code=0, err=${result.errorMsg}) - skipping CF solve for url=$url")
                return result
            }
            if (!stillChallenge && (result.text.isNotEmpty() || result.code in listOf(400, 401, 403, 404, 405))) {
                return result
            }

            val poisonedCookie = ReelFrenStore.cookie(targetHost).ifBlank { ReelFrenStore.cookie(siteHost) }
            ReelFrenLog.d(
                "Client.cf",
                "Triggering CF solve - code=${result.code} size=${result.text.length} isChallenge=$stillChallenge hasCookie=${poisonedCookie.isNotBlank()} err=${result.errorMsg} url=$url"
            )
            if (!ReelFrenCloudflare.solve(ReelFrenConfig.REEL_SITE, invalidatedCookie = poisonedCookie)) {
                cfCooldownUntilMs = System.currentTimeMillis() + CF_FAILURE_COOLDOWN_MS
                ReelFrenLog.d("Client.cf", "CF solve failed; activating ${CF_FAILURE_COOLDOWN_MS / 1000}s cooldown")
                return FetchResult(0, "", "Cloudflare Solve Failed")
            }

            cfCooldownUntilMs = 0L
            delay(500L)
            result = executeWithRetry(url, isApiCall)
            val postChallenge = ReelFrenCloudflare.isChallengeResponse(result.text)
            ReelFrenLog.d(
                "Client.cf",
                "Post-solve retry - code=${result.code} size=${result.text.length} isChallenge=$postChallenge err=${result.errorMsg} url=$url"
            )

            if (isApiCall && result.code in 502..504) return result
            if (result.text.isEmpty() || postChallenge) {
                return FetchResult(result.code, "", "Cloudflare Challenge Blocked")
            }
            return result
        }
    }

    suspend fun get(url: String, isApiCall: Boolean = true): String? {
        val res = getDetailed(url, isApiCall)
        if (res.code in 502..504) return ""
        if (res.text.isEmpty()) return null
        return res.text
    }

    suspend fun home(slug: String, page: Int = 1, category: String = ""): List<HomeItem> {
        val inFlightKey = "$slug|$page|$category"
        val newDeferred = CompletableDeferred<List<HomeItem>>()
        val existing = inFlightHome.putIfAbsent(inFlightKey, newDeferred)
        if (existing != null) {
            ReelFrenLog.d("Client.home", "Coalescing concurrent home request for key=$inFlightKey")
            return existing.await()
        }

        return try {
            val items = fetchHomeInternal(slug, page, category)
            newDeferred.complete(items)
            items
        } catch (ce: CancellationException) {
            newDeferred.complete(emptyList())
            throw ce
        } catch (t: Throwable) {
            newDeferred.complete(emptyList())
            throw t
        } finally {
            inFlightHome.remove(inFlightKey, newDeferred)
        }
    }

    private suspend fun fetchHomeInternal(slug: String, page: Int, category: String): List<HomeItem> {
        if (isCfCooldownActive()) {
            ReelFrenLog.d("Client.home", "Short-circuiting home fetch (CF cooldown active) for slug=$slug page=$page")
            return emptyList()
        }

        val effectiveCategory = category.ifEmpty { resolveCategory(slug) }
        if (isCfCooldownActive()) {
            ReelFrenLog.d("Client.home", "Short-circuiting after explore (CF cooldown active) for slug=$slug page=$page")
            return emptyList()
        }

        val cacheKey = if (effectiveCategory.isNotEmpty()) "${slug}_${effectiveCategory}" else slug
        val seenSet = getOrCreateSeenSet(cacheKey, reset = page <= 1)

        val isScopedProvider = slug.isNotEmpty() && slug != "all_dramas"
        val canTryLatestFeed = isScopedProvider && effectiveCategory.isEmpty()
        val useLatestFeed = canTryLatestFeed && (getTimed(latestFeedSupportedBySlug, slug) ?: true)

        suspend fun fetchApiPage(latestFlag: Boolean): Pair<List<HomeItem>, List<HomeItem>> {
            val apiEndpoint = homeUrl(slug, effectiveCategory, page, latestFlag)
            ReelFrenLog.d("Client.home", "Step 1: API - slug=$slug page=$page cat='$effectiveCategory' latest=$latestFlag url=$apiEndpoint")
            val rawResponse = get(apiEndpoint, isApiCall = true)
            val rawItems = rawResponse?.let(ReelFrenParse::homeItems).orEmpty()
            val freshItems = rawItems.distinctBy { it.id }.filter { !seenSet.contains(it.id) }
            return rawItems to freshItems
        }

        var (apiItems, freshApiItems) = fetchApiPage(useLatestFeed)

        if (freshApiItems.isEmpty() && isCfCooldownActive()) {
            ReelFrenLog.d("Client.home", "Skipping fallbacks (CF cooldown active) for slug=$slug page=$page")
            return emptyList()
        }

        if (freshApiItems.isEmpty() && useLatestFeed) {
            ReelFrenLog.d("Client.home", "Step 1b: API feed=latest empty/dup - retrying without feed param for slug=$slug page=$page")
            val retryResult = fetchApiPage(false)
            apiItems = retryResult.first
            freshApiItems = retryResult.second
            if (freshApiItems.isNotEmpty() || page <= 1) {
                putTimed(latestFeedSupportedBySlug, slug, false)
            }
        } else if (freshApiItems.isNotEmpty() && useLatestFeed) {
            putTimed(latestFeedSupportedBySlug, slug, true)
        }

        if (freshApiItems.isNotEmpty()) {
            seenSet.addAll(freshApiItems.map { it.id })
            ReelFrenLog.d("Client.home", "Step 1: API SUCCESS - slug=$slug page=$page raw=${apiItems.size} fresh=${freshApiItems.size}")
            return freshApiItems
        }

        if (isCfCooldownActive()) {
            ReelFrenLog.d("Client.home", "Skipping HTML fallback (CF cooldown active) for slug=$slug page=$page")
            return emptyList()
        }

        if (!isScopedProvider) {
            ReelFrenLog.d("Client.home", "Step 2: Skipping empty HTML fallback for global feed slug=$slug page=$page")
            return emptyList()
        }

        val htmlEndpoint = homeHtmlUrl(slug, page, effectiveCategory)
        ReelFrenLog.d("Client.home", "Step 2: HTML Fallback - API empty or duplicate. Attempting slug=$slug page=$page url=$htmlEndpoint")

        val htmlStr = get(htmlEndpoint, isApiCall = false)
        if (htmlStr.isNullOrEmpty()) {
            ReelFrenLog.d("Client.home", "Step 2: HTML Fallback FAILED - empty response for slug=$slug page=$page")
            return emptyList()
        }

        val htmlItems = ReelFrenParse.homeHtml(htmlStr, slug)
        val freshHtmlItems = htmlItems.distinctBy { it.id }.filter { !seenSet.contains(it.id) }
        seenSet.addAll(freshHtmlItems.map { it.id })

        ReelFrenLog.d("Client.home", "Step 2: HTML Fallback DONE - slug=$slug page=$page raw=${htmlItems.size} fresh=${freshHtmlItems.size}")
        return freshHtmlItems
    }

    suspend fun search(slug: String, term: String): List<HomeItem> {
        val cleanSlug = slug.trim().lowercase(Locale.ROOT)
        val cleanTerm = term.trim()
        if (cleanTerm.isEmpty() || cleanSlug.isEmpty() || cleanSlug == "all_dramas") {
            ReelFrenLog.d("Client.search", "Skipping search - invalid slug='$slug' or empty term='$term'")
            return emptyList()
        }

        val url = searchUrl(cleanSlug, cleanTerm)
        ReelFrenLog.d("Client.search", "Step 1: API - slug=$cleanSlug term='$cleanTerm' url=$url")
        val res = getDetailed(url, isApiCall = true)
        val preview = if (res.text.length <= 140) res.text else "${res.text.take(140)}..."
        ReelFrenLog.d(
            "Client.search",
            "API Search Response - slug=$cleanSlug code=${res.code} size=${res.text.length} err=${res.errorMsg} body=$preview"
        )

        if (res.code == 200 && res.text.isNotEmpty()) {
            val apiItems = ReelFrenParse.homeItems(res.text)
            ReelFrenLog.d("Client.search", "Step 1: API SUCCESS - slug=$cleanSlug returned=${apiItems.size} items.")
            return apiItems
        }

        ReelFrenLog.d("Client.search", "Step 1: API FAILED/EMPTY - slug=$cleanSlug code=${res.code}")
        return emptyList()
    }

    suspend fun detail(slug: String, id: String): DetailInfo? {
        ReelFrenLog.d("Client.detail", "Step 1: HTML - Attempting HTML detail fetch for id=$id")
        val htmlUrl = detailHtmlUrl(slug, id)
        val htmlRes = getDetailed(htmlUrl, isApiCall = false)
        ReelFrenLog.d("Client.detail", "HTML Detail Response - Code: ${htmlRes.code}, Size: ${htmlRes.text.length}, Error: ${htmlRes.errorMsg}")

        val htmlStr = htmlRes.text
        val is404 = htmlStr.isEmpty() || htmlStr.contains("404 Not Found", ignoreCase = true) || htmlRes.code == 404

        if (!is404) {
            val parsedHtml = ReelFrenParse.detailHtml(htmlStr, slug, id)
            if (parsedHtml != null && parsedHtml.title.isNotEmpty() && parsedHtml.episodes > 0) {
                ReelFrenLog.d("Client.detail", "Step 1: HTML SUCCESS - Parsed Title: '${parsedHtml.title}', Episodes: ${parsedHtml.episodes}")
                return parsedHtml
            } else {
                ReelFrenLog.d("Client.detail", "Step 1: HTML FAILED - Parser returned null or incomplete data.")
            }
        } else {
            ReelFrenLog.d("Client.detail", "Step 1: HTML FAILED - Site returned 404 Not Found.")
        }

        ReelFrenLog.d("Client.detail", "Step 2: Search Fallback - HTML detail failed. Attempting search fetch for id=$id")
        val searchResults = search(slug, id)
        val match = searchResults.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: searchResults.firstOrNull()

        if (match != null) {
            ReelFrenLog.d("Client.detail", "Step 2: Search Fallback SUCCESS - Match Found: '${match.title}', Episodes: ${match.episodes}")
            val epCount = if (match.episodes > 0) match.episodes else 80
            val videos = (1..epCount).map { epNum ->
                VideoEntry(episode = epNum, duration = 0, vid = "ep_$epNum", available = true)
            }

            return DetailInfo(
                id = match.id,
                provider = match.provider.ifEmpty { slug },
                title = match.title,
                cover = match.cover,
                intro = match.intro,
                episodes = maxOf(epCount, videos.size),
                videos = videos
            )
        } else {
            ReelFrenLog.d("Client.detail", "Step 2: Search Fallback FAILED - No Matches Found.")
        }

        return null
    }

    suspend fun playback(slug: String, id: String, ep: Int, serverId: Int): PlaybackInfo? {
        ReelFrenLog.d("Client.playback", "Step 1: API - Attempting API playback for slug=$slug, ep=$ep, server=$serverId")
        val url = videoUrl(slug, id, ep, serverId)
        val res = getDetailed(url, isApiCall = true)

        val preview = if (res.text.length <= 140) res.text else "${res.text.take(140)}..."
        ReelFrenLog.d("Client.playback", "API Playback Response - server=$serverId code=${res.code} size=${res.text.length} err=${res.errorMsg} body=$preview")

        if (res.code == 200 && res.text.isNotEmpty()) {
            val info = ReelFrenParse.playback(res.text, serverId)
            if (info != null && info.qualities.isNotEmpty()) {
                ReelFrenLog.d("Client.playback", "Step 1: API SUCCESS - server=$serverId parsedQualities=${info.qualities.size}")
                return info
            }
        }

        ReelFrenLog.d("Client.playback", "Step 2: HTML Fallback - API playback failed/empty. Attempting HTML fetch for ep=$ep")
        val htmlUrl = ReelFrenUrl.episode(slug, id, ep)
        val htmlRes = getDetailed(htmlUrl, isApiCall = false)

        if (htmlRes.code == 200 && htmlRes.text.isNotEmpty()) {
            val info = ReelFrenParse.playbackHtml(htmlRes.text, serverId, ep)
            if (info != null && info.qualities.isNotEmpty()) {
                ReelFrenLog.d("Client.playback", "Step 2: HTML Fallback SUCCESS - server=$serverId parsedQualities=${info.qualities.size}")
                return info
            }
        }

        ReelFrenLog.d("Client.playback", "Step 2: HTML Fallback FAILED - No video found in HTML for ep=$ep.")
        return null
    }

    fun absUrl(value: String): String {
        val clean = value.trim()

        // FIX: Prevent Next.js internal RSC tokens from being sent to CoilImageLoader resulting in HTTP 403s.
        if (clean.isEmpty() || clean.startsWith("$")) return ""

        if (clean.startsWith("https://", true) || clean.startsWith("http://", true)) return clean
        if (clean.startsWith("//")) return "https:$clean"
        val base = apiBase()
        return if (clean.startsWith("/")) "$base$clean" else "$base/$clean"
    }
}

// ----------------------------------------------------------------------
// PARSERS
// ----------------------------------------------------------------------
object ReelFrenParse {
    private val SUB_DIRECT_KEYS = arrayOf("subtitleUrl", "subUrl", "subtitle", "vtt", "srt", "captionUrl", "webvtt")
    private val SUB_URL_KEYS = arrayOf("url", "src", "file", "subUrl", "subtitleUrl", "vtt", "srt", "link", "path", "webvtt")
    private val SUB_LANG_KEYS = arrayOf("lang", "srclang", "srcLang", "language", "code", "locale", "langCode", "iso", "languageCode", "name")
    private val SUB_LABEL_KEYS = arrayOf("label", "name", "title", "display", "langName", "language")

    private val itemPatternRegex = Regex("""\{[^{}]*"(?:id|dramaId)":"[^"]+"[^{}]*"provider":"[^"]+"[^{}]*\}""")
    private val schemaRegex = Regex("""<script type="application/ld\+json">\s*(\{.*?"@type":\s*"TVSeries".*?\})\s*</script>""", RegexOption.DOT_MATCHES_ALL)
    private val epParamRegex = Regex("""[?&]ep=(\d+)""")
    private val ogTitleRegex = Regex("""<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val titleTagRegex = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val ogImageRegex = Regex("""<meta[^>]+property=["']og:image["'][^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val metaDescRegex = Regex("""<meta[^>]*(?:name=["']description["']|property=["']og:description["'])[^>]+content=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val chipEpRegex = Regex("""(\d+)(?:<!-- -->)?\s*Episode""", RegexOption.IGNORE_CASE)
    private val nextJsEpCountRegex = Regex(""""episodes"\s*:\s*(\d+)""")
    private val totalEpCountRegex = Regex(""""totalEpisodes"\s*:\s*(\d+)""")

    private fun clean(o: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val v = o.optString(key, "").trim()
            if (v.isNotEmpty() && !v.equals("null", ignoreCase = true) && !v.equals("undefined", ignoreCase = true)) return v
        }
        return ""
    }

    private fun findArrayRecursively(obj: JSONObject, vararg keysToFind: String): JSONArray? {
        for (key in keysToFind) {
            val arr = obj.optJSONArray(key)
            if (arr != null && arr.length() > 0) return arr
        }
        val it = obj.keys()
        while (it.hasNext()) {
            val key = it.next()
            val child = obj.optJSONObject(key)
            if (child != null) {
                val found = findArrayRecursively(child, *keysToFind)
                if (found != null) return found
            }
        }
        return null
    }

    fun homeItems(body: String): List<HomeItem> {
        if (body.isBlank()) return emptyList()
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()

        val dataObj = root.optJSONObject("data")
        var arr = root.optJSONArray("data")
            ?: dataObj?.optJSONArray("items")
            ?: dataObj?.optJSONArray("list")
            ?: dataObj?.optJSONArray("results")
            ?: root.optJSONArray("items")
            ?: root.optJSONArray("list")
            ?: root.optJSONArray("results")

        if (arr == null) {
            arr = findArrayRecursively(root, "data", "items", "list", "results") ?: return emptyList()
        }

        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = clean(o, "id").ifEmpty { clean(o, "dramaId") }
            val title = clean(o, "title").ifEmpty { clean(o, "name") }

            if (id.isEmpty() || title.isEmpty()) null
            else {
                val epCount = o.optInt("episodes").takeIf { it > 0 } ?: o.optInt("totalEpisodes").takeIf { it > 0 } ?: o.optInt("episodeCount").takeIf { it > 0 } ?: 0
                HomeItem(id = id, provider = clean(o, "provider"), title = title, cover = ReelFrenClient.absUrl(clean(o, "cover").ifEmpty { clean(o, "poster") }), intro = clean(o, "intro"), episodes = epCount)
            }
        }
    }

    fun detail(body: String): DetailInfo? {
        if (body.isBlank()) return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null

        var obj2 = root.optJSONObject("detail")
        if (obj2 == null) obj2 = root.optJSONObject("data")
        if (obj2 == null) obj2 = root

        val id = clean(obj2, "id", "dramaId")
        val title = clean(obj2, "title", "name", "dramaName")
        if (id.isEmpty() || title.isEmpty()) return null

        val provider = clean(obj2, "provider")
        val cover = ReelFrenClient.absUrl(clean(obj2, "cover", "poster", "imageUrl"))
        val intro = clean(obj2, "intro", "description", "summary")

        val videos = mutableListOf<VideoEntry>()
        val array = obj2.optJSONArray("videos") ?: findArrayRecursively(obj2, "episodes", "list")
        if (array != null) {
            for (i in 0 until array.length()) {
                val video = array.optJSONObject(i) ?: continue
                videos.add(
                    VideoEntry(
                        episode = video.optInt("episode", i + 1),
                        duration = video.optInt("duration"),
                        vid = clean(video, "vid", "id", "videoId").ifEmpty { "ep_${i + 1}" },
                        available = video.optBoolean("available", video.optBoolean("is_free", true))
                    )
                )
            }
        }

        val sortedVideos = videos.sortedBy { it.episode }
        val episodes = obj2.optInt("episodes", sortedVideos.size)

        return DetailInfo(id = id, provider = provider, title = title, cover = cover, intro = intro, episodes = episodes, videos = sortedVideos)
    }

    fun playback(body: String, requestedServerId: Int): PlaybackInfo? {
        if (body.isBlank()) return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null

        var obj2 = root.optJSONObject("data")
        if (obj2 == null) obj2 = root.optJSONObject("playback")
        if (obj2 == null) obj2 = root

        val qualities = mutableListOf<QualityEntry>()
        val subs = mutableListOf<SubtitleEntry>()

        val qArr = findArrayRecursively(obj2, "qualityList", "qualities", "sources", "videos", "list", "streams")

        if (qArr != null) {
            for (i in 0 until qArr.length()) {
                val q = qArr.optJSONObject(i) ?: continue
                val url = clean(q, "url", "src", "file", "videoUrl")
                if (url.isNotEmpty()) {
                    qualities += QualityEntry(
                        label = clean(q, "label", "quality", "name", "resolution").ifEmpty { "Auto" },
                        url = url,
                        format = clean(q, "format")
                    )
                }
                collectSubtitlesFromNode(q, subs)
            }
        }

        val directUrl = clean(obj2, "videoUrl", "url", "streamUrl", "playUrl", "m3u8", "src")
        if (directUrl.isNotEmpty() && qualities.none { it.url == directUrl }) {
            val format = if (directUrl.contains(".m3u8", true)) "hls" else if (directUrl.contains(".mpd", true)) "dash" else "video"
            qualities.add(0, QualityEntry("Auto", directUrl, format))
        }

        if (qualities.isEmpty()) return null

        collectSubtitlesFromNode(obj2, subs)

        return PlaybackInfo(
            title = clean(obj2, "title", "name"),
            episodeNumber = obj2.optInt("episodeNumber", 1),
            totalEpisodes = obj2.optInt("totalEpisodes", 1),
            locked = obj2.optBoolean("locked", obj2.optBoolean("isLocked")),
            qualities = qualities,
            subtitles = subs.distinctBy { "${it.lang.lowercase(Locale.ROOT)}|${it.url}" },
            server = requestedServerId.toString()
        )
    }

    // --- HTML FALLBACK PARSERS ---

    fun playbackHtml(htmlBody: String, requestedServerId: Int, epNumber: Int): PlaybackInfo? {
        if (htmlBody.isBlank()) return null

        val nextJsPayload = htmlBody.substringAfter("__PAGE__?", "").substringBefore("}]}]", "")
        if (nextJsPayload.isEmpty()) return null

        val unescaped = unescapeNextPayload(nextJsPayload) + "}"
        val obj = runCatching { JSONObject(unescaped) }.getOrNull() ?: return null

        val videoUrl = clean(obj, "videoUrl", "url", "streamUrl", "playUrl", "m3u8", "src")
        if (videoUrl.isBlank()) return null

        val absVideoUrl = ReelFrenClient.absUrl(videoUrl)

        val qualities = listOf(
            QualityEntry(
                label = "Auto",
                url = absVideoUrl,
                format = ReelFrenQuality.inferFormat(absVideoUrl)
            )
        )

        return PlaybackInfo(
            title = "Episode $epNumber",
            episodeNumber = epNumber,
            totalEpisodes = epNumber,
            locked = false,
            qualities = qualities,
            subtitles = emptyList(),
            server = requestedServerId.toString()
        )
    }

    fun detailHtml(htmlBody: String, fallbackSlug: String, fallbackId: String): DetailInfo? {
        if (htmlBody.isBlank()) return null

        val epNumbers = epParamRegex.findAll(htmlBody).mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }.filter { it > 0 }.toMutableSet()
        val chipEps = chipEpRegex.find(htmlBody)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val nextJsEps = nextJsEpCountRegex.find(htmlBody)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val nestedEps = totalEpCountRegex.find(htmlBody)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val maxRegexEps = maxOf(chipEps, nextJsEps, nestedEps, epNumbers.maxOrNull() ?: 0)

        fun findMatchingDetail(source: String): DetailInfo? {
            for (rawJson in extractAllJsonObjectsForKey(source, "detail")) {
                val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: continue
                val parsed = buildDetailFromJson(obj, fallbackSlug, fallbackId)?.takeIf {
                    it.title.isNotEmpty() && !it.title.equals("ReelFren", ignoreCase = true)
                }
                if (parsed != null && parsed.id.equals(fallbackId, ignoreCase = true)) {
                    return parsed
                }
            }
            return null
        }

        // Check raw HTML first; only unescape targeted <script> slices around \"detail\":{ if needed.
        var bestNextJs = findMatchingDetail(htmlBody)
        if (bestNextJs == null) {
            val escapedToken = """\"detail\":{"""
            var searchFrom = 0
            while (searchFrom < htmlBody.length) {
                val idx = htmlBody.indexOf(escapedToken, searchFrom)
                if (idx == -1) break
                val sliceEnd = htmlBody.indexOf("</script>", idx).takeIf { it != -1 } ?: minOf(htmlBody.length, idx + 32_768)
                val unescapedSlice = unescapeNextPayload(htmlBody.substring(idx, sliceEnd))
                bestNextJs = findMatchingDetail(unescapedSlice)
                if (bestNextJs != null) break
                searchFrom = sliceEnd
            }
        }

        if (bestNextJs != null) {
            val maxEp = maxOf(bestNextJs.episodes, maxRegexEps)
            if (maxEp > bestNextJs.videos.size) {
                if (maxEp > 0) { for (n in 1..maxEp) epNumbers += n }
                val finalVideos = epNumbers.sorted().map { epNum -> VideoEntry(episode = epNum, duration = 0, vid = "ep_$epNum", available = true) }
                return bestNextJs.copy(
                    episodes = maxOf(bestNextJs.episodes, finalVideos.size),
                    videos = if (finalVideos.size > bestNextJs.videos.size) finalVideos else bestNextJs.videos
                )
            }
            return bestNextJs
        }

        val schemaMatch = schemaRegex.find(htmlBody)
        if (schemaMatch != null) {
            val schemaObj = runCatching { JSONObject(schemaMatch.groupValues[1]) }.getOrNull()
            if (schemaObj != null) {
                val title = clean(schemaObj, "name").replace("Episode 1", "").trim()
                if (title.isNotEmpty() && !title.equals("ReelFren", ignoreCase = true)) {
                    val cover = ReelFrenClient.absUrl(clean(schemaObj, "image"))
                    val intro = clean(schemaObj, "description").replace(Regex("""Watch Now: .*? as a free short drama on ReelFren."""), "").trim()

                    val schemaEps = schemaObj.optInt("numberOfEpisodes", 0)
                    val maxEp = maxOf(schemaEps, maxRegexEps)
                    if (maxEp > 0) { for (n in 1..maxEp) epNumbers += n }

                    val videos = epNumbers.sorted().map { epNum -> VideoEntry(episode = epNum, duration = 0, vid = "ep_$epNum", available = true) }
                    return DetailInfo(id = fallbackId, provider = fallbackSlug, title = title, cover = cover, intro = intro, episodes = maxOf(maxEp, videos.size), videos = videos)
                }
            }
        }

        val ogTitle = ogTitleRegex.find(htmlBody)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val pageTitle = titleTagRegex.find(htmlBody)?.groupValues?.getOrNull(1)?.substringBefore("|")?.trim().orEmpty()
        val title = ogTitle.ifEmpty { pageTitle }.replace("Episode 1", "").trim()

        if (title.isEmpty() || title.contains("Just a moment", ignoreCase = true) || title.contains("Cloudflare", ignoreCase = true) || title.equals("ReelFren", ignoreCase = true)) {
            return null
        }

        val rawCover = ogImageRegex.find(htmlBody)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        val cover = ReelFrenClient.absUrl(rawCover)
        val intro = metaDescRegex.find(htmlBody)?.groupValues?.getOrNull(1)?.trim().orEmpty()

        if (maxRegexEps > 0) { for (n in 1..maxRegexEps) epNumbers += n }
        val videos = epNumbers.sorted().map { epNum -> VideoEntry(episode = epNum, duration = 0, vid = "ep_$epNum", available = true) }

        return DetailInfo(
            id = fallbackId,
            provider = fallbackSlug,
            title = title,
            cover = cover,
            intro = intro.replace(Regex("""Watch Now: .*? as a free short drama on ReelFren."""), "").trim(),
            episodes = maxOf(maxRegexEps, videos.size),
            videos = videos
        )
    }

    private fun extractItemsFromHtml(htmlBody: String, requestedSlug: String): List<HomeItem> {
        if (htmlBody.isBlank()) return emptyList()
        val bodyToScan = if (htmlBody.contains("""\"provider\"""")) unescapeNextPayload(htmlBody) else htmlBody
        val results = mutableListOf<HomeItem>()
        val seenIds = mutableSetOf<String>()

        for (match in itemPatternRegex.findAll(bodyToScan)) {
            val o = runCatching { JSONObject(match.value) }.getOrNull() ?: continue
            val id = clean(o, "id").ifEmpty { clean(o, "dramaId") }
            val title = clean(o, "title").ifEmpty { clean(o, "name") }
            val provider = clean(o, "provider")

            if (requestedSlug.isNotEmpty() && requestedSlug != "all_dramas" && provider.isNotEmpty() && provider != requestedSlug) continue

            if (id.isNotEmpty() && title.isNotEmpty() && !title.equals("ReelFren", ignoreCase = true)) {
                if (seenIds.add(id)) {
                    val epCount = o.optInt("episodes").takeIf { it > 0 } ?: o.optInt("totalEpisodes").takeIf { it > 0 } ?: o.optInt("episodeCount").takeIf { it > 0 } ?: 0
                    results += HomeItem(
                        id = id,
                        provider = provider.ifEmpty { requestedSlug },
                        title = title,
                        cover = ReelFrenClient.absUrl(clean(o, "cover").ifEmpty { clean(o, "poster") }),
                        intro = clean(o, "intro"),
                        episodes = epCount
                    )
                }
            }
        }
        return results
    }

    fun homeHtml(htmlBody: String, requestedSlug: String): List<HomeItem> {
        return extractItemsFromHtml(htmlBody, requestedSlug)
    }

    fun searchHtml(htmlBody: String, requestedSlug: String, query: String): List<HomeItem> {
        val results = extractItemsFromHtml(htmlBody, requestedSlug)
        val cleanQuery = query.trim().lowercase(Locale.ROOT)

        if (cleanQuery.isEmpty()) return results

        val tokens = cleanQuery.split("\\s+".toRegex()).filter { it.length > 2 }

        return results.filter { item ->
            val lowerTitle = item.title.lowercase(Locale.ROOT)
            lowerTitle.contains(cleanQuery) || (tokens.isNotEmpty() && tokens.any { lowerTitle.contains(it) })
        }
    }

    private fun extractAllJsonObjectsForKey(source: String, key: String): List<String> {
        val results = mutableListOf<String>()
        val token = "\"$key\":{"
        var searchFrom = 0

        while (searchFrom < source.length) {
            val startIndex = source.indexOf(token, searchFrom)
            if (startIndex == -1) break

            val objectStart = startIndex + token.length - 1
            var braceCount = 0
            var isString = false
            var isEscaped = false
            var endIndex = -1

            for (i in objectStart until source.length) {
                val ch = source[i]
                if (isEscaped) { isEscaped = false; continue }
                if (ch == '\\') { isEscaped = true; continue }
                if (ch == '"') { isString = !isString; continue }
                if (!isString) {
                    if (ch == '{') braceCount++
                    else if (ch == '}') {
                        braceCount--
                        if (braceCount == 0) { endIndex = i + 1; break }
                    }
                }
            }

            if (endIndex > objectStart) {
                results += source.substring(objectStart, endIndex)
                searchFrom = endIndex
            } else {
                searchFrom = startIndex + token.length
            }
        }
        return results
    }

    private fun unescapeNextPayload(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                when (val next = raw[i + 1]) {
                    '"' -> { sb.append('"'); i += 2 }
                    '\\' -> { sb.append('\\'); i += 2 }
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    'u' -> {
                        if (i + 5 < raw.length) {
                            val hex = raw.substring(i + 2, i + 6).toIntOrNull(16)
                            if (hex != null) { sb.append(hex.toChar()); i += 6; continue }
                        }
                        sb.append(ch); i++
                    }
                    else -> { sb.append(ch).append(next); i += 2 }
                }
            } else {
                sb.append(ch); i++
            }
        }
        return sb.toString()
    }

    private fun buildDetailFromJson(root: JSONObject, fallbackSlug: String, fallbackId: String): DetailInfo? {
        val id = clean(root, "id", "dramaId").ifEmpty { fallbackId }
        val title = clean(root, "title", "name", "dramaName")
        if (title.isEmpty()) return null

        val provider = clean(root, "provider").ifEmpty { fallbackSlug }
        val cover = ReelFrenClient.absUrl(clean(root, "cover", "poster", "imageUrl"))
        val intro = clean(root, "intro", "description", "summary")

        val videos = mutableListOf<VideoEntry>()
        val vArr = findArrayRecursively(root, "videos", "episodes", "list")
        if (vArr != null) {
            for (i in 0 until vArr.length()) {
                val v = vArr.optJSONObject(i) ?: continue
                val epNum = v.optInt("episode", v.optInt("ep", i + 1)).takeIf { it > 0 } ?: (i + 1)
                val vid = clean(v, "vid", "id", "videoId").ifEmpty { "ep_$epNum" }
                videos += VideoEntry(episode = epNum, duration = v.optInt("duration", v.optInt("length")), vid = vid, available = v.optBoolean("available", v.optBoolean("is_free", true)))
            }
        }

        val parsedTotal = clean(root, "episodes", "total_episodes", "numberOfEpisodes").toIntOrNull() ?: 0
        val totalEps = maxOf(parsedTotal, videos.size)

        if (videos.isEmpty() && totalEps > 0) {
            for (epNum in 1..totalEps) {
                videos += VideoEntry(episode = epNum, duration = 0, vid = "ep_$epNum", available = true)
            }
        }

        return DetailInfo(id = id, provider = provider, title = title, cover = cover, intro = intro, episodes = if (totalEps > 0) totalEps else videos.size, videos = videos.distinctBy { it.episode }.sortedBy { it.episode })
    }

    private fun collectSubtitlesFromNode(node: JSONObject, out: MutableList<SubtitleEntry>) {
        val keys = node.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val lowerKey = key.lowercase(Locale.ROOT)
            if (lowerKey.contains("sub") || lowerKey.contains("track") || lowerKey.contains("caption")) {
                node.optJSONArray(key)?.let { arr -> parseSubtitleArray(arr, out) }
                node.optJSONObject(key)?.let { obj -> parseSubtitleObjectOrMap(obj, out) }
            }
        }
        for (key in SUB_DIRECT_KEYS) {
            if (node.optJSONObject(key) != null || node.optJSONArray(key) != null) continue
            val directUrl = clean(node, key)
            if (looksLikeSubtitleUrl(directUrl)) {
                val fallbackLang = clean(node, "lang", "language", "srclang").ifEmpty { "English" }
                out += SubtitleEntry(label = clean(node, "subtitleLabel").ifEmpty { fallbackLang }, lang = fallbackLang, url = directUrl)
            }
        }
    }

    private fun parseSubtitleArray(arr: JSONArray, out: MutableList<SubtitleEntry>) {
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i)
            if (s != null) {
                parseSingleSubtitleObject(s)?.let { out += it }
            } else {
                val rawUrl = arr.optString(i, "").trim()
                if (looksLikeSubtitleUrl(rawUrl)) {
                    val guessedLang = guessLangFromUrl(rawUrl)
                    out += SubtitleEntry(label = if (guessedLang == "und") "Subtitle ${i + 1}" else guessedLang.uppercase(Locale.ROOT), lang = guessedLang, url = rawUrl)
                }
            }
        }
    }

    private fun parseSubtitleObjectOrMap(obj: JSONObject, out: MutableList<SubtitleEntry>) {
        parseSingleSubtitleObject(obj)?.let { out += it; return }
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val nestedObj = obj.optJSONObject(k)
            if (nestedObj != null) {
                val entry = parseSingleSubtitleObject(nestedObj, defaultLang = k)
                if (entry != null) out += entry
            } else {
                val rawUrl = clean(obj, k)
                if (looksLikeSubtitleUrl(rawUrl)) out += SubtitleEntry(label = k, lang = k, url = rawUrl)
            }
        }
    }

    private fun parseSingleSubtitleObject(s: JSONObject, defaultLang: String = ""): SubtitleEntry? {
        val kind = clean(s, "kind", "type").lowercase(Locale.ROOT)
        if (kind == "thumbnails" || kind == "chapters" || kind == "metadata") return null
        val u = clean(s, *SUB_URL_KEYS)
        if (!looksLikeSubtitleUrl(u)) return null
        val lang = clean(s, *SUB_LANG_KEYS).ifEmpty { defaultLang }.ifEmpty { "English" }
        return SubtitleEntry(label = clean(s, *SUB_LABEL_KEYS).ifEmpty { lang }, lang = lang, url = u)
    }

    private fun looksLikeSubtitleUrl(u: String): Boolean {
        val trimmed = u.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower == "null" || lower == "none" || lower == "false" || lower == "0" || lower == "#" || lower == "hardcoded") return false
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("//") || lower.startsWith("/") || lower.startsWith("data:")
    }

    private fun guessLangFromUrl(url: String): String {
        val filename = url.substringAfterLast('/').substringBefore('?')
        val match = Regex("(?:^|[._-])(en|es|pt|id|ar|fr|de|it|ru|zh|ja|ko|hi|vi|th|ms|tr)(?:[._-]|$)", RegexOption.IGNORE_CASE).find(filename)
        if (match != null) {
            val code = match.groupValues[1].lowercase()
            return when (code) { "jp" -> "ja"; "kr" -> "ko"; "in" -> "id"; else -> code }
        }
        val lowerUrl = url.lowercase()
        val langs = listOf("english" to "en", "spanish" to "es", "indonesian" to "id", "portuguese" to "pt", "arabic" to "ar", "french" to "fr", "german" to "de", "japanese" to "ja", "korean" to "ko", "chinese" to "zh")
        for ((name, code) in langs) { if (lowerUrl.contains(name)) return code }
        return "und"
    }
}

// ----------------------------------------------------------------------
// SUBTITLES
// ----------------------------------------------------------------------
object ReelFrenSubtitles {
    private val PLACEHOLDER_VALUES = setOf("", "null", "none", "false", "0", "#", "-", "n/a", "na", "hardcoded", "undefined")
    private val mediaRegex = Regex("""#EXT-X-MEDIA:([^\r\n]*)""", RegexOption.IGNORE_CASE)
    private val typeRegex  = Regex("""TYPE=SUBTITLES""", RegexOption.IGNORE_CASE)
    private val uriRegex   = Regex("""URI=(?:"([^"]+)"|'([^']+)'|([^,\s]+))""", RegexOption.IGNORE_CASE)
    private val langRegex  = Regex("""LANGUAGE=(?:"([^"]*)"|'([^']*)'|([^,\s]+))""", RegexOption.IGNORE_CASE)
    private val nameRegex  = Regex("""NAME=(?:"([^"]*)"|'([^']*)'|([^,\s]+))""", RegexOption.IGNORE_CASE)

    suspend fun emit(entries: List<SubtitleEntry>, qualities: List<QualityEntry>, callback: (SubtitleFile) -> Unit) {
        val seenUrls = mutableSetOf<String>()
        val seenLabels = mutableMapOf<String, Int>()

        for (entry in entries) {
            val resolved = resolveUrl(entry.url) ?: continue
            if (!seenUrls.add(resolved)) continue

            val baseLabel = resolveDisplayLabel(entry.lang, entry.label)
            val count = seenLabels.getOrDefault(baseLabel, 0)
            seenLabels[baseLabel] = count + 1
            val displayLabel = if (count > 0) "$baseLabel ${count + 1}" else baseLabel

            callback(SubtitleFile(lang = displayLabel, url = resolved))
        }

        val hlsUrls = qualities.filter { isHls(it) }.map { ReelFrenClient.absUrl(it.url) }.distinct()
        for (hlsUrl in hlsUrls) {
            for (sub in extractHlsSubs(hlsUrl)) {
                val url = runCatching { sub.url }.getOrNull() ?: continue
                if (seenUrls.add(url)) {
                    val baseLabel = sub.lang
                    val count = seenLabels.getOrDefault(baseLabel, 0)
                    seenLabels[baseLabel] = count + 1
                    val displayLabel = if (count > 0) "$baseLabel ${count + 1}" else baseLabel

                    callback(SubtitleFile(lang = displayLabel, url = url))
                }
            }
        }
    }

    private fun isHls(q: QualityEntry): Boolean = q.format.equals("hls", ignoreCase = true) || q.url.contains(".m3u8", ignoreCase = true)

    private fun resolveUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.lowercase(Locale.ROOT) in PLACEHOLDER_VALUES) return null
        if (trimmed.startsWith("data:", ignoreCase = true)) return trimmed
        return ReelFrenClient.absUrl(trimmed).ifBlank { null }
    }

    private fun resolveRelativeUrl(baseUrl: String, relative: String): String {
        val clean = relative.trim()
        if (clean.isEmpty()) return ""
        if (clean.startsWith("https://", true) || clean.startsWith("http://", true)) return clean
        if (clean.startsWith("//")) return "https:$clean"
        return runCatching { URI(baseUrl).resolve(clean).toString() }.getOrElse {
            if (clean.startsWith("/")) {
                val origin = runCatching { val u = URI(baseUrl); "${u.scheme}://${u.authority}" }.getOrDefault(ReelFrenStore.apiBase())
                "$origin$clean"
            } else {
                val baseDir = baseUrl.substringBefore('?').substringBeforeLast('/', "")
                if (baseDir.isNotEmpty()) "$baseDir/$clean" else ReelFrenClient.absUrl(clean)
            }
        }
    }

    private fun resolveDisplayLabel(rawLang: String, rawLabel: String): String {
        val nLang = normalizeLang(rawLang)
        var finalLang = nLang

        if (nLang == "und") {
            finalLang = normalizeLang(rawLabel)
        }

        val fullLangName = langLabel(finalLang)

        if (fullLangName != "Unknown") {
            return fullLangName
        }

        val cleaned = rawLabel.trim()

        if (cleaned.isEmpty()) {
            return "English"
        }

        return cleaned.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString()
        }
    }

    private fun normalizeLang(raw: String): String {
        val l = raw.trim().lowercase(Locale.ROOT)
        return when {
            l.isBlank() -> "und"
            l == "en" || l.startsWith("en-") || l.startsWith("en_") || l.contains("english") || l == "eng" -> "en"
            l == "id" || l == "in" || l.startsWith("id-") || l.contains("indonesian") || l.contains("indonesia") || l.contains("bahasa") || l == "ind" -> "id"
            l == "es" || l.startsWith("es-") || l.contains("spanish") || l.contains("español") || l == "spa" -> "es"
            l == "pt" || l.startsWith("pt-") || l.contains("portuguese") || l.contains("português") || l == "por" -> "pt"
            l == "zh" || l.startsWith("zh-") || l.contains("chinese") || l == "chi" || l == "zho" -> "zh"
            l == "ja" || l == "jp" || l.startsWith("ja-") || l.contains("japanese") || l == "jpn" -> "ja"
            l == "ko" || l == "kr" || l.startsWith("ko-") || l.contains("korean") || l == "kor" -> "ko"
            l == "th" || l.startsWith("th-") || l.contains("thai") || l == "tha" -> "th"
            l == "vi" || l.startsWith("vi-") || l.contains("vietnamese") || l == "vie" -> "vi"
            l == "fr" || l.startsWith("fr-") || l.contains("french") || l == "fre" || l == "fra" -> "fr"
            l == "de" || l.startsWith("de-") || l.contains("german") || l == "ger" || l == "deu" -> "de"
            l == "ar" || l.startsWith("ar-") || l.contains("arabic") || l == "ara" -> "ar"
            l == "hi" || l.startsWith("hi-") || l.contains("hindi") || l == "hin" -> "hi"
            l == "fil" || l == "tl" || l.contains("filipino") || l.contains("tagalog") -> "fil"
            l == "ms" || l.startsWith("ms-") || l.contains("malay") || l == "may" || l == "msa" -> "ms"
            l == "ru" || l.startsWith("ru-") || l.contains("russian") || l == "rus" -> "ru"
            l == "tr" || l.startsWith("tr-") || l.contains("turkish") || l == "tur" -> "tr"
            l == "it" || l.startsWith("it-") || l.contains("italian") || l == "ita" -> "it"
            l == "pl" || l.startsWith("pl-") || l.contains("polish") || l == "pol" -> "pl"
            l == "nl" || l.startsWith("nl-") || l.contains("dutch") || l == "dut" || l == "nld" -> "nl"
            l.length == 2 || l.length == 3 -> l
            else -> "und"
        }
    }

    private fun langLabel(lang: String): String = when (lang) {
        "en" -> "English"; "id" -> "Indonesian"; "es" -> "Spanish"; "pt" -> "Portuguese"; "zh" -> "Chinese"; "ja" -> "Japanese"; "ko" -> "Korean"; "th" -> "Thai"; "vi" -> "Vietnamese"; "fr" -> "French"; "de" -> "German"; "ar" -> "Arabic"; "hi" -> "Hindi"; "fil" -> "Filipino"; "ms" -> "Malay"; "ru" -> "Russian"; "tr" -> "Turkish"; "it" -> "Italian"; "pl" -> "Polish"; "nl" -> "Dutch"; "und" -> "Unknown"
        else -> lang.uppercase(Locale.ROOT)
    }

    private fun groupValue(m: MatchResult): String {
        for (i in 1 until m.groupValues.size) { val v = m.groupValues[i]; if (v.isNotEmpty()) return v }
        return ""
    }

    private suspend fun extractHlsSubs(m3u8Url: String): List<SubtitleFile> {
        val manifest = try { app.get(m3u8Url, headers = ReelFrenClient.videoHeaders(m3u8Url)).text } catch (ce: CancellationException) { throw ce } catch (_: Exception) { return emptyList() }
        val result = mutableListOf<SubtitleFile>()
        for (m in mediaRegex.findAll(manifest)) {
            val line = m.groupValues.getOrNull(1).orEmpty()
            if (!typeRegex.containsMatchIn(line)) continue
            val uri = uriRegex.find(line)?.let { groupValue(it) } ?: continue
            val abs = resolveRelativeUrl(m3u8Url, uri)
            if (abs.isBlank()) continue
            val rawLang = langRegex.find(line)?.let { groupValue(it) }.orEmpty()
            val rawName = nameRegex.find(line)?.let { groupValue(it) }.orEmpty()
            val displayLabel = resolveDisplayLabel(rawLang, rawName)
            val finalSubUrl = if (abs.substringBefore('?').endsWith(".m3u8", ignoreCase = true)) { resolveSubtitleM3u8ToDirectFile(abs) ?: continue } else { abs }
            result += SubtitleFile(lang = displayLabel, url = finalSubUrl)
        }
        return result
    }

    private suspend fun resolveSubtitleM3u8ToDirectFile(subM3u8Url: String): String? {
        val subManifest = try { app.get(subM3u8Url, headers = ReelFrenClient.videoHeaders(subM3u8Url)).text } catch (ce: CancellationException) { throw ce } catch (_: Exception) { return null }
        val segments = subManifest.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
        if (segments.isEmpty()) return null
        if (segments.size == 1) return resolveRelativeUrl(subM3u8Url, segments[0]).ifBlank { null }
        val sb = StringBuilder()
        for (seg in segments) {
            val segUrl = resolveRelativeUrl(subM3u8Url, seg)
            try { sb.append(app.get(segUrl, headers = ReelFrenClient.videoHeaders(segUrl)).text).append("\n") } catch (_: Exception) {}
        }
        if (sb.isNotEmpty()) {
            val base64 = Base64.encodeToString(sb.toString().toByteArray(), Base64.NO_WRAP)
            return "data:text/plain;base64,$base64"
        }
        return null
    }
}

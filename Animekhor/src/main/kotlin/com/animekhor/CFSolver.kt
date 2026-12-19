package com.animekhor

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

const val SAFE_FALLBACK_UA =
    "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

object AnimekhorStore {
    @Volatile
    var appContext: Context? = null
        private set

    @Volatile
    var defaultSystemUa: String = SAFE_FALLBACK_UA
        private set

    @Volatile
    private var storePrefs: SharedPreferences? = null

    private val memoryUa = ConcurrentHashMap<String, String>()
    private val memoryCookies = ConcurrentHashMap<String, String>()
    private val androidTokenRegex = Regex("""\(Linux;\s*Android[^)]+\)""")
    private val wvVersionRegex = Regex("""Version/\d+\.\d+\s*""")
    private const val ROOT_DOMAIN = "animekhor.org"

    fun normalizeUa(rawUa: String): String {
        val cleaned = rawUa
            .replace(androidTokenRegex, "(Linux; Android 10; K)")
            .replace(wvVersionRegex, "")
            .replace("; wv", "")
            .trim()
        return if (cleaned.contains("Chrome/")) cleaned else SAFE_FALLBACK_UA
    }

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        appContext = app
        storePrefs = app.getSharedPreferences("animekhor_cf_store", Context.MODE_PRIVATE)
        val rawUa = runCatching { WebSettings.getDefaultUserAgent(app) }.getOrNull()
        if (!rawUa.isNullOrBlank()) {
            defaultSystemUa = normalizeUa(rawUa)
        }
    }

    fun cookie(host: String): String {
        if (host.isBlank()) return ""
        val norm = host.lowercase(Locale.ROOT)
        memoryCookies[norm]?.let { return it }
        val saved = storePrefs?.getString("cookie_$norm", "").orEmpty()
        if (saved.isNotEmpty()) {
            memoryCookies[norm] = saved
            return saved
        }
        if (norm != ROOT_DOMAIN && norm.endsWith(".$ROOT_DOMAIN")) {
            return cookie(ROOT_DOMAIN)
        }
        return ""
    }

    fun saveCookie(host: String, cookie: String) {
        if (host.isBlank()) return
        val norm = host.lowercase(Locale.ROOT)
        if (cookie.isBlank()) {
            memoryCookies.remove(norm)
        } else {
            memoryCookies[norm] = cookie
        }
        storePrefs?.edit()?.putString("cookie_$norm", cookie)?.apply()
    }

    fun userAgent(host: String): String {
        if (host.isBlank()) return defaultSystemUa
        val norm = host.lowercase(Locale.ROOT)
        memoryUa[norm]?.let { return it }
        val saved = storePrefs?.getString("ua_$norm", null)?.takeIf { it.isNotBlank() }
        if (saved != null) {
            val cleaned = normalizeUa(saved)
            memoryUa[norm] = cleaned
            return cleaned
        }
        if (norm != ROOT_DOMAIN && norm.endsWith(".$ROOT_DOMAIN")) {
            return userAgent(ROOT_DOMAIN)
        }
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

class WebViewCookieJar : CookieJar {
    private fun manager(): CookieManager? = runCatching { CookieManager.getInstance() }.getOrNull()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        val host = url.host.lowercase(Locale.ROOT)
        if (!host.contains("animekhor")) return

        val cm = manager() ?: return
        val urlString = url.toString()
        runCatching {
            for (cookie in cookies) {
                cm.setCookie(urlString, cookie.toString())
            }
            cm.flush()
            val latest = cm.getCookie(urlString) ?: cm.getCookie("https://$host/")
            if (!latest.isNullOrBlank() && CFState.extractClearanceToken(latest).isNotEmpty()) {
                AnimekhorStore.saveCookie(host, latest)
            }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val host = url.host.lowercase(Locale.ROOT)
        if (!host.contains("animekhor")) return emptyList()

        val merged = LinkedHashMap<String, Cookie>()

        val cmStr = runCatching {
            manager()?.getCookie(url.toString()) ?: manager()?.getCookie("https://$host/")
        }.getOrNull()
        if (!cmStr.isNullOrBlank()) {
            cmStr.split(";").forEach { raw ->
                val parsed = Cookie.parse(url, raw.trim())
                if (parsed != null) merged[parsed.name] = parsed
            }
        }

        val stored = AnimekhorStore.cookie(host)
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

class SolveSession(
    val deferred: CompletableDeferred<Boolean> = CompletableDeferred(),
    val allowInteractive: AtomicBoolean = AtomicBoolean(false),
    @Volatile var abortSilent: (() -> Unit)? = null
)

fun isRealSiteHtml(html: String): Boolean {
    if (html.length < 300) return false
    val l = html.lowercase(Locale.ROOT)

    val hasRealSiteClass = l.contains("listupd") ||
        l.contains("entry-title") ||
        l.contains("eplister") ||
        l.contains("embed_holder") ||
        l.contains("bsx") ||
        l.contains("ts_config") ||
        l.contains("postbody")

    val isChallenge = l.contains("cf-browser-verification") ||
        l.contains("cf-turnstile") ||
        l.contains("challenges.cloudflare.com") ||
        l.contains("g-recaptcha") ||
        l.contains("cf_chl_opt")

    return hasRealSiteClass && !isChallenge
}

fun isCfChallengeHtml(html: String): Boolean {
    if (html.isBlank()) return false
    val trimmed = html.trimStart()
    if (trimmed.startsWith("{") || trimmed.startsWith("[")) return false
    if (isRealSiteHtml(trimmed)) return false

    val sample = if (trimmed.length > 8000) trimmed.substring(0, 8000) else trimmed
    val l = sample.lowercase(Locale.ROOT)
    return l.contains("<title>bot verification") ||
        l.contains("/cdn-cgi/challenge-platform/") ||
        l.contains("cf-browser-verification") ||
        l.contains("cf-challenge") ||
        l.contains("cf-turnstile") ||
        l.contains("challenges.cloudflare.com") ||
        l.contains("g-recaptcha") ||
        l.contains("h-captcha") ||
        l.contains("<title>just a moment") ||
        l.contains("just a moment") ||
        l.contains("<title>attention required") ||
        l.contains("verifying you are human") ||
        l.contains("verify you are human") ||
        l.contains("checking your browser") ||
        l.contains("please wait while we verify") ||
        l.contains("_cf_chl_opt") ||
        l.contains("cf_chl_opt")
}

fun isHumanOnlyChallenge(html: String): Boolean {
    if (isRealSiteHtml(html)) return false
    val l = html.lowercase(Locale.ROOT)
    return l.contains("<title>bot verification") ||
        l.contains("h-captcha") || l.contains("hcaptcha") ||
        l.contains("g-recaptcha") || l.contains("recaptcha/api.js") ||
        (l.contains("captcha") && !l.contains("cf_chl_opt") && !l.contains("turnstile"))
}

private fun isChallengeOrBlankTitle(title: String?): Boolean {
    val t = title?.lowercase(Locale.ROOT)?.trim().orEmpty()
    return t.isEmpty() || t == "about:blank" || t.startsWith("loading") ||
        t.contains("please wait") || t.contains("just a moment") ||
        t.contains("checking your browser") || t.contains("verify you are human") ||
        t.contains("verifying you are human") || t.contains("403 forbidden") ||
        t.contains("access denied") || t.contains("attention required") ||
        t.contains("bot verification")
}

internal fun decodeJsHtml(rawJsResult: String?): String? {
    if (rawJsResult.isNullOrBlank() || rawJsResult == "null") return null
    return runCatching { JSONTokener(rawJsResult).nextValue() as? String }.getOrNull()
}

internal fun shouldAllowBackgroundWebResource(req: WebResourceRequest?): Boolean {
    if (req == null) return true
    if (req.isForMainFrame) return true
    val host = req.url?.host?.lowercase(Locale.ROOT) ?: return true

    val isChallengeProvider = host.contains("cloudflare") ||
        host.contains("google") ||
        host.contains("gstatic") ||
        host.contains("hcaptcha") ||
        host.contains("recaptcha")

    if (isChallengeProvider) return true
    if (!host.contains("animekhor")) return false

    val path = req.url?.path?.lowercase(Locale.ROOT).orEmpty()
    if (path.endsWith(".mp4") || path.endsWith(".m3u8") || path.endsWith(".ts") ||
        path.endsWith(".webm") || path.endsWith(".mp3")
    ) {
        return false
    }
    return true
}

object CFState {
    @Volatile
    private var globalUserAgent: String = ""

    private val solving = ConcurrentHashMap<String, SolveSession>()
    private val solvedHtmlCache = ConcurrentHashMap<String, Pair<Long, String>>()
    private val verifiedHosts = ConcurrentHashMap<String, Long>()
    private val failedUntil = ConcurrentHashMap<String, Long>()

    private const val DEFAULT_COOLDOWN_MS = 5_000L
    private const val HTML_CACHE_TTL_MS = 45_000L
    private const val VERIFIED_HOST_TTL_MS = 30 * 60_000L
    private val clearanceRegex = Regex("""(?:^|;\s*)cf_clearance=([^;]+)""")

    val solverScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun hostOf(url: String): String =
        runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT) ?: ""

    fun extractClearanceToken(cookieHeader: String?): String =
        cookieHeader?.let { clearanceRegex.find(it)?.groupValues?.getOrNull(1) }.orEmpty()

    fun initializeGlobalUA(context: Context) {
        if (globalUserAgent.isNotBlank()) return
        if (AnimekhorStore.appContext == null) {
            AnimekhorStore.init(context)
        }
        val storedUa = AnimekhorStore.userAgent("animekhor.org")
        if (storedUa.isNotBlank()) {
            globalUserAgent = storedUa
            return
        }
        val rawUa = runCatching { WebSettings.getDefaultUserAgent(context) }.getOrNull()
        if (!rawUa.isNullOrBlank()) {
            val cleaned = AnimekhorStore.normalizeUa(rawUa)
            globalUserAgent = cleaned
            AnimekhorStore.setUserAgent("animekhor.org", cleaned)
            return
        }
        globalUserAgent = SAFE_FALLBACK_UA
    }

    fun getBrowserUserAgent(
        context: Context? = CommonActivity.activity,
        host: String = "animekhor.org"
    ): String {
        val perHost = AnimekhorStore.userAgent(host)
        if (perHost.isNotBlank() && perHost != SAFE_FALLBACK_UA) return perHost
        if (globalUserAgent.isNotBlank()) return globalUserAgent
        if (context != null) {
            initializeGlobalUA(context)
            if (globalUserAgent.isNotBlank()) return globalUserAgent
        }
        return SAFE_FALLBACK_UA
    }

    private fun normalizeUrl(url: String): String = url.trim().trimEnd('/')

    fun isHostVerified(host: String): Boolean {
        val key = host.lowercase(Locale.ROOT)
        val verifiedAt = verifiedHosts[key] ?: return false
        if (System.currentTimeMillis() - verifiedAt > VERIFIED_HOST_TTL_MS) {
            verifiedHosts.remove(key)
            return false
        }
        return true
    }

    fun markHostVerified(host: String) {
        if (host.isNotBlank()) verifiedHosts[host.lowercase(Locale.ROOT)] = System.currentTimeMillis()
    }

    fun markHostUnverified(host: String) {
        if (host.isNotBlank()) verifiedHosts.remove(host.lowercase(Locale.ROOT))
    }

    fun clearRuntimeCaches() {
        verifiedHosts.clear()
        solvedHtmlCache.clear()
        failedUntil.clear()
    }

    fun scrubStaleClearance(url: String, host: String) {
        val normHost = host.lowercase(Locale.ROOT)
        AnimekhorStore.saveCookie(normHost, "")
        runCatching {
            val cm = CookieManager.getInstance()
            val origins = linkedSetOf(url, "https://$normHost", "https://$normHost/")
            val cookieNames = linkedSetOf("cf_clearance", "__cf_bm", "_cfuvid")
            val expireAttrs = "Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"

            for (origin in origins) {
                for (name in cookieNames) {
                    for (path in listOf("/", "/anime", "/anime/")) {
                        cm.setCookie(origin, "$name=; $expireAttrs; Path=$path; Secure; HttpOnly")
                        cm.setCookie(origin, "$name=; $expireAttrs; Domain=$normHost; Path=$path; Secure; HttpOnly")
                        cm.setCookie(origin, "$name=; $expireAttrs; Domain=.$normHost; Path=$path; Secure; HttpOnly")
                    }
                }
            }
            cm.flush()
        }
    }

    fun persistCookie(url: String, host: String, ua: String) {
        val normHost = host.lowercase(Locale.ROOT)
        runCatching {
            val cm = CookieManager.getInstance()
            val cookie = extractAllCookies(normHost, url)
            if (cookie.isNotBlank()) {
                AnimekhorStore.saveCookie(normHost, cookie)
                AnimekhorStore.setUserAgent(normHost, ua)
                globalUserAgent = AnimekhorStore.normalizeUa(ua)
                ioScope.launch { runCatching { cm.flush() } }
                AnimekhorLogger.d("CF/cookie") {
                    "Persisted cookies for $normHost (hasClearance=${extractClearanceToken(cookie).isNotEmpty()}, len=${cookie.length})"
                }
            }
        }.onFailure { e ->
            AnimekhorLogger.e("CF/cookie", "Failed persisting cookie for $normHost: ${e.message}", e)
        }
    }

    fun mergeCookies(existingCookieHeader: String?, managedCookieHeader: String?): String {
        val cookieMap = LinkedHashMap<String, String>()
        listOfNotNull(existingCookieHeader, managedCookieHeader).forEach { header ->
            header.split(";").forEach { pair ->
                val trimmed = pair.trim()
                val eqIdx = trimmed.indexOf('=')
                if (eqIdx > 0) {
                    val key = trimmed.substring(0, eqIdx).trim()
                    val value = trimmed.substring(eqIdx + 1).trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) {
                        cookieMap[key] = value
                    }
                }
            }
        }
        return cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun extractAllCookies(host: String, url: String): String {
        val normHost = host.lowercase(Locale.ROOT)
        val cm = runCatching { CookieManager.getInstance() }.getOrNull()
        val sources = listOfNotNull(
            AnimekhorStore.cookie(normHost).takeIf { it.isNotBlank() },
            runCatching { cm?.getCookie("https://$normHost/") }.getOrNull(),
            runCatching { cm?.getCookie("https://$normHost/anime/") }.getOrNull(),
            runCatching { cm?.getCookie(url) }.getOrNull()
        ).filter { it.isNotBlank() }
        return mergeCookies(sources.joinToString("; "), null)
    }

    fun storeSolvedHtml(url: String, html: String) {
        if (html.length <= 200) return
        val key = normalizeUrl(url)
        val now = System.currentTimeMillis()
        solvedHtmlCache.entries.removeIf { now - it.value.first > HTML_CACHE_TTL_MS }
        if (solvedHtmlCache.size >= 12) {
            solvedHtmlCache.minByOrNull { it.value.first }?.key?.let { solvedHtmlCache.remove(it) }
        }
        solvedHtmlCache[key] = now to html
    }

    fun getSolvedHtml(url: String): String? {
        val key = normalizeUrl(url)
        val entry = solvedHtmlCache[key] ?: return null
        if (System.currentTimeMillis() - entry.first > HTML_CACHE_TTL_MS) {
            solvedHtmlCache.remove(key)
            return null
        }
        return entry.second
    }

    suspend fun awaitOngoingSolve(host: String) {
        solving[host.lowercase(Locale.ROOT)]?.deferred?.await()
    }

    fun beginSolve(
        host: String,
        interactiveAllowed: Boolean,
        forceInteractive: Boolean
    ): Pair<SolveSession, Boolean> {
        val key = host.lowercase(Locale.ROOT)
        while (true) {
            val fresh = SolveSession(allowInteractive = AtomicBoolean(interactiveAllowed))
            val existing = solving.putIfAbsent(key, fresh)
            if (existing == null) return fresh to true

            if (existing.deferred.isCompleted) {
                if (solving.replace(key, existing, fresh)) return fresh to true
                continue
            }

            if (interactiveAllowed) existing.allowInteractive.set(true)
            if (forceInteractive) existing.abortSilent?.invoke()
            return existing to false
        }
    }

    fun completeAndEndSolve(host: String, session: SolveSession, result: Boolean) {
        val key = host.lowercase(Locale.ROOT)
        solving.remove(key, session)
        if (!session.deferred.isCompleted) {
            runCatching { session.deferred.complete(result) }
        }
    }

    fun isInCooldown(host: String): Boolean {
        val key = host.lowercase(Locale.ROOT)
        val until = failedUntil[key] ?: return false
        if (System.currentTimeMillis() > until) {
            failedUntil.remove(key)
            return false
        }
        return true
    }

    fun markFailure(host: String, cooldownMs: Long = DEFAULT_COOLDOWN_MS) {
        failedUntil[host.lowercase(Locale.ROOT)] = System.currentTimeMillis() + cooldownMs
    }

    fun clearFailure(host: String) {
        failedUntil.remove(host.lowercase(Locale.ROOT))
    }
}

class CFInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val host = original.url.host.lowercase(Locale.ROOT)
        val builder = original.newBuilder()

        builder.header("User-Agent", CFState.getBrowserUserAgent(host = host))
        builder.removeHeader("X-Requested-With")

        val existing = original.header("Cookie")
        val managed = CFState.extractAllCookies(host, original.url.toString())
        val merged = CFState.mergeCookies(existing, managed)
        if (merged.isNotEmpty()) {
            builder.header("Cookie", merged)
        }

        if (original.header("Accept").isNullOrBlank()) {
            builder.header(
                "Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8"
            )
        }
        if (original.header("Accept-Language").isNullOrBlank()) {
            builder.header("Accept-Language", "en-US,en;q=0.9")
        }
        builder.header("Upgrade-Insecure-Requests", "1")

        return chain.proceed(builder.build())
    }
}

class CFSolver(
    private val url: String,
    private val invalidatedCookie: String? = null,
    private val forceInteractive: Boolean = false,
    private val silentOnly: Boolean = false
) {
    constructor(url: String, skipSilent: Boolean) : this(
        url = url,
        invalidatedCookie = null,
        forceInteractive = skipSilent,
        silentOnly = false
    )

    private val webViewHeaders = mapOf("Accept-Language" to "en-US,en;q=0.9")

    private fun resolveActivity(): Activity? {
        CommonActivity.activity?.let { if (!it.isFinishing && !it.isDestroyed) return it }
        var ctx: Context? = AnimekhorStore.appContext
        var depth = 0
        while (ctx != null && depth < 12) {
            if (ctx is Activity && !ctx.isFinishing && !ctx.isDestroyed) return ctx
            ctx = (ctx as? ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    suspend fun solve(): Boolean {
        val host = CFState.hostOf(url)
        if (host.isBlank() || !host.contains("animekhor", ignoreCase = true)) return false

        if (!forceInteractive && CFState.isInCooldown(host)) {
            return false
        }

        val (session, isOwner) = CFState.beginSolve(host, !silentOnly, forceInteractive)
        if (!isOwner) {
            return session.deferred.await()
        }

        val staleToken = CFState.extractClearanceToken(invalidatedCookie)
        val currentToken = CFState.extractClearanceToken(AnimekhorStore.cookie(host))
        if (!forceInteractive && invalidatedCookie == null && currentToken.isNotEmpty() && CFState.isHostVerified(host)) {
            CFState.completeAndEndSolve(host, session, true)
            return true
        }

        CFState.solverScope.launch {
            try {
                val activity = resolveActivity()
                if (activity == null) {
                    CFState.completeAndEndSolve(host, session, false)
                    return@launch
                }

                val residualToken = if (invalidatedCookie != null || forceInteractive) {
                    runCatching {
                        CFState.extractClearanceToken(CFState.extractAllCookies(host, url))
                    }.getOrDefault("")
                } else ""

                val rejectedTokens = setOf(staleToken, residualToken)
                    .filter { it.isNotEmpty() }
                    .toSet()

                if (invalidatedCookie != null || forceInteractive) {
                    CFState.scrubStaleClearance(url, host)
                }

                val silentSuccess = if (!forceInteractive) {
                    attemptSilentResolution(activity, host, rejectedTokens, session)
                } else false

                if (silentSuccess) {
                    CFState.clearFailure(host)
                    CFState.markHostVerified(host)
                    CFState.completeAndEndSolve(host, session, true)
                } else if (!session.allowInteractive.get()) {
                    CFState.markFailure(host)
                    CFState.completeAndEndSolve(host, session, false)
                } else {
                    withContext(Dispatchers.Main) {
                        runCatching {
                            Toast.makeText(activity, "Verifying browser...", Toast.LENGTH_SHORT).show()
                        }
                    }
                    val dialogSuccess = awaitDialogResolution(activity, host, rejectedTokens)
                    if (dialogSuccess) {
                        CFState.clearFailure(host)
                        CFState.markHostVerified(host)
                    } else {
                        CFState.markFailure(host)
                    }
                    CFState.completeAndEndSolve(host, session, dialogSuccess)
                }
            } catch (e: Exception) {
                AnimekhorLogger.e("CF/solve", "Solve error on $host: ${e.message}", e)
                CFState.markFailure(host)
                CFState.completeAndEndSolve(host, session, false)
            }
        }

        return session.deferred.await()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun attemptSilentResolution(
        activity: Activity,
        host: String,
        rejectedTokens: Set<String>,
        session: SolveSession
    ): Boolean = withContext(Dispatchers.Main) {
        if (activity.isFinishing || activity.isDestroyed) return@withContext false
        val decor = activity.window?.decorView as? ViewGroup ?: return@withContext false

        suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            val settling = AtomicBoolean(false)
            var freshTokenCount = 0
            var mainFrameError: String? = null
            val handler = Handler(Looper.getMainLooper())
            var timeoutRunnable: Runnable? = null
            var pollRunnable: Runnable? = null

            val ua = CFState.getBrowserUserAgent(activity, host)
            val cookieManager = CookieManager.getInstance().apply { setAcceptCookie(true) }

            val container = object : FrameLayout(activity) {
                override fun dispatchTouchEvent(ev: MotionEvent?) = false
            }.apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1200)
                alpha = 0.01f
                isClickable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }

            val webView = WebView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1200)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    @Suppress("DEPRECATION")
                    databaseEnabled = true
                    loadsImagesAutomatically = true
                    blockNetworkImage = false
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    userAgentString = ua
                }
                webChromeClient = WebChromeClient()
            }
            cookieManager.setAcceptThirdPartyCookies(webView, true)
            container.addView(webView)

            fun destroyWebViewOnMain() {
                runCatching {
                    webView.stopLoading()
                    webView.webViewClient = WebViewClient()
                    container.removeView(webView)
                    decor.removeView(container)
                    webView.destroy()
                }
            }

            fun finish(success: Boolean) {
                if (!done.compareAndSet(false, true)) return
                session.abortSilent = null
                timeoutRunnable?.let { handler.removeCallbacks(it) }
                pollRunnable?.let { handler.removeCallbacks(it) }
                if (success) {
                    CFState.persistCookie(url, host, ua)
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    destroyWebViewOnMain()
                } else {
                    handler.post { destroyWebViewOnMain() }
                }
                if (cont.isActive) cont.resume(success)
            }
            session.abortSilent = { handler.post { finish(false) } }

            fun evaluateCompletion() {
                if (done.get() || settling.get()) return
                val rawCookie = runCatching { cookieManager.getCookie(url) }.getOrNull()
                    ?: AnimekhorStore.cookie(host)
                val token = CFState.extractClearanceToken(rawCookie)
                val title = webView.title.orEmpty()
                val isFreshToken = token.isNotEmpty() && token !in rejectedTokens

                webView.evaluateJavascript(
                    "(function(){ return document.documentElement ? document.documentElement.outerHTML : ''; })();"
                ) { raw ->
                    if (done.get() || settling.get()) return@evaluateJavascript
                    val html = decodeJsHtml(raw).orEmpty()

                    if (isRealSiteHtml(html)) {
                        CFState.storeSolvedHtml(url, html)
                        webView.url?.let { loaded -> CFState.storeSolvedHtml(loaded, html) }
                        if (settling.compareAndSet(false, true)) {
                            handler.postDelayed({ finish(true) }, 400L)
                        }
                        return@evaluateJavascript
                    }

                    if (isHumanOnlyChallenge(html)) {
                        finish(false)
                        return@evaluateJavascript
                    }

                    if (isFreshToken) {
                        if (!isChallengeOrBlankTitle(title)) {
                            if (settling.compareAndSet(false, true)) {
                                handler.postDelayed({ finish(true) }, 700L)
                            }
                        } else if (++freshTokenCount >= 4 && settling.compareAndSet(false, true)) {
                            finish(true)
                        }
                    } else {
                        freshTokenCount = 0
                    }
                }
            }

            webView.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse? {
                    if (!shouldAllowBackgroundWebResource(request)) {
                        return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                    }
                    return super.shouldInterceptRequest(view, request)
                }

                override fun onPageStarted(view: WebView?, startedUrl: String?, favicon: Bitmap?) {
                    if (done.get() || startedUrl == null || startedUrl == "about:blank") return
                    mainFrameError = null
                }

                override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                    val currentUrl = loadedUrl ?: url
                    if (currentUrl == "about:blank" || done.get()) return
                    evaluateCompletion()
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        mainFrameError = "${error?.errorCode}: ${error?.description}"
                        AnimekhorLogger.d("CF/silent") { "Main-frame error on $host: $mainFrameError" }
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    if (request?.isForMainFrame == true &&
                        errorResponse?.statusCode in 500..599 &&
                        errorResponse?.statusCode != 503
                    ) {
                        finish(false)
                    }
                }
            }

            val startMs = SystemClock.uptimeMillis()
            val pollRunnableObj = object : Runnable {
                override fun run() {
                    if (done.get()) return
                    evaluateCompletion()
                    if (done.get()) return
                    if (mainFrameError != null && !isChallengeOrBlankTitle(webView.title)) {
                        finish(false)
                        return
                    }
                    if (SystemClock.uptimeMillis() - startMs >= 20_000L) {
                        finish(false)
                        return
                    }
                    handler.postDelayed(this, 1_000L)
                }
            }
            pollRunnable = pollRunnableObj

            cont.invokeOnCancellation { finish(false) }
            timeoutRunnable = Runnable { finish(false) }.also { handler.postDelayed(it, 22_000L) }

            decor.addView(container)
            webView.onResume()
            webView.resumeTimers()
            webView.loadUrl(url, webViewHeaders)
            handler.postDelayed(pollRunnableObj, 600L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun awaitDialogResolution(
        activity: Activity,
        host: String,
        rejectedTokens: Set<String>
    ): Boolean = withContext(Dispatchers.Main) {
        if (activity.isFinishing || activity.isDestroyed) return@withContext false

        suspendCancellableCoroutine { cont ->
            val resolved = AtomicBoolean(false)
            val settling = AtomicBoolean(false)
            var freshTokenCount = 0
            val handler = Handler(Looper.getMainLooper())
            var timeoutRunnable: Runnable? = null
            var watchdogRunnable: Runnable? = null
            var dialog: Dialog? = null
            var web: WebView? = null
            val ua = CFState.getBrowserUserAgent(activity, host)

            val cookieManager = CookieManager.getInstance().apply { setAcceptCookie(true) }

            fun finish(success: Boolean) {
                if (!resolved.compareAndSet(false, true)) return
                timeoutRunnable?.let { handler.removeCallbacks(it) }
                watchdogRunnable?.let { handler.removeCallbacks(it) }
                if (success) {
                    CFState.persistCookie(url, host, ua)
                }
                handler.post {
                    runCatching { (web?.parent as? ViewGroup)?.removeView(web) }
                    runCatching {
                        web?.stopLoading()
                        web?.webViewClient = WebViewClient()
                        web?.loadUrl("about:blank")
                        web?.destroy()
                    }
                    web = null
                    runCatching { dialog?.dismiss() }
                    dialog = null
                }
                if (cont.isActive) cont.resume(success)
            }

            try {
                val dlg = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
                dialog = dlg

                val layout = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.parseColor("#0A0C12"))
                }

                val header = TextView(activity).apply {
                    text = "Verifying you are human..."
                    setTextColor(Color.WHITE)
                    textSize = 18f
                    setPadding(50, 50, 50, 20)
                }
                val status = TextView(activity).apply {
                    text = "Complete the verification below - this window will close automatically."
                    setTextColor(Color.parseColor("#A0A0A0"))
                    textSize = 13f
                    setPadding(50, 0, 50, 30)
                }

                val webView = WebView(activity).apply {
                    isFocusable = true
                    isFocusableInTouchMode = true
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        @Suppress("DEPRECATION")
                        databaseEnabled = true
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        loadsImagesAutomatically = true
                        blockNetworkImage = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        userAgentString = ua
                        mediaPlaybackRequiresUserGesture = false
                    }
                    webChromeClient = WebChromeClient()
                }
                web = webView
                cookieManager.setAcceptThirdPartyCookies(webView, true)

                val buttonRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(50, 10, 50, 40)
                }
                val continueBtn = Button(activity).apply {
                    text = "Continue"
                    setBackgroundColor(Color.parseColor("#0C70DE"))
                    setTextColor(Color.WHITE)
                    setOnClickListener {
                        web?.evaluateJavascript(
                            "(function(){ return document.documentElement ? document.documentElement.outerHTML : ''; })();"
                        ) { raw ->
                            val html = decodeJsHtml(raw).orEmpty()
                            val token = CFState.extractClearanceToken(CFState.extractAllCookies(host, url))
                            val isFreshToken = token.isNotEmpty() && token !in rejectedTokens
                            if (isRealSiteHtml(html) || (isFreshToken && !isChallengeOrBlankTitle(web?.title))) {
                                if (isRealSiteHtml(html)) {
                                    CFState.storeSolvedHtml(url, html)
                                    web?.url?.let { loaded -> CFState.storeSolvedHtml(loaded, html) }
                                }
                                finish(true)
                            } else {
                                status.text = "Please complete the verification first, then tap Continue."
                                status.setTextColor(Color.parseColor("#E04040"))
                            }
                        }
                    }
                }
                val cancelBtn = Button(activity).apply {
                    text = "Cancel"
                    setBackgroundColor(Color.parseColor("#333333"))
                    setTextColor(Color.WHITE)
                    setOnClickListener { finish(false) }
                }
                buttonRow.addView(continueBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                buttonRow.addView(Space(activity), LinearLayout.LayoutParams(20, 1))
                buttonRow.addView(cancelBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                fun checkInteractiveCompletion() {
                    if (resolved.get() || settling.get()) return
                    val rawCookie = runCatching { cookieManager.getCookie(url) }.getOrNull()
                        ?: AnimekhorStore.cookie(host)
                    val token = CFState.extractClearanceToken(rawCookie)
                    val title = webView.title.orEmpty()
                    val isFreshToken = token.isNotEmpty() && token !in rejectedTokens

                    webView.evaluateJavascript(
                        "(function(){ return document.documentElement ? document.documentElement.outerHTML : ''; })();"
                    ) { raw ->
                        if (resolved.get() || settling.get()) return@evaluateJavascript
                        val html = decodeJsHtml(raw).orEmpty()

                        if (isRealSiteHtml(html)) {
                            CFState.storeSolvedHtml(url, html)
                            webView.url?.let { loaded -> CFState.storeSolvedHtml(loaded, html) }
                            if (settling.compareAndSet(false, true)) {
                                handler.postDelayed({ finish(true) }, 500L)
                            }
                            return@evaluateJavascript
                        }

                        if (isFreshToken) {
                            if (!isChallengeOrBlankTitle(title)) {
                                if (settling.compareAndSet(false, true)) {
                                    handler.postDelayed({ finish(true) }, 700L)
                                }
                            } else if (++freshTokenCount >= 4 && settling.compareAndSet(false, true)) {
                                finish(true)
                            }
                        } else {
                            freshTokenCount = 0
                        }
                    }
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                        val currentUrl = loadedUrl ?: url
                        if (currentUrl == "about:blank" || resolved.get()) return
                        checkInteractiveCompletion()
                    }
                }

                layout.addView(header)
                layout.addView(status)
                layout.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                layout.addView(buttonRow)

                dlg.setContentView(layout)
                dlg.setOnDismissListener { if (!resolved.get()) finish(false) }
                cont.invokeOnCancellation { finish(false) }

                dlg.show()
                webView.onResume()
                webView.resumeTimers()
                webView.requestFocus()
                webView.loadUrl(url, webViewHeaders)

                val watchdog = object : Runnable {
                    var count = 0
                    override fun run() {
                        if (resolved.get() || settling.get()) return
                        checkInteractiveCompletion()
                        if (resolved.get() || settling.get()) return
                        if (++count < 60) {
                            handler.postDelayed(this, 1_500L)
                        } else {
                            finish(false)
                        }
                    }
                }
                watchdogRunnable = watchdog
                handler.postDelayed(watchdog, 1_500L)
                timeoutRunnable = Runnable { finish(false) }.also { handler.postDelayed(it, 90_000L) }
            } catch (e: Exception) {
                AnimekhorLogger.e("CF/interactive", "Interactive dialog error: ${e.message}", e)
                finish(false)
            }
        }
    }
}

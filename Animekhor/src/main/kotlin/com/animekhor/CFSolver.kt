package com.animekhor

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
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
import android.widget.TextView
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
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

const val SAFE_FALLBACK_UA =
    "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

object AnimekhorStore {
    @Volatile var appContext: Context? = null
    private const val PREF_NAME = "animekhor_cf_store"
    private const val KEY_PREFIX_COOKIE = "cookie_"
    private const val KEY_PREFIX_UA = "ua_"
    private const val ROOT_DOMAIN = "animekhor.org"
    private val memoryCookies = ConcurrentHashMap<String, String>()
    private val memoryUas = ConcurrentHashMap<String, String>()

    fun normalizeUa(rawUa: String): String =
        rawUa.replace("; wv", "")
            .replace(Regex("""Version/\d+\.\d+\s*"""), "")
            .trim()
            .ifBlank { SAFE_FALLBACK_UA }

    fun init(ctx: Context) {
        val app = ctx.applicationContext ?: ctx
        appContext = app
        runCatching {
            val prefs = app.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            prefs.all.forEach { (k, v) ->
                val s = v as? String ?: return@forEach
                when {
                    k.startsWith(KEY_PREFIX_COOKIE) && s.isNotBlank() -> memoryCookies[k.removePrefix(KEY_PREFIX_COOKIE)] = s
                    k.startsWith(KEY_PREFIX_UA) && s.isNotBlank() -> memoryUas[k.removePrefix(KEY_PREFIX_UA)] = s
                }
            }
        }
    }

    fun cookie(host: String): String {
        val h = host.lowercase(Locale.ROOT)
        return memoryCookies[h] ?: memoryCookies[ROOT_DOMAIN].orEmpty()
    }

    fun saveCookie(host: String, cookie: String) {
        val h = host.lowercase(Locale.ROOT)
        if (cookie.isBlank()) memoryCookies.remove(h) else memoryCookies[h] = cookie
        runCatching {
            val ed = appContext?.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)?.edit() ?: return
            if (cookie.isBlank()) ed.remove("$KEY_PREFIX_COOKIE$h") else ed.putString("$KEY_PREFIX_COOKIE$h", cookie)
            ed.apply()
        }
    }

    fun userAgent(host: String): String {
        val h = host.lowercase(Locale.ROOT)
        return memoryUas[h] ?: memoryUas[ROOT_DOMAIN].orEmpty()
    }

    fun setUserAgent(host: String, ua: String) {
        val h = host.lowercase(Locale.ROOT)
        val cleaned = normalizeUa(ua)
        memoryUas[h] = cleaned
        runCatching {
            appContext?.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)?.edit()
                ?.putString("$KEY_PREFIX_UA$h", cleaned)?.apply()
        }
    }

    fun clearAll() {
        memoryCookies.clear()
        memoryUas.clear()
        runCatching { appContext?.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)?.edit()?.clear()?.apply() }
    }
}

class WebViewCookieJar : CookieJar {
    private fun manager(): CookieManager? = runCatching { CookieManager.getInstance() }.getOrNull()

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        val cm = manager() ?: return
        val host = url.host.lowercase(Locale.ROOT)
        val urlStr = url.toString()
        runCatching {
            for (c in cookies) cm.setCookie(urlStr, c.toString())
            cm.getCookie(urlStr)?.takeIf { it.isNotBlank() }?.let { AnimekhorStore.saveCookie(host, it) }
        }
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val host = url.host.lowercase(Locale.ROOT)
        val raw = runCatching { manager()?.getCookie(url.toString()) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: AnimekhorStore.cookie(host)
        if (raw.isBlank()) return emptyList()
        return raw.split(";").mapNotNull { Cookie.parse(url, it.trim()) }
    }
}

class SolveSession(
    val deferred: CompletableDeferred<Boolean> = CompletableDeferred(),
    val allowInteractive: AtomicBoolean = AtomicBoolean(false),
    @Volatile var abortSilent: (() -> Unit)? = null
)

fun isRealSiteHtml(html: String): Boolean {
    if (html.isBlank()) return false
    val l = html.lowercase(Locale.ROOT)
    val hasMarkers = l.contains("listupd") || l.contains("article class=\"bs\"") ||
        l.contains("eplister") || l.contains("episodelist") ||
        l.contains("entry-title") || l.contains("server-item")
    val hasChallenge = l.contains("cf-browser-verification") || l.contains("cf-challenge-running") ||
        l.contains("just a moment...") || l.contains("attention required!")
    return hasMarkers && !hasChallenge
}

fun isCfChallengeHtml(html: String): Boolean {
    val trimmed = html.trimStart()
    if (trimmed.isEmpty()) return false
    val l = (if (trimmed.length > 8000) trimmed.substring(0, 8000) else trimmed).lowercase(Locale.ROOT)
    return l.contains("cf-browser-verification") || l.contains("cf-challenge-running") ||
        l.contains("just a moment...") || l.contains("checking your browser") ||
        l.contains("verify you are human") || l.contains("attention required!") ||
        l.contains("cf-turnstile") || l.contains("__cf_chl_")
}

fun isHumanOnlyChallenge(html: String): Boolean {
    val l = html.lowercase(Locale.ROOT)
    return l.contains("verify you are human") || l.contains("challenges.cloudflare.com/turnstile") ||
        l.contains("hcaptcha") || l.contains("g-recaptcha")
}

private fun isChallengeOrBlankTitle(title: String?): Boolean {
    val t = title?.lowercase(Locale.ROOT)?.trim().orEmpty()
    return t.isEmpty() || t.contains("just a moment") || t.contains("attention required") ||
        t.contains("checking your browser") || t.contains("cloudflare")
}

internal fun decodeJsHtml(rawJsResult: String?): String? {
    if (rawJsResult.isNullOrBlank() || rawJsResult == "null") return null
    return runCatching { JSONTokener(rawJsResult).nextValue() as? String }.getOrNull()
}

object CFState {
    private val verifiedHosts = ConcurrentHashMap<String, Long>()
    private val failedUntil = ConcurrentHashMap<String, Long>()
    private val solvedHtmlCache = ConcurrentHashMap<String, Pair<Long, String>>()
    private val solving = ConcurrentHashMap<String, SolveSession>()
    private val clearanceRegex = Regex("""(?:^|;\s*)cf_clearance=([^;]+)""")
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var globalUserAgent: String = SAFE_FALLBACK_UA
    private const val DEFAULT_COOLDOWN_MS = 5_000L
    private const val HTML_CACHE_TTL_MS = 20_000L
    private const val VERIFIED_HOST_TTL_MS = 10 * 60_000L
    private const val SILENT_TIMEOUT_MS = 30_000L
    private const val DIALOG_TIMEOUT_MS = 90_000L

    fun hostOf(url: String): String =
        runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT).orEmpty()

    fun extractClearanceToken(cookieHeader: String?): String =
        cookieHeader?.let { clearanceRegex.find(it)?.groupValues?.get(1)?.trim() }.orEmpty()

    fun initializeGlobalUA(context: Context) {
        if (AnimekhorStore.appContext == null) AnimekhorStore.init(context)
        val stored = AnimekhorStore.userAgent("animekhor.org")
        if (stored.isNotBlank()) {
            globalUserAgent = stored
            return
        }
        runCatching {
            val cleaned = AnimekhorStore.normalizeUa(WebSettings.getDefaultUserAgent(context))
            globalUserAgent = cleaned
            AnimekhorStore.setUserAgent("animekhor.org", cleaned)
        }
    }

    fun getBrowserUserAgent(context: Context? = null, host: String = "animekhor.org"): String {
        val perHost = AnimekhorStore.userAgent(host)
        if (perHost.isNotBlank()) return perHost
        if (globalUserAgent != SAFE_FALLBACK_UA) return globalUserAgent
        if (context != null) initializeGlobalUA(context)
        return globalUserAgent
    }

    private fun normalizeUrl(url: String): String = url.trim().trimEnd('/')

    fun isHostVerified(host: String): Boolean {
        val ts = verifiedHosts[host.lowercase(Locale.ROOT)] ?: return false
        return System.currentTimeMillis() - ts < VERIFIED_HOST_TTL_MS
    }

    fun markHostVerified(host: String) { verifiedHosts[host.lowercase(Locale.ROOT)] = System.currentTimeMillis() }
    fun markHostUnverified(host: String) { verifiedHosts.remove(host.lowercase(Locale.ROOT)) }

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
            val expire = "Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"
            for (origin in linkedSetOf(url, "https://$normHost", "https://$normHost/")) {
                for (name in listOf("cf_clearance", "__cf_bm", "_cfuvid")) {
                    for (path in listOf("/", "/anime", "/anime/")) {
                        cm.setCookie(origin, "$name=; $expire; Path=$path; Secure; HttpOnly")
                        cm.setCookie(origin, "$name=; $expire; Domain=$normHost; Path=$path; Secure; HttpOnly")
                        cm.setCookie(origin, "$name=; $expire; Domain=.$normHost; Path=$path; Secure; HttpOnly")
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
            }
        }
    }

    fun mergeCookies(existingCookieHeader: String?, managedCookieHeader: String?): String {
        val map = LinkedHashMap<String, String>()
        listOfNotNull(existingCookieHeader, managedCookieHeader).forEach { header ->
            header.split(";").forEach { pair ->
                val idx = pair.indexOf('=')
                if (idx > 0) {
                    val k = pair.substring(0, idx).trim()
                    val v = pair.substring(idx + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty()) map[k] = v
                }
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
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
        if (html.length <= 200 || isCfChallengeHtml(html)) return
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

    fun beginSolve(host: String, interactiveAllowed: Boolean): Pair<SolveSession, Boolean> {
        val norm = host.lowercase(Locale.ROOT)
        val fresh = SolveSession(allowInteractive = AtomicBoolean(interactiveAllowed))
        val existing = solving.putIfAbsent(norm, fresh)
        if (existing != null) {
            if (interactiveAllowed && existing.allowInteractive.compareAndSet(false, true)) {
                existing.abortSilent?.invoke()
            }
            return existing to false
        }
        return fresh to true
    }

    fun completeAndEndSolve(host: String, session: SolveSession, result: Boolean) {
        if (!session.deferred.isCompleted) session.deferred.complete(result)
        solving.remove(host.lowercase(Locale.ROOT), session)
    }

    fun isInCooldown(host: String): Boolean {
        val until = failedUntil[host.lowercase(Locale.ROOT)] ?: return false
        if (System.currentTimeMillis() >= until) {
            failedUntil.remove(host.lowercase(Locale.ROOT))
            return false
        }
        return true
    }

    fun markFailure(host: String, cooldownMs: Long = DEFAULT_COOLDOWN_MS) {
        failedUntil[host.lowercase(Locale.ROOT)] = System.currentTimeMillis() + cooldownMs
    }

    fun clearFailure(host: String) { failedUntil.remove(host.lowercase(Locale.ROOT)) }

    internal fun silentTimeoutMs() = SILENT_TIMEOUT_MS
    internal fun dialogTimeoutMs() = DIALOG_TIMEOUT_MS
}

class CFInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val host = original.url.host.lowercase(Locale.ROOT)
        val builder = original.newBuilder()
            .header("User-Agent", CFState.getBrowserUserAgent(host = host))
            .removeHeader("X-Requested-With")
            .header("Upgrade-Insecure-Requests", "1")
        val merged = CFState.mergeCookies(original.header("Cookie"), CFState.extractAllCookies(host, original.url.toString()))
        if (merged.isNotEmpty()) builder.header("Cookie", merged)
        if (original.header("Accept").isNullOrBlank()) {
            builder.header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8")
        }
        if (original.header("Accept-Language").isNullOrBlank()) {
            builder.header("Accept-Language", "en-US,en;q=0.9")
        }
        return chain.proceed(builder.build())
    }
}

class CFSolver(
    private val url: String,
    private val invalidatedCookie: String? = null,
    private val interactiveAllowed: Boolean = true,
    private val forceInteractive: Boolean = false
) {
    private fun resolveActivity(): Activity? =
        runCatching { CommonActivity.activity }.getOrNull()
            ?.takeIf { !it.isFinishing && !it.isDestroyed }

    private fun handleSslError(targetHost: String, handler: SslErrorHandler?, error: SslError?) {
        val errHost = CFState.hostOf(error?.url.orEmpty())
        if (errHost.isEmpty() || errHost == targetHost || errHost.endsWith(".$targetHost")) {
            handler?.proceed()
        } else handler?.cancel()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createConfiguredWebView(activity: Activity, ua: String): WebView {
        val cm = CookieManager.getInstance().apply { setAcceptCookie(true) }
        return WebView(activity).apply {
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
            cm.setAcceptThirdPartyCookies(this, true)
        }
    }

    suspend fun solve(): Boolean {
        val host = CFState.hostOf(url)
        if (host.isBlank()) return false
        if (CFState.isInCooldown(host)) return false
        val (session, isOwner) = CFState.beginSolve(host, interactiveAllowed)
        if (!isOwner) return session.deferred.await()

        val rejectedTokens = buildSet {
            invalidatedCookie?.let { CFState.extractClearanceToken(it) }?.takeIf { it.isNotEmpty() }?.let(::add)
            CFState.extractClearanceToken(AnimekhorStore.cookie(host)).takeIf { it.isNotEmpty() }?.let(::add)
        }

        var result = false
        try {
            val activity = resolveActivity() ?: return false
            CFState.markHostUnverified(host)
            CFState.scrubStaleClearance(url, host)
            if (!forceInteractive) {
                result = attemptSilentResolution(activity, host, rejectedTokens, session)
            }
            if (!result && session.allowInteractive.get()) {
                result = awaitDialogResolution(activity, host, rejectedTokens)
            }
            if (result) {
                CFState.clearFailure(host)
                CFState.markHostVerified(host)
            } else {
                CFState.markFailure(host)
            }
        } finally {
            CFState.completeAndEndSolve(host, session, result)
        }
        return result
    }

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
            val handler = Handler(Looper.getMainLooper())
            val ua = CFState.getBrowserUserAgent(activity, host)
            val cm = CookieManager.getInstance()
            val webView = createConfiguredWebView(activity, ua).apply {
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1200)
            }
            val container = object : FrameLayout(activity) {
                override fun dispatchTouchEvent(ev: MotionEvent?) = false
            }.apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1200)
                alpha = 0.01f
                isClickable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(webView)
            }

            var pollRunnable: Runnable? = null
            var timeoutRunnable: Runnable? = null

            fun destroy() {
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
                timeoutRunnable?.let(handler::removeCallbacks)
                pollRunnable?.let(handler::removeCallbacks)
                if (success) CFState.persistCookie(url, host, ua)
                if (Looper.myLooper() == Looper.getMainLooper()) destroy() else handler.post { destroy() }
                if (cont.isActive) cont.resume(success)
            }
            session.abortSilent = { handler.post { finish(false) } }

            fun evaluate() {
                if (done.get() || settling.get()) return
                val rawCookie = runCatching { cm.getCookie(url) }.getOrNull() ?: AnimekhorStore.cookie(host)
                val token = CFState.extractClearanceToken(rawCookie)
                val isFresh = token.isNotEmpty() && token !in rejectedTokens
                val title = webView.title.orEmpty()
                webView.evaluateJavascript("(function(){return document.documentElement?document.documentElement.outerHTML:'';})();") { raw ->
                    if (done.get() || settling.get()) return@evaluateJavascript
                    val html = decodeJsHtml(raw).orEmpty()
                    if (isRealSiteHtml(html)) {
                        CFState.storeSolvedHtml(url, html)
                        webView.url?.let { CFState.storeSolvedHtml(it, html) }
                        if (settling.compareAndSet(false, true)) handler.postDelayed({ finish(true) }, 400L)
                        return@evaluateJavascript
                    }
                    if (isHumanOnlyChallenge(html)) { finish(false); return@evaluateJavascript }
                    if (isFresh) {
                        if (!isChallengeOrBlankTitle(title) && settling.compareAndSet(false, true)) {
                            handler.postDelayed({ finish(true) }, 700L)
                        } else if (++freshTokenCount >= 4 && settling.compareAndSet(false, true)) {
                            finish(true)
                        }
                    } else freshTokenCount = 0
                }
            }

            webView.webViewClient = object : WebViewClient() {
                override fun onReceivedSslError(view: WebView?, h: SslErrorHandler?, e: SslError?) = handleSslError(host, h, e)
                override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                    if (!done.get() && loadedUrl != "about:blank") evaluate()
                }
                override fun onReceivedHttpError(view: WebView?, req: WebResourceRequest?, res: WebResourceResponse?) {
                    val code = res?.statusCode ?: 0
                    if (req?.isForMainFrame == true && code in 500..599 && code !in setOf(502, 503, 504)) finish(false)
                }
            }

            val startMs = SystemClock.uptimeMillis()
            val poll = object : Runnable {
                override fun run() {
                    if (done.get()) return
                    evaluate()
                    if (SystemClock.uptimeMillis() - startMs >= CFState.silentTimeoutMs()) {
                        finish(false); return
                    }
                    handler.postDelayed(this, 1_000L)
                }
            }
            pollRunnable = poll
            timeoutRunnable = Runnable { finish(false) }.also { handler.postDelayed(it, CFState.silentTimeoutMs() + 2_000L) }
            cont.invokeOnCancellation { finish(false) }

            decor.addView(container)
            webView.onResume()
            webView.resumeTimers()
            webView.loadUrl(url, mapOf("Accept-Language" to "en-US,en;q=0.9"))
            handler.postDelayed(poll, 600L)
        }
    }

    private suspend fun awaitDialogResolution(
        activity: Activity,
        host: String,
        rejectedTokens: Set<String>
    ): Boolean = withContext(Dispatchers.Main) {
        if (activity.isFinishing || activity.isDestroyed) return@withContext false

        suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            val handler = Handler(Looper.getMainLooper())
            val ua = CFState.getBrowserUserAgent(activity, host)
            val cm = CookieManager.getInstance()
            val webView = createConfiguredWebView(activity, ua)
            var dialog: AlertDialog? = null
            var pollRunnable: Runnable? = null
            var timeoutRunnable: Runnable? = null

            fun finish(success: Boolean) {
                if (!done.compareAndSet(false, true)) return
                timeoutRunnable?.let(handler::removeCallbacks)
                pollRunnable?.let(handler::removeCallbacks)
                if (success) CFState.persistCookie(url, host, ua)
                runCatching {
                    dialog?.dismiss()
                    webView.stopLoading()
                    webView.webViewClient = WebViewClient()
                    (webView.parent as? ViewGroup)?.removeView(webView)
                    webView.destroy()
                }
                if (cont.isActive) cont.resume(success)
            }

            fun checkCompletion() {
                if (done.get()) return
                val rawCookie = runCatching { cm.getCookie(url) }.getOrNull() ?: AnimekhorStore.cookie(host)
                val token = CFState.extractClearanceToken(rawCookie)
                val title = webView.title.orEmpty()
                webView.evaluateJavascript("(function(){return document.documentElement?document.documentElement.outerHTML:'';})();") { raw ->
                    if (done.get()) return@evaluateJavascript
                    val html = decodeJsHtml(raw).orEmpty()
                    if (isRealSiteHtml(html)) {
                        CFState.storeSolvedHtml(url, html)
                        webView.url?.let { CFState.storeSolvedHtml(it, html) }
                        finish(true)
                    } else if (token.isNotEmpty() && token !in rejectedTokens && !isChallengeOrBlankTitle(title)) {
                        finish(true)
                    }
                }
            }

            webView.webViewClient = object : WebViewClient() {
                override fun onReceivedSslError(view: WebView?, h: SslErrorHandler?, e: SslError?) = handleSslError(host, h, e)
                override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                    if (!done.get() && loadedUrl != "about:blank") checkCompletion()
                }
            }

            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#111827"))
                addView(TextView(activity).apply {
                    text = "Verify $host"
                    setTextColor(Color.WHITE)
                    textSize = 15f
                    setPadding(24, 16, 24, 12)
                    gravity = Gravity.CENTER_VERTICAL
                })
                addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1100))
                addView(LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                    setPadding(12, 8, 12, 8)
                    addView(Button(activity).apply { text = "Cancel"; setOnClickListener { finish(false) } })
                    addView(Button(activity).apply { text = "Done"; setOnClickListener { checkCompletion(); handler.postDelayed({ if (!done.get()) finish(false) }, 600L) } })
                })
            }

            dialog = AlertDialog.Builder(activity)
                .setView(root)
                .setCancelable(true)
                .setOnCancelListener { finish(false) }
                .create()
            dialog.show()

            val poll = object : Runnable {
                override fun run() {
                    if (done.get()) return
                    checkCompletion()
                    handler.postDelayed(this, 1_000L)
                }
            }
            pollRunnable = poll
            timeoutRunnable = Runnable { finish(false) }.also { handler.postDelayed(it, CFState.dialogTimeoutMs()) }
            cont.invokeOnCancellation { finish(false) }

            webView.loadUrl(url, mapOf("Accept-Language" to "en-US,en;q=0.9"))
            handler.postDelayed(poll, 800L)
        }
    }
}

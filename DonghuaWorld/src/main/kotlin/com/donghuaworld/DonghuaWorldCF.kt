package com.donghuaworld

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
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

/**
 * Hybrid Cloudflare & cookie helper for donghuaworld.com.
 *
 * Combines:
 * - Animekhor: persistent per-host store (UA + cookies), WebViewCookieJar,
 *   CFInterceptor cookie/UA merging, SolveSession deduplication, verifiedHosts,
 *   failure cooldowns, background WebView resource filtering, HTML/title
 *   validators, and fullscreen interactive dialog with Continue/Cancel controls.
 * - ReelFren: lean single-file structure, trusted-domain SSL handling, dark
 *   dialog styling (#0A0C12), and targeted stale-clearance scrubbing.
 */
object DonghuaWorldStore {
    private const val PREFS_NAME = "donghuaworld_cf_store"
    private const val SAFE_FALLBACK_UA =
        "Mozilla/5.0 (Linux; Android 13; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    @Volatile
    var appContext: Context? = null

    @Volatile
    private var defaultSystemUa: String = SAFE_FALLBACK_UA

    private var prefs: SharedPreferences? = null
    private val memoryUa = ConcurrentHashMap<String, String>()
    private val memoryCookies = ConcurrentHashMap<String, String>()
    private val androidTokenRegex = Regex("""\(Linux;\s*Android[^)]+\)""")
    private val wvVersionRegex = Regex("""Version/\d+\.\d+\s*""")

    fun normalizeUa(rawUa: String): String {
        val cleaned = rawUa
            .replace(wvVersionRegex, "")
            .replace("; wv", "")
            .replace(androidTokenRegex, "(Linux; Android 10; K)")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
        return cleaned.ifBlank { SAFE_FALLBACK_UA }
    }

    fun init(ctx: Context) {
        val app = ctx.applicationContext
        appContext = app
        if (prefs == null) {
            prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
        val rawUa = runCatching { WebSettings.getDefaultUserAgent(app) }.getOrNull()
        if (!rawUa.isNullOrBlank()) {
            defaultSystemUa = normalizeUa(rawUa)
        }
    }

    fun cookie(host: String): String {
        val norm = host.lowercase(Locale.ROOT)
        memoryCookies[norm]?.takeIf { it.isNotBlank() }?.let { return it }
        val saved = prefs?.getString("cookie_$norm", "").orEmpty()
        if (saved.isNotBlank()) memoryCookies[norm] = saved
        return saved
    }

    fun saveCookie(host: String, cookie: String) {
        val norm = host.lowercase(Locale.ROOT)
        if (cookie.isBlank()) {
            memoryCookies.remove(norm)
            prefs?.edit()?.remove("cookie_$norm")?.apply()
        } else {
            memoryCookies[norm] = cookie
            prefs?.edit()?.putString("cookie_$norm", cookie)?.apply()
        }
    }

    fun userAgent(host: String): String {
        val norm = host.lowercase(Locale.ROOT)
        memoryUa[norm]?.takeIf { it.isNotBlank() }?.let { return it }
        val saved = prefs?.getString("ua_$norm", null)?.takeIf { it.isNotBlank() }
        if (saved != null) {
            val cleaned = normalizeUa(saved)
            memoryUa[norm] = cleaned
            return cleaned
        }
        return defaultSystemUa
    }

    fun setUserAgent(host: String, ua: String) {
        val norm = host.lowercase(Locale.ROOT)
        val cleaned = normalizeUa(ua)
        memoryUa[norm] = cleaned
        prefs?.edit()?.putString("ua_$norm", cleaned)?.apply()
    }

    fun clearAll() {
        memoryCookies.clear()
        memoryUa.clear()
        prefs?.edit()?.clear()?.apply()
    }
}

class SolveSession(
    val deferred: CompletableDeferred<Boolean> = CompletableDeferred(),
    val allowInteractive: AtomicBoolean = AtomicBoolean(false),
)

object DonghuaWorldCF {
    const val ROOT_DOMAIN = "donghuaworld.com"
    private const val HTML_CACHE_TTL_MS = 45_000L
    private const val MAX_HTML_CACHE_ENTRIES = 12
    private const val VERIFIED_TTL_MS = 10 * 60_000L
    private const val DEFAULT_COOLDOWN_MS = 5_000L
    private const val SILENT_TIMEOUT_MS = 30_000L
    private const val DIALOG_TIMEOUT_MS = 90_000L
    private const val POLL_INTERVAL_MS = 600L

    private val clearanceRegex = Regex("""(?:^|;\s*)cf_clearance=([^;]+)""")

    private const val SHADOW_HOOK_JS = """
        (function() {
            if (!Element.prototype.__cfOrigAttachShadow) {
                Element.prototype.__cfOrigAttachShadow = Element.prototype.attachShadow;
                Element.prototype.attachShadow = function(init) {
                    var sr = this.__cfOrigAttachShadow.call(this, init);
                    window.__cfLastShadowHost = this;
                    window.__cfLastShadowRoot = sr;
                    return sr;
                };
            }
        })();
    """
    private val solverScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val solving = ConcurrentHashMap<String, SolveSession>()
    private val htmlCache = ConcurrentHashMap<String, Pair<Long, String>>()
    private val verifiedHosts = ConcurrentHashMap<String, Long>()
    private val failedUntil = ConcurrentHashMap<String, Long>()

    fun init(context: Context) {
        DonghuaWorldStore.init(context)
        DonghuaWorldLog.d("CF", "init() done UA=${userAgent()}")
    }

    fun isTargetHost(host: String): Boolean {
        val norm = host.lowercase(Locale.ROOT)
        return norm == ROOT_DOMAIN || norm.endsWith(".$ROOT_DOMAIN")
    }

    fun hostOf(url: String): String =
        runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT).orEmpty()

    fun userAgent(host: String = ROOT_DOMAIN): String = DonghuaWorldStore.userAgent(host)

    private fun extractClearanceToken(cookieHeader: String?): String =
        cookieHeader?.let { clearanceRegex.find(it)?.groupValues?.getOrNull(1) }.orEmpty()

    private fun normalizeUrl(url: String): String = url.trim().trimEnd('/')

    fun isRealSiteHtml(html: String): Boolean {
        if (html.isBlank()) return false
        val l = html.lowercase(Locale.ROOT)
        val hasMarkers = l.contains("listupd") ||
            l.contains("article class=\"bs\"") ||
            l.contains("eplister") ||
            l.contains("episodelist") ||
            l.contains("entry-title") ||
            l.contains("server-item") ||
            l.contains("hot series") ||
            l.contains("latest updates") ||
            l.contains("donghua world") ||
            l.contains("all series") ||
            l.contains("3d series")
        val hasChallenge = l.contains("cf-browser-verification") ||
            l.contains("cf-challenge-running") ||
            l.contains("just a moment...") ||
            l.contains("attention required!")
        return hasMarkers && !hasChallenge
    }

    fun isChallengeHtml(html: String): Boolean {
        val trimmed = html.trimStart()
        if (trimmed.isEmpty()) return false
        val sample = if (trimmed.length > 8000) trimmed.substring(0, 8000) else trimmed
        val l = sample.lowercase(Locale.ROOT)
        return l.contains("cf-browser-verification") ||
            l.contains("cf-challenge-running") ||
            l.contains("just a moment...") ||
            l.contains("checking your browser") ||
            l.contains("verify you are human") ||
            l.contains("attention required!") ||
            l.contains("cf-turnstile") ||
            l.contains("__cf_chl_")
    }

    fun isHumanOnlyChallenge(html: String): Boolean {
        val l = html.lowercase(Locale.ROOT)
        return l.contains("verify you are human") ||
            l.contains("challenges.cloudflare.com/turnstile") ||
            l.contains("hcaptcha") ||
            l.contains("g-recaptcha")
    }

    private fun isChallengeOrBlankTitle(title: String?): Boolean {
        val t = title?.lowercase(Locale.ROOT)?.trim().orEmpty()
        return t.isEmpty() ||
            t.contains("just a moment") ||
            t.contains("attention required") ||
            t.contains("checking your browser") ||
            t.contains("cloudflare")
    }

    private fun decodeJsHtml(rawJsResult: String?): String? {
        if (rawJsResult.isNullOrBlank() || rawJsResult == "null") return null
        return runCatching { JSONTokener(rawJsResult).nextValue() as? String }.getOrNull()
    }

    private fun shouldAllowBackgroundWebResource(req: WebResourceRequest?): Boolean {
        val r = req ?: return true
        if (r.isForMainFrame) return true
        val host = r.url?.host?.lowercase(Locale.ROOT) ?: return true
        val isChallengeProvider = host.contains("cloudflare") ||
            host.contains("cf-assets") ||
            host.contains("cdn-cgi") ||
            host.contains("turnstile") ||
            host.contains("hcaptcha") ||
            host.contains("recaptcha")
        if (isChallengeProvider) return true
        val path = r.url?.path?.lowercase(Locale.ROOT).orEmpty()
        val blockedExt = listOf(
            ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico",
            ".woff", ".woff2", ".ttf", ".otf", ".mp4", ".m3u8", ".ts", ".mp3"
        )
        return blockedExt.none { path.endsWith(it) }
    }

    private fun handleSslError(targetHost: String, sslHandler: SslErrorHandler?, error: SslError?) {
        val errHost = hostOf(error?.url.orEmpty())
        val isTrusted = errHost.isEmpty() ||
            errHost == targetHost ||
            errHost.endsWith(".$targetHost") ||
            errHost.contains("cloudflare", ignoreCase = true)
        if (isTrusted) {
            sslHandler?.proceed()
        } else {
            sslHandler?.cancel()
        }
    }

    fun isHostVerified(host: String): Boolean {
        val key = host.lowercase(Locale.ROOT)
        val verifiedAt = verifiedHosts[key] ?: return false
        return System.currentTimeMillis() - verifiedAt < VERIFIED_TTL_MS
    }

    fun markHostVerified(host: String) {
        val key = host.lowercase(Locale.ROOT)
        verifiedHosts[key] = System.currentTimeMillis()
        failedUntil.remove(key)
    }

    fun markHostUnverified(host: String) {
        verifiedHosts.remove(host.lowercase(Locale.ROOT))
    }

    fun isInCooldown(host: String): Boolean {
        val key = host.lowercase(Locale.ROOT)
        val until = failedUntil[key] ?: return false
        if (System.currentTimeMillis() >= until) {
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

    fun storeHtml(url: String, html: String) {
        if (html.isBlank()) return
        val key = normalizeUrl(url)
        val now = System.currentTimeMillis()
        htmlCache[key] = now to html
        if (htmlCache.size > MAX_HTML_CACHE_ENTRIES) {
            val oldest = htmlCache.entries.minByOrNull { it.value.first }?.key
            if (oldest != null) htmlCache.remove(oldest)
        }
    }

    fun getCachedHtml(url: String): String? {
        val key = normalizeUrl(url)
        val entry = htmlCache[key] ?: return null
        if (System.currentTimeMillis() - entry.first > HTML_CACHE_TTL_MS) {
            htmlCache.remove(key)
            return null
        }
        return entry.second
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
                    if (key.isNotEmpty()) cookieMap[key] = value
                }
            }
        }
        return cookieMap.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun extractAllCookies(host: String, url: String): String {
        val normHost = host.lowercase(Locale.ROOT)
        val cm = runCatching { CookieManager.getInstance() }.getOrNull()
        val sources = listOfNotNull(
            runCatching { cm?.getCookie(url) }.getOrNull(),
            runCatching { cm?.getCookie("https://$normHost") }.getOrNull(),
            runCatching { cm?.getCookie("https://$normHost/") }.getOrNull(),
            DonghuaWorldStore.cookie(normHost)
        )
        var merged = ""
        for (src in sources) {
            if (src.isNotBlank()) merged = mergeCookies(merged, src)
        }
        return merged
    }

    private fun persistCookie(url: String, host: String, ua: String) {
        val normHost = host.lowercase(Locale.ROOT)
        runCatching {
            val cookie = extractAllCookies(normHost, url)
            if (cookie.isNotBlank()) {
                DonghuaWorldStore.saveCookie(normHost, cookie)
                DonghuaWorldStore.setUserAgent(normHost, ua)
            }
            CookieManager.getInstance().flush()
        }
    }

    private fun scrubStaleClearance(url: String, host: String) {
        val normHost = host.lowercase(Locale.ROOT)
        DonghuaWorldStore.saveCookie(normHost, "")
        runCatching {
            val cm = CookieManager.getInstance()
            val origins = linkedSetOf(url, "https://$normHost", "https://$normHost/")
            val cookieNames = linkedSetOf("cf_clearance", "__cf_bm", "_cfuvid")
            val expireAttrs = "Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"
            for (origin in origins) {
                for (name in cookieNames) {
                    cm.setCookie(origin, "$name=; Path=/; $expireAttrs")
                    cm.setCookie(origin, "$name=; Domain=.$normHost; Path=/; $expireAttrs")
                }
            }
            cm.flush()
        }
    }

    fun clearSiteCookies(host: String = ROOT_DOMAIN) {
        val norm = host.lowercase(Locale.ROOT)
        htmlCache.clear()
        verifiedHosts.remove(norm)
        failedUntil.remove(norm)
        DonghuaWorldStore.saveCookie(norm, "")
        runCatching {
            val cm = CookieManager.getInstance()
            val origins = listOf("https://$norm/", "https://www.$norm/")
            val expire = "Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"
            for (origin in origins) {
                val existing = cm.getCookie(origin).orEmpty()
                val names = existing.split(";")
                    .mapNotNull { it.trim().substringBefore('=').takeIf { n -> n.isNotBlank() } }
                    .distinct()
                for (name in names) {
                    cm.setCookie(origin, "$name=; Path=/; $expire")
                    cm.setCookie(origin, "$name=; Domain=.$norm; Path=/; $expire")
                }
            }
            cm.flush()
        }
    }

    suspend fun awaitOngoing(host: String) {
        val session = solving[host.lowercase(Locale.ROOT)] ?: return
        runCatching { session.deferred.await() }
    }

    private fun beginSolve(
        host: String,
        interactiveAllowed: Boolean,
        forceInteractive: Boolean
    ): Pair<SolveSession, Boolean> {
        val key = host.lowercase(Locale.ROOT)
        while (true) {
            val fresh = SolveSession(allowInteractive = AtomicBoolean(interactiveAllowed))
            val existing = solving.putIfAbsent(key, fresh)
            if (existing == null) {
                return fresh to true
            }
            if (interactiveAllowed || forceInteractive) {
                existing.allowInteractive.set(true)
            }
            return existing to false
        }
    }

    private fun completeAndEndSolve(host: String, session: SolveSession, result: Boolean) {
        val key = host.lowercase(Locale.ROOT)
        solving.remove(key, session)
        if (!session.deferred.isCompleted) {
            session.deferred.complete(result)
        }
    }

    private fun resolveActivity(): Activity? {
        CommonActivity.activity?.takeIf { !it.isFinishing && !it.isDestroyed }?.let { return it }
        var ctx: Context? = DonghuaWorldStore.appContext
        var depth = 0
        while (ctx != null && depth < 6) {
            if (ctx is Activity && !ctx.isFinishing && !ctx.isDestroyed) return ctx
            ctx = (ctx as? ContextWrapper)?.baseContext
            depth++
        }
        return null
    }

    class HostCookieJar : CookieJar {
        private fun manager(): CookieManager? = runCatching { CookieManager.getInstance() }.getOrNull()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            val host = url.host.lowercase(Locale.ROOT)
            if (!isTargetHost(host)) return
            val cm = manager() ?: return
            val urlString = url.toString()
            runCatching {
                for (cookie in cookies) {
                    cm.setCookie(urlString, cookie.toString())
                }
                val latest = extractAllCookies(host, urlString)
                if (latest.isNotBlank()) DonghuaWorldStore.saveCookie(host, latest)
                cm.flush()
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val host = url.host.lowercase(Locale.ROOT)
            if (!isTargetHost(host)) return emptyList()
            val merged = LinkedHashMap<String, Cookie>()
            val cmStr = runCatching { manager()?.getCookie(url.toString()) }.getOrNull().orEmpty()
            val stored = DonghuaWorldStore.cookie(host)
            for (source in listOf(stored, cmStr)) {
                if (source.isBlank()) continue
                for (raw in source.split(";")) {
                    val parsed = Cookie.parse(url, raw.trim())
                    if (parsed != null) merged[parsed.name] = parsed
                }
            }
            return merged.values.toList()
        }
    }

    class UaInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            val host = req.url.host.lowercase(Locale.ROOT)
            if (!isTargetHost(host)) return chain.proceed(req)
            val builder = req.newBuilder()
                .header("User-Agent", userAgent(host))
                .header("Accept-Language", "en-US,en;q=0.9")
            val existing = req.header("Cookie")
            val managed = extractAllCookies(host, req.url.toString())
            val merged = mergeCookies(existing, managed)
            if (merged.isNotBlank()) {
                builder.header("Cookie", merged)
            }
            DonghuaWorldLog.d("CF/http", "req ${req.url} cookieLen=${merged.length} hasClearance=${extractClearanceToken(merged).isNotEmpty()}")
            return chain.proceed(builder.build())
        }
    }

    suspend fun resolveInteractively(
        url: String,
        invalidatedCookie: String? = null,
        forceInteractive: Boolean = false,
        silentOnly: Boolean = false
    ): Boolean {
        val host = hostOf(url)
        if (!isTargetHost(host)) return false
        if (!forceInteractive && isInCooldown(host)) {
            DonghuaWorldLog.d("CF", "resolveInteractively SKIP cooldown host=$host")
            return false
        }

        val (session, isOwner) = beginSolve(host, !silentOnly, forceInteractive)
        if (!isOwner) {
            return runCatching { session.deferred.await() }.getOrDefault(false)
        }

        val staleToken = extractClearanceToken(invalidatedCookie)
        val currentToken = extractClearanceToken(DonghuaWorldStore.cookie(host))
        val result = CompletableDeferred<Boolean>()

        solverScope.launch {
            try {
                val activity = resolveActivity()
                if (activity == null) {
                    markFailure(host)
                    completeAndEndSolve(host, session, false)
                    result.complete(false)
                    return@launch
                }

                val residualToken = if (invalidatedCookie != null || forceInteractive) {
                    scrubStaleClearance(url, host)
                    currentToken
                } else {
                    ""
                }
                val rejectedTokens = setOf(staleToken, residualToken).filter { it.isNotEmpty() }.toSet()

                val silentSuccess = if (!forceInteractive) {
                    attemptSilentResolution(activity, url, host, rejectedTokens)
                } else {
                    false
                }

                val finalSuccess = if (silentSuccess) {
                    true
                } else if (session.allowInteractive.get()) {
                    awaitDialogResolution(activity, url, host, rejectedTokens)
                } else {
                    false
                }

                if (finalSuccess) {
                    markHostVerified(host)
                } else {
                    markFailure(host)
                }
                completeAndEndSolve(host, session, finalSuccess)
                result.complete(finalSuccess)
            } catch (t: Throwable) {
                DonghuaWorldLog.e("CF", "Solve failed for $url", t)
                markFailure(host)
                completeAndEndSolve(host, session, false)
                result.complete(false)
            }
        }

        return result.await()
    }

    private fun simulateTouchTap(web: WebView, handler: Handler, x: Float, y: Float) {
        runCatching {
            val downTime = SystemClock.uptimeMillis()
            val props = arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                }
            )
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply {
                    this.x = x
                    this.y = y
                    pressure = 1.0f
                    size = 1.0f
                }
            )
            val down = MotionEvent.obtain(
                downTime, downTime, MotionEvent.ACTION_DOWN,
                1, props, coords, 0, 0, 1.0f, 1.0f, 0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0
            )
            web.dispatchTouchEvent(down)
            down.recycle()

            handler.postDelayed({
                runCatching {
                    coords[0].x += 2f
                    coords[0].y += 2f
                    val move = MotionEvent.obtain(
                        downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE,
                        1, props, coords, 0, 0, 1.0f, 1.0f, 0, 0,
                        InputDevice.SOURCE_TOUCHSCREEN, 0
                    )
                    web.dispatchTouchEvent(move)
                    move.recycle()
                }
            }, 30L)

            handler.postDelayed({
                runCatching {
                    val up = MotionEvent.obtain(
                        downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP,
                        1, props, coords, 0, 0, 1.0f, 1.0f, 0, 0,
                        InputDevice.SOURCE_TOUCHSCREEN, 0
                    )
                    web.dispatchTouchEvent(up)
                    up.recycle()
                }
            }, 80L)
        }
    }

    private fun locateAndTapTurnstile(web: WebView, handler: Handler, isActive: () -> Boolean) {
        val locateJs = """
            (function() {
                var dpr = window.devicePixelRatio || 1;
                function toPhys(el) {
                    if (!el || !el.getBoundingClientRect) return '';
                    var r = el.getBoundingClientRect();
                    if (r.width < 180 || r.height < 40) return '';
                    return Math.round((r.left + 28) * dpr) + ',' + Math.round((r.top + (r.height / 2)) * dpr);
                }
                if (window.__cfLastShadowRoot) {
                    var c1 = toPhys(window.__cfLastShadowRoot.querySelector('iframe'));
                    if (c1) return c1;
                }
                if (window.__cfLastShadowHost) {
                    var c2 = toPhys(window.__cfLastShadowHost);
                    if (c2) return c2;
                }
                var c3 = toPhys(document.querySelector('iframe[src*="challenges.cloudflare.com"], #turnstile-wrapper, .cf-turnstile'));
                if (c3) return c3;
                return '';
            })();
        """.trimIndent()
        web.evaluateJavascript(locateJs) { res ->
            if (!isActive()) return@evaluateJavascript
            val raw = res?.trim('"').orEmpty()
            if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) return@evaluateJavascript
            val parts = raw.split(",")
            if (parts.size != 2) return@evaluateJavascript
            val tapX = parts[0].toFloatOrNull() ?: return@evaluateJavascript
            val tapY = parts[1].toFloatOrNull() ?: return@evaluateJavascript
            DonghuaWorldLog.d("CF", "autoTap Turnstile x=$tapX y=$tapY")
            simulateTouchTap(web, handler, tapX, tapY)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun attemptSilentResolution(
        activity: Activity,
        url: String,
        host: String,
        rejectedTokens: Set<String>
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        val decor = activity.window?.decorView as? ViewGroup ?: return@withContext false
        suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            val settling = AtomicBoolean(false)
            var freshTokenCount = 0
            val handler = Handler(Looper.getMainLooper())
            var timeoutRunnable: Runnable? = null
            var pollRunnable: Runnable? = null

            val ua = userAgent(host)
            val cookieManager = CookieManager.getInstance().apply { setAcceptCookie(true) }

            val container = object : FrameLayout(activity) {
                override fun dispatchTouchEvent(ev: MotionEvent?) = false
            }.apply {
                alpha = 0f
                visibility = View.INVISIBLE
                isClickable = false
                isFocusable = false
            }

            val webView = WebView(activity).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = ua
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                cookieManager.setAcceptThirdPartyCookies(this, true)
            }

            fun destroyWebView() {
                runCatching {
                    webView.stopLoading()
                    (container.parent as? ViewGroup)?.removeView(container)
                    webView.destroy()
                }
            }

            fun finish(success: Boolean) {
                if (!done.compareAndSet(false, true)) return
                timeoutRunnable?.let { handler.removeCallbacks(it) }
                pollRunnable?.let { handler.removeCallbacks(it) }
                DonghuaWorldLog.d("CF/silent", "finish(success=$success) host=$host url=$url")
                if (success) {
                    persistCookie(url, host, ua)
                }
                destroyWebView()
                if (cont.isActive) cont.resume(success)
            }

            fun evaluateCompletion() {
                if (done.get()) return
                val rawCookie = extractAllCookies(host, url)
                val token = extractClearanceToken(rawCookie)
                val title = webView.title.orEmpty()
                val isFreshToken = token.isNotEmpty() && token !in rejectedTokens
                if (isFreshToken) freshTokenCount++
                DonghuaWorldLog.d("CF/silent", "eval title='$title' hasToken=${token.isNotEmpty()} fresh=$isFreshToken count=$freshTokenCount")

                if (isFreshToken || !isChallengeOrBlankTitle(title)) {
                    if (settling.compareAndSet(false, true)) {
                        webView.evaluateJavascript("document.documentElement ? document.documentElement.outerHTML : ''") { raw ->
                            val html = decodeJsHtml(raw).orEmpty()
                            val looksLoaded = !isChallengeOrBlankTitle(title) && !isChallengeHtml(html) && html.length > 2000
                            if (isRealSiteHtml(html) || looksLoaded || (isFreshToken && !isChallengeHtml(html) && html.isNotBlank())) {
                                if (isRealSiteHtml(html) || looksLoaded) storeHtml(url, html)
                                finish(true)
                            } else if (isHumanOnlyChallenge(html)) {
                                DonghuaWorldLog.d("CF", "Human-only challenge detected during silent solve; escalating")
                                finish(false)
                            } else {
                                settling.set(false)
                            }
                        }
                    }
                }
            }

            webView.webViewClient = object : WebViewClient() {
                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    handleSslError(host, handler, error)
                }

                override fun onPageStarted(view: WebView?, startedUrl: String?, favicon: Bitmap?) {
                    if (done.get() || startedUrl == null || startedUrl == "about:blank") return
                    DonghuaWorldLog.d("CF", "Silent load started: $startedUrl")
                    view?.evaluateJavascript(SHADOW_HOOK_JS, null)
                }

                override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                    evaluateCompletion()
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    if (request?.isForMainFrame == true) {
                        DonghuaWorldLog.d("CF", "Silent main-frame error: ${error?.description}")
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    if (request?.isForMainFrame == true && errorResponse?.statusCode in listOf(403, 503)) {
                        DonghuaWorldLog.d("CF", "Silent HTTP ${errorResponse?.statusCode} on main frame")
                    }
                }
            }

            container.addView(
                webView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            decor.addView(container, ViewGroup.LayoutParams(1, 1))
            webView.loadUrl(url, mapOf("Accept-Language" to "en-US,en;q=0.9"))

            val startMs = SystemClock.uptimeMillis()
            val poll = object : Runnable {
                var ticks = 0
                override fun run() {
                    if (done.get()) return
                    if (SystemClock.uptimeMillis() - startMs >= SILENT_TIMEOUT_MS) {
                        finish(false)
                        return
                    }
                    ticks++
                    evaluateCompletion()
                    if (!done.get() && !settling.get() && ticks >= 4 && ticks % 4 == 0 && isChallengeOrBlankTitle(webView.title)) {
                        locateAndTapTurnstile(webView, handler) { !done.get() && !settling.get() }
                    }
                    handler.postDelayed(this, POLL_INTERVAL_MS)
                }
            }
            pollRunnable = poll
            handler.postDelayed(poll, POLL_INTERVAL_MS)

            val timeout = Runnable { finish(false) }
            timeoutRunnable = timeout
            handler.postDelayed(timeout, SILENT_TIMEOUT_MS)

            cont.invokeOnCancellation {
                handler.post { finish(false) }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun awaitDialogResolution(
        activity: Activity,
        url: String,
        host: String,
        rejectedTokens: Set<String>
    ): Boolean = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { cont ->
            val resolved = AtomicBoolean(false)
            val settling = AtomicBoolean(false)
            val handler = Handler(Looper.getMainLooper())
            var timeoutRunnable: Runnable? = null
            var watchdogRunnable: Runnable? = null
            var dialog: Dialog? = null
            var web: WebView? = null
            val ua = userAgent(host)
            val cookieManager = CookieManager.getInstance().apply { setAcceptCookie(true) }

            fun finish(success: Boolean) {
                if (!resolved.compareAndSet(false, true)) return
                timeoutRunnable?.let { handler.removeCallbacks(it) }
                watchdogRunnable?.let { handler.removeCallbacks(it) }
                DonghuaWorldLog.d("CF/dialog", "finish(success=$success) host=$host url=$url")
                if (success) {
                    persistCookie(url, host, ua)
                }
                runCatching {
                    web?.stopLoading()
                    web?.destroy()
                }
                runCatching { dialog?.dismiss() }
                if (cont.isActive) cont.resume(success)
            }

            if (activity.isFinishing || activity.isDestroyed) {
                finish(false)
                return@suspendCancellableCoroutine
            }

            val dlg = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            dialog = dlg

            val layout = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#0A0C12"))
            }

            val header = TextView(activity).apply {
                text = "DonghuaWorld Verification"
                textSize = 18f
                setTextColor(Color.WHITE)
                setPadding(32, 28, 32, 8)
            }

            val status = TextView(activity).apply {
                text = "Complete the verification below to continue."
                textSize = 13f
                setTextColor(Color.parseColor("#A0A8B8"))
                setPadding(32, 0, 32, 20)
            }

            val webView = WebView(activity).apply {
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.userAgentString = ua
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                cookieManager.setAcceptThirdPartyCookies(this, true)
            }
            web = webView

            fun checkCompletion(manualClick: Boolean = false) {
                if (resolved.get()) return
                val rawCookie = extractAllCookies(host, url)
                val token = extractClearanceToken(rawCookie)
                val title = webView.title.orEmpty()
                val isFreshToken = token.isNotEmpty() && token !in rejectedTokens

                DonghuaWorldLog.d("CF/dialog", "check manual=$manualClick title='$title' hasToken=${token.isNotEmpty()} fresh=$isFreshToken")
                if (manualClick || isFreshToken || !isChallengeOrBlankTitle(title)) {
                    if (manualClick || settling.compareAndSet(false, true)) {
                        webView.evaluateJavascript("document.documentElement ? document.documentElement.outerHTML : ''") { raw ->
                            val html = decodeJsHtml(raw).orEmpty()
                            val looksLoaded = !isChallengeOrBlankTitle(title) && !isChallengeHtml(html) && html.length > 2000
                            if (isRealSiteHtml(html) || looksLoaded || (isFreshToken && !isChallengeHtml(html) && html.isNotBlank())) {
                                if (isRealSiteHtml(html) || looksLoaded) storeHtml(url, html)
                                finish(true)
                            } else if (manualClick && isChallengeHtml(html)) {
                                status.text = "Challenge is still active. Please finish verification first."
                                settling.set(false)
                            } else if (manualClick) {
                                finish(true)
                            } else {
                                settling.set(false)
                            }
                        }
                    }
                }
            }

            webView.webViewClient = object : WebViewClient() {
                override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                    handleSslError(host, handler, error)
                }

                override fun onPageStarted(view: WebView?, startedUrl: String?, favicon: Bitmap?) {
                    if (resolved.get() || startedUrl == null || startedUrl == "about:blank") return
                    view?.evaluateJavascript(SHADOW_HOOK_JS, null)
                }

                override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                    checkCompletion(manualClick = false)
                }
            }

            val buttonRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(24, 16, 24, 24)
            }

            val continueBtn = Button(activity).apply {
                text = "Continue"
                setOnClickListener { checkCompletion(manualClick = true) }
            }

            val cancelBtn = Button(activity).apply {
                text = "Cancel"
                setOnClickListener { finish(false) }
            }

            buttonRow.addView(cancelBtn)
            buttonRow.addView(Space(activity), LinearLayout.LayoutParams(0, 1, 1f))
            buttonRow.addView(continueBtn)

            layout.addView(header)
            layout.addView(status)
            layout.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            layout.addView(buttonRow)

            dlg.setContentView(layout)
            dlg.setCancelable(true)
            dlg.setOnCancelListener { finish(false) }
            dlg.show()

            webView.loadUrl(url, mapOf("Accept-Language" to "en-US,en;q=0.9"))

            val watchdog = object : Runnable {
                var ticks = 0
                override fun run() {
                    if (resolved.get()) return
                    ticks++
                    checkCompletion(manualClick = false)
                    if (!resolved.get() && !settling.get() && ticks >= 3 && ticks % 3 == 0 && isChallengeOrBlankTitle(webView.title)) {
                        locateAndTapTurnstile(webView, handler) { !resolved.get() && !settling.get() }
                    }
                    handler.postDelayed(this, 800L)
                }
            }
            watchdogRunnable = watchdog
            handler.postDelayed(watchdog, 1000L)

            val timeout = Runnable { finish(false) }
            timeoutRunnable = timeout
            handler.postDelayed(timeout, DIALOG_TIMEOUT_MS)

            cont.invokeOnCancellation {
                handler.post { finish(false) }
            }
        }
    }
}

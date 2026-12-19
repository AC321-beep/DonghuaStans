package com.donghuaworld

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.INFER_TYPE
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import com.lagradost.nicehttp.Requests
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import org.json.JSONTokener
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Host-scoped verification and cookie helper for donghuaworld.com.
 * Keeps TLS validation enabled, uses the unmodified system WebView User-Agent,
 * shares CookieManager cookies only for donghuaworld.com, and opens a visible
 * verification dialog only when the site returns a browser-check challenge.
 */
object DonghuaWorldCF {
    const val ROOT_DOMAIN = "donghuaworld.com"
    private const val HTML_CACHE_TTL_MS = 45_000L
    private const val MAX_HTML_CACHE_ENTRIES = 12
    private const val COOLDOWN_MS = 5_000L
    private const val DIALOG_TIMEOUT_MS = 90_000L

    private val clearanceRegex = Regex("""(?:^|;\s*)cf_clearance=([^;]+)""")
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val solving = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val htmlCache = ConcurrentHashMap<String, Pair<Long, String>>()
    private val failedUntil = ConcurrentHashMap<String, Long>()

    @Volatile
    private var systemUserAgent: String? = null

    fun init(context: Context) {
        if (systemUserAgent.isNullOrBlank()) {
            systemUserAgent = runCatching {
                WebSettings.getDefaultUserAgent(context.applicationContext)
            }.getOrNull()
        }
    }

    fun isTargetHost(host: String): Boolean {
        val norm = host.lowercase(Locale.ROOT)
        return norm == ROOT_DOMAIN || norm.endsWith(".$ROOT_DOMAIN")
    }

    fun hostOf(url: String): String =
        runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT).orEmpty()

    fun userAgent(): String? = systemUserAgent?.takeIf { it.isNotBlank() }

    private fun extractClearanceToken(cookieHeader: String?): String =
        cookieHeader?.let { clearanceRegex.find(it)?.groupValues?.getOrNull(1) }.orEmpty()

    fun isRealSiteHtml(html: String): Boolean {
        if (html.length < 300) return false
        val l = html.lowercase(Locale.ROOT)
        val hasMarkers = l.contains("listupd") ||
            l.contains("entry-title") ||
            l.contains("eplister") ||
            l.contains("episodelist") ||
            l.contains("server-item") ||
            l.contains("bsx") ||
            l.contains("postbody")
        val hasChallenge = l.contains("cf-browser-verification") ||
            l.contains("cf-turnstile") ||
            l.contains("challenges.cloudflare.com") ||
            l.contains("g-recaptcha") ||
            l.contains("cf_chl_opt")
        return hasMarkers && !hasChallenge
    }

    fun isChallengeHtml(html: String): Boolean {
        if (html.isBlank()) return false
        val trimmed = html.trimStart()
        if (isRealSiteHtml(trimmed)) return false
        val sample = if (trimmed.length > 8000) trimmed.substring(0, 8000) else trimmed
        val l = sample.lowercase(Locale.ROOT)
        return l.contains("/cdn-cgi/challenge-platform/") ||
            l.contains("cf-browser-verification") ||
            l.contains("cf-challenge") ||
            l.contains("cf-turnstile") ||
            l.contains("challenges.cloudflare.com") ||
            l.contains("<title>just a moment") ||
            l.contains("<title>attention required") ||
            l.contains("verify you are human") ||
            l.contains("checking your browser") ||
            l.contains("_cf_chl_opt") ||
            l.contains("cf_chl_opt")
    }

    private fun isChallengeOrBlankTitle(title: String?): Boolean {
        val t = title?.lowercase(Locale.ROOT)?.trim().orEmpty()
        return t.isEmpty() || t == "about:blank" || t.startsWith("loading") ||
            t.contains("please wait") || t.contains("just a moment") ||
            t.contains("checking your browser") || t.contains("verify you are human") ||
            t.contains("403 forbidden") || t.contains("access denied") ||
            t.contains("attention required")
    }

    private fun decodeJsHtml(rawJsResult: String?): String? {
        if (rawJsResult.isNullOrBlank() || rawJsResult == "null") return null
        return runCatching { JSONTokener(rawJsResult).nextValue() as? String }.getOrNull()
    }

    private fun normalizeUrl(url: String): String = url.trim().trimEnd('/')

    fun storeHtml(url: String, html: String) {
        if (!isRealSiteHtml(html)) return
        val now = System.currentTimeMillis()
        htmlCache.entries.removeIf { now - it.value.first > HTML_CACHE_TTL_MS }
        if (htmlCache.size >= MAX_HTML_CACHE_ENTRIES) {
            htmlCache.minByOrNull { it.value.first }?.key?.let { htmlCache.remove(it) }
        }
        htmlCache[normalizeUrl(url)] = now to html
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

    fun clearSiteCookies(host: String = ROOT_DOMAIN) {
        val norm = host.lowercase(Locale.ROOT)
        htmlCache.clear()
        failedUntil.clear()
        runCatching {
            val cm = CookieManager.getInstance()
            val origins = listOf("https://$norm/", "https://www.$norm/")
            val expire = "Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"
            for (origin in origins) {
                val existing = cm.getCookie(origin).orEmpty()
                val names = existing.split(";")
                    .map { it.substringBefore("=").trim() }
                    .filter { it.isNotEmpty() }
                    .toMutableSet()
                    .apply { addAll(listOf("cf_clearance", "__cf_bm", "_cfuvid")) }
                for (name in names) {
                    cm.setCookie(origin, "$name=; $expire; Path=/")
                    cm.setCookie(origin, "$name=; $expire; Domain=.$norm; Path=/")
                    cm.setCookie(origin, "$name=; $expire; Domain=$norm; Path=/")
                }
            }
            cm.flush()
        }
    }

    private fun isInCooldown(host: String): Boolean {
        val until = failedUntil[host] ?: return false
        if (System.currentTimeMillis() > until) {
            failedUntil.remove(host)
            return false
        }
        return true
    }

    suspend fun awaitOngoing(host: String) {
        solving[host.lowercase(Locale.ROOT)]?.await()
    }

    class HostCookieJar : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty() || !isTargetHost(url.host)) return
            val urlString = url.toString()
            runCatching {
                val cm = CookieManager.getInstance()
                for (cookie in cookies) cm.setCookie(urlString, cookie.toString())
                ioScope.launch { runCatching { cm.flush() } }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            if (!isTargetHost(url.host)) return emptyList()
            val raw = runCatching {
                val cm = CookieManager.getInstance()
                cm.getCookie(url.toString()) ?: cm.getCookie("https://${url.host}/")
            }.getOrNull().orEmpty()
            if (raw.isBlank()) return emptyList()
            return raw.split(";").mapNotNull { Cookie.parse(url, it.trim()) }
        }
    }

    class UaInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            if (!isTargetHost(req.url.host)) return chain.proceed(req)
            val ua = userAgent() ?: return chain.proceed(req)
            val updated = req.newBuilder()
                .header("User-Agent", ua)
                .build()
            return chain.proceed(updated)
        }
    }

    suspend fun resolveInteractively(url: String): Boolean {
        val host = hostOf(url)
        if (!isTargetHost(host) || isInCooldown(host)) return false

        val fresh = CompletableDeferred<Boolean>()
        val existing = solving.putIfAbsent(host, fresh)
        if (existing != null) return existing.await()

        return try {
            val activity = CommonActivity.activity
                ?.takeIf { !it.isFinishing && !it.isDestroyed }
                ?: return false.also { failedUntil[host] = System.currentTimeMillis() + COOLDOWN_MS }

            init(activity)
            val previousToken = runCatching {
                extractClearanceToken(CookieManager.getInstance().getCookie(url))
            }.getOrDefault("")

            val verified = showVerificationDialog(activity, url, previousToken)
            if (verified) failedUntil.remove(host)
            else failedUntil[host] = System.currentTimeMillis() + COOLDOWN_MS
            verified
        } finally {
            solving.remove(host, fresh)
            if (!fresh.isCompleted) fresh.complete(false)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun showVerificationDialog(
        activity: Activity,
        url: String,
        previousToken: String
    ): Boolean = withContext(Dispatchers.Main) {
        if (activity.isFinishing || activity.isDestroyed) return@withContext false

        suspendCancellableCoroutine { cont ->
            val finished = AtomicBoolean(false)
            val handler = Handler(Looper.getMainLooper())
            val cookieManager = CookieManager.getInstance().apply { setAcceptCookie(true) }
            var timeoutRunnable: Runnable? = null
            var watchdogRunnable: Runnable? = null
            var dialog: Dialog? = null
            var web: WebView? = null

            fun complete(success: Boolean) {
                if (!finished.compareAndSet(false, true)) return
                timeoutRunnable?.let { handler.removeCallbacks(it) }
                watchdogRunnable?.let { handler.removeCallbacks(it) }
                if (success) ioScope.launch { runCatching { cookieManager.flush() } }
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
                val titleView = TextView(activity).apply {
                    text = "Browser Verification Required"
                    setTextColor(Color.WHITE)
                    textSize = 18f
                    setPadding(48, 48, 48, 16)
                }
                val statusView = TextView(activity).apply {
                    text = "Complete the check below. This window closes automatically once verified."
                    setTextColor(Color.parseColor("#A0A0A0"))
                    textSize = 13f
                    setPadding(48, 0, 48, 24)
                }

                val webView = WebView(activity).apply {
                    isFocusable = true
                    isFocusableInTouchMode = true
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        useWideViewPort = true
                        loadWithOverviewMode = true
                    }
                }
                web = webView
                cookieManager.setAcceptThirdPartyCookies(webView, true)

                fun checkCompletion(manualClick: Boolean = false) {
                    if (finished.get()) return
                    // Single Binder IPC read per tick
                    val rawCookie = runCatching { cookieManager.getCookie(url) }.getOrNull()
                    val token = extractClearanceToken(rawCookie)
                    val hasFreshToken = token.isNotEmpty() && token != previousToken

                    webView.evaluateJavascript(
                        "(function(){ return document.documentElement ? document.documentElement.outerHTML : ''; })();"
                    ) { raw ->
                        if (finished.get()) return@evaluateJavascript
                        val html = decodeJsHtml(raw).orEmpty()
                        if (isRealSiteHtml(html)) {
                            storeHtml(url, html)
                            webView.url?.let { loaded -> storeHtml(loaded, html) }
                            complete(true)
                        } else if (hasFreshToken && !isChallengeOrBlankTitle(webView.title)) {
                            complete(true)
                        } else if (manualClick) {
                            statusView.text = "Verification is still pending. Please finish the check first."
                            statusView.setTextColor(Color.parseColor("#E04040"))
                        }
                    }
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                        if (loadedUrl == "about:blank" || finished.get()) return
                        checkCompletion()
                    }
                }

                val buttonRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(48, 12, 48, 36)
                }
                val continueBtn = Button(activity).apply {
                    text = "Continue"
                    setBackgroundColor(Color.parseColor("#0C70DE"))
                    setTextColor(Color.WHITE)
                    setOnClickListener { checkCompletion(manualClick = true) }
                }
                val cancelBtn = Button(activity).apply {
                    text = "Cancel"
                    setBackgroundColor(Color.parseColor("#333333"))
                    setTextColor(Color.WHITE)
                    setOnClickListener { complete(false) }
                }
                buttonRow.addView(continueBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                buttonRow.addView(Space(activity), LinearLayout.LayoutParams(20, 1))
                buttonRow.addView(cancelBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

                layout.addView(titleView)
                layout.addView(statusView)
                layout.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                layout.addView(buttonRow)

                dlg.setContentView(layout)
                dlg.setOnDismissListener { if (!finished.get()) complete(false) }
                cont.invokeOnCancellation { complete(false) }

                dlg.show()
                webView.loadUrl(url)

                val watchdog = object : Runnable {
                    override fun run() {
                        if (finished.get()) return
                        checkCompletion()
                        if (!finished.get()) handler.postDelayed(this, 1_500L)
                    }
                }
                watchdogRunnable = watchdog
                handler.postDelayed(watchdog, 1_500L)
                timeoutRunnable = Runnable { complete(false) }.also { handler.postDelayed(it, DIALOG_TIMEOUT_MS) }
            } catch (_: Exception) {
                complete(false)
            }
        }
    }
}

class DonghuaWorldProvider : MainAPI() {
    override var mainUrl = "https://donghuaworld.com"
    override var name = "DonghuaWorld"
    override val hasMainPage = true
    override var lang = "zh"
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.Movie, TvType.Anime, TvType.TvSeries)

    private companion object {
        const val FETCH_TIMEOUT_MS = 15_000L
        val mainPageSemaphore = Semaphore(4)

        val scopedClient by lazy {
            app.baseClient.newBuilder()
                .cookieJar(DonghuaWorldCF.HostCookieJar())
                .addInterceptor(DonghuaWorldCF.UaInterceptor())
                .build()
        }
        val scopedApp by lazy { Requests(scopedClient) }

        val RE_BASE64_WS = Regex("\\s+")
        val RE_IFRAME_SRC = Regex("""src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val RE_DIRECT_MEDIA = Regex("""(https?://[^\s"'<>]+\.(?:m3u8|mp4)[^\s"'<>]*)""", RegexOption.IGNORE_CASE)
        val RE_EP_EXPLICIT = Regex("""\b(?:Episode|Ep\.?|E)\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        val RE_EP_HREF = Regex("""\b(?:episode|ep)-(\d+(?:-\d+)?)""", RegexOption.IGNORE_CASE)
        val RE_NUM = Regex("""(\d+(?:\.\d+)?)""")
    }

    override val mainPage = mainPageOf(
        "" to "Recently Updated",
        "anime/?status=ongoing&order=latest" to "Ongoing",
        "anime/?status=completed&order=update" to "Completed",
        "anime/?type=movie&order=update" to "Movies",
        "anime/?type=ona&order=update" to "Donghua (ONA)",
        "anime/?type=comic&order=update" to "Comic",
        "anime/?order=popular" to "Popular"
    )

    private suspend fun executeGet(url: String): NiceResponse? = try {
        withTimeoutOrNull(FETCH_TIMEOUT_MS) { scopedApp.get(url) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun fetchDocument(url: String): Document? {
        val host = DonghuaWorldCF.hostOf(url)
        if (!DonghuaWorldCF.isTargetHost(host)) return null

        DonghuaWorldCF.getCachedHtml(url)?.let { return Jsoup.parse(it, url) }
        withTimeoutOrNull(90_000L) { DonghuaWorldCF.awaitOngoing(host) }
        DonghuaWorldCF.getCachedHtml(url)?.let { return Jsoup.parse(it, url) }

        var response = executeGet(url)
        var code = response?.code ?: 0
        var text = response?.text.orEmpty()

        if (response != null && code in 200..299 && DonghuaWorldCF.isRealSiteHtml(text)) {
            return response.document
        }

        val cfMitigated = response?.headers?.get("cf-mitigated")
            ?.contains("challenge", ignoreCase = true) == true
        val needsVerification = cfMitigated ||
            DonghuaWorldCF.isChallengeHtml(text) ||
            (code in listOf(403, 503) && !DonghuaWorldCF.isRealSiteHtml(text))

        if (!needsVerification) {
            return if (response != null && code in 200..299 && text.isNotBlank()) response.document else null
        }

        val verified = DonghuaWorldCF.resolveInteractively(url)
        if (!verified) return null

        DonghuaWorldCF.getCachedHtml(url)?.let { return Jsoup.parse(it, url) }

        response = executeGet(url)
        code = response?.code ?: 0
        text = response?.text.orEmpty()
        return if (response != null && code in 200..299 && text.isNotBlank() && !DonghuaWorldCF.isChallengeHtml(text)) {
            response.document
        } else null
    }

    private fun Document.selectGridCards(): List<Element> =
        select("article.bs").filter { element ->
            element.parents().none { parent ->
                parent.id() == "sidebar" ||
                    parent.hasClass("popularslider") ||
                    parent.hasClass("widget") ||
                    parent.hasClass("ts-wpop-series-gen") ||
                    parent.hasClass("series-gen") ||
                    parent.tagName() == "aside"
            }
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val basePath = request.data.substringBefore("?")
        val query = if (request.data.contains("?")) "?" + request.data.substringAfter("?") else ""
        val cleanBasePath = basePath.trimEnd('/')

        val url = if (page == 1) {
            if (request.data.isBlank()) mainUrl else "$mainUrl/$cleanBasePath/$query"
        } else {
            if (request.data.isBlank()) {
                "$mainUrl/page/$page/"
            } else if (cleanBasePath.isEmpty()) {
                "$mainUrl/page/$page/$query"
            } else {
                "$mainUrl/$cleanBasePath/page/$page/$query"
            }
        }

        val home = mainPageSemaphore.withPermit {
            fetchDocument(url)
                ?.selectGridCards()
                ?.mapNotNull { it.toSearchResult() }
                ?.distinctBy { getCanonicalSlug(it.url) }
                ?: emptyList()
        }

        return newHomePageResponse(request.name, home, hasNext = home.isNotEmpty())
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val page1Doc = fetchDocument("$mainUrl/page/1/?s=$encoded") ?: return emptyList()
        val page1Results = page1Doc.selectGridCards().mapNotNull { it.toSearchResult() }
        val hasNextPage = page1Doc.selectFirst(".pagination .next, a.next.page-numbers, .hpage a.r") != null

        val page2Results = if (hasNextPage && page1Results.size >= 10) {
            fetchDocument("$mainUrl/page/2/?s=$encoded")
                ?.selectGridCards()
                ?.mapNotNull { it.toSearchResult() }
                ?: emptyList()
        } else emptyList()

        return (page1Results + page2Results).distinctBy { it.url.trimEnd('/') }
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val linkElement = this.selectFirst("a[href*=/anime/], a[href*=/donghua/], a[href*=/movie/], a[href*=/comic/]")
            ?: this.selectFirst("a") ?: return null
        val title = linkElement.attr("title")
            .ifEmpty { this.selectFirst(".eggtitle")?.text() ?: "" }
            .ifEmpty { this.selectFirst(".tt")?.text() ?: "" }
            .ifEmpty { linkElement.text() }
            .trim()
            .takeIf { it.isNotBlank() } ?: return null
        val href = fixUrlNull(linkElement.attr("href")) ?: return null
        val posterUrl = fixUrlNull(
            this.selectFirst("img")?.let { img ->
                img.attr("data-src")
                    .ifEmpty { img.attr("data-lazy-src") }
                    .ifEmpty { img.attr("src") }
            }
        )
        return newMovieSearchResponse(title, href, TvType.Movie) { this.posterUrl = posterUrl }
    }

    override suspend fun load(url: String): LoadResponse {
        val document = fetchDocument(url) ?: throw ErrorLoadingException("Failed to load $url")
        val title = document.selectFirst("h1.entry-title, h1.title")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: throw ErrorLoadingException("Failed to parse title from $url")
        val poster = document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: document.selectFirst(".thumbook .thumb img, .thumb img, img.wp-post-image")?.let { img ->
                fixUrlNull(
                    img.attr("data-src")
                        .ifEmpty { img.attr("data-lazy-src") }
                        .ifEmpty { img.attr("src") }
                )
            }
            ?: ""
        val description = document.selectFirst("div.entry-content, div.description, div.summary")?.text()?.trim()

        val typeText = document.selectFirst(".spe")?.text()
        val hasEpisodeList = document.selectFirst(".eplister, .episodelist, .episodes-list, .eplist") != null ||
            document.selectFirst("a[href*=/episode-]") != null
        val isMovie = typeText?.contains("Movie", ignoreCase = true) == true || !hasEpisodeList

        if (isMovie) {
            val href = document.selectFirst(".eplister li > a, .episodelist li > a, a[href*=/watch], a[href*=/episode-]")
                ?.attr("href")?.let { fixUrlNull(it) } ?: url
            return newMovieLoadResponse(title, url, TvType.Movie, href) {
                this.posterUrl = poster
                this.plot = description
            }
        } else {
            var epListElements: List<Element> = document.select(".episodelist li, .eplister li, .episodes-list li, .eplist li")
            if (epListElements.isEmpty()) {
                val epPage = document.selectFirst(
                    ".nvsc a[href*='/anime/'], .allc a[href*='/anime/'], .breadcrumb a[href*='/anime/'], " +
                        ".ts-breadcrumb a[href*='/anime/'], .nvsc a[href*='/donghua/'], .allc a[href*='/donghua/']"
                )?.attr("href")?.let { fixUrlNull(it) }.orEmpty()
                if (epPage.isNotBlank() && epPage.trimEnd('/') != url.trimEnd('/')) {
                    epListElements = fetchDocument(epPage)
                        ?.select(".episodelist li, .eplister li, .episodes-list li, .eplist li")
                        ?: emptyList()
                }
            }

            val episodes = epListElements.mapNotNull { info ->
                val href = info.selectFirst("a")?.attr("href")?.let { fixUrlNull(it) } ?: return@mapNotNull null
                val episodeText = info.selectFirst(".epl-title, .ep-title, a span")?.text()?.trim()
                    ?: info.selectFirst("a")?.text()?.trim().orEmpty()
                val epNumText = info.selectFirst(".epl-num")?.text()?.trim().orEmpty()
                val epNum = RE_NUM.find(epNumText)?.groupValues?.get(1)?.toDoubleOrNull()
                    ?: RE_EP_EXPLICIT.find(episodeText)?.groupValues?.get(1)?.toDoubleOrNull()
                    ?: RE_EP_HREF.find(href)?.groupValues?.get(1)?.replace('-', '.')?.toDoubleOrNull()
                    ?: RE_NUM.findAll(episodeText).lastOrNull()?.groupValues?.get(1)?.toDoubleOrNull()

                newEpisode(href) {
                    this.name = episodeText.takeIf { it.isNotBlank() } ?: epNum?.let { "Episode $it" } ?: "Episode"
                    this.posterUrl = poster
                    this.episode = epNum?.toInt()
                }
            }.distinctBy { it.data }.reversed().ifEmpty {
                val looksPlayable = url.contains("/episode-", ignoreCase = true) ||
                    document.selectFirst("div.server-item a, #embed_holder iframe, iframe[src]") != null
                if (looksPlayable) {
                    listOf(
                        newEpisode(url) {
                            this.name = title
                            this.posterUrl = poster
                        }
                    )
                } else emptyList()
            }

            return newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
                this.posterUrl = poster
                this.plot = description
            }
        }
    }

    private fun decodeEmbedAttr(input: String): String {
        val trimmed = input.trim()
        if (trimmed.startsWith("http", ignoreCase = true) ||
            trimmed.startsWith("//") ||
            trimmed.startsWith("<")
        ) return trimmed
        return try {
            val normalized = trimmed.replace(RE_BASE64_WS, "").replace('-', '+').replace('_', '/')
            val padded = when (normalized.length % 4) {
                2 -> "$normalized=="
                3 -> "$normalized="
                else -> normalized
            }
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).trim()
        } catch (_: Exception) {
            trimmed
        }
    }

    private fun Element.extractIframeSrc(): String? {
        return listOf(attr("data-lazy-src"), attr("data-src"), attr("src"))
            .firstOrNull { src ->
                src.isNotBlank() &&
                    !src.equals("about:blank", ignoreCase = true) &&
                    !src.startsWith("data:", ignoreCase = true) &&
                    !src.startsWith("javascript:", ignoreCase = true)
            }?.trim()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val document = fetchDocument(data) ?: return false

        val seenEmbedUrls = ConcurrentHashMap.newKeySet<String>()
        val emittedStreamUrls = ConcurrentHashMap.newKeySet<String>()
        val emittedSubUrls = ConcurrentHashMap.newKeySet<String>()

        val trackingCallback: (ExtractorLink) -> Unit = { link ->
            if (emittedStreamUrls.add(link.url)) callback(link)
        }
        val trackingSubCallback: (SubtitleFile) -> Unit = { sub ->
            if (emittedSubUrls.add(sub.url)) subtitleCallback(sub)
        }

        val embedUrls = mutableListOf<String>()
        val serverItems = document.select("div.server-item a")
        serverItems.forEach { item ->
            val rawHash = item.attr("data-hash").trim()
            if (rawHash.isBlank()) return@forEach
            val decoded = decodeEmbedAttr(rawHash)
            val iframeSrc = when {
                decoded.startsWith("http", ignoreCase = true) || decoded.startsWith("//") -> decoded
                else -> RE_IFRAME_SRC.find(decoded)?.groupValues?.get(1)
            }
            if (!iframeSrc.isNullOrBlank()) {
                val finalUrl = fixUrl(iframeSrc)
                if (seenEmbedUrls.add(finalUrl)) embedUrls.add(finalUrl)
            }
        }

        if (serverItems.isEmpty()) {
            document.select("iframe").forEach { iframe ->
                val raw = iframe.extractIframeSrc() ?: return@forEach
                val src = fixUrl(raw)
                if (!src.contains("youtube", true) && !src.contains("disqus", true) && seenEmbedUrls.add(src)) {
                    embedUrls.add(src)
                }
            }
        }

        coroutineScope {
            embedUrls.map { finalUrl ->
                async {
                    try {
                        when {
                            finalUrl.contains("rumble.com", ignoreCase = true) ->
                                Rumble().getUrl(finalUrl, mainUrl, trackingSubCallback, trackingCallback)
                            finalUrl.contains("player.donghuaplanet.com", ignoreCase = true) ->
                                Donghuaplanet().getUrl(finalUrl, mainUrl, trackingSubCallback, trackingCallback)
                            finalUrl.contains("player.donghuaworld.in", ignoreCase = true) ->
                                PlayerDonghuaworld().getUrl(finalUrl, mainUrl, trackingSubCallback, trackingCallback)
                            finalUrl.contains("dailymotion.com", ignoreCase = true) ||
                                finalUrl.contains("dai.ly", ignoreCase = true) ->
                                DailymotionCustom().getUrl(finalUrl, data, trackingSubCallback, trackingCallback)
                            else ->
                                loadExtractor(finalUrl, referer = mainUrl, trackingSubCallback, trackingCallback)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Ignore failing mirror so remaining servers still resolve
                    }
                }
            }.awaitAll()
        }

        if (emittedStreamUrls.isEmpty()) {
            val pageHtml = document.toString()
            val directMatches = RE_DIRECT_MEDIA.findAll(pageHtml).map { it.groupValues[1] }.distinct()
            for (directUrl in directMatches) {
                try {
                    if (directUrl.contains(".m3u8", ignoreCase = true)) {
                        withTimeoutOrNull(6_000L) {
                            M3u8Helper.generateM3u8(name, directUrl, data)
                        }?.forEach(trackingCallback)
                    } else {
                        trackingCallback(
                            newExtractorLink(name = name, source = name, url = directUrl, type = INFER_TYPE) {
                                this.referer = data
                            }
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Try next fallback URL
                }
            }
        }

        return emittedStreamUrls.isNotEmpty()
    }

    private fun getCanonicalSlug(url: String): String {
        return try {
            val path = url.substringAfter("://").substringAfter("/").substringBefore("?").substringBefore("#")
            val segments = path.split("/").filter { it.isNotBlank() }
            segments.lastOrNull() ?: url
        } catch (_: Exception) {
            url
        }
    }
}

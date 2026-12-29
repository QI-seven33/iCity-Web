package com.sevan.icity

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Activity
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.GeolocationPermissions
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.content.FileProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.splashscreen.SplashScreenViewProvider
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.Locale
import java.util.concurrent.Executors
import org.json.JSONObject

private const val HOME = "https://icity.ly/"
private const val PICK_FILE = 1
private const val LOAD_TIMEOUT_MS = 25_000L
private const val COMMIT_SETTLE_MS = 600L
private const val SPLASH_WATCHDOG_MS = 2_500L
private const val SKIN_SETTLE_MS = 90L

internal val PAPER = Color.parseColor("#F7F6F6")
internal val INK = Color.parseColor("#1C1C1E")
internal val MUTED = Color.parseColor("#8E8E93")
internal val BLUE = Color.parseColor("#3D7FD3")
internal val BLUE_PRESSED = Color.parseColor("#2F6DBE")

class MainActivity : Activity() {
    private lateinit var root: FrameLayout
    private lateinit var pull: SwipeRefreshLayout
    private lateinit var page: WebView
    private lateinit var loading: LoadingBar
    private var errorView: View? = null
    private var pageReady = false
    private var readyScheduled = false
    private var contentRevealed = false
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var sheet: CompressSheet? = null
    @Volatile private var cancelCompress = false
    private val uploadIo = Executors.newSingleThreadExecutor()
    private val pendingPicks = ArrayDeque<Uri>()
    private val resolvedPicks = ArrayList<Uri>()
    private var modernBack: ModernBack? = null
    private var skinCss = ""
    private var skinJs = ""
    private var skinScript = ""
    private var documentStartSkin = false
    private val handler = Handler(Looper.getMainLooper())
    private var timeout: Runnable? = null
    private var commitFinish: Runnable? = null
    private var navInFlight = false
    private var navCommitted = false
    private var lastUrl: String = HOME
    private var failedMainFrame = false
    private var recovering = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        uploadIo.execute { ImageCompressor.cleanupOld(applicationContext) }
        loadSkin()

        // The splash screen stays up until the first page (skin applied) is ready;
        // content fades in underneath while the icon fades out in playSplashExit().
        root = FrameLayout(this).apply {
            setBackgroundColor(PAPER)
            alpha = 0f
        }
        setContentView(root)
        fitSystemBars()

        splash.setKeepOnScreenCondition { !pageReady }
        splash.setOnExitAnimationListener(::playSplashExit)
        handler.postDelayed({ allowPageReady() }, SPLASH_WATCHDOG_MS)

        // Browser-style top hairline: 3dp capsule pinned under the status bar, drawn by LoadingBar.
        loading = LoadingBar(this)
        root.addView(loading, FrameLayout.LayoutParams(MATCH_PARENT, dp(3), Gravity.TOP))

        if (Build.VERSION.SDK_INT >= 33) modernBack = ModernBack(this) { onBackRequested() }

        mountPage()
        lastUrl = savedInstanceState?.getString("lastUrl") ?: HOME
        val history = savedInstanceState?.getBundle("history")
        if (history == null || page.restoreState(history) == null) {
            startLoading()
            page.loadUrl(lastUrl)
        }
        updateBackState()
    }

    /**
     * Called the moment a navigation is requested (link tap, reload, back, retry), before the
     * network answers — WebView only fires onPageStarted once the response starts, which on a
     * slow connection would leave the user staring at a blank page with no feedback.
     *
     * Also arms the overall timeout here: WebView may keep waiting on the first byte for a long
     * time (or never start the load at all), and callbacks alone cannot bound that wait.
     */
    private fun startLoading() {
        if (!::loading.isInitialized || errorView != null) return
        navCommitted = false
        loading.begin()
        if (::page.isInitialized) armTimeout(page)
    }

    private fun playSplashExit(view: SplashScreenViewProvider) {
        revealContent()
        view.iconView
            .animate()
            .alpha(0f)
            .scaleX(1.06f)
            .scaleY(1.06f)
            .setDuration(200L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction { runCatching { view.remove() } }
            .start()
        handler.postDelayed({ runCatching { view.remove() } }, 520L)
    }

    private fun revealContent() {
        if (contentRevealed) return
        contentRevealed = true
        root.animate()
            .alpha(1f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun schedulePageReady() {
        if (pageReady || readyScheduled) return
        readyScheduled = true
        handler.postDelayed({ allowPageReady() }, SKIN_SETTLE_MS)
    }

    private fun allowPageReady() {
        if (pageReady) return
        pageReady = true
        // safety net in case the exit callback is ever missed
        handler.postDelayed({ revealContent() }, 800L)
    }

    private fun loadSkin() {
        skinCss =
            runCatching {
                    assets.open("skin.css").bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
                .getOrDefault("")
        skinJs =
            runCatching {
                    assets.open("skin.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
                .getOrDefault("")
        skinScript = buildSkinScript()
    }

    /**
     * One self-contained script used both as a document-start script (so the skin is in place
     * before the first paint) and as the fallback evaluateJavascript payload.
     */
    private fun buildSkinScript(): String {
        if (skinCss.isEmpty() && skinJs.isEmpty()) return ""
        return buildString {
            append("(function(){try{")
            append("var d=document;")
            append("function ensure(){")
            append("var r=d.documentElement;if(!r)return false;")
            append("r.classList.add('icity-app');")
            append("if(!d.getElementById('icity-skin')){")
            append("var s=d.createElement('style');s.id='icity-skin';")
            append("s.textContent=").append(JSONObject.quote(skinCss)).append(";")
            append("(d.head||r).appendChild(s);}")
            append("return true;}")
            // Safe to run at any moment, any number of times: the stylesheet is installed as soon
            // as the document element exists, and skinJs runs once the body is parsed. A document
            // swap can execute this while the old page is still current or the new one is bare;
            // in both cases we arm DOMContentLoaded / load so the skin still lands in time.
            append("function bodyRun(){")
            append("if(window.__icityBodyDone)return true;")
            append("ensure();")
            append("if(d.readyState==='loading'||!d.body)return false;")
            append("window.__icityBodyDone=true;")
            append("try{")
            append(skinJs)
            append("}catch(e){}")
            append("return true;}")
            append("ensure();")
            append("if(!bodyRun()&&!window.__icityArmed){")
            append("window.__icityArmed=true;")
            append("d.addEventListener('DOMContentLoaded',function(){if(!bodyRun())ensure();});")
            append("window.addEventListener('load',function(){if(!bodyRun())ensure();});")
            append("}")
            append("}catch(e){}})();")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun createPage(): WebView {
        val web = WebView(this)
        web.setBackgroundColor(PAPER)
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            // Keep the site's own light palette regardless of system dark mode / theme.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                forceDark = WebSettings.FORCE_DARK_OFF
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                setAlgorithmicDarkeningAllowed(false)
            }
            val shellVersion =
                runCatching { packageManager.getPackageInfo(packageName, 0).versionName }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: "1.3"
            userAgentString = "${userAgentString} iCityAndroidShell/$shellVersion"
        }
        documentStartSkin =
            skinScript.isNotEmpty() &&
                WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(web, skinScript, setOf("*"))
                    true
                }.getOrDefault(false)
        web.webViewClient =
            object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest,
                ): Boolean {
                    val uri = request.url
                    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return true
                    if (scheme == "http" || scheme == "https") {
                        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
                        if (isInternalHost(host)) {
                            // fragment-only jumps (e.g. comment anchors) never load a page
                            val loadsDocument = !isSameDocument(view.url, uri)
                            if (request.isForMainFrame && loadsDocument) startLoading()
                            if (scheme == "http") {
                                view.loadUrl(
                                    uri.buildUpon().scheme("https").build().toString()
                                )
                                return true
                            }
                            return false
                        }
                        openExternal(uri)
                        return true
                    }
                    if (scheme in BLOCKED_SCHEMES) return true
                    if (request.isForMainFrame && request.hasGesture()) openExternal(uri)
                    return true
                }

                override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                    failedMainFrame = false
                    navInFlight = true
                    navCommitted = false
                    if (url != null && url.startsWith("http")) {
                        lastUrl = url
                        loading.begin()
                    }
                    armTimeout(view)
                }

                override fun onPageCommitVisible(view: WebView, url: String?) {
                    if (url == null || !url.startsWith("http")) return
                    // The new document has painted. If the load event is still being held up by
                    // slow subresources, finish the bar shortly instead of creeping on the old
                    // progress and risking a timeout panel over a page the user can already use.
                    navCommitted = true
                    scheduleCommitFinish(view)
                    if (documentStartSkin) {
                        // style was installed at document start; confirm it landed (a history
                        // navigation can restore a document without re-running start scripts)
                        ensureSkin(view)
                    } else {
                        // legacy fallback: inject early for looks, release splash only in onPageFinished
                        injectSkin(view, scheduleReady = false)
                    }
                }

                override fun doUpdateVisitedHistory(
                    view: WebView,
                    url: String?,
                    isReload: Boolean,
                ) {
                    if (url != null && url.startsWith("http")) {
                        if (!navInFlight) {
                            // The site swaps pages in place (Turbolinks / history.pushState):
                            // WebView fires no page callbacks for it. Any bar or timeout left
                            // over from an earlier navigation belongs to a document that is
                            // already gone — settle it instead of letting it creep or fail.
                            settleStaleNavigation()
                        }
                        lastUrl = url
                    }
                    updateBackState()
                }

                override fun onPageFinished(view: WebView, url: String?) {
                    disarmTimeout()
                    cancelCommitFinish()
                    navInFlight = false
                    pull.isRefreshing = false
                    if (!failedMainFrame) loading.complete()
                    if (documentStartSkin) {
                        ensureSkin(view)
                    } else {
                        injectSkin(view)
                    }
                    updateBackState()
                }

                override fun onReceivedError(
                    view: WebView,
                    request: WebResourceRequest,
                    error: WebResourceError,
                ) {
                    if (!request.isForMainFrame) return
                    if (request.url.scheme !in HTTP_SCHEMES) return
                    val kind =
                        if (error.errorCode == ERROR_TIMEOUT) Failure.TIMEOUT else Failure.OFFLINE
                    failMainFrame(kind, retryTarget(request))
                }

                override fun onReceivedHttpError(
                    view: WebView,
                    request: WebResourceRequest,
                    errorResponse: WebResourceResponse,
                ) {
                    if (!request.isForMainFrame) return
                    if (errorResponse.statusCode < 500) return
                    failMainFrame(Failure.SERVER, retryTarget(request))
                }

                override fun onReceivedSslError(
                    view: WebView,
                    handler: SslErrorHandler,
                    error: android.net.http.SslError,
                ) {
                    handler.cancel()
                    failMainFrame(Failure.SECURE, lastUrl)
                }

                override fun onRenderProcessGone(
                    view: WebView,
                    detail: RenderProcessGoneDetail,
                ): Boolean {
                    if (view !== page) return true
                    if (recovering) return true
                    recovering = true
                    replacePage(lastUrl)
                    recovering = false
                    Toast.makeText(this@MainActivity, "页面已恢复", Toast.LENGTH_SHORT).show()
                    return true
                }
            }

        web.webChromeClient =
            object : WebChromeClient() {
                override fun onProgressChanged(view: WebView, progress: Int) {
                    if (errorView == null) loading.advance(progress) else loading.cancel()
                }

                override fun onShowFileChooser(
                    view: WebView,
                    callback: ValueCallback<Array<Uri>>,
                    params: FileChooserParams,
                ): Boolean {
                    if (fileCallback != null) {
                        callback.onReceiveValue(null)
                        return true
                    }
                    fileCallback = callback
                    try {
                        val intent = params.createIntent()
                        if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                        startActivityForResult(intent, PICK_FILE)
                    } catch (_: ActivityNotFoundException) {
                        finishSelection(null)
                    }
                    return true
                }

                override fun onGeolocationPermissionsShowPrompt(
                    origin: String,
                    callback: GeolocationPermissions.Callback,
                ) {
                    // The site's web version does not use location; never grant it.
                    callback.invoke(origin, false, false)
                }
            }

        web.setDownloadListener(
            DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                startDownload(url, userAgent, contentDisposition, mimeType)
            }
        )
        return web
    }

    private fun mountPage() {
        pull =
            SwipeRefreshLayout(this).apply {
                setColorSchemeColors(BLUE)
                setProgressBackgroundColorSchemeColor(Color.WHITE)
                setOnRefreshListener { reloadFromPull() }
                setOnChildScrollUpCallback { _, _ -> ::page.isInitialized && page.scrollY > 0 }
                setBackgroundColor(PAPER)
            }
        page = createPage()
        pull.addView(page, android.view.ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(pull, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.bringChildToFront(loading)
        errorView?.let { root.bringChildToFront(it) }
    }

    private fun replacePage(url: String) {
        disarmTimeout()
        cancelCommitFinish()
        navInFlight = false
        navCommitted = false
        dismissFailure()
        val old = pull
        root.removeView(old)
        runCatching {
            old.removeView(page)
            page.destroy()
        }
        failedMainFrame = false
        loading.cancel()
        mountPage()
        startLoading()
        page.loadUrl(url)
    }

    private fun reloadFromPull() {
        if (failedMainFrame) {
            pull.isRefreshing = false
            return
        }
        startLoading()
        page.reload()
    }

    private fun injectSkin(view: WebView, scheduleReady: Boolean = true) {
        if (skinScript.isEmpty()) {
            if (scheduleReady) schedulePageReady()
            return
        }
        view.evaluateJavascript(skinScript) { if (scheduleReady) schedulePageReady() }
    }

    /** Re-checks that the skin really is in this document; injects it if the start script was skipped. */
    private fun ensureSkin(view: WebView) {
        view.evaluateJavascript(
            "(function(){try{return !!(document.getElementById('icity-skin')" +
                "&&document.documentElement.classList.contains('icity-app'));}catch(e){return false;}})()"
        ) { result ->
            if (result == "true") schedulePageReady() else injectSkin(view)
        }
    }

    private fun armTimeout(target: WebView, delayMs: Long = LOAD_TIMEOUT_MS) {
        disarmTimeout()
        val runnable =
            Runnable {
                timeout = null
                if (page === target && !failedMainFrame && !recovering) {
                    target.stopLoading()
                    if (navCommitted) {
                        // A page is already on screen; only a straggling subresource is
                        // outstanding. Stop waiting quietly — never cover a visible page with
                        // an error screen just because an image or script is slow.
                        loading.cancel()
                    } else {
                        failMainFrame(Failure.TIMEOUT, target.url ?: lastUrl)
                    }
                }
            }
        timeout = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private fun disarmTimeout() {
        timeout?.let(handler::removeCallbacks)
        timeout = null
    }

    /**
     * Once the new document has painted, the bar should not wait indefinitely for every last
     * subresource (onPageFinished waits for them all). Give the load event a short grace period,
     * then close the bar; a late onPageFinished / timeout afterwards is harmless.
     */
    private fun scheduleCommitFinish(target: WebView) {
        cancelCommitFinish()
        val runnable =
            Runnable {
                commitFinish = null
                if (page === target && !failedMainFrame && !recovering && loading.isActive) {
                    loading.complete()
                }
            }
        commitFinish = runnable
        handler.postDelayed(runnable, COMMIT_SETTLE_MS)
    }

    private fun cancelCommitFinish() {
        commitFinish?.let(handler::removeCallbacks)
        commitFinish = null
    }

    /**
     * A same-document navigation (Turbolinks page swap, history.pushState, popstate) finished
     * without WebView page callbacks: drop the bar and any timer from the previous document.
     */
    private fun settleStaleNavigation() {
        cancelCommitFinish()
        disarmTimeout()
        navCommitted = false
        if (::loading.isInitialized && loading.isActive) loading.cancel()
    }

    private fun retryTarget(request: WebResourceRequest): String =
        if (request.method.equals("GET", ignoreCase = true)) request.url.toString() else HOME

    private fun failMainFrame(kind: Failure, retryUrl: String) {
        disarmTimeout()
        cancelCommitFinish()
        navInFlight = false
        navCommitted = false
        failedMainFrame = true
        if (::pull.isInitialized) pull.isRefreshing = false
        showFailure(kind, retryUrl)
    }

    private fun showFailure(kind: Failure, retryUrl: String) {
        dismissFailure()
        cancelCommitFinish()
        navInFlight = false
        navCommitted = false
        allowPageReady()
        loading.cancel()
        if (::page.isInitialized) {
            page.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        val panel =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setBackgroundColor(PAPER)
                isClickable = true
                setPadding(dp(36), dp(24), dp(36), dp(24))
            }
        panel.addView(
            ImageView(this).apply {
                setImageResource(R.drawable.ic_splash_logo)
                contentDescription = "iCity"
            },
            LinearLayout.LayoutParams(dp(84), dp(84)),
        )
        panel.addView(
            TextView(this).apply {
                text = kind.title
                textSize = 17f
                setTextColor(INK)
                gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(0, dp(18), 0, 0)
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        panel.addView(
            TextView(this).apply {
                text = kind.body
                textSize = 14f
                setTextColor(MUTED)
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.3f)
                setPadding(0, dp(8), 0, 0)
            },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT),
        )
        panel.addView(
            pillButton("重新加载") {
                dismissFailure()
                if (::page.isInitialized) {
                    startLoading()
                    page.loadUrl(retryUrl)
                }
            },
            LinearLayout.LayoutParams(dp(196), dp(48)).apply { topMargin = dp(22) },
        )
        if (retryUrl != HOME) {
            panel.addView(
                textButton("回到首页") {
                    dismissFailure()
                    if (::page.isInitialized) {
                        startLoading()
                        page.loadUrl(HOME)
                    }
                },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
                    topMargin = dp(6)
                },
            )
        }
        errorView = panel
        root.addView(panel, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun dismissFailure() {
        errorView?.let(root::removeView)
        errorView = null
        if (::page.isInitialized) {
            page.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        }
    }

    private fun pillButton(label: String, onClick: () -> Unit): Button {
        val fill =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(BLUE)
            }
        val pressed = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(BLUE_PRESSED) }
        val states =
            android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), pressed)
                addState(intArrayOf(), fill)
            }
        val ripple = RippleDrawable(ColorStateList.valueOf(Color.argb(48, 255, 255, 255)), states, null)
        return Button(this).apply {
            text = label
            textSize = 16f
            isAllCaps = false
            letterSpacing = 0.03f
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            stateListAnimator = null
            minimumHeight = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            background = ripple
            setOnClickListener { onClick() }
        }
    }

    private fun textButton(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(BLUE)
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background =
                RippleDrawable(ColorStateList.valueOf(Color.argb(28, 61, 127, 211)), null, null)
            setOnClickListener { onClick() }
        }

    private fun startDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
    ) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            Toast.makeText(this, "暂不支持下载此链接", Toast.LENGTH_SHORT).show()
            return
        }
        // the tap that started this download is not a page navigation
        if (::loading.isInitialized) loading.cancel()
        try {
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val request =
                DownloadManager.Request(Uri.parse(url)).apply {
                    if (!mimeType.isNullOrEmpty()) setMimeType(mimeType)
                    CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                    if (!userAgent.isNullOrEmpty()) addRequestHeader("User-Agent", userAgent)
                    setTitle(fileName)
                    setNotificationVisibility(
                        DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                    )
                    if (Build.VERSION.SDK_INT >= 29) {
                        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                    } else {
                        setDestinationInExternalFilesDir(
                            this@MainActivity,
                            Environment.DIRECTORY_DOWNLOADS,
                            fileName,
                        )
                    }
                }
            (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            Toast.makeText(this, "已开始下载：$fileName", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "暂时无法下载这个文件", Toast.LENGTH_SHORT).show()
        }
    }

    private fun isSameDocument(from: String?, to: Uri): Boolean {
        if (from.isNullOrEmpty()) return false
        val a = Uri.parse(from)
        return a.scheme == to.scheme &&
            a.host == to.host &&
            a.port == to.port &&
            a.path == to.path &&
            a.query == to.query
    }

    private fun isInternalHost(host: String): Boolean =
        host == "icity.ly" || host.endsWith(".icity.ly")

    private fun openExternal(uri: Uri) {
        val target =
            if (uri.scheme.equals("http", ignoreCase = true))
                uri.buildUpon().scheme("https").build()
            else uri
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, target).addCategory(Intent.CATEGORY_BROWSABLE)
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "没有可打开此链接的应用", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun fitSystemBars() {
        window.statusBarColor = PAPER
        window.navigationBarColor = PAPER
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            root.setOnApplyWindowInsetsListener { view, insets ->
                val bars =
                    insets.getInsets(
                        WindowInsets.Type.systemBars() or
                            WindowInsets.Type.ime() or
                            WindowInsets.Type.displayCutout()
                    )
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
            root.requestApplyInsets()
        }
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value + 0.5f).toInt()

    private fun updateBackState() {
        modernBack?.setEnabled(sheet != null || (::page.isInitialized && page.canGoBack()))
    }

    private fun onBackRequested() {
        val panel = sheet
        if (panel != null) {
            panel.pressBack()
            return
        }
        if (::page.isInitialized && page.canGoBack()) {
            dismissFailure()
            startLoading()
            page.goBack()
        } else {
            finish()
        }
    }

    @Deprecated("Android 13 and above use OnBackInvokedDispatcher")
    override fun onBackPressed() {
        val panel = sheet
        if (panel != null) {
            panel.pressBack()
            return
        }
        if (::page.isInitialized && page.canGoBack()) {
            dismissFailure()
            startLoading()
            page.goBack()
        } else {
            super.onBackPressed()
        }
    }

    private fun finishSelection(uris: Array<Uri>?) {
        val callback = fileCallback
        fileCallback = null
        callback?.onReceiveValue(uris)
    }

    @Deprecated("Framework activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_FILE) return
        val clips = data?.clipData
        val selected =
            when {
                resultCode != RESULT_OK -> null
                clips != null ->
                    (0 until clips.itemCount).mapNotNull { clips.getItemAt(it).uri }.toTypedArray()
                else -> WebChromeClient.FileChooserParams.parseResult(resultCode, data)
            }
        val cleaned =
            selected
                ?.filter { it.scheme == "content" }
                ?.distinct()
                ?.takeIf { it.isNotEmpty() }
                ?.toTypedArray()
        if (cleaned == null) {
            finishSelection(null)
        } else {
            onFilesPicked(cleaned)
        }
    }

    /**
     * Picked files go through the converter only when they need it; everything else is handed
     * straight to WebView exactly as before. A queue keeps multi-select working when several
     * images are chosen at once.
     */
    private fun onFilesPicked(uris: Array<Uri>) {
        cancelCompress = false
        pendingPicks.clear()
        resolvedPicks.clear()
        pendingPicks.addAll(uris)
        stepPicks()
    }

    private fun stepPicks() {
        if (pendingPicks.isEmpty()) {
            val done = resolvedPicks.toTypedArray()
            finishSelection(if (done.isEmpty()) null else done)
            return
        }
        val uri = pendingPicks.removeFirst()
        val app = applicationContext
        uploadIo.execute {
            val src = runCatching { ImageCompressor.inspect(app, uri) }.getOrNull()
            val needs = src != null && ImageCompressor.needsWork(src)
            val thumb = if (needs) ImageCompressor.thumbnail(app, uri) else null
            runOnUiThread {
                if (isFinishing || isDestroyed || fileCallback == null) return@runOnUiThread
                if (src == null || !needs) {
                    resolvedPicks.add(uri)
                    stepPicks()
                } else {
                    showCompressSheet(src, thumb)
                }
            }
        }
    }

    private fun showCompressSheet(src: ImageCompressor.Source, thumb: Bitmap?) {
        val panel =
            CompressSheet(
                activity = this,
                source = src,
                thumb = thumb,
                onCancel = {
                    cancelCompress = true
                    sheet = null
                    pendingPicks.clear()
                    resolvedPicks.clear()
                    updateBackState()
                    finishSelection(null)
                },
                onConfirm = { format -> compressAndSend(src, format) },
            )
        sheet = panel
        panel.attachTo(findViewById(android.R.id.content))
        updateBackState()
    }

    private fun compressAndSend(src: ImageCompressor.Source, format: ImageCompressor.OutFormat) {
        val panel = sheet ?: return
        cancelCompress = false
        val app = applicationContext
        uploadIo.execute {
            var last = -1
            val out =
                try {
                    ImageCompressor.compress(app, src, format, ImageCompressor.TARGET_BYTES) { pct ->
                        if (!cancelCompress && pct >= last + 4) {
                            last = pct
                            runOnUiThread {
                                if (!cancelCompress && sheet === panel) panel.setProgress(pct)
                            }
                        }
                    }
                } catch (_: Throwable) {
                    null
                }
            runOnUiThread {
                if (cancelCompress || sheet !== panel) {
                    out?.file?.delete()
                    return@runOnUiThread
                }
                if (out == null) {
                    panel.showFailure(
                        if (format == ImageCompressor.OutFormat.PNG) {
                            "PNG 无法压到 5MB 以下，建议改用 JPG 再试一次。"
                        } else {
                            "这张图片无法压缩，请换一张图片重试。"
                        }
                    )
                    return@runOnUiThread
                }
                val uri =
                    try {
                        FileProvider.getUriForFile(app, "${packageName}.uploads", out.file)
                    } catch (_: Throwable) {
                        null
                    }
                if (uri == null) {
                    out.file.delete()
                    panel.showFailure("无法准备压缩后的文件，请重试。")
                    return@runOnUiThread
                }
                resolvedPicks.add(uri)
                val label = out.format.label
                val msg =
                    if (out.bytes < src.size) {
                        "已压缩为 $label（${ImageCompressor.formatBytes(out.bytes)} · ${out.width}×${out.height}）"
                    } else {
                        "已转换为 $label（${ImageCompressor.formatBytes(out.bytes)}）"
                    }
                Toast.makeText(app, msg, Toast.LENGTH_SHORT).show()
                closeSheet { stepPicks() }
            }
        }
    }

    private fun closeSheet(then: () -> Unit) {
        val panel = sheet
        sheet = null
        updateBackState()
        if (panel == null) {
            then()
            return
        }
        panel.dismissNow { then() }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("lastUrl", lastUrl)
        val history = Bundle()
        if (::page.isInitialized && page.saveState(history) != null) {
            val parcel = android.os.Parcel.obtain()
            try {
                parcel.writeBundle(history)
                if (parcel.dataSize() <= 256 * 1024) out.putBundle("history", history)
            } finally {
                parcel.recycle()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if (::page.isInitialized) page.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (::page.isInitialized) page.onResume()
    }

    override fun onStop() {
        super.onStop()
        CookieManager.getInstance().flush()
    }

    override fun onDestroy() {
        disband()
        super.onDestroy()
    }

    private fun disband() {
        handler.removeCallbacksAndMessages(null)
        timeout = null
        commitFinish = null
        navInFlight = false
        navCommitted = false
        modernBack?.setEnabled(false)
        cancelCompress = true
        sheet?.detachNow()
        sheet = null
        pendingPicks.clear()
        resolvedPicks.clear()
        uploadIo.shutdownNow()
        finishSelection(null)
        if (::page.isInitialized) {
            runCatching {
                pull.removeView(page)
                root.removeView(pull)
                page.destroy()
            }
        }
    }

    @TargetApi(33)
    private class ModernBack(activity: Activity, back: () -> Unit) {
        private val dispatcher = activity.onBackInvokedDispatcher
        private val callback = OnBackInvokedCallback { back() }
        private var enabled = false

        fun setEnabled(value: Boolean) {
            if (enabled == value) return
            if (value)
                dispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    callback,
                )
            else dispatcher.unregisterOnBackInvokedCallback(callback)
            enabled = value
        }
    }

    private enum class Failure(val title: String, val body: String) {
        OFFLINE("无法连接到 iCity", "请检查网络连接后重试。"),
        TIMEOUT("加载时间过长", "网络似乎不太稳定，请稍后重试。"),
        SERVER("iCity 暂时不可用", "服务器没有响应，请稍后重试。"),
        SECURE("安全连接失败", "无法验证与 iCity 的安全连接，已中断加载。"),
    }

    companion object {
        private val HTTP_SCHEMES = setOf("http", "https")
        private val BLOCKED_SCHEMES =
            setOf("file", "content", "javascript", "data", "about", "intent", "blob")
    }
}

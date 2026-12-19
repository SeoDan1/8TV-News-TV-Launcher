package com.example.eighttvlauncher

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.URL
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class MainActivity : Activity() {

    companion object {
        const val EXTRA_FROM_BOOT = "from_boot"
    }

    private val logTag = "8TVLauncher"
    private val channelId = "UCJZTvwnKU0PBH4dhDJkFyZw"
    private val livePageUrl = "https://www.youtube.com/channel/$channelId/live"
    private val fallbackUrl = "https://www.youtube.com/channel/$channelId/streams"
    private val embedOrigin = "https://seodan1.github.io"

    private val malaysiaTz = TimeZone.getTimeZone("Asia/Kuala_Lumpur")
    private val cutoffHourMyt = 20 // 8:00 PM MYT
    private val fetchTimeoutMs = 7_000L
    private val retryIntervalMs = 15_000L
    private val bootWifiRetryMs = 10_000L
    private val maxBootWifiRetries = 3

    private val canonicalRegex = Regex(
        """<link\s+rel="canonical"\s+href="https://www\.youtube\.com/watch\?v=([a-zA-Z0-9_-]{11})["']"""
    )
    private val ogUrlRegex = Regex(
        """<meta\s+property="og:url"\s+content="https://www\.youtube\.com/watch\?v=([a-zA-Z0-9_-]{11})["']"""
    )
    private val redirectVideoIdRegex = Regex("""[?&]v=([a-zA-Z0-9_-]{11})""")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val checkAttempt = AtomicInteger(0)
    private val hasOpenedExternal = AtomicBoolean(false)

    @Volatile
    private var activeConn: HttpURLConnection? = null
    @Volatile
    private var currentVideoId: String? = null

    private var fromBoot = false
    private var bootWifiRetries = 0
    private var isResumed = false

    private var activeTimeout: Runnable? = null
    private var activeRetry: Runnable? = null
    private var activeCountdown: Runnable? = null

    private var rootLayout: FrameLayout? = null
    private var waitingContainer: LinearLayout? = null
    private var statusView: TextView? = null
    private var detailView: TextView? = null
    private var checkNowBtn: Button? = null
    private var playerContainer: FrameLayout? = null
    private var webView: WebView? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private data class FetchResult(
        val videoId: String?,
        val reason: String,
        val isNetworkError: Boolean = false
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {
            fromBoot = intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) ?: false
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            val root = FrameLayout(this).apply {
                setBackgroundColor(Color.parseColor("#141824"))
            }
            rootLayout = root

            val waiting = buildWaitingContainer()
            waitingContainer = waiting
            root.addView(
                waiting,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )

            setContentView(root)
            // Defer fullscreen until after setContentView and view attachment
            window.decorView.post { enterFullscreen() }
        } catch (t: Throwable) {
            Log.e(logTag, "Fatal error in onCreate", t)
            showFatalError(t)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            if (intent.getBooleanExtra(EXTRA_FROM_BOOT, false)) {
                fromBoot = true
                bootWifiRetries = 0
            }
        }
    }

    private fun buildWaitingContainer(): LinearLayout {
        val pad = dp(32)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(pad, pad, pad, pad)
        }

        val status = TextView(this).apply {
            text = "Connecting to 8TV Mandarin News..."
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        val detail = TextView(this).apply {
            text = "Waiting for stream check..."
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#B8C0D4"))
            setPadding(0, dp(10), 0, dp(24))
        }

        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val retryBtn = createPillButton("Check Now") {
            bootWifiRetries = 0
            startLiveCheck()
        }
        val openBtn = createPillButton("Open in YouTube") {
            val targetUrl = currentVideoId?.let {
                "https://www.youtube.com/watch?v=$it"
            } ?: fallbackUrl
            openInYouTubeAndFinish(targetUrl)
        }
        val btnParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            setMargins(dp(8), dp(4), dp(8), dp(4))
        }
        buttonRow.addView(retryBtn, btnParams)
        buttonRow.addView(openBtn, btnParams)

        column.addView(status)
        column.addView(detail)
        column.addView(buttonRow)

        statusView = status
        detailView = detail
        checkNowBtn = retryBtn
        return column
    }

    private fun ensureWaitingUiVisible(title: String, detail: String) {
        val root = rootLayout ?: return
        val waiting = waitingContainer ?: return
        if (waiting.parent == null) {
            root.removeAllViews()
            root.setBackgroundColor(Color.parseColor("#141824"))
            root.addView(
                waiting,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            checkNowBtn?.requestFocus()
        }
        statusView?.text = title
        detailView?.text = detail
    }

    private fun startLiveCheck() {
        if (hasOpenedExternal.get() || isFinishing || isDestroyed) return

        cancelScheduledWork()
        disconnectActiveConnectionAsync()
        destroyWebView()
        currentVideoId = null

        val attempt = checkAttempt.incrementAndGet()
        ensureWaitingUiVisible(
            title = "Checking 8TV Mandarin News...",
            detail = "Current time (MYT): ${currentTimeMyt()}"
        )

        val timeout = Runnable {
            if (checkAttempt.get() != attempt || !isResumed || isFinishing || isDestroyed) {
                return@Runnable
            }
            checkAttempt.incrementAndGet()
            Log.w(logTag, "Hard timeout hit after 7s")
            disconnectActiveConnectionAsync()
            handleNoStream(reason = "Timed out finding live link", isNetworkError = true)
        }
        activeTimeout = timeout
        mainHandler.postDelayed(timeout, fetchTimeoutMs)

        thread(isDaemon = true) {
            val result = fetchCurrentLiveVideoId(attempt)
            runOnUiThread {
                if (checkAttempt.get() != attempt || !isResumed || isFinishing || isDestroyed) {
                    return@runOnUiThread
                }
                cancelTimeoutOnly()

                if (result.videoId != null) {
                    currentVideoId = result.videoId
                    startWebViewPlayer(result.videoId)
                } else {
                    Log.w(logTag, "No live video: ${result.reason}")
                    handleNoStream(reason = result.reason, isNetworkError = result.isNetworkError)
                }
            }
        }
    }

    private fun handleNoStream(reason: String, isNetworkError: Boolean) {
        if (hasOpenedExternal.get() || !isResumed || isFinishing || isDestroyed) return

        val after8Pm = isAfter8PmMyt()
        if (after8Pm) {
            // Give a cold-booted TV up to 3 quick retries if Wi-Fi is still connecting
            if (fromBoot && isNetworkError && bootWifiRetries < maxBootWifiRetries) {
                bootWifiRetries += 1
                scheduleRetry(
                    title = "Waiting for TV network ($bootWifiRetries/$maxBootWifiRetries)...",
                    reason = reason,
                    delayMs = bootWifiRetryMs,
                    redirectNote = "Will redirect to YouTube if still unavailable"
                )
                return
            }

            openInYouTubeAndFinish(
                url = fallbackUrl,
                toastMessage = "$reason — opening 8TV News channel."
            )
            return
        }

        // Before 8:00 PM MYT: never redirect, keep refreshing every 15 seconds
        scheduleRetry(
            title = "Waiting for 8TV Mandarin News livestream...",
            reason = reason,
            delayMs = retryIntervalMs,
            redirectNote = "Starts at 8:00 PM MYT (no redirect before 8:00 PM)"
        )
    }

    private fun scheduleRetry(
        title: String,
        reason: String,
        delayMs: Long,
        redirectNote: String
    ) {
        cancelScheduledWork()
        val targetMs = System.currentTimeMillis() + delayMs

        val countdown = object : Runnable {
            override fun run() {
                if (!isResumed || hasOpenedExternal.get() || isFinishing || isDestroyed) return
                val remainingMs = targetMs - System.currentTimeMillis()
                val secs = if (remainingMs > 0) ((remainingMs + 999L) / 1000L) else 0L
                ensureWaitingUiVisible(
                    title = title,
                    detail = "$reason\n$redirectNote\nTime: ${currentTimeMyt()}  •  Retrying in ${secs}s..."
                )
                if (remainingMs > 0) {
                    mainHandler.postDelayed(this, 1_000L)
                }
            }
        }
        activeCountdown = countdown
        countdown.run()

        val retry = Runnable {
            if (isResumed && !hasOpenedExternal.get() && !isFinishing && !isDestroyed) {
                startLiveCheck()
            }
        }
        activeRetry = retry
        mainHandler.postDelayed(retry, delayMs)
    }

    private fun isAfter8PmMyt(): Boolean {
        val cal = Calendar.getInstance(malaysiaTz)
        return cal.get(Calendar.HOUR_OF_DAY) >= cutoffHourMyt
    }

    private fun currentTimeMyt(): String {
        val fmt = SimpleDateFormat("h:mm:ss a", Locale.US)
        fmt.timeZone = malaysiaTz
        return fmt.format(Date())
    }

    private fun showFatalError(t: Throwable) {
        try {
            val pad = dp(20)
            val tv = TextView(this).apply {
                text = "Launch error:\n\n${Log.getStackTraceString(t)}"
                textSize = 13f
                setTextColor(Color.WHITE)
                setPadding(pad, pad, pad, pad)
                setTextIsSelectable(true)
            }
            val scroll = ScrollView(this).apply {
                setBackgroundColor(Color.parseColor("#141824"))
                addView(tv)
            }
            setContentView(scroll)
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun startWebViewPlayer(videoId: String) {
        val root = rootLayout ?: return
        statusView?.text = "Loading player..."

        var createdWebView: WebView? = null
        try {
            val container = FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
            }

            val wv = WebView(this).apply {
                setBackgroundColor(Color.BLACK)
                isFocusable = true
                isFocusableInTouchMode = true

                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                settings.loadWithOverviewMode = true
                settings.useWideViewPort = true

                try {
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(this, true)
                } catch (t: Throwable) {
                    Log.w(logTag, "CookieManager init skipped", t)
                }

                addJavascriptInterface(PlayerBridge(videoId), "AndroidBridge")

                webChromeClient = object : WebChromeClient() {
                    override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                        val host = rootLayout
                        if (view == null || host == null || customView != null) {
                            callback?.onCustomViewHidden()
                            return
                        }
                        customView = view
                        customViewCallback = callback
                        playerContainer?.visibility = View.GONE
                        host.addView(
                            view,
                            FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                        window.decorView.post { enterFullscreen() }
                    }

                    override fun onHideCustomView() {
                        hideCustomView()
                    }
                }

                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean {
                        val target = request?.url?.toString() ?: return false
                        return handleExternalNavigation(target)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                        return if (url != null) handleExternalNavigation(url) else false
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && request?.isForMainFrame == true) {
                            val desc = error?.description?.toString() ?: "WebView error"
                            Log.e(logTag, "Main-frame WebView error: $desc")
                            if (currentVideoId != videoId) return
                            if (isAfter8PmMyt()) {
                                openInYouTubeAndFinish(
                                    url = "https://www.youtube.com/watch?v=$videoId",
                                    toastMessage = "Player error — opening YouTube app."
                                )
                            } else {
                                destroyWebView()
                                currentVideoId = null
                                handleNoStream("Player error: $desc", isNetworkError = true)
                            }
                        }
                    }
                }
            }
            createdWebView = wv

            val fallbackBtn = createPillButton("Open in YouTube") {
                val targetUrl = currentVideoId?.let {
                    "https://www.youtube.com/watch?v=$it"
                } ?: fallbackUrl
                openInYouTubeAndFinish(targetUrl)
            }

            container.addView(
                wv,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            container.addView(
                fallbackBtn,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                ).apply {
                    setMargins(dp(16), dp(16), dp(16), dp(16))
                }
            )

            wv.loadDataWithBaseURL(
                "$embedOrigin/",
                buildEmbedHtml(videoId),
                "text/html",
                "utf-8",
                null
            )

            root.removeAllViews()
            root.setBackgroundColor(Color.BLACK)
            root.addView(
                container,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )

            playerContainer = container
            webView = wv
            wv.requestFocus()
            window.decorView.post { enterFullscreen() }
        } catch (t: Throwable) {
            Log.e(logTag, "WebView init failed", t)
            try {
                createdWebView?.destroy()
            } catch (_: Throwable) {
            }
            if (isAfter8PmMyt()) {
                openInYouTubeAndFinish(
                    url = "https://www.youtube.com/watch?v=$videoId",
                    toastMessage = "WebView failed (${t.javaClass.simpleName}) — opening YouTube."
                )
            } else {
                handleNoStream("WebView failed (${t.javaClass.simpleName})", isNetworkError = false)
            }
        }
    }

    private fun buildEmbedHtml(videoId: String): String {
        val encodedOrigin = Uri.encode(embedOrigin)
        return """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
              <meta name="referrer" content="strict-origin-when-cross-origin">
              <style>
                html, body {
                  margin: 0;
                  padding: 0;
                  width: 100%;
                  height: 100%;
                  background: #000000;
                  overflow: hidden;
                }
                #player {
                  position: fixed;
                  top: 0;
                  left: 0;
                  width: 100%;
                  height: 100%;
                  border: 0;
                }
              </style>
            </head>
            <body>
              <iframe
                id="player"
                src="https://www.youtube.com/embed/$videoId?enablejsapi=1&amp;autoplay=1&amp;playsinline=1&amp;rel=0&amp;origin=$encodedOrigin"
                title="8TV Mandarin News Live"
                allow="autoplay; encrypted-media; fullscreen; picture-in-picture"
                referrerpolicy="strict-origin-when-cross-origin"
                allowfullscreen>
              </iframe>
              <script src="https://www.youtube.com/iframe_api"></script>
              <script>
                var ytPlayer = null;
                function onYouTubeIframeAPIReady() {
                  ytPlayer = new YT.Player('player', {
                    events: {
                      onReady: function(event) {
                        try { event.target.playVideo(); } catch (e) {}
                        if (window.AndroidBridge) { window.AndroidBridge.onPlayerReady(); }
                      },
                      onError: function(event) {
                        if (window.AndroidBridge) { window.AndroidBridge.onPlayerError(event.data); }
                      }
                    }
                  });
                }
              </script>
            </body>
            </html>
        """.trimIndent()
    }

    private inner class PlayerBridge(private val videoId: String) {
        @JavascriptInterface
        fun onPlayerReady() {
            Log.d(logTag, "YouTube IFrame player ready for videoId=$videoId")
        }

        @JavascriptInterface
        fun onPlayerError(code: Int) {
            Log.w(logTag, "YouTube IFrame player error code=$code")
            runOnUiThread {
                if (isFinishing || isDestroyed || currentVideoId != videoId) return@runOnUiThread
                val reason = when (code) {
                    101, 150 -> "Embed disabled by channel (error $code)"
                    153 -> "Embed rejected (error 153)"
                    100 -> "Stream unavailable (error 100)"
                    else -> "Player error $code"
                }
                if (isAfter8PmMyt()) {
                    openInYouTubeAndFinish(
                        url = "https://www.youtube.com/watch?v=$videoId",
                        toastMessage = "$reason — opening YouTube app."
                    )
                } else {
                    destroyWebView()
                    currentVideoId = null
                    handleNoStream(reason, isNetworkError = false)
                }
            }
        }
    }

    private fun handleExternalNavigation(url: String): Boolean {
        val uri = Uri.parse(url)
        val host = uri.host?.lowercase() ?: ""
        val path = uri.path ?: ""
        if (host == "seodan1.github.io") return false
        if (host.endsWith("youtube.com") && path.startsWith("/embed/")) return false
        if (host.endsWith("youtube-nocookie.com") && path.startsWith("/embed/")) return false
        if (host.contains("youtube.com") || host == "youtu.be" || url.startsWith("vnd.youtube:")) {
            openInYouTubeAndFinish(url)
            return true
        }
        return false
    }

    private fun hideCustomView() {
        val view = customView ?: return
        rootLayout?.removeView(view)
        customView = null
        playerContainer?.visibility = View.VISIBLE
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        window.decorView.post { enterFullscreen() }
    }

    private fun enterFullscreen() {
        if (isFinishing || isDestroyed) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.setDecorFitsSystemWindows(false)
                window.insetsController?.let { controller ->
                    controller.hide(
                        WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
                    )
                    controller.systemBarsBehavior =
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
            }
        } catch (t: Throwable) {
            Log.w(logTag, "Fullscreen skipped", t)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            window.decorView.post { enterFullscreen() }
        }
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        webView?.onResume()
        window.decorView.post { enterFullscreen() }
        if (webView == null && !hasOpenedExternal.get()) {
            startLiveCheck()
        }
    }

    override fun onPause() {
        isResumed = false
        webView?.onPause()
        if (webView == null) {
            checkAttempt.incrementAndGet()
            cancelScheduledWork()
            disconnectActiveConnectionAsync()
        }
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (customView != null) {
            hideCustomView()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onDestroy() {
        isResumed = false
        checkAttempt.incrementAndGet()
        hasOpenedExternal.set(true)
        cancelScheduledWork()
        disconnectActiveConnectionAsync()
        destroyWebView()
        super.onDestroy()
    }

    private fun cancelTimeoutOnly() {
        activeTimeout?.let { mainHandler.removeCallbacks(it) }
        activeTimeout = null
    }

    private fun cancelScheduledWork() {
        cancelTimeoutOnly()
        activeRetry?.let { mainHandler.removeCallbacks(it) }
        activeRetry = null
        activeCountdown?.let { mainHandler.removeCallbacks(it) }
        activeCountdown = null
    }

    private fun destroyWebView() {
        val wv = webView ?: return
        webView = null
        playerContainer = null
        try {
            hideCustomView()
            wv.stopLoading()
            wv.loadUrl("about:blank")
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.destroy()
        } catch (_: Throwable) {
        }
    }

    private fun disconnectActiveConnectionAsync() {
        val conn = activeConn ?: return
        activeConn = null
        thread(isDaemon = true) {
            try {
                conn.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun createPillButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            isFocusable = true
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            applyButtonStyle(this, false)
            setOnFocusChangeListener { v, hasFocus ->
                applyButtonStyle(v as Button, hasFocus)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun applyButtonStyle(button: Button, focused: Boolean) {
        val drawable = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            if (focused) {
                setColor(Color.parseColor("#E50914"))
                setStroke(dp(2), Color.WHITE)
            } else {
                setColor(Color.parseColor("#99141824"))
                setStroke(dp(1), Color.parseColor("#66FFFFFF"))
            }
        }
        button.background = drawable
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun updateDetail(attempt: Int, message: String) {
        runOnUiThread {
            if (checkAttempt.get() == attempt && !isFinishing && !isDestroyed) {
                detailView?.text = message
            }
        }
    }

    private fun fetchCurrentLiveVideoId(attempt: Int): FetchResult {
        var conn: HttpURLConnection? = null
        val startMs = System.currentTimeMillis()

        return try {
            conn = (URL(livePageUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 4_000
                readTimeout = 4_000
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
                )
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                setRequestProperty("Connection", "close")
            }
            activeConn = conn

            val code = conn.responseCode
            val finalUrl = conn.url.toString()
            Log.d(logTag, "Attempt #$attempt HTTP $code, finalUrl=$finalUrl")

            if (code !in 200..299) {
                return FetchResult(null, "HTTP $code")
            }
            if (finalUrl.contains("consent.youtube.com")) {
                return FetchResult(null, "YouTube consent redirect")
            }

            redirectVideoIdRegex.find(finalUrl)?.groupValues?.get(1)?.let {
                return FetchResult(it, "Redirect")
            }

            updateDetail(attempt, "Scanning live page (HTTP $code)...")

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                val buffer = CharArray(8192)
                val window = StringBuilder()
                var totalChars = 0
                var lastReportChars = 0
                val maxChars = 1_500_000

                while (totalChars < maxChars && checkAttempt.get() == attempt) {
                    if (System.currentTimeMillis() - startMs >= 6_000L) {
                        return FetchResult(
                            null,
                            "Scan timed out (${totalChars / 1024} KB read)",
                            isNetworkError = true
                        )
                    }

                    val read = reader.read(buffer)
                    if (read == -1) break
                    totalChars += read
                    window.append(buffer, 0, read)

                    val chunk = window.toString()
                    val match = canonicalRegex.find(chunk) ?: ogUrlRegex.find(chunk)
                    if (match != null) {
                        return FetchResult(match.groupValues[1], "Found")
                    }

                    if (window.length > 512) {
                        window.delete(0, window.length - 512)
                    }

                    if (totalChars - lastReportChars >= 100_000) {
                        lastReportChars = totalChars
                        updateDetail(attempt, "Scanning live page (${totalChars / 1024} KB)...")
                    }
                }

                FetchResult(null, "No active stream found yet (${totalChars / 1024} KB read)")
            }
        } catch (t: Throwable) {
            Log.e(logTag, "Fetch error", t)
            val isNetErr = t is UnknownHostException || t is ConnectException || t is SocketException
            FetchResult(null, "${t.javaClass.simpleName}: ${t.message ?: "error"}", isNetworkError = isNetErr)
        } finally {
            activeConn = null
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private fun openInYouTubeAndFinish(url: String, toastMessage: String? = null) {
        if (!hasOpenedExternal.compareAndSet(false, true)) return
        checkAttempt.incrementAndGet()
        cancelScheduledWork()
        disconnectActiveConnectionAsync()
        if (toastMessage != null) {
            Toast.makeText(this, toastMessage, Toast.LENGTH_LONG).show()
        }
        webView?.stopLoading()
        webView?.onPause()
        openInYouTube(url)
        finish()
    }

    private fun openInYouTube(url: String) {
        val uri = Uri.parse(url)
        val packages = listOf(
            "com.google.android.youtube.tv",
            "com.google.android.youtube"
        )
        for (pkg in packages) {
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW, uri).apply {
                        setPackage(pkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
                return
            } catch (_: Exception) {
            }
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "No YouTube or browser app found on this device.",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}

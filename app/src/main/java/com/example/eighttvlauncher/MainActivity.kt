package com.example.eighttvlauncher

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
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
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private val logTag = "8TVLauncher"
    private val channelId = "UCJZTvwnKU0PBH4dhDJkFyZw"
    private val livePageUrl = "https://www.youtube.com/channel/$channelId/live"
    private val fallbackUrl = "https://www.youtube.com/channel/$channelId/streams"
    private val embedOrigin = "https://seodan1.github.io"

    private val canonicalRegex = Regex(
        """<link\s+rel="canonical"\s+href="https://www\.youtube\.com/watch\?v=([a-zA-Z0-9_-]{11})["']"""
    )
    private val ogUrlRegex = Regex(
        """<meta\s+property="og:url"\s+content="https://www\.youtube\.com/watch\?v=([a-zA-Z0-9_-]{11})["']"""
    )
    private val redirectVideoIdRegex = Regex("""[?&]v=([a-zA-Z0-9_-]{11})""")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hasFinishedFetch = AtomicBoolean(false)
    private val hasOpenedExternal = AtomicBoolean(false)

    @Volatile
    private var activeConn: HttpURLConnection? = null
    @Volatile
    private var currentVideoId: String? = null

    private var rootLayout: FrameLayout? = null
    private var statusView: TextView? = null
    private var playerContainer: FrameLayout? = null
    private var webView: WebView? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private val timeoutRunnable = Runnable {
        if (!hasFinishedFetch.compareAndSet(false, true)) return@Runnable
        Log.w(logTag, "Hard timeout hit after 7s; launching fallback")
        disconnectActiveConnectionAsync()
        openInYouTubeAndFinish(
            url = fallbackUrl,
            toastMessage = "Timed out finding live link — opening 8TV News channel."
        )
    }

    private data class FetchResult(val videoId: String?, val reason: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            val root = FrameLayout(this).apply {
                setBackgroundColor(Color.parseColor("#141824"))
            }

            val pad = dp(32)
            val status = TextView(this).apply {
                text = "Connecting to 8TV Mandarin News..."
                textSize = 24f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(pad, pad, pad, pad)
            }
            root.addView(
                status,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )

            rootLayout = root
            statusView = status
            setContentView(root)

            // Defer fullscreen until after setContentView and view attachment
            window.decorView.post { enterFullscreen() }

            mainHandler.postDelayed(timeoutRunnable, 7_000L)

            thread(isDaemon = true) {
                val result = fetchCurrentLiveVideoId()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (!hasFinishedFetch.compareAndSet(false, true)) return@runOnUiThread
                    mainHandler.removeCallbacks(timeoutRunnable)

                    if (result.videoId != null) {
                        currentVideoId = result.videoId
                        startWebViewPlayer(result.videoId)
                    } else {
                        Log.w(logTag, "Fallback triggered: ${result.reason}")
                        openInYouTubeAndFinish(
                            url = fallbackUrl,
                            toastMessage = "${result.reason} — opening 8TV News channel."
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(logTag, "Fatal error in onCreate", t)
            showFatalError(t)
        }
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
                            openInYouTubeAndFinish(
                                url = "https://www.youtube.com/watch?v=$videoId",
                                toastMessage = "Player error — opening YouTube app."
                            )
                        }
                    }
                }
            }
            createdWebView = wv

            val fallbackBtn = Button(this).apply {
                text = "Open in YouTube"
                textSize = 13f
                isAllCaps = false
                setTextColor(Color.WHITE)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                isFocusable = true
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                applyButtonStyle(this, false)
                setOnFocusChangeListener { v, hasFocus ->
                    applyButtonStyle(v as Button, hasFocus)
                }
                setOnClickListener {
                    val targetUrl = currentVideoId?.let {
                        "https://www.youtube.com/watch?v=$it"
                    } ?: fallbackUrl
                    openInYouTubeAndFinish(targetUrl)
                }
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
            openInYouTubeAndFinish(
                url = "https://www.youtube.com/watch?v=$videoId",
                toastMessage = "WebView failed (${t.javaClass.simpleName}) — opening YouTube."
            )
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
                if (isFinishing || isDestroyed) return@runOnUiThread
                val reason = when (code) {
                    101, 150 -> "Embed disabled by channel (error $code)"
                    153 -> "Embed rejected (error 153)"
                    100 -> "Stream unavailable (error 100)"
                    else -> "Player error $code"
                }
                openInYouTubeAndFinish(
                    url = "https://www.youtube.com/watch?v=$videoId",
                    toastMessage = "$reason — opening YouTube app."
                )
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

    override fun onPause() {
        webView?.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView?.onResume()
        window.decorView.post { enterFullscreen() }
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
        hasFinishedFetch.set(true)
        hasOpenedExternal.set(true)
        mainHandler.removeCallbacks(timeoutRunnable)
        disconnectActiveConnectionAsync()
        destroyWebView()
        super.onDestroy()
    }

    private fun destroyWebView() {
        val wv = webView ?: return
        webView = null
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

    private fun updateStatus(message: String) {
        runOnUiThread {
            if (!hasFinishedFetch.get() && !isFinishing && !isDestroyed) {
                statusView?.text = message
            }
        }
    }

    private fun fetchCurrentLiveVideoId(): FetchResult {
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
            Log.d(logTag, "HTTP $code, finalUrl=$finalUrl")

            if (code !in 200..299) {
                return FetchResult(null, "HTTP $code")
            }
            if (finalUrl.contains("consent.youtube.com")) {
                return FetchResult(null, "YouTube consent redirect")
            }

            redirectVideoIdRegex.find(finalUrl)?.groupValues?.get(1)?.let {
                return FetchResult(it, "Redirect")
            }

            updateStatus("Scanning live page (HTTP $code)...")

            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                val buffer = CharArray(8192)
                val window = StringBuilder()
                var totalChars = 0
                var lastReportChars = 0
                val maxChars = 1_500_000

                while (totalChars < maxChars && !hasFinishedFetch.get()) {
                    if (System.currentTimeMillis() - startMs >= 6_000L) {
                        return FetchResult(null, "Scan timed out (${totalChars / 1024} KB read)")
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
                        updateStatus("Scanning live page (${totalChars / 1024} KB)...")
                    }
                }

                FetchResult(null, "Live ID not found (${totalChars / 1024} KB read)")
            }
        } catch (t: Throwable) {
            Log.e(logTag, "Fetch error", t)
            FetchResult(null, "${t.javaClass.simpleName}: ${t.message ?: "error"}")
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

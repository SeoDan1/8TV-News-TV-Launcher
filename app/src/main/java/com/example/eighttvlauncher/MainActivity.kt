package com.example.eighttvlauncher

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private val tag = "8TVLauncher"
    private val channelId = "UCJZTvwnKU0PBH4dhDJkFyZw"
    private val livePageUrl = "https://www.youtube.com/channel/$channelId/live"
    private val fallbackUrl = "https://www.youtube.com/channel/$channelId/streams"

    private val canonicalRegex = Regex(
        """<link\s+rel="canonical"\s+href="https://www\.youtube\.com/watch\?v=([a-zA-Z0-9_-]{11})["']"""
    )
    private val ogUrlRegex = Regex(
        """<meta\s+property="og:url"\s+content="https://www\.youtube\.com/watch\?v=([a-zA-Z0-9_-]{11})["']"""
    )
    private val redirectVideoIdRegex = Regex("""[?&]v=([a-zA-Z0-9_-]{11})""")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val hasLaunched = AtomicBoolean(false)

    @Volatile
    private var activeConn: HttpURLConnection? = null
    private lateinit var statusView: TextView

    private val timeoutRunnable = Runnable {
        Log.w(tag, "Hard timeout hit after 7s; launching fallback")
        thread(isDaemon = true) {
            try {
                activeConn?.disconnect()
            } catch (_: Throwable) {
            }
        }
        launchAndFinish(
            url = fallbackUrl,
            statusMessage = "Timed out — opening 8TV News channel...",
            toastMessage = "Timed out finding live link — opening 8TV News channel."
        )
    }

    private data class FetchResult(val videoId: String?, val reason: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (32 * resources.displayMetrics.density).toInt()
        statusView = TextView(this).apply {
            text = "Connecting to 8TV Mandarin News..."
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#141824"))
            setPadding(pad, pad, pad, pad)
        }
        setContentView(statusView)

        mainHandler.postDelayed(timeoutRunnable, 7_000L)

        thread(isDaemon = true) {
            val result = fetchCurrentLiveVideoId()
            runOnUiThread {
                if (result.videoId != null) {
                    launchAndFinish(
                        url = "https://www.youtube.com/watch?v=${result.videoId}",
                        statusMessage = "Opening livestream..."
                    )
                } else {
                    Log.w(tag, "Fallback triggered: ${result.reason}")
                    launchAndFinish(
                        url = fallbackUrl,
                        statusMessage = "${result.reason}\nOpening 8TV News channel...",
                        toastMessage = "${result.reason} — opening channel."
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        hasLaunched.set(true)
        mainHandler.removeCallbacks(timeoutRunnable)
        super.onDestroy()
    }

    private fun updateStatus(message: String) {
        runOnUiThread {
            if (!hasLaunched.get() && !isFinishing && !isDestroyed) {
                statusView.text = message
            }
        }
    }

    private fun launchAndFinish(
        url: String,
        statusMessage: String,
        toastMessage: String? = null
    ) {
        if (!hasLaunched.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(timeoutRunnable)
        statusView.text = statusMessage
        if (toastMessage != null) {
            Toast.makeText(this, toastMessage, Toast.LENGTH_LONG).show()
        }
        openInYouTube(url)
        finish()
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
            Log.d(tag, "HTTP $code, finalUrl=$finalUrl")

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

                while (totalChars < maxChars && !hasLaunched.get()) {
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
            Log.e(tag, "Fetch error", t)
            FetchResult(null, "${t.javaClass.simpleName}: ${t.message ?: "error"}")
        } finally {
            activeConn = null
            try {
                conn?.disconnect()
            } catch (_: Throwable) {
            }
        }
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
            } catch (_: ActivityNotFoundException) {
                // Not installed on this device; try the next option
            }
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, uri).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                this,
                "No YouTube or browser app found on this device.",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}

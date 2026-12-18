package com.example.eighttvlauncher

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import android.widget.Toast
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private val channelId = "UCJZTvwnKU0PBH4dhDJkFyZw"
    private val livePageUrl = "https://www.youtube.com/channel/$channelId/live"
    private val canonicalRegex = Regex(
        """<link\s+rel="canonical"\s+href="https://www\.youtube\.com/watch\?v=([a-zA-Z0-9_-]{11})["']"""
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val pad = (32 * resources.displayMetrics.density).toInt()
        val statusView = TextView(this).apply {
            text = "Finding 8TV Mandarin News livestream..."
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#141824"))
            setPadding(pad, pad, pad, pad)
        }
        setContentView(statusView)

        thread {
            val videoId = fetchCurrentLiveVideoId()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread

                if (videoId != null) {
                    openInYouTube("https://www.youtube.com/watch?v=$videoId")
                } else {
                    Toast.makeText(
                        this,
                        "No active livestream found — opening 8TV News channel.",
                        Toast.LENGTH_LONG
                    ).show()
                    openInYouTube("https://www.youtube.com/channel/$channelId/streams")
                }
                finish()
            }
        }
    }

    private fun fetchCurrentLiveVideoId(): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(livePageUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
                )
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            }
            val html = conn.inputStream.bufferedReader().use { it.readText() }
            canonicalRegex.find(html)?.groupValues?.get(1)
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun openInYouTube(url: String) {
        // Swap to "org.smarttube.stable" if you use SmartTube instead of YouTube TV
        val tvIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            setPackage("com.google.android.youtube.tv")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try {
            startActivity(tvIntent)
        } catch (e: ActivityNotFoundException) {
            try {
                startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            } catch (e2: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "No YouTube or browser app found on this device.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}

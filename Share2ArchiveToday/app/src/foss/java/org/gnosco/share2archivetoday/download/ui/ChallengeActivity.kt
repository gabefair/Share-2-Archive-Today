package org.gnosco.share2archivetoday.download.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import org.gnosco.share2archivetoday.R
import org.gnosco.share2archivetoday.download.history.DownloadHistoryStore
import org.gnosco.share2archivetoday.download.service.DownloadScheduler
import org.gnosco.share2archivetoday.ytdlp.SiteSessions
import org.gnosco.share2archivetoday.ytdlp.YtDlpBridge

/**
 * A real browser for the moments yt-dlp cannot get past on its own: "confirm you're not a
 * bot", a Cloudflare interstitial, a captcha, or a sign-in the user chooses to give.
 *
 * The person passes the check; on Done the cookies the site set (and, for a challenge, the
 * WebView's User-Agent, which clearance cookies are bound to) are handed to yt-dlp. Nothing
 * is solved automatically. The WebView uses the downloader's own profile, separate from any
 * other browsing.
 */
class ChallengeActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var startUrl: String
    private var signIn = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startUrl = intent.getStringExtra(EXTRA_URL) ?: run {
            finish()
            return
        }
        signIn = intent.getStringExtra(EXTRA_MODE) == MODE_SIGN_IN
        setContentView(R.layout.activity_challenge)

        findViewById<TextView>(R.id.challenge_title).text =
            getString(if (signIn) R.string.challenge_signin_title else R.string.challenge_title)
        if (signIn && isYouTube(startUrl)) {
            findViewById<TextView>(R.id.challenge_hint).text = getString(R.string.settings_signin_warning)
        }
        val progress = findViewById<ProgressBar>(R.id.challenge_progress)
        webView = findViewById(R.id.challenge_webview)
        SiteSessions.applyProfile(webView)
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.scheme !in setOf("http", "https")
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progress.visibility = if (newProgress >= 100) View.GONE else View.VISIBLE
            }
        }
        if (savedInstanceState != null) {
            webView.restoreState(savedInstanceState)
        } else {
            webView.loadUrl(startUrl)
        }

        findViewById<Button>(R.id.challenge_cancel).setOnClickListener {
            setResult(RESULT_CANCELED)
            finish()
        }
        findViewById<Button>(R.id.challenge_done).setOnClickListener { capture() }
        onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
            if (webView.canGoBack()) {
                webView.goBack()
            } else {
                setResult(RESULT_CANCELED)
                finish()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onDestroy() {
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }

    private fun capture() {
        val urls = linkedSetOf(startUrl)
        webView.url?.let(urls::add)
        if (isYouTube(startUrl)) urls += YOUTUBE_SESSION_URLS
        val count = SiteSessions.capture(
            this,
            urls.toList(),
            webView.settings.userAgentString,
            bindUserAgent = !signIn,
        )
        Toast.makeText(
            this,
            if (count > 0) getString(R.string.challenge_saved, count) else getString(R.string.challenge_nothing_saved),
            Toast.LENGTH_SHORT,
        ).show()
        val app = applicationContext
        Thread {
            runCatching { YtDlpBridge.get(app).refreshSessions() }
                .onFailure { Log.w(TAG, "Could not refresh yt-dlp sessions", it) }
        }.start()

        // Visible right now, so a user-initiated download job may be scheduled.
        intent.getStringExtra(EXTRA_RETRY_DOWNLOAD_ID)?.let { id ->
            DownloadHistoryStore(this).findById(id)?.let { DownloadScheduler.retry(this, it) }
        }
        setResult(RESULT_OK)
        finish()
    }

    private fun isYouTube(url: String): Boolean {
        val host = Uri.parse(url).host.orEmpty()
        return host == "youtu.be" || host.endsWith("youtube.com") || host.endsWith("google.com")
    }

    companion object {
        private const val TAG = "ChallengeActivity"
        const val EXTRA_URL = "url"
        const val EXTRA_MODE = "mode"
        const val EXTRA_RETRY_DOWNLOAD_ID = "retry_download_id"
        const val MODE_CHALLENGE = "challenge"
        const val MODE_SIGN_IN = "sign_in"
        const val YOUTUBE_SIGN_IN_URL =
            "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fwww.youtube.com%2F"
        private val YOUTUBE_SESSION_URLS = listOf(
            "https://www.youtube.com/",
            "https://accounts.google.com/",
            "https://www.google.com/",
        )

        fun intent(context: Context, url: String, mode: String = MODE_CHALLENGE, retryDownloadId: String? = null): Intent =
            Intent(context, ChallengeActivity::class.java)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_MODE, mode)
                .apply { retryDownloadId?.let { putExtra(EXTRA_RETRY_DOWNLOAD_ID, it) } }
    }
}

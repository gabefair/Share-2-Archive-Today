package org.gnosco.share2archivetoday.ytdlp

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Hidden WebViews for the parts of yt-dlp that need a real browser engine: the PhantomJS
 * extractors (via android_webview.py) and, when the WebView provider lacks
 * JavaScriptSandbox, YouTube's challenge solver. Called from the Python thread; every
 * method blocks and none may run on the main thread.
 */
class HeadlessBrowser private constructor(private val app: Context) {

    fun isAvailable(): Boolean = runCatching { WebView.getCurrentWebViewPackage() != null }.getOrDefault(false)

    /** Evaluates [code] in a blank page and returns its completion value as a string. */
    fun evaluate(code: String, timeoutMs: Int): String {
        val page = JsPage.open(app, BLANK_BASE_URL, BLANK_HTML, userAgent = null, timeoutMs = timeoutMs)
        try {
            return page.evaluate(code, timeoutMs)
        } finally {
            page.close()
        }
    }

    /**
     * PhantomJS `page.setContent(html, url)` + `onLoadFinished: jscode`. Returns JSON
     * {html, stdout, cookies:[{name,value}]} once the script calls saveAndExit().
     */
    fun renderPage(url: String, html: String, userAgent: String?, cookiesJson: String, jscode: String, timeoutMs: Int): String {
        val cookies = JSONArray(cookiesJson)
        runOnMain {
            val manager = SiteSessions.cookieManager()
            for (i in 0 until cookies.length()) {
                val c = cookies.getJSONObject(i)
                manager.setCookie(url, "${c.getString("name")}=${c.optString("value")}; Path=${c.optString("path", "/")}")
            }
            manager.flush()
        }
        val page = JsPage.open(app, url, html, userAgent, timeoutMs)
        try {
            val result = page.runUntilDone(PHANTOM_HARNESS, jscode, timeoutMs)
            val jar = runOnMain { SiteSessions.cookieManager().getCookie(url) }.orEmpty()
            val outCookies = JSONArray()
            jar.split(';').map { it.trim() }.filter { '=' in it }.forEach {
                outCookies.put(JSONObject().put("name", it.substringBefore('=')).put("value", it.substringAfter('=')))
            }
            return JSONObject()
                .put("html", result.first)
                .put("stdout", result.second)
                .put("cookies", outCookies)
                .toString()
        } finally {
            page.close()
        }
    }

    companion object {
        private const val BLANK_BASE_URL = "https://localhost/"
        private const val BLANK_HTML = "<!DOCTYPE html><html><head></head><body></body></html>"

        // Emulates the PhantomJS page API the extractors' jscode relies on.
        private const val PHANTOM_HARNESS = """
            window.__s2aLog = [];
            console.log = function () { window.__s2aLog.push(Array.prototype.map.call(arguments, String).join(' ')); };
            var page = {
              settings: {},
              evaluate: function (fn) { return fn.apply(window, Array.prototype.slice.call(arguments, 1)); },
              get content() { return document.documentElement.outerHTML; },
            };
            var saveAndExit = function () {
              S2A.done(document.documentElement.outerHTML, window.__s2aLog.join('\n'));
            };
            var phantom = { exit: saveAndExit, cookies: [], addCookie: function () {} };
        """

        @Volatile private var instance: HeadlessBrowser? = null

        fun get(context: Context): HeadlessBrowser =
            instance ?: synchronized(this) {
                instance ?: HeadlessBrowser(context.applicationContext).also { instance = it }
            }
    }
}

private val mainHandler = Handler(Looper.getMainLooper())

/** Runs [block] on the main thread and waits for its result. */
internal fun <T> runOnMain(timeoutMs: Long = 15_000, block: () -> T): T {
    if (Looper.myLooper() == Looper.getMainLooper()) return block()
    val latch = CountDownLatch(1)
    var value: Result<T>? = null
    mainHandler.post {
        value = runCatching(block)
        latch.countDown()
    }
    if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) throw TimeoutException("Main thread did not respond")
    return value!!.getOrThrow()
}

/**
 * One hidden WebView page with a `S2A` JavaScript bridge. Results of asynchronous scripts
 * come back through S2A.resolve / S2A.reject; synchronous ones through evaluateJavascript.
 */
internal class JsPage private constructor(private val webView: WebView, private val bridge: Bridge) {

    class Bridge {
        val loaded = CountDownLatch(1)
        val pending = ConcurrentHashMap<String, Pending>()
        @Volatile var done: Pair<String, String>? = null
        val doneLatch = CountDownLatch(1)

        class Pending {
            val latch = CountDownLatch(1)
            @Volatile var value: String? = null
            @Volatile var error: String? = null
        }

        @JavascriptInterface
        fun resolve(id: String, value: String?) {
            pending[id]?.let { it.value = value.orEmpty(); it.latch.countDown() }
        }

        @JavascriptInterface
        fun reject(id: String, message: String?) {
            pending[id]?.let { it.error = message ?: "error"; it.latch.countDown() }
        }

        @JavascriptInterface
        fun done(html: String?, stdout: String?) {
            done = html.orEmpty() to stdout.orEmpty()
            doneLatch.countDown()
        }
    }

    /** Synchronous completion value of [code], decoded from evaluateJavascript's JSON. */
    fun evaluate(code: String, timeoutMs: Int): String {
        val latch = CountDownLatch(1)
        var raw: String? = null
        mainHandler.post {
            webView.evaluateJavascript(code) { value ->
                raw = value
                latch.countDown()
            }
        }
        if (!latch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)) throw TimeoutException("Script timed out")
        return decode(raw)
    }

    /** Awaits [expression] (which may be a Promise) and returns it as a string. */
    fun evaluateAsync(expression: String, timeoutMs: Int): String {
        val id = UUID.randomUUID().toString()
        val pending = Bridge.Pending()
        bridge.pending[id] = pending
        try {
            val script = """
                (function () {
                  Promise.resolve().then(function () { return ($expression); }).then(
                    function (v) { S2A.resolve(${JSONObject.quote(id)}, typeof v === 'string' ? v : JSON.stringify(v)); },
                    function (e) { S2A.reject(${JSONObject.quote(id)}, String((e && e.stack) || e)); });
                  return null;
                })()
            """.trimIndent()
            mainHandler.post { webView.evaluateJavascript(script, null) }
            if (!pending.latch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)) throw TimeoutException("Script timed out")
            pending.error?.let { throw IllegalStateException(it) }
            return pending.value.orEmpty()
        } finally {
            bridge.pending.remove(id)
        }
    }

    /** Installs [harness], runs [jscode] and waits for it to call S2A.done(). */
    fun runUntilDone(harness: String, jscode: String, timeoutMs: Int): Pair<String, String> {
        val script = "$harness\ntry {\n$jscode\n} catch (e) { S2A.done(document.documentElement.outerHTML, 'ERROR: ' + e); }\nnull;"
        mainHandler.post { webView.evaluateJavascript(script, null) }
        if (!bridge.doneLatch.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)) {
            throw TimeoutException("Page script did not call saveAndExit()")
        }
        return bridge.done!!
    }

    fun close() {
        mainHandler.post {
            webView.removeJavascriptInterface(BRIDGE_NAME)
            webView.stopLoading()
            webView.destroy()
        }
    }

    companion object {
        private const val BRIDGE_NAME = "S2A"

        @SuppressLint("SetJavaScriptEnabled")
        fun open(context: Context, baseUrl: String, html: String, userAgent: String?, timeoutMs: Int): JsPage {
            val bridge = Bridge()
            val webView = runOnMain {
                WebView(context).apply {
                    SiteSessions.applyProfile(this)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    userAgent?.let { settings.userAgentString = it }
                    addJavascriptInterface(bridge, BRIDGE_NAME)
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String?) {
                            bridge.loaded.countDown()
                        }
                    }
                    loadDataWithBaseURL(baseUrl, html, "text/html", "utf-8", null)
                }
            }
            val page = JsPage(webView, bridge)
            if (!bridge.loaded.await(timeoutMs.toLong(), TimeUnit.MILLISECONDS)) {
                page.close()
                throw TimeoutException("WebView page did not load")
            }
            return page
        }

        private fun decode(raw: String?): String {
            if (raw == null || raw == "null" || raw == "undefined") return ""
            return when (val value = runCatching { JSONTokener(raw).nextValue() }.getOrNull()) {
                is String -> value
                null -> raw
                else -> value.toString()
            }
        }
    }
}

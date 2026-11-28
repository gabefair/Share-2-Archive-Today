package org.gnosco.share2archivetoday.ytdlp

import android.content.Context
import android.util.Log
import android.webkit.WebSettings
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Mints YouTube PO ("proof of origin") tokens with BotGuard running in a hidden WebView,
 * for android_pot.py.
 *
 * 1. POST the BotGuard challenge request (`jnn/v1/Create`) and decode the challenge.
 * 2. Run the challenge's interpreter and program in the WebView; take a snapshot.
 * 3. Exchange the snapshot for an integrity token (`jnn/v1/GenerateIT`, ~12 h lifetime).
 * 4. Mint one token per content binding (visitor data, data sync id or video id).
 *
 * Steps 1-3 happen once per integrity token; minting is cheap. Called from the Python thread.
 */
class PoTokenMinter private constructor(private val app: Context) {

    private val lock = Any()
    private var page: JsPage? = null
    private var integrityToken: String? = null
    @Volatile private var expiresAtMs = 0L

    fun isAvailable(): Boolean = HeadlessBrowser.get(app).isAvailable()

    /** Expiry of the current integrity token, epoch seconds (0 before the first mint). */
    fun expiresAt(): Long = expiresAtMs / 1000

    fun mint(contentBinding: String): String = synchronized(lock) {
        try {
            ensureReady()
            mintOnPage(contentBinding)
        } catch (e: Exception) {
            // A stale VM or an expired integrity token: start over once.
            Log.w(TAG, "PO token mint failed; reloading BotGuard", e)
            reset()
            ensureReady()
            mintOnPage(contentBinding)
        }
    }

    private fun mintOnPage(binding: String): String {
        val token = integrityToken ?: error("No integrity token")
        return page!!.evaluateAsync(
            "obtainPoToken(${JSONObject.quote(token)}, ${JSONObject.quote(binding)})",
            SCRIPT_TIMEOUT_MS,
        )
    }

    private fun ensureReady() {
        if (page != null && integrityToken != null &&
            System.currentTimeMillis() < expiresAtMs - REFRESH_MARGIN_MS
        ) {
            return
        }
        reset()
        val userAgent = WebSettings.getDefaultUserAgent(app)
        val html = app.assets.open("po_token.html").use { it.readBytes().decodeToString() }
        val newPage = JsPage.open(app, YOUTUBE, html, userAgent, SCRIPT_TIMEOUT_MS)
        try {
            val challenge = Challenge.parse(post(CREATE_URL, JSONArray().put(REQUEST_KEY).toString(), userAgent))
            val interpreter = challenge.interpreterJs
                ?: challenge.interpreterUrl?.let { fetchText(if (it.startsWith("//")) "https:$it" else it, userAgent) }
                ?: error("BotGuard challenge has no interpreter")
            newPage.evaluate("window.__s2aInterpreter = ${JSONObject.quote(interpreter)}; 0", SCRIPT_TIMEOUT_MS)
            val snapshot = newPage.evaluateAsync(
                "runBotGuard(${JSONObject().put("globalName", challenge.globalName).put("program", challenge.program)})",
                SCRIPT_TIMEOUT_MS,
            )
            val response = JSONArray(post(GENERATE_IT_URL, JSONArray().put(REQUEST_KEY).put(snapshot).toString(), userAgent))
            integrityToken = response.getString(0)
            val ttlSeconds = response.optLong(1, DEFAULT_TTL_SECONDS).takeIf { it > 0 } ?: DEFAULT_TTL_SECONDS
            expiresAtMs = System.currentTimeMillis() + ttlSeconds * 1000
            page = newPage
        } catch (e: Exception) {
            newPage.close()
            throw e
        }
    }

    private fun reset() {
        page?.close()
        page = null
        integrityToken = null
        expiresAtMs = 0
    }

    private fun post(url: String, body: String, userAgent: String): String {
        val conn = SharedHttpEngine.get(app).openConnection(URL(url)) as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = HTTP_TIMEOUT_MS
            conn.readTimeout = HTTP_TIMEOUT_MS
            conn.setRequestProperty("Content-Type", "application/json+protobuf")
            conn.setRequestProperty("x-goog-api-key", GOOGLE_API_KEY)
            conn.setRequestProperty("x-user-agent", "grpc-web-javascript/0.1")
            conn.setRequestProperty("User-Agent", userAgent)
            conn.outputStream.use { it.write(body.toByteArray()) }
            if (conn.responseCode !in 200..299) throw HttpStatusException(conn.responseCode, url)
            return conn.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchText(url: String, userAgent: String): String {
        val conn = SharedHttpEngine.get(app).openConnection(URL(url)) as HttpURLConnection
        try {
            conn.setRequestProperty("User-Agent", userAgent)
            if (conn.responseCode !in 200..299) throw HttpStatusException(conn.responseCode, url)
            return conn.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            conn.disconnect()
        }
    }

    /** The decoded `jnn/v1/Create` response. */
    internal class Challenge(
        val interpreterJs: String?,
        val interpreterUrl: String?,
        val program: String,
        val globalName: String,
    ) {
        companion object {
            fun parse(raw: String): Challenge {
                val scrambled = JSONArray(raw)
                val data = if (scrambled.length() > 1 && scrambled.opt(1) is String) {
                    JSONArray(descramble(scrambled.getString(1)))
                } else {
                    scrambled.getJSONArray(0)
                }
                return Challenge(
                    interpreterJs = data.optJSONArray(1)?.firstString(),
                    interpreterUrl = data.optJSONArray(2)?.firstString(),
                    program = data.getString(4),
                    globalName = data.getString(5),
                )
            }

            /** base64 (URL-safe tolerated), then every byte shifted by 97. */
            fun descramble(scrambled: String): String {
                val normalized = scrambled.replace('-', '+').replace('_', '/').replace('.', '=')
                val bytes = Base64.getDecoder().decode(normalized)
                return ByteArray(bytes.size) { (bytes[it] + 97).toByte() }.decodeToString()
            }

            private fun JSONArray.firstString(): String? =
                (0 until length()).map { opt(it) }.firstOrNull { it is String } as String?
        }
    }

    companion object {
        private const val TAG = "PoTokenMinter"
        private const val YOUTUBE = "https://www.youtube.com/"
        private const val CREATE_URL = "https://www.youtube.com/api/jnn/v1/Create"
        private const val GENERATE_IT_URL = "https://www.youtube.com/api/jnn/v1/GenerateIT"
        // Public key and request key used by YouTube's web player (same as bgutils-js).
        private const val GOOGLE_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw"
        private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
        private const val DEFAULT_TTL_SECONDS = 6L * 3600
        private const val REFRESH_MARGIN_MS = 10L * 60 * 1000
        private const val SCRIPT_TIMEOUT_MS = 60_000
        private const val HTTP_TIMEOUT_MS = 30_000

        @Volatile private var instance: PoTokenMinter? = null

        fun get(context: Context): PoTokenMinter =
            instance ?: synchronized(this) {
                instance ?: PoTokenMinter(context.applicationContext).also { instance = it }
            }
    }
}

package org.gnosco.share2archivetoday.ytdlp

import android.content.Context
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

/**
 * yt-dlp's own HTTP requests over the platform HttpEngine (Cronet), for android_net.py.
 *
 * Redirects are not followed here: Python follows them so yt-dlp's redirect rules apply and
 * Set-Cookie on an intermediate response reaches its cookie jar. Cronet keeps no cookies
 * of its own. Called from Python threads; every call blocks.
 */
class HttpEngineBridge private constructor(context: Context) {

    private val engine = SharedHttpEngine.get(context)

    fun isAvailable(): Boolean = true

    /** Plain-HTTP hosts the platform stack refuses are left to yt-dlp's urllib handler. */
    fun cleartextPermitted(host: String): Boolean =
        android.security.NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host)

    fun open(method: String, url: String, headersJson: String, body: ByteArray?, timeoutMs: Int): Call {
        val conn = engine.openConnection(URL(url)) as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.requestMethod = method
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        val headers = JSONObject(headersJson)
        for (name in headers.keys()) conn.setRequestProperty(name, headers.getString(name))
        if (body != null) {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
        }
        return Call(conn, conn.responseCode)
    }

    class Call internal constructor(private val conn: HttpURLConnection, private val status: Int) {
        private val stream: InputStream? by lazy {
            try {
                if (status >= 400) conn.errorStream else conn.inputStream
            } catch (_: IOException) {
                conn.errorStream
            }
        }

        fun getStatus(): Int = status

        fun getReason(): String? = runCatching { conn.responseMessage }.getOrNull()

        fun getUrl(): String = conn.url.toString()

        /** [[name, value], …] with one entry per value, so repeated Set-Cookie survives. */
        fun getHeadersJson(): String {
            val out = JSONArray()
            for ((name, values) in conn.headerFields) {
                if (name == null) continue
                for (value in values) out.put(JSONArray().put(name).put(value))
            }
            return out.toString()
        }

        /** Up to [max] bytes; empty at end of stream. */
        fun read(max: Int): ByteArray {
            val input = stream ?: return ByteArray(0)
            val buf = ByteArray(max.coerceIn(1, MAX_READ))
            val n = input.read(buf)
            return if (n <= 0) ByteArray(0) else buf.copyOf(n)
        }

        fun close() {
            runCatching { stream?.close() }
            conn.disconnect()
        }
    }

    companion object {
        private const val MAX_READ = 1024 * 1024

        @Volatile private var instance: HttpEngineBridge? = null

        fun get(context: Context): HttpEngineBridge =
            instance ?: synchronized(this) {
                instance ?: HttpEngineBridge(context.applicationContext).also { instance = it }
            }
    }
}

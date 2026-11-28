package org.gnosco.share2archivetoday.ytdlp

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.File
import org.json.JSONObject

/**
 * Cookies and browser identity the user earned in the app's WebView (a passed bot check, a
 * Cloudflare clearance, an optional sign-in), handed to yt-dlp as a Netscape cookies.txt.
 *
 * Every app WebView uses a dedicated profile when the provider supports it, so these
 * sessions are isolated from anything else and are not rotated by unrelated browsing.
 */
object SiteSessions {

    const val PROFILE = "ytdlp"
    private const val COOKIE_LIFETIME_SECONDS = 180L * 24 * 3600

    fun cookieFile(context: Context): File = File(context.filesDir, "yt-dlp/cookies.txt")

    private fun userAgentFile(context: Context): File = File(context.filesDir, "yt-dlp/site_user_agents.json")

    /** Main thread only. */
    fun applyProfile(webView: WebView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            ProfileStore.getInstance().getOrCreateProfile(PROFILE)
            WebViewCompat.setProfile(webView, PROFILE)
        }
    }

    /** Main thread only. */
    fun cookieManager(): CookieManager =
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            ProfileStore.getInstance().getOrCreateProfile(PROFILE).cookieManager
        } else {
            CookieManager.getInstance()
        }

    fun hasSession(context: Context): Boolean = cookieFile(context).let { it.isFile && it.length() > 0 }

    /**
     * Copies the WebView's cookies for [urls] into yt-dlp's jar (main thread). When
     * [bindUserAgent] is set, yt-dlp will also send [userAgent] to that site: clearance
     * cookies are only honoured for the browser that earned them.
     *
     * @return the number of cookies captured
     */
    fun capture(context: Context, urls: List<String>, userAgent: String?, bindUserAgent: Boolean): Int {
        val manager = cookieManager()
        manager.flush()
        val jar = NetscapeCookies.load(cookieFile(context))
        val expiry = System.currentTimeMillis() / 1000 + COOKIE_LIFETIME_SECONDS
        var captured = 0
        for (url in urls) {
            val uri = Uri.parse(url)
            val host = uri.host ?: continue
            val domain = "." + host.removePrefix("www.")
            val secure = uri.scheme == "https"
            val raw = manager.getCookie(url) ?: continue
            for (pair in raw.split(';')) {
                val trimmed = pair.trim()
                if ('=' !in trimmed) continue
                jar.put(NetscapeCookies.Cookie(domain, "/", secure, expiry, trimmed.substringBefore('='), trimmed.substringAfter('=')))
                captured++
            }
            if (bindUserAgent && userAgent != null) {
                val agents = userAgents(context)
                agents.put(host.removePrefix("www."), userAgent)
                userAgentFile(context).apply { parentFile?.mkdirs() }.writeText(agents.toString())
            }
        }
        NetscapeCookies.save(cookieFile(context), jar)
        return captured
    }

    fun userAgentsJson(context: Context): String = userAgents(context).toString()

    private fun userAgents(context: Context): JSONObject =
        runCatching { JSONObject(userAgentFile(context).readText()) }.getOrDefault(JSONObject())

    /** Forgets every captured session, in yt-dlp and in the WebView profile (main thread). */
    fun clear(context: Context) {
        cookieFile(context).delete()
        userAgentFile(context).delete()
        cookieManager().apply {
            removeAllCookies(null)
            flush()
        }
    }
}

/** yt-dlp's cookies.txt format (Netscape): domain, subdomains, path, secure, expiry, name, value. */
internal object NetscapeCookies {

    data class Cookie(
        val domain: String,
        val path: String,
        val secure: Boolean,
        val expiry: Long,
        val name: String,
        val value: String,
    ) {
        val key: String get() = "$domain\t$path\t$name"
    }

    class Jar(val cookies: LinkedHashMap<String, Cookie> = linkedMapOf()) {
        fun put(cookie: Cookie) {
            cookies[cookie.key] = cookie
        }
    }

    fun load(file: File): Jar {
        val jar = Jar()
        if (!file.isFile) return jar
        file.readLines().forEach { line ->
            val clean = line.removePrefix("#HttpOnly_")
            if (clean.isBlank() || clean.startsWith("#")) return@forEach
            val f = clean.split('\t')
            if (f.size < 7) return@forEach
            jar.put(Cookie(f[0], f[2], f[3].equals("TRUE", true), f[4].toLongOrNull() ?: 0L, f[5], f[6]))
        }
        return jar
    }

    fun save(file: File, jar: Jar) {
        file.parentFile?.mkdirs()
        val text = buildString {
            append("# Netscape HTTP Cookie File\n")
            append("# Written by Share 2 Archive Today from its challenge/sign-in WebView.\n")
            for (c in jar.cookies.values) {
                val subdomains = if (c.domain.startsWith(".")) "TRUE" else "FALSE"
                append(listOf(c.domain, subdomains, c.path, if (c.secure) "TRUE" else "FALSE", c.expiry, c.name, c.value).joinToString("\t"))
                append('\n')
            }
        }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        tmp.renameTo(file)
    }
}

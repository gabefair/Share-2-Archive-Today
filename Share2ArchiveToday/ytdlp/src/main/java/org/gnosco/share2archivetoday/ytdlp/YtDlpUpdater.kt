package org.gnosco.share2archivetoday.ytdlp

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject

/**
 * User-initiated update of the yt-dlp Python package, without waiting for an app release.
 *
 * Trust comes from yt-dlp itself: SHA2-256SUMS must carry a valid OpenPGP signature from the
 * signing key bundled from the pinned submodule (public.key), the zipapp must match its line
 * in that file, and the EJS solver the release pins is checked against the release's own
 * SHA3-512 hashes. A release that fails to import is rejected and the bundled one is used.
 *
 * Disabled in builds made with -Ps2a.ytdlpRuntimeUpdates=false (e.g. if a store's policy
 * forbids downloading code).
 */
class YtDlpUpdater(private val context: Context, private val bridge: YtDlpBridge) {

    data class Release(val version: String, val zipappUrl: String, val sumsUrl: String, val signatureUrl: String)

    sealed class Outcome {
        data class Installed(val version: String) : Outcome()
        data class UpToDate(val version: String) : Outcome()
        data class Disabled(val reason: String) : Outcome()
    }

    fun update(onStatus: (String) -> Unit = {}): Outcome {
        if (!enabled) return Outcome.Disabled("Runtime yt-dlp updates are disabled in this build")
        onStatus("Checking for a new yt-dlp…")
        val release = latestRelease()
        val current = bridge.version
        if (compareVersions(release.version, current) <= 0) return Outcome.UpToDate(current)

        onStatus("Verifying yt-dlp ${release.version}…")
        val sums = download(release.sumsUrl)
        val signature = download(release.signatureUrl)
        val key = context.assets.open(SIGNING_KEY_ASSET).use { it.readBytes() }
        OpenPgpVerifier.verifyDetached(sums, signature, key)
        val expected = expectedSha256(sums.decodeToString(), ZIPAPP_NAME)
            ?: error("SHA2-256SUMS has no entry for $ZIPAPP_NAME")

        val work = File(context.cacheDir, "yt-dlp-update").apply { deleteRecursively(); mkdirs() }
        try {
            onStatus("Downloading yt-dlp ${release.version}…")
            val zipapp = File(work, ZIPAPP_NAME).apply { writeBytes(download(release.zipappUrl)) }
            if (Hashing.sha256(zipapp) != expected) error("Downloaded yt-dlp does not match its signed checksum")

            val meta = JSONObject(bridge.inspectZipapp(zipapp.absolutePath))
            if (meta.getString("version") != release.version) {
                error("Release ${release.version} contains yt-dlp ${meta.getString("version")}")
            }
            val ejsVersion = meta.getString("ejs_version")
            onStatus("Downloading challenge solver $ejsVersion…")
            val (wheelUrl, wheelSha) = ejsWheel(ejsVersion)
            val wheel = File(work, "yt_dlp_ejs.whl").apply { writeBytes(download(wheelUrl)) }
            if (Hashing.sha256(wheel) != wheelSha) error("yt-dlp-ejs wheel does not match PyPI's digest")

            onStatus("Installing yt-dlp ${release.version}…")
            return Outcome.Installed(bridge.installUpdate(zipapp.absolutePath, wheel.absolutePath))
        } finally {
            work.deleteRecursively()
        }
    }

    fun latestRelease(): Release {
        val json = JSONObject(download(LATEST_RELEASE_API).decodeToString())
        val assets = json.getJSONArray("assets")
        fun asset(name: String): String =
            (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name") == name }
                ?.getString("browser_download_url")
                ?: error("Release is missing $name")
        return Release(
            version = json.getString("tag_name").removePrefix("v"),
            zipappUrl = asset(ZIPAPP_NAME),
            sumsUrl = asset("SHA2-256SUMS"),
            signatureUrl = asset("SHA2-256SUMS.sig"),
        )
    }

    private fun ejsWheel(version: String): Pair<String, String> {
        val json = JSONObject(download(PYPI_EJS.format(version)).decodeToString())
        val urls = json.getJSONArray("urls")
        val wheel = (0 until urls.length()).map { urls.getJSONObject(it) }
            .firstOrNull { it.getString("packagetype") == "bdist_wheel" }
            ?: error("No yt-dlp-ejs $version wheel on PyPI")
        return wheel.getString("url") to wheel.getJSONObject("digests").getString("sha256")
    }

    private fun download(url: String): ByteArray {
        var current = url
        repeat(MAX_REDIRECTS) {
            val conn = SharedHttpEngine.get(context).openConnection(URL(current)) as HttpURLConnection
            try {
                conn.connectTimeout = TIMEOUT_MS
                conn.readTimeout = TIMEOUT_MS
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("Accept", "application/json, application/octet-stream, */*")
                when (val code = conn.responseCode) {
                    in 200..299 -> return conn.inputStream.use { it.readBytes() }
                    in 300..399 -> current = URL(URL(current), conn.getHeaderField("Location")).toString()
                    else -> throw HttpStatusException(code, current)
                }
            } finally {
                conn.disconnect()
            }
        }
        error("Too many redirects for $url")
    }

    companion object {
        const val SIGNING_KEY_ASSET = "yt-dlp-signing-key.asc"
        private const val ZIPAPP_NAME = "yt-dlp"
        private const val LATEST_RELEASE_API = "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"
        private const val PYPI_EJS = "https://pypi.org/pypi/yt-dlp-ejs/%s/json"
        private const val TIMEOUT_MS = 60_000
        private const val MAX_REDIRECTS = 5

        val enabled: Boolean get() = BuildConfig.YTDLP_RUNTIME_UPDATES

        /** "2026.08.19" < "2026.08.19.1" < "2026.10.02". */
        fun compareVersions(a: String, b: String): Int {
            val pa = a.split('.').map { it.toIntOrNull() ?: 0 }
            val pb = b.split('.').map { it.toIntOrNull() ?: 0 }
            for (i in 0 until maxOf(pa.size, pb.size)) {
                val d = pa.getOrElse(i) { 0 }.compareTo(pb.getOrElse(i) { 0 })
                if (d != 0) return d
            }
            return 0
        }

        internal fun expectedSha256(sums: String, name: String): String? =
            sums.lineSequence()
                .map { it.trim().split(Regex("\\s+"), limit = 2) }
                .firstOrNull { it.size == 2 && it[1].removePrefix("*") == name }
                ?.get(0)?.lowercase()
    }
}

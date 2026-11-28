package org.gnosco.share2archivetoday.ytdlp

import android.content.Context
import android.util.Log
import androidx.core.os.ConfigurationCompat
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * Thin Kotlin wrapper around ytdlp_bridge.py.
 *
 * Chaquopy allows one Python caller at a time; all JNI entry points run on a
 * dedicated single-thread executor to avoid ART/JIT races seen on emulators.
 * Python is only held for extraction (seconds): the byte transfer runs in Kotlin, so
 * a probe never waits behind a download.
 *
 * Startup activates a yt-dlp release installed by [YtDlpUpdater], if any; if it fails to
 * import, it is rejected and the bundled release is used instead.
 */
class YtDlpBridge private constructor(private val app: Context, private val py: Python) {

    private val module get() = py.getModule("ytdlp_bridge")
    private val updater get() = py.getModule("ytdlp_updater")
    private val updatesRoot = File(app.filesDir, "yt-dlp/updates").apply { mkdirs() }

    /** yt-dlp release currently imported (bundled, or installed by the updater). */
    @Volatile var version: String = "unknown"
        private set

    /** Version installed by the in-app updater and in use, or null when running the bundled one. */
    @Volatile var updatedVersion: String? = null
        private set

    fun ping(): String = runPython { module.callAttr("ping").toString() }

    fun probe(url: String): ProbeResult = runPython {
        ProbeResult.parse(module.callAttr("probe", url).toString())
    }

    fun interface ProgressCallback {
        fun onProgress(json: String)
    }

    /** Polled from the Python progress hook so a running download can be aborted. */
    fun interface CancelSignal {
        fun isCancelled(): Boolean
    }

    fun interface LogCallback {
        fun onLog(level: String, message: String)
    }

    data class DownloadOptions(
        val outTemplate: String = "%(title).80B [%(id)s].%(ext)s",
        val continuedl: Boolean = true,
        val archiveMetadata: Boolean = false,
        val includeComments: Boolean = false,
        val writeSubtitles: Boolean = false,
        /** BCP-47 / yt-dlp language tags. Avoid "all" — it 429s YouTube. */
        val subtitleLangs: List<String> = defaultSubtitleLangs(),
        /** False on a link refresh: metadata and comments were already written. */
        val sidecars: Boolean = true,
        /** False forces a fresh extraction even if the probe could be reused. */
        val reuseProbe: Boolean = true,
    ) {
        fun toJson(): String = JSONObject().apply {
            put("out_template", outTemplate)
            put("continuedl", continuedl)
            put("archive_metadata", archiveMetadata)
            put("include_comments", includeComments)
            put("write_subtitles", writeSubtitles)
            put("subtitle_langs", JSONArray(subtitleLangs))
            put("sidecars", sidecars)
            put("reuse_probe", reuseProbe)
        }.toString()
    }

    /**
     * Plan right before a transfer (a fresh extraction, or the probe when its signed URLs
     * are still good). Returns the URLs, headers and fragment lists for [formatIds]; with
     * archive metadata on, sidecars are written to [outDir].
     */
    fun resolve(
        url: String,
        formatIds: List<String>,
        outDir: String,
        options: DownloadOptions,
        onLog: LogCallback? = null,
    ): TransferPlan = runPython {
        val raw = module.callAttr(
            "resolve",
            url,
            JSONArray(formatIds).toString(),
            outDir,
            options.toJson(),
            onLog,
        ).toString()
        TransferPlan.parse(raw)
    }

    /**
     * yt-dlp's own downloader: the fallback for protocols the native engine does not cover.
     *
     * @param formatSpec a yt-dlp format selector. Comma-separated ids ("137,140") fetch
     *   several streams in one extraction without invoking the unavailable merger;
     *   [DownloadOptions.outTemplate] must then contain %(format_id)s.
     */
    fun download(
        url: String,
        formatSpec: String,
        outDir: String,
        options: DownloadOptions = DownloadOptions(),
        onProgress: ((DownloadProgress) -> Unit)? = null,
        cancelSignal: CancelSignal? = null,
        onLog: LogCallback? = null,
    ): DownloadResult = runPython {
        val progress = onProgress?.let { listener ->
            ProgressCallback { json -> listener(DownloadProgress.parse(json)) }
        }
        val raw = module.callAttr(
            "download",
            url,
            formatSpec,
            outDir,
            options.toJson(),
            progress,
            cancelSignal,
            onLog,
        ).toString()
        DownloadResult.parse(raw)
    }

    /** Re-reads the captured site sessions (after the challenge or sign-in WebView). */
    fun refreshSessions() = runPython {
        module.callAttr("set_site_user_agents", SiteSessions.userAgentsJson(app))
        Unit
    }

    /** JSON {version, ejs_version} of a downloaded release zipapp, read without running it. */
    fun inspectZipapp(path: String): String = runPython {
        updater.callAttr("inspect_zipapp", path).toString()
    }

    /**
     * Stages a verified release and switches to it now. If it fails to import or configure,
     * it is rejected, the bundled release is restored, and the error is rethrown.
     */
    fun installUpdate(zipappPath: String, ejsWheelPath: String): String = runPython {
        val installed = updater.callAttr("install", updatesRoot.absolutePath, zipappPath, ejsWheelPath).toString()
        updater.callAttr("purge_modules")
        activateAndConfigure()
        if (updatedVersion != installed) error("yt-dlp $installed could not be loaded on this device")
        installed
    }

    /** Deletes any updated release and goes back to the one bundled in the APK. */
    fun revertToBundled() = runPython {
        updater.callAttr("reset", updatesRoot.absolutePath)
        updatedVersion = null
        configureModules()
    }

    /** Runs on the Python thread. Falls back to the bundled release if the update breaks. */
    private fun activateAndConfigure() {
        val active = if (YtDlpUpdater.enabled) {
            updater.callAttr("activate", updatesRoot.absolutePath)?.toString()
        } else {
            null
        }
        try {
            configureModules()
            updatedVersion = active
        } catch (t: Throwable) {
            if (active == null) throw t
            Log.e(TAG, "yt-dlp $active failed to load; reverting to the bundled release", t)
            updater.callAttr("reject_active", updatesRoot.absolutePath)
            updatedVersion = null
            configureModules()
        }
    }

    private fun configureModules() {
        py.getModule("android_shims")
        val cache = File(app.cacheDir, "yt-dlp").apply { mkdirs() }
        module.callAttr(
            "configure",
            cache.absolutePath,
            SiteSessions.cookieFile(app).absolutePath,
            JsSandboxBridge.get(app),
            HttpEngineBridge.get(app),
            PoTokenMinter.get(app),
            HeadlessBrowser.get(app),
        )
        module.callAttr("set_site_user_agents", SiteSessions.userAgentsJson(app))
        version = module.callAttr("ytdlp_version").toString()
    }

    private fun <T> runPython(block: () -> T): T = pythonExecutor.submit<T> { block() }.get()

    companion object {
        private const val TAG = "YtDlpBridge"

        @Volatile private var instance: YtDlpBridge? = null

        /** Single thread for every Python call (Chaquopy + ART stability). */
        private val pythonExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, "ytdlp-python").apply { isDaemon = true }
        }

        /**
         * System language(s) plus English for captions. Prefer [context] locales when
         * available; otherwise [Locale.getDefault]. Never returns `"all"`.
         */
        fun defaultSubtitleLangs(context: Context? = null): List<String> {
            val out = linkedSetOf<String>()
            if (context != null) {
                val locales = ConfigurationCompat.getLocales(context.resources.configuration)
                for (i in 0 until locales.size()) {
                    val loc = locales[i] ?: continue
                    out.add(loc.toLanguageTag())
                    loc.language.takeIf { it.isNotBlank() }?.let { out.add(it) }
                }
            }
            if (out.isEmpty()) {
                val fallback = Locale.getDefault()
                out.add(fallback.toLanguageTag())
                fallback.language.takeIf { it.isNotBlank() }?.let { out.add(it) }
            }
            out.add("en")
            return out.toList()
        }

        /** The bridge if Python is already running; never starts it (safe on the main thread). */
        fun peek(): YtDlpBridge? = instance

        fun get(context: Context): YtDlpBridge {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val app = context.applicationContext
                if (!Python.isStarted()) {
                    Python.start(AndroidPlatform(app))
                }
                val bridge = YtDlpBridge(app, Python.getInstance())
                try {
                    // android_shims must land before yt_dlp imports subprocess, and an
                    // updated release must be on sys.path before yt_dlp is imported at all.
                    bridge.runPython {
                        bridge.py.getModule("android_shims")
                        bridge.activateAndConfigure()
                    }
                    Log.i(TAG, "Python bridge ready: ${bridge.ping()}")
                } catch (t: Throwable) {
                    Log.e(TAG, "Python bridge warmup failed", t)
                    throw t
                }
                return bridge.also { instance = it }
            }
        }
    }
}

/** The user-facing choices; their names match `PRESETS` in ytdlp_bridge.py. */
enum class Preset(val key: String) {
    SHARE("share"),
    /** Share for recipients without AV1/Opus decoders: H.264 + AAC. */
    SHARE_COMPAT("share_compat"),
    HD("hd"),
    ARCHIVE("archive"),
    AUDIO("audio"),
    ;

    companion object {
        fun fromKey(key: String?): Preset? = entries.firstOrNull { it.key == key }
    }
}

/** What yt-dlp selected for one preset. */
data class PresetChoice(
    val formatIds: List<String>,
    val height: Int?,
    val fps: Double?,
    val vcodec: String?,
    val acodec: String?,
    val estimatedBytes: Long?,
    val protocols: List<String>,
    /** Languages of the audio tracks, main track first (Archive keeps one per language). */
    val audioLanguages: List<String> = emptyList(),
) {
    companion object {
        fun parse(o: JSONObject): PresetChoice = PresetChoice(
            formatIds = o.optJSONArray("format_ids").strings(),
            height = o.optIntOrNull("height"),
            fps = o.optDoubleOrNull("fps"),
            vcodec = o.optStringOrNull("vcodec"),
            acodec = o.optStringOrNull("acodec"),
            estimatedBytes = o.optLongOrNull("estimated_bytes"),
            protocols = o.optJSONArray("protocols").strings(),
            audioLanguages = o.optJSONArray("audio_languages").strings(),
        )
    }
}

data class ProbeResult(
    val id: String?,
    val title: String,
    val duration: Double?,
    val uploader: String?,
    /** Canonical single-video URL; differs from the shared URL for playlist/channel links. */
    val webpageUrl: String?,
    val extractor: String?,
    val presets: Map<Preset, PresetChoice>,
    /** False when YouTube's JS challenges could not run (no usable WebView sandbox). */
    val jsChallengesSolved: Boolean = true,
    /** True when BotGuard can mint YouTube PO tokens on this device. */
    val poTokensAvailable: Boolean = false,
    /** The site extractor failed and the Generic extractor found the media instead. */
    val genericFallback: Boolean = false,
) {
    val isYouTube: Boolean get() = extractor?.startsWith("Youtube", ignoreCase = true) == true

    companion object {
        fun parse(raw: String): ProbeResult {
            val o = JSONObject(raw)
            val presetsJson = o.optJSONObject("presets") ?: JSONObject()
            val presets = buildMap {
                for (key in presetsJson.keys()) {
                    val preset = Preset.fromKey(key) ?: continue
                    put(preset, PresetChoice.parse(presetsJson.getJSONObject(key)))
                }
            }
            return ProbeResult(
                id = o.optStringOrNull("id"),
                title = o.optString("title", "video"),
                duration = o.optDoubleOrNull("duration"),
                uploader = o.optStringOrNull("uploader"),
                webpageUrl = o.optStringOrNull("webpage_url"),
                extractor = o.optStringOrNull("extractor"),
                presets = presets,
                jsChallengesSolved = o.optString("js_challenges", "solved") == "solved",
                poTokensAvailable = o.optString("po_tokens") == "available",
                genericFallback = o.optBoolean("generic_fallback"),
            )
        }
    }
}

/** One fragment of a segmented (DASH) stream; [url] or [path] relative to the base URL. */
data class Fragment(val url: String?, val path: String?, val range: String?)

/** How to fetch one stream; produced by yt-dlp, executed by NativeTransfer. */
data class StreamPlan(
    val formatId: String,
    val protocol: String,
    val url: String,
    val manifestUrl: String?,
    val fragmentBaseUrl: String?,
    val fragments: List<Fragment>,
    val headers: Map<String, String>,
    val cookie: String?,
    val filesize: Long?,
    val httpChunkSize: Long?,
    val ext: String,
    val vcodec: String?,
    val acodec: String?,
    val height: Int?,
    /** False when the stream needs a yt-dlp downloader feature the native engine lacks. */
    val native: Boolean,
    val language: String? = null,
    val formatNote: String? = null,
    /** Total bitrate in kbit/s as yt-dlp reports it. */
    val tbr: Double? = null,
) {
    val hasVideo: Boolean get() = vcodec != null
    val hasAudio: Boolean get() = acodec != null

    /** All request headers, including the cookie yt-dlp's jar holds for this URL. */
    fun requestHeaders(): Map<String, String> =
        if (cookie.isNullOrBlank()) headers else headers + ("Cookie" to cookie)

    companion object {
        fun parse(o: JSONObject): StreamPlan {
            val headersJson = o.optJSONObject("headers") ?: JSONObject()
            val fragArr = o.optJSONArray("fragments") ?: JSONArray()
            return StreamPlan(
                formatId = o.getString("format_id"),
                protocol = o.optString("protocol"),
                url = o.optString("url"),
                manifestUrl = o.optStringOrNull("manifest_url"),
                fragmentBaseUrl = o.optStringOrNull("fragment_base_url"),
                fragments = List(fragArr.length()) { i ->
                    val f = fragArr.getJSONObject(i)
                    Fragment(f.optStringOrNull("url"), f.optStringOrNull("path"), f.optStringOrNull("range"))
                },
                headers = buildMap { for (k in headersJson.keys()) put(k, headersJson.getString(k)) },
                cookie = o.optStringOrNull("cookie"),
                filesize = o.optLongOrNull("filesize"),
                httpChunkSize = o.optLongOrNull("http_chunk_size"),
                ext = o.optString("ext", "bin"),
                vcodec = o.optStringOrNull("vcodec"),
                acodec = o.optStringOrNull("acodec"),
                height = o.optIntOrNull("height"),
                native = o.optBoolean("native"),
                language = o.optStringOrNull("language"),
                formatNote = o.optStringOrNull("format_note"),
                tbr = o.optDoubleOrNull("tbr"),
            )
        }
    }
}

data class TransferPlan(
    val title: String?,
    val streams: List<StreamPlan>,
    val sidecars: List<DownloadSidecar>,
    val provenance: JSONObject?,
) {
    val native: Boolean get() = streams.all { it.native }

    companion object {
        fun parse(raw: String): TransferPlan {
            val o = JSONObject(raw)
            val streams = o.optJSONArray("streams") ?: JSONArray()
            return TransferPlan(
                title = o.optStringOrNull("title"),
                streams = List(streams.length()) { StreamPlan.parse(streams.getJSONObject(it)) },
                sidecars = parseSidecars(o.optJSONArray("sidecars")),
                provenance = o.optJSONObject("provenance"),
            )
        }
    }
}

data class DownloadProgress(
    val status: String,
    val downloaded: Long = 0,
    val total: Long = 0,
    val speed: Double? = null,
    val eta: Long? = null,
    val filename: String? = null,
) {
    companion object {
        fun parse(raw: String): DownloadProgress {
            val o = JSONObject(raw)
            return DownloadProgress(
                status = o.optString("status"),
                downloaded = o.optLong("downloaded"),
                total = o.optLong("total"),
                speed = o.optDoubleOrNull("speed"),
                eta = o.optLongOrNull("eta"),
                filename = o.optStringOrNull("filename"),
            )
        }
    }
}

data class DownloadSidecar(val path: String, val kind: String)

/** One media file written by a download; a comma format selector produces several. */
data class DownloadedFile(
    val path: String,
    val formatId: String,
    val ext: String,
    val bytes: Long,
    val vcodec: String?,
    val acodec: String?,
    val language: String? = null,
) {
    val hasVideo: Boolean get() = !vcodec.isNullOrBlank() && vcodec != "none"
    val hasAudio: Boolean get() = !acodec.isNullOrBlank() && acodec != "none"
}

data class DownloadResult(
    val filepath: String,
    val title: String?,
    val ext: String?,
    val files: List<DownloadedFile> = emptyList(),
    val sidecars: List<DownloadSidecar> = emptyList(),
    /** yt-dlp's account of what was fetched; folded into the archive manifest verbatim. */
    val provenance: JSONObject? = null,
) {
    fun fileFor(formatId: String): DownloadedFile? = files.firstOrNull { it.formatId == formatId }

    companion object {
        fun parse(raw: String): DownloadResult {
            val o = JSONObject(raw)
            val fileArr = o.optJSONArray("files") ?: JSONArray()
            val files = List(fileArr.length()) { i ->
                val f = fileArr.getJSONObject(i)
                DownloadedFile(
                    path = f.getString("path"),
                    formatId = f.optString("format_id"),
                    ext = f.optString("ext"),
                    bytes = f.optLong("bytes"),
                    vcodec = f.optStringOrNull("vcodec"),
                    acodec = f.optStringOrNull("acodec"),
                    language = f.optStringOrNull("language"),
                )
            }
            return DownloadResult(
                filepath = o.getString("filepath"),
                title = o.optStringOrNull("title"),
                ext = o.optStringOrNull("ext"),
                files = files,
                sidecars = parseSidecars(o.optJSONArray("sidecars")),
                provenance = o.optJSONObject("provenance"),
            )
        }
    }
}

private fun parseSidecars(arr: JSONArray?): List<DownloadSidecar> {
    if (arr == null) return emptyList()
    return List(arr.length()) { i ->
        val s = arr.getJSONObject(i)
        DownloadSidecar(path = s.getString("path"), kind = s.optString("kind", "infojson"))
    }
}

private fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else List(length()) { getString(it) }

private fun JSONObject.optStringOrNull(key: String): String? =
    if (isNull(key)) null else optString(key).ifEmpty { null }

private fun JSONObject.optIntOrNull(key: String): Int? =
    if (isNull(key) || !has(key)) null else optInt(key)

private fun JSONObject.optLongOrNull(key: String): Long? =
    if (isNull(key) || !has(key)) null else optLong(key)

private fun JSONObject.optDoubleOrNull(key: String): Double? =
    if (isNull(key) || !has(key)) null else optDouble(key)

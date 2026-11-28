package org.gnosco.share2archivetoday.ytdlp

import android.content.Context
import android.util.Log
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.IsolateTerminatedException
import androidx.javascriptengine.JavaScriptIsolate
import androidx.javascriptengine.JavaScriptSandbox
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Runs yt-dlp's EJS challenge solver on the device's V8 (WebView's isolated process).
 *
 * Called from the Python thread by `android_jsc.AndroidSandboxJCP`, so every method here
 * blocks; none may run on the main thread.
 *
 * android_jsc wraps each script in a function scope, so one isolate is reused across solves
 * and V8 stays warm. The isolate and the sandbox connection are recycled periodically,
 * because isolate memory is only fully released when they close. When the WebView provider
 * has no usable JavaScriptSandbox (some de-Googled ROMs), scripts run in a hidden WebView.
 */
class JsSandboxBridge private constructor(private val appContext: Context) {

    private val lock = Any()
    private var sandbox: JavaScriptSandbox? = null
    private var isolate: JavaScriptIsolate? = null
    private var evaluationsOnSandbox = 0

    @Volatile private var sandboxAvailability: Boolean? = null

    /** Cached: yt-dlp asks repeatedly and the check must stay cheap. */
    fun isAvailable(): Boolean = sandboxUsable() || HeadlessBrowser.get(appContext).isAvailable()

    /** Evaluates [code] and returns its completion value as a string. */
    fun evaluate(code: String): String {
        if (!sandboxUsable()) return HeadlessBrowser.get(appContext).evaluate(code, (TIMEOUT_SECONDS * 1000).toInt())
        synchronized(lock) {
            var lastError: Throwable? = null
            for (attempt in 0 until 2) {
                val iso = isolate() ?: break
                try {
                    return iso.evaluateJavaScriptAsync(code).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } catch (e: TimeoutException) {
                    resetSandbox()
                    throw IllegalStateException("JS challenge timed out after ${TIMEOUT_SECONDS}s", e)
                } catch (e: ExecutionException) {
                    val cause = e.cause ?: e
                    if (cause !is IsolateTerminatedException) throw cause
                    // The sandbox process died or the isolate ran out of memory; retry once on
                    // a fresh connection.
                    Log.w(TAG, "Isolate terminated (attempt $attempt)", cause)
                    lastError = cause
                    resetSandbox()
                } finally {
                    recycleIfDue()
                }
            }
            throw lastError ?: IllegalStateException("JS challenge failed")
        }
    }

    private fun sandboxUsable(): Boolean {
        sandboxAvailability?.let { return it }
        val result = runCatching { JavaScriptSandbox.isSupported() && connect() != null }
            .onFailure { Log.w(TAG, "JavaScriptSandbox unavailable", it) }
            .getOrDefault(false)
        sandboxAvailability = result
        return result
    }

    private fun isolate(): JavaScriptIsolate? {
        isolate?.let { return it }
        val sb = connect() ?: return null
        val params = IsolateStartupParameters()
        if (sb.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT)) {
            params.setMaxEvaluationReturnSizeBytes(MAX_RETURN_BYTES)
        }
        return sb.createIsolate(params).also { isolate = it }
    }

    /**
     * Connects lazily. Returns null when the sandbox exists but cannot take the ~2-3 MB
     * YouTube player script in one evaluation (Binder transaction limit).
     */
    private fun connect(): JavaScriptSandbox? = synchronized(lock) {
        sandbox?.let { return it }
        val sb = JavaScriptSandbox.createConnectedInstanceAsync(appContext)
            .get(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        if (!sb.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_EVALUATE_WITHOUT_TRANSACTION_LIMIT)) {
            Log.w(TAG, "JavaScriptSandbox lacks EVALUATE_WITHOUT_TRANSACTION_LIMIT; using WebView")
            runCatching { sb.close() }
            return null
        }
        sandbox = sb
        evaluationsOnSandbox = 0
        sb
    }

    private fun recycleIfDue() {
        evaluationsOnSandbox++
        if (evaluationsOnSandbox >= RECYCLE_AFTER_EVALUATIONS) resetSandbox()
    }

    private fun resetSandbox() = synchronized(lock) {
        runCatching { isolate?.close() }
        isolate = null
        runCatching { sandbox?.close() }
        sandbox = null
        evaluationsOnSandbox = 0
    }

    companion object {
        private const val TAG = "JsSandboxBridge"
        private const val TIMEOUT_SECONDS = 60L
        private const val CONNECT_TIMEOUT_SECONDS = 15L
        private const val MAX_RETURN_BYTES = 32 * 1024 * 1024
        private const val RECYCLE_AFTER_EVALUATIONS = 16

        @Volatile private var instance: JsSandboxBridge? = null

        fun get(context: Context): JsSandboxBridge =
            instance ?: synchronized(this) {
                instance ?: JsSandboxBridge(context.applicationContext).also { instance = it }
            }
    }
}

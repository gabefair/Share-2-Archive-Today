package org.gnosco.share2archivetoday.download.service

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** FIFO list of downloads still owed, surviving process death. */
internal class DownloadQueueStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun all(): List<DownloadRequest> = loadMutable()

    @Synchronized
    fun add(request: DownloadRequest, replace: Boolean): Boolean {
        val list = loadMutable()
        val index = list.indexOfFirst { it.downloadId == request.downloadId }
        if (index >= 0) {
            if (!replace) return false
            list[index] = request
        } else {
            list.add(request)
        }
        save(list)
        return true
    }

    var adoptedLegacyJobs: Boolean
        get() = prefs.getBoolean(KEY_ADOPTED, false)
        set(value) = prefs.edit().putBoolean(KEY_ADOPTED, value).apply()

    @Synchronized
    fun clear() {
        prefs.edit().remove(KEY).apply()
    }

    @Synchronized
    fun remove(downloadId: String): Boolean {
        val list = loadMutable()
        val removed = list.removeAll { it.downloadId == downloadId }
        if (removed) save(list)
        return removed
    }

    private fun loadMutable(): MutableList<DownloadRequest> {
        val raw = prefs.getString(KEY, null) ?: return mutableListOf()
        val arr = JSONArray(raw)
        return buildList {
            for (i in 0 until arr.length()) {
                runCatching {
                    add(DownloadRequest.fromJson(JSONObject(arr.getString(i))))
                }
            }
        }.toMutableList()
    }

    private fun save(list: List<DownloadRequest>) {
        val arr = JSONArray()
        for (req in list) {
            arr.put(req.toJson().toString())
        }
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    companion object {
        private const val PREFS = "download_queue"
        private const val KEY = "fifo"
        private const val KEY_ADOPTED = "adopted_legacy_jobs"

        fun get(context: Context) = DownloadQueueStore(context)
    }
}
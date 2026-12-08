package org.gnosco.share2archivetoday.download.service

import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update

/**
 * Limits how many downloads transfer at once: one on mobile data, two on Wi-Fi.
 *
 * Unscheduled backlog entries sit in [DownloadQueueStore] until [DownloadQueue.pump]
 * schedules them while the app is visible. Among jobs already registered with
 * JobScheduler, only [DownloadJobService.maxSlots] may transfer bytes at once; the rest
 * wait here in FIFO order. A job still waiting for Wi-Fi has not started and takes no slot.
 */
class DownloadSlots {

    private val waiting = ArrayList<String>()
    private var running = 0
    private val changes = MutableStateFlow(0L)

    val runningCount: Int @Synchronized get() = running
    val queuedCount: Int @Synchronized get() = waiting.size

    /** Whether a download started now would have to wait. */
    @Synchronized
    fun isFull(limit: Int): Boolean = running + waiting.size >= limit

    /** Re-checks the waiters, after the network or a cancel flag changed. */
    fun poke() = changes.update { it + 1 }

    /**
     * Suspends until [id] may start and returns true, or returns false once [cancelled]
     * reports true (call [poke] after setting it). Every true result needs a [release].
     *
     * @param onQueued called with the 1-based queue position whenever it changes.
     */
    suspend fun acquire(
        id: String,
        limit: () -> Int,
        cancelled: () -> Boolean,
        onQueued: (position: Int) -> Unit,
    ): Boolean {
        synchronized(this) { waiting += id }
        var acquired = false
        var shownPosition = 0
        try {
            changes.first {
                if (cancelled()) return@first true
                val position = synchronized(this) {
                    val index = waiting.indexOf(id)
                    if (index == 0 && running < limit()) {
                        waiting.removeAt(0)
                        running++
                        acquired = true
                    }
                    index + 1
                }
                if (!acquired && position != shownPosition) {
                    shownPosition = position
                    onQueued(position)
                }
                acquired
            }
        } finally {
            if (!acquired) synchronized(this) { waiting.remove(id) }
            // The queue moved either way; let the others re-check their position.
            poke()
        }
        return acquired
    }

    fun release() {
        synchronized(this) { running-- }
        poke()
    }

    companion object {
        const val MOBILE_SLOTS = 1
        const val WIFI_SLOTS = 2

        /** A VPN's capabilities carry the transports of the network underneath it. */
        fun limitFor(caps: NetworkCapabilities?): Int =
            if (caps != null &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            ) {
                WIFI_SLOTS
            } else {
                MOBILE_SLOTS
            }
    }
}

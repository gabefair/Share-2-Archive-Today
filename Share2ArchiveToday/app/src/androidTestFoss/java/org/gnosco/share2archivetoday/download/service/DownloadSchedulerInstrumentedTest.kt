package org.gnosco.share2archivetoday.download.service

import android.app.job.JobScheduler
import android.content.Context
import android.net.NetworkCapabilities
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.gnosco.share2archivetoday.download.ui.DownloadHistoryActivity
import org.gnosco.share2archivetoday.ytdlp.Preset
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Schedules and cancels a real user-initiated data transfer job. UIDT jobs may only be
 * scheduled while the app is visible, so an activity is in front throughout.
 */
@RunWith(AndroidJUnit4::class)
class DownloadSchedulerInstrumentedTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scheduler = context.getSystemService(JobScheduler::class.java)

    private fun request(id: String, wifiOnly: Boolean) = DownloadRequest(
        downloadId = id,
        url = "https://invalid.example/never-fetched",
        originalUrl = "https://invalid.example/never-fetched",
        title = "UIDT smoke test",
        preset = Preset.HD,
        formatIds = listOf("0"),
        estimatedBytes = 1_000_000,
        wifiOnly = wifiOnly,
    )

    @After
    fun tearDown() {
        DownloadQueue.cancel(context, "uidt-smoke")
        DownloadQueue.cancel(context, "uidt-wifi")
    }

    @Test
    fun schedulesAUserInitiatedJobAndCancelsIt() {
        ActivityScenario.launch(DownloadHistoryActivity::class.java).use {
            assertTrue(DownloadQueue.offer(context, request("uidt-smoke", wifiOnly = false)))
            val id = DownloadScheduler.jobIdFor("uidt-smoke")
            val job = scheduler.getPendingJob(id)
            assertNotNull(job)
            assertTrue(job!!.isUserInitiated)
            val network = job.requiredNetwork!!
            assertTrue(network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
            assertFalse(network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            assertFalse("must run behind a VPN", network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))

            DownloadQueue.cancel(context, "uidt-smoke")
            assertNull(scheduler.getPendingJob(id))
        }
    }

    @Test
    fun waitForWifiAddsTheUnmeteredConstraint() {
        ActivityScenario.launch(DownloadHistoryActivity::class.java).use {
            assertTrue(DownloadQueue.offer(context, request("uidt-wifi", wifiOnly = true)))
            val job = scheduler.getPendingJob(DownloadScheduler.jobIdFor("uidt-wifi"))!!
            assertTrue(job.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        }
    }

    @Test
    fun aSecondIdenticalStartDoesNotReplaceTheRunningJob() {
        ActivityScenario.launch(DownloadHistoryActivity::class.java).use {
            assertTrue(DownloadQueue.offer(context, request("uidt-smoke", wifiOnly = false)))
            val first = scheduler.getPendingJob(DownloadScheduler.jobIdFor("uidt-smoke"))
            assertTrue(DownloadScheduler.enqueue(context, request("uidt-smoke", wifiOnly = true)))
            val second = scheduler.getPendingJob(DownloadScheduler.jobIdFor("uidt-smoke"))
            // Still the original constraints: re-sharing a link must not restart its download.
            assertFalse(second!!.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
            assertNotNull(first)
        }
    }
}

package org.gnosco.share2archivetoday.download.service

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.gnosco.share2archivetoday.ArchiveToday
import org.gnosco.share2archivetoday.BuildConfig
import org.gnosco.share2archivetoday.R
import org.gnosco.share2archivetoday.download.DownloadErrorMessages
import org.gnosco.share2archivetoday.download.history.ArchiveBundleStore
import org.gnosco.share2archivetoday.download.history.BestPartialStore
import org.gnosco.share2archivetoday.download.history.DownloadHistoryStore
import org.gnosco.share2archivetoday.download.history.HistoryEntry
import org.gnosco.share2archivetoday.ytdlp.ArchiveManifest
import org.gnosco.share2archivetoday.ytdlp.DownloadNaming
import org.gnosco.share2archivetoday.ytdlp.DownloadsPublisher
import org.gnosco.share2archivetoday.ytdlp.MediaTypes
import org.gnosco.share2archivetoday.ytdlp.TimestampProofs
import org.gnosco.share2archivetoday.ytdlp.YtDlpBridge
import org.gnosco.share2archivetoday.ytdlp.YtDlpFailureClassifier

sealed class DownloadOutcome {
    data class Success(val uri: Uri) : DownloadOutcome()
    /** @param verifyUrl set when the site asked for a human check the user can pass in the app. */
    data class Failed(val message: String, val retryable: Boolean, val verifyUrl: String? = null) : DownloadOutcome()
    data object Cancelled : DownloadOutcome()
    /** Stopped by the system (network lost, quota); the job is rescheduled and resumes. */
    data object Interrupted : DownloadOutcome()
}

/**
 * Runs yt-dlp + publish + history for one [DownloadRequest].
 *
 * Cancellation is polled via the cancel flag. When [interrupted] reports true at that
 * point, the stop came from the system rather than the user, so nothing is recorded in
 * history and the partial files stay for the rescheduled job.
 */
class DownloadPipeline(
    private val context: Context,
    private val onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    private val onStatus: (String) -> Unit = {},
    private val interrupted: () -> Boolean = { false },
) {
    private val history = DownloadHistoryStore(context)
    private val partials = BestPartialStore(context)
    private val archiveBundles = ArchiveBundleStore(context)

    fun run(request: DownloadRequest, cancelSignal: AtomicBoolean): DownloadOutcome {
        return try {
            val copies = DownloadsPublisher.peakCopies(request.formatIds.size) +
                (if (request.keepOriginalStreams) 1 else 0)
            if (!DownloadsPublisher.hasRoomFor(context, request.estimatedBytes, copies)) {
                throw java.io.IOException("Not enough space left on device for this download")
            }

            val executor = DownloadExecutor(
                context = context,
                bridge = YtDlpBridge.get(context),
                partials = partials,
                onProgress = onProgress,
                onStatus = onStatus,
                cancelled = { cancelSignal.get() },
            )
            val result = executor.execute(request)

            if (cancelSignal.get()) return stopped(request)

            // Re-check space before the publish copy (mux peak may have filled the disk).
            if (!DownloadsPublisher.hasRoomFor(context, result.primary.file.length(), copies = 2)) {
                throw java.io.IOException("Not enough space left on device for this download")
            }

            onStatus("Saving…")
            val published = publishAll(request, result)
            val hasBundle = request.archiveMetadata && archiveBundles.exists(request.downloadId)
            val videoId = request.videoId
                ?: result.provenance?.optString("id")?.takeIf { it.isNotBlank() }
            val webpageUrl = request.webpageUrl
                ?: result.provenance?.optString("webpage_url")?.takeIf { it.isNotBlank() }
            val contentHash = published.sha256
            val storageFolder = published.storageFolder

            history.add(
                HistoryEntry(
                    id = request.downloadId,
                    url = request.originalUrl,
                    title = request.title,
                    mediaStoreUri = published.uri.toString(),
                    success = true,
                    error = null,
                    timestamp = System.currentTimeMillis(),
                    estimatedBytes = result.primary.file.length(),
                    webpageUrl = webpageUrl,
                    videoId = videoId,
                    retry = request,
                    hasArchiveBundle = hasBundle,
                    contentHash = contentHash,
                    storageFolder = storageFolder,
                    timestampSummary = published.timestampSummary,
                )
            )
            partials.clear(request.downloadId)
            DownloadOutcome.Success(published.uri)
        } catch (t: Throwable) {
            val kind = YtDlpFailureClassifier.classify(t)
            val cancelled = cancelSignal.get() || kind == YtDlpFailureClassifier.Kind.CANCELLED
            if (cancelled) return stopped(request)
            val friendly = DownloadErrorMessages.message(context, t)
            Log.e(TAG, "Download failed kind=$kind for ${request.url}", t)
            history.add(
                HistoryEntry(
                    id = request.downloadId,
                    url = request.originalUrl,
                    title = request.title,
                    mediaStoreUri = null,
                    success = false,
                    error = friendly,
                    timestamp = System.currentTimeMillis(),
                    estimatedBytes = null,
                    webpageUrl = request.webpageUrl,
                    videoId = request.videoId,
                    retry = request,
                )
            )
            // 403 usually means a stale extractor or a blocked client; silently retrying it
            // only adds bot pressure. The user can still retry from History.
            val retryable = kind == YtDlpFailureClassifier.Kind.NETWORK
            val verifyUrl = request.url.takeIf { kind == YtDlpFailureClassifier.Kind.BOT_CHECK }
            DownloadOutcome.Failed(friendly, retryable, verifyUrl)
        } finally {
            runCatching { partials.gc(keepIds = setOf(request.downloadId)) }
        }
    }

    private fun stopped(request: DownloadRequest): DownloadOutcome {
        if (interrupted()) return DownloadOutcome.Interrupted
        recordCancel(request)
        return DownloadOutcome.Cancelled
    }

    private fun recordCancel(request: DownloadRequest) {
        history.add(
            HistoryEntry(
                id = request.downloadId,
                url = request.originalUrl,
                title = request.title,
                mediaStoreUri = null,
                success = false,
                error = context.getString(R.string.download_cancelled),
                timestamp = System.currentTimeMillis(),
                estimatedBytes = null,
                webpageUrl = request.webpageUrl,
                videoId = request.videoId,
                retry = request,
            )
        )
    }

    private data class PublishResult(
        val uri: Uri,
        val storageFolder: String,
        val sha256: String,
        val timestampSummary: String?,
    )

    private fun publishAll(request: DownloadRequest, result: DownloadExecutor.Result): PublishResult {
        val baseName = DownloadNaming.sanitize(request.title)
        val id = result.provenance?.optString("id").orEmpty()
        val storageFolder = DownloadNaming.folderName(
            baseName,
            DownloadNaming.sanitize(id.ifBlank { request.downloadId }, maxChars = 16),
        )

        val manifestArtifacts = mutableListOf<ArchiveManifest.Artifact>()
        var primary: DownloadsPublisher.Published? = null

        for (artifact in result.allArtifacts) {
            val name = DownloadNaming.artifactName(baseName, "", artifact.file.extension)
            val published = DownloadsPublisher.publish(
                context,
                artifact.file,
                name,
                artifact.mimeType,
                storageFolder,
            )
            if (primary == null) primary = published
            manifestArtifacts += ArchiveManifest.Artifact(
                displayName = published.displayName,
                file = artifact.file,
                kind = artifact.role,
                sha256 = published.sha256,
            )
        }

        // Subtitles and the thumbnail are not personal data: published beside the video with
        // matching names so players pick them up.
        for (sidecar in result.sidecars.filter { it.kind in PUBLIC_SIDECARS }) {
            val file = File(sidecar.path)
            if (!file.isFile) continue
            val name = DownloadNaming.sidecarName(baseName, file.name)
            val published = runCatching {
                DownloadsPublisher.publish(context, file, name, MediaTypes.sidecarMime(file.name), storageFolder)
            }.onFailure { Log.w(TAG, "Could not publish $name", it) }.getOrNull() ?: continue
            manifestArtifacts += ArchiveManifest.Artifact(published.displayName, file, sidecar.kind, published.sha256)
        }

        if (result.originals.isNotEmpty()) {
            onStatus("Saving original streams…")
            val folder = "$storageFolder/$ORIGINALS_FOLDER"
            for (original in result.originals) {
                val name = "$baseName.${original.file.name}"
                val published = DownloadsPublisher.publish(context, original.file, name, original.mimeType, folder)
                manifestArtifacts += ArchiveManifest.Artifact(
                    "$ORIGINALS_FOLDER/${published.displayName}", original.file, original.role, published.sha256,
                )
            }
        }

        val bundleArtifacts = if (request.archiveMetadata) {
            storeArchiveBundle(request.downloadId, result, baseName)
        } else {
            emptyList()
        }
        val manifest = writeManifest(request, result, baseName, storageFolder, manifestArtifacts + bundleArtifacts)
        val timestampSummary = if (request.timestampProof && manifest != null) {
            stampManifest(manifest, storageFolder)
        } else {
            null
        }

        val first = primary ?: error("Nothing was published")
        return PublishResult(
            uri = first.uri,
            storageFolder = storageFolder,
            sha256 = first.sha256,
            timestampSummary = timestampSummary,
        )
    }

    /**
     * Asks a Time-Stamp Authority and OpenTimestamps calendars to attest the manifest's hash
     * (only the hash leaves the device). Failure is logged, never fatal: the capture stands.
     */
    private fun stampManifest(manifest: File, storageFolder: String): String? {
        onStatus("Requesting timestamp proof…")
        val proofs = runCatching { TimestampProofs.stamp(context, manifest) }
            .onFailure { Log.w(TAG, "Timestamp proofs failed", it) }
            .getOrDefault(emptyList())
        for (proof in proofs) {
            runCatching {
                val mime = if (proof.kind == "rfc3161") "application/timestamp-reply" else "application/octet-stream"
                DownloadsPublisher.publish(context, proof.file, proof.file.name, mime, storageFolder)
            }.onFailure { Log.w(TAG, "Could not publish ${proof.file.name}", it) }
        }
        if (proofs.isEmpty()) return context.getString(R.string.download_timestamp_failed)
        return proofs.joinToString("\n") { proof ->
            when (proof.kind) {
                "rfc3161" -> context.getString(R.string.download_timestamp_rfc3161, proof.time, proof.service)
                else -> context.getString(R.string.download_timestamp_ots, proof.service)
            }
        }
    }

    /**
     * Sidecars that can carry personal data (info.json, description, comments) stay in
     * app-private storage; History can open, share, or export them on request.
     */
    private fun storeArchiveBundle(
        downloadId: String,
        result: DownloadExecutor.Result,
        baseName: String,
    ): List<ArchiveManifest.Artifact> {
        for (sidecar in result.sidecars) {
            if (sidecar.kind in PUBLIC_SIDECARS) continue
            val file = File(sidecar.path)
            if (!file.isFile) continue
            val name = DownloadNaming.sidecarName(baseName, file.name)
            archiveBundles.putFile(downloadId, file, name)
        }
        return archiveBundles.listArtifacts(downloadId)
            .filter { it.kind != "manifest" }
            .map { ArchiveManifest.Artifact(it.displayName, it.file, it.kind) }
    }

    /**
     * The manifest holds only hashes, URLs, versions and timestamps, so it is published
     * beside the media for every download: chain of custody must survive an uninstall.
     */
    private fun writeManifest(
        request: DownloadRequest,
        result: DownloadExecutor.Result,
        baseName: String,
        storageFolder: String,
        artifacts: List<ArchiveManifest.Artifact>,
    ): File? {
        return runCatching {
            val json = ArchiveManifest.build(
                capture = ArchiveManifest.Capture(
                    originalUrl = request.originalUrl,
                    resolvedUrl = request.url.takeIf { it != request.originalUrl },
                    appVersion = BuildConfig.VERSION_NAME,
                    appFlavor = BuildConfig.FLAVOR,
                    ytdlpVersion = runCatching { YtDlpBridge.get(context).version }
                        .getOrDefault("unknown"),
                    remuxTool = result.remuxTool,
                    remuxOperation = result.remuxOperation,
                    pageArchiveUrl = ArchiveToday.submissionUrl(request.originalUrl),
                    notes = result.notes,
                    transcode = result.transcode,
                    containerEdits = result.containerEdits,
                    timestampProofRequested = request.timestampProof,
                ),
                provenance = result.provenance,
                artifacts = artifacts,
            )
            val name = baseName + ArchiveManifest.FILE_SUFFIX
            val file = File(partials.workDir(request.downloadId), name).apply { writeText(json) }
            DownloadsPublisher.publish(context, file, name, "application/json", storageFolder)
            file
        }.onFailure { Log.w(TAG, "Failed to write archive manifest", it) }.getOrNull()
    }

    companion object {
        private const val TAG = "DownloadPipeline"
        private const val ORIGINALS_FOLDER = "Original streams"
        private val PUBLIC_SIDECARS = setOf("subtitle", "thumbnail")
    }
}

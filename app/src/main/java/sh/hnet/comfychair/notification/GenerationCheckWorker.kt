package sh.hnet.comfychair.notification

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.suspendCancellableCoroutine
import sh.hnet.comfychair.ComfyUIClient
import sh.hnet.comfychair.connection.ConnectionManager
import sh.hnet.comfychair.storage.CredentialStorage
import sh.hnet.comfychair.storage.ServerStorage
import sh.hnet.comfychair.util.DebugLogger
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * WorkManager periodic worker that checks for completed generations
 * that weren't notified (e.g., because the app was killed during generation).
 *
 * This acts as a fallback mechanism to ensure notifications are eventually delivered.
 *
 * Runs every 15 minutes (minimum WorkManager interval).
 */
class GenerationCheckWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "GenCheckWorker"

        /**
         * Schedule the periodic generation check worker.
         * Safe to call multiple times - WorkManager deduplicates.
         */
        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val workRequest = PeriodicWorkRequestBuilder<GenerationCheckWorker>(
                repeatInterval = 5,
                repeatIntervalTimeUnit = TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .addTag(NotificationConstants.WORK_TAG_GENERATION_CHECK)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                NotificationConstants.WORK_NAME_GENERATION_CHECK,
                ExistingPeriodicWorkPolicy.KEEP,
                workRequest
            )

            DebugLogger.d(TAG, "Scheduled periodic generation check")
        }

        /**
         * One expedited check now (alarm wake-up path). Falls back to
         * regular work when the expedited quota is exhausted.
         */
        fun scheduleExpeditedCheck(context: Context) {
            try {
                val request = OneTimeWorkRequestBuilder<GenerationCheckWorker>()
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .addTag(NotificationConstants.WORK_TAG_GENERATION_CHECK)
                    .build()
                WorkManager.getInstance(context).enqueue(request)
                DebugLogger.d(TAG, "Scheduled expedited generation check")
            } catch (e: Exception) {
                DebugLogger.w(TAG, "Expedited check schedule failed: ${e.message}")
            }
        }

        /**
         * Cancel the periodic generation check worker.
         */
        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(NotificationConstants.WORK_NAME_GENERATION_CHECK)
            DebugLogger.d(TAG, "Cancelled periodic generation check")
        }
    }

    override suspend fun doWork(): Result {
        DebugLogger.d(TAG, "Running generation check")

        // Check if we have pending generation info
        if (!NotificationHelper.hasPendingGeneration(applicationContext)) {
            DebugLogger.d(TAG, "No pending generation to check")
            return Result.success()
        }

        val pendingGeneration = NotificationHelper.getPendingGeneration(applicationContext)
        if (pendingGeneration == null) {
            DebugLogger.d(TAG, "No pending generation info")
            return Result.success()
        }

        DebugLogger.i(TAG, "Checking pending generation: promptId=${Obfuscator.promptId(pendingGeneration.promptId)}, ownerId=${pendingGeneration.ownerId}")

        // Cold wake-up (alarm pulled a killed/frozen process back):
        // there is no live client and nobody is going to reconnect for
        // us, so rebuild a minimal one from the persisted server
        // record instead of retrying until the user reopens the app.
        // The beta7 log showed exactly that stall: repeated
        // "ComfyUIClient not available yet, will retry".
        val liveClient = ConnectionManager.clientOrNull
        val coldClient = if (liveClient == null) buildColdClient(pendingGeneration) else null
        val client = liveClient ?: coldClient
        if (client == null) {
            DebugLogger.w(TAG, "No client and no saved server to rebuild from, will retry")
            return Result.retry()
        }

        // Check if this prompt has already been notified
        if (NotificationHelper.hasNotified(applicationContext, pendingGeneration.promptId)) {
            DebugLogger.d(TAG, "Already notified for this promptId, clearing pending")
            NotificationHelper.clearPendingGeneration(applicationContext)
            GenerationForegroundService.stopIfIdle(applicationContext, otherActiveJobs(pendingGeneration.promptId))
            coldClient?.shutdown()
            return Result.success()
        }

        // Poll the server to check if the generation is complete
        return try {
            if (!ensureProtocol(client)) {
                DebugLogger.w(TAG, "Server unreachable for completion check, will retry")
                return Result.retry()
            }
            val isComplete = checkGenerationComplete(client, pendingGeneration.promptId)
            if (isComplete) {
                DebugLogger.i(TAG, "Pending generation is complete, showing notification")
                val isVideo = pendingGeneration.contentType == "VIDEO"
                NotificationHelper.showCompletionNotification(
                    context = applicationContext,
                    promptId = pendingGeneration.promptId,
                    ownerId = pendingGeneration.ownerId,
                    contentType = pendingGeneration.contentType,
                    isVideo = isVideo
                )
                NotificationHelper.markNotified(applicationContext, pendingGeneration.promptId)
                NotificationHelper.clearPendingGeneration(applicationContext)
                NotificationHelper.cancelGeneratingNotification(applicationContext)
                GenerationForegroundService.stopIfIdle(applicationContext, otherActiveJobs(pendingGeneration.promptId))
                Result.success()
            } else {
                DebugLogger.d(TAG, "Generation not yet complete")
                Result.success()
            }
        } catch (e: Exception) {
            DebugLogger.e(TAG, "Error checking generation: ${e.message}")
            Result.retry()
        } finally {
            coldClient?.shutdown()
        }
    }

    /**
     * Rebuild a throwaway client for the pending job's server from
     * persisted state (server record + stored credentials). Falls
     * back to the selected server for pending records saved before
     * beta8 carried a serverId.
     */
    private fun buildColdClient(
        pending: NotificationHelper.PendingGeneration
    ): ComfyUIClient? = try {
        val storage = ServerStorage(applicationContext)
        val server = pending.serverId?.let { storage.getServer(it) }
            ?: storage.getSelectedServer()
        server?.let {
            val credentials = CredentialStorage(applicationContext)
                .getCredentials(it.id, it.authType)
            DebugLogger.i(TAG, "Cold completion check: rebuilt client for saved server")
            ComfyUIClient(applicationContext, it.hostname, it.port, credentials)
        }
    } catch (e: Exception) {
        DebugLogger.w(TAG, "Cold client rebuild failed: ${e.message}")
        null
    }

    /** A fresh client has no detected protocol yet; probe once. */
    private suspend fun ensureProtocol(client: ComfyUIClient): Boolean {
        if (client.getBaseUrl() != null) return true
        return suspendCancellableCoroutine { continuation ->
            client.testConnection { success, _, _, _ ->
                if (continuation.isActive) continuation.resume(success)
            }
        }
    }

    /**
     * Check if a generation is complete by querying the server history.
     */
    private suspend fun checkGenerationComplete(client: ComfyUIClient, promptId: String): Boolean {
        return suspendCancellableCoroutine { continuation ->
            client.fetchHistory(promptId) { historyJson ->
                if (continuation.isActive) {
                    // Complete only when the history entry carries outputs;
                    // an empty/absent entry means still running or unknown.
                    val outputs = historyJson?.optJSONObject(promptId)?.optJSONObject("outputs")
                    continuation.resume(outputs != null && outputs.length() > 0)
                }
            }
        }
    }

    private fun otherActiveJobs(finishedPromptId: String): Int =
        sh.hnet.comfychair.queue.JobRegistry.queueState.value.ownJobs.values.count {
            (it.status == sh.hnet.comfychair.queue.JobStatus.PENDING ||
                it.status == sh.hnet.comfychair.queue.JobStatus.EXECUTING) &&
                it.promptId != finishedPromptId
        }

    private object Obfuscator {
        fun promptId(id: String): String = if (id.length > 8) "${id.take(4)}...${id.takeLast(4)}" else id
    }
}

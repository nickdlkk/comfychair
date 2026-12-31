package sh.hnet.comfychair.notification

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import sh.hnet.comfychair.MainActivity
import sh.hnet.comfychair.R
import sh.hnet.comfychair.connection.ConnectionManager
import sh.hnet.comfychair.connection.WebSocketMessage
import sh.hnet.comfychair.connection.WebSocketState
import sh.hnet.comfychair.queue.JobRegistry
import sh.hnet.comfychair.queue.JobStatus
import sh.hnet.comfychair.util.DebugLogger

/**
 * Foreground service that monitors generation progress and shows notifications.
 *
 * This service subscribes DIRECTLY to ConnectionManager.webSocketMessages,
 * making it independent of the app's ViewModel lifecycle. Even if the app
 * process is killed, this service can receive completion events through
 * the WorkManager fallback (polling) mechanism.
 *
 * Lifecycle:
 * - Started when app connects to a server (so it's ready when generation begins)
 * - Subscribes to ConnectionManager's WebSocket messages directly
 * - When generation completes (ExecutionComplete/ExecutionSuccess), shows completion notification
 * - Stops itself after completion notification is shown (or on error)
 *
 * This service ensures notifications are delivered even when the app is in the background
 * or the screen is off, using the notification as a persistent indicator.
 */
class GenerationForegroundService : Service() {

    // Deliberately NOT Dispatchers.Main and not tied to any Activity:
    // progress/completion handling must not stall with the UI thread
    // or an Activity lifecycle. Cancelled only in onDestroy.
    private val serviceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var webSocketMessagesJob: Job? = null
    private var webSocketStateJob: Job? = null

    // Held while a generation is pending so the CPU/Wi-Fi stay up in the
    // background and the WebSocket (and its completion event) survives.
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lastProgressPercent: Int? = null
    private var lastProgressUpdateMs: Long = 0L

    // Pending generation info from SharedPreferences (survives service restarts)
    private var pendingPromptId: String? = null
    private var pendingOwnerId: String? = null
    private var pendingContentType: String? = null

    companion object {
        private const val TAG = "GenFgService"

        // Safety cap so a wedged job cannot hold the CPU forever; refreshed
        // implicitly by the service being restarted per generation.
        private const val WAKE_LOCK_TIMEOUT_MS = 2 * 60 * 60 * 1000L

        // Intent action to start this service
        const val ACTION_START = "sh.hnet.comfychair.action.START_GENERATION_SERVICE"

        // Intent action to notify service of new generation
        const val ACTION_GENERATION_STARTED = "sh.hnet.comfychair.action.GENERATION_STARTED"

        // Placeholder start at Generate-tap time, before a prompt_id
        // exists: the service (and its locks) must already be up while
        // the app is still foreground, because starting a foreground
        // service after backgrounding is exactly what Android forbids.
        const val ACTION_GENERATION_PLACEHOLDER = "sh.hnet.comfychair.action.GENERATION_PLACEHOLDER"
        const val EXTRA_OWNER_ID = "owner_id"
        const val EXTRA_CONTENT_TYPE = "content_type"
        const val EXTRA_PROMPT_ID = "prompt_id"

        /**
         * Start the foreground service.
         * Safe to call multiple times - service will manage its own state.
         */
        fun start(context: Context) {
            val intent = Intent(context, GenerationForegroundService::class.java).apply {
                action = ACTION_START
            }
            startSafely(context, intent, "start")
        }

        /**
         * Start the service as a placeholder the moment the user taps
         * Generate, while the app is still foreground. The prompt_id
         * (and pending record) follow via [notifyGenerationStarted]
         * once the submit returns; if the submit fails the caller
         * stops the placeholder via [stopIfIdle].
         */
        fun startPlaceholder(context: Context, ownerId: String, contentType: String) {
            val intent = Intent(context, GenerationForegroundService::class.java).apply {
                action = ACTION_GENERATION_PLACEHOLDER
                putExtra(EXTRA_OWNER_ID, ownerId)
                putExtra(EXTRA_CONTENT_TYPE, contentType)
            }
            startSafely(context, intent, "startPlaceholder")
        }

        /**
         * Starting a foreground service can be refused (background
         * start restrictions, OEM policy, ...). That must never crash
         * the process: keep-alive degrades to the persisted pending
         * record + history recovery, which need no service.
         */
        private fun startSafely(context: Context, intent: Intent, what: String) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                DebugLogger.w(
                    TAG,
                    "$what: foreground service start refused (${e::class.simpleName}: ${e.message}); " +
                        "falling back to pending record + recovery"
                )
            }
        }

        /**
         * Notify the service that a new generation has started.
         * This is used to show the foreground notification with correct content type.
         * Also saves pending generation info to SharedPreferences so the service
         * can show completion notification even if it's restarted.
         */
        fun notifyGenerationStarted(context: Context, ownerId: String, contentType: String, promptId: String) {
            // Save to SharedPreferences FIRST (so it survives service restarts)
            NotificationHelper.savePendingGeneration(context, promptId, ownerId, contentType)

            val intent = Intent(context, GenerationForegroundService::class.java).apply {
                action = ACTION_GENERATION_STARTED
                putExtra(EXTRA_OWNER_ID, ownerId)
                putExtra(EXTRA_CONTENT_TYPE, contentType)
                putExtra(EXTRA_PROMPT_ID, promptId)
            }
            // Must be startForegroundService: the service may not be running
            // yet, and a plain startService from a backgrounded app is
            // rejected on Android 8+ (and never promotes to foreground).
            // If even that is refused, the pending record saved above
            // plus the worker/recovery paths still deliver the result.
            startSafely(context, intent, "notifyGenerationStarted")
            // Fallback poll in case the process is killed anyway
            try {
                GenerationCheckWorker.schedule(context)
            } catch (e: Exception) {
                DebugLogger.w(TAG, "notifyGenerationStarted: worker schedule failed: ${e.message}")
            }
            // Alarm wake-up chain: periodic work alone did not run
            // while the process was OEM-frozen (2026-12-31 log)
            GenerationCheckAlarm.schedule(context)
        }

        /**
         * Stop the foreground service.
         */
        fun stop(context: Context) {
            // Keep-alive is over: disarm the wake-up alarm so its
            // status-bar alarm icon disappears with the generation.
            GenerationCheckAlarm.cancel(context)
            try {
                context.stopService(Intent(context, GenerationForegroundService::class.java))
            } catch (e: Exception) {
                DebugLogger.w(TAG, "stop failed: ${e.message}")
            }
        }

        /**
         * Stop only when nothing needs keep-alive any more: no pending
         * record and no other tracked job still active. [otherActiveJobs]
         * is counted by the caller (excluding the job that just ended),
         * since the pending record is a single slot and a second queued
         * job may not own it.
         */
        fun stopIfIdle(context: Context, otherActiveJobs: Int) {
            val hasPending = NotificationHelper.hasPendingGeneration(context)
            if (KeepAlivePolicy.shouldStopForegroundService(hasPending, otherActiveJobs)) {
                stop(context)
            } else {
                DebugLogger.d(
                    TAG,
                    "stopIfIdle: keeping service (hasPending=$hasPending, otherActiveJobs=$otherActiveJobs)"
                )
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        DebugLogger.d(TAG, "onCreate")

        // Create notification channels
        NotificationHelper.createNotificationChannels(this)

        acquireLocks()

        // Start in foreground immediately with a placeholder notification
        startForegroundWithNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DebugLogger.d(TAG, "onStartCommand: action=${intent?.action}")

        when (intent?.action) {
            ACTION_START -> {
                // Just started - subscribe to WebSocket
                subscribeToWebSocket()
            }
            ACTION_GENERATION_PLACEHOLDER -> {
                // Generate tapped, submit still in flight: hold locks and
                // show the generating notification from the start.
                acquireLocks()
                val ownerId = intent.getStringExtra(EXTRA_OWNER_ID)
                val contentType = intent.getStringExtra(EXTRA_CONTENT_TYPE) ?: "IMAGE"
                if (ownerId != null) {
                    pendingOwnerId = ownerId
                    pendingContentType = contentType
                    subscribeToWebSocket()
                    showGeneratingNotification(ownerId, if (contentType == "VIDEO") "VIDEO" else "IMAGE")
                }
            }
            ACTION_GENERATION_STARTED -> {
                // Refresh the locks per generation: a placeholder (or a
                // previous job) may have held them long enough that the
                // wake-lock timeout is partly burned.
                acquireLocks()
                val ownerId = intent.getStringExtra(EXTRA_OWNER_ID)
                val contentType = intent.getStringExtra(EXTRA_CONTENT_TYPE) ?: "IMAGE"
                val promptId = intent.getStringExtra(EXTRA_PROMPT_ID)

                if (ownerId != null && promptId != null) {
                    DebugLogger.d(TAG, "Generation started: ownerId=$ownerId, contentType=$contentType, promptId=${Obfuscator.promptId(promptId)}")

                    // Update pending info (already saved to SharedPreferences by caller)
                    pendingOwnerId = ownerId
                    pendingContentType = contentType
                    pendingPromptId = promptId

                    subscribeToWebSocket()
                    logKeepAliveState()
                    startHeartbeat()

                    // Update foreground notification to show "generating" state
                    val isVideo = contentType == "VIDEO"
                    showGeneratingNotification(ownerId, if (isVideo) "VIDEO" else "IMAGE")
                }
            }
            else -> {
                // Regular start - try to restore pending generation and subscribe
                restorePendingGeneration()
                subscribeToWebSocket()
            }
        }

        // START_STICKY: we want the service to keep running
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Android 15 dataSync budget (6h per 24h) exhausted: the system
     * requires stopping promptly. The pending record stays, so the
     * alarm/worker/recovery paths still deliver the result.
     */
    override fun onTimeout(startId: Int) {
        DebugLogger.w(TAG, "dataSync foreground-service timeout; stopping, pending record kept")
        releaseLocks()
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        DebugLogger.d(TAG, "onDestroy")
        releaseLocks()
        serviceScope.cancel()
    }

    private fun acquireLocks() {
        // Refresh semantics: drop any previous hold first so the
        // wake-lock timeout restarts for this generation.
        releaseLocks()
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "ComfyChair:generation"
            ).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wifiManager.createWifiLock(
                WifiManager.WIFI_MODE_FULL_HIGH_PERF, "ComfyChair:generation"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
            DebugLogger.d(TAG, "Wake/Wi-Fi locks acquired")
        } catch (e: Exception) {
            DebugLogger.w(TAG, "Failed to acquire locks: ${e.message}")
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (e: Exception) {
            DebugLogger.w(TAG, "WakeLock release failed: ${e.message}")
        }
        wakeLock = null
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (e: Exception) {
            DebugLogger.w(TAG, "WifiLock release failed: ${e.message}")
        }
        wifiLock = null
    }

    /**
     * Restore pending generation info from SharedPreferences.
     * Called on service startup to recover state after app process was killed.
     */
    private fun restorePendingGeneration() {
        val pending = NotificationHelper.getPendingGeneration(this)
        if (pending != null) {
            pendingPromptId = pending.promptId
            pendingOwnerId = pending.ownerId
            pendingContentType = pending.contentType
            DebugLogger.d(TAG, "Restored pending generation: promptId=${Obfuscator.promptId(pending.promptId)}, owner=${pending.ownerId}")
        }
    }

    /**
     * Subscribe to ConnectionManager's WebSocket messages and state.
     * This is the core of the background monitoring - it works independently
     * of the app's ViewModel lifecycle.
     */
    /**
     * One evidence line per generation: which allowances were actually
     * in place when it started, so a frozen-process log can be told
     * apart from a missing-whitelist log after the fact.
     */
    private fun logKeepAliveState() {
        try {
            val status = KeepAliveSetup.status(this)
            DebugLogger.i(
                TAG,
                "Keep-alive state: batteryExempt=${status.batteryExempt}, " +
                    "exactAlarm=${status.exactAlarmGranted}, " +
                    "standbyBucket=${status.standbyBucket}, " +
                    "backgroundRestricted=${status.backgroundRestricted}, " +
                    "wakeLockHeld=${wakeLock?.isHeld}, wifiLockHeld=${wifiLock?.isHeld}, " +
                    "alarmLevel=${GenerationCheckAlarm.lastLevel}"
            )
        } catch (e: Exception) {
            DebugLogger.w(TAG, "Keep-alive state log failed: ${e.message}")
        }
    }

    private var heartbeatJob: Job? = null

    /**
     * 30s heartbeat while a generation is pending. If the log shows
     * heartbeats stopping dead at backgrounding while the ongoing
     * notification stays in the shade, the whole process was frozen
     * by the OEM — notification present does not mean process alive.
     */
    private fun startHeartbeat() {
        if (heartbeatJob?.isActive == true) return
        heartbeatJob = serviceScope.launch {
            while (isActive && pendingPromptId != null) {
                delay(30_000L)
                if (pendingPromptId != null) {
                    DebugLogger.d(
                        TAG,
                        "Heartbeat: pending generation alive, wakeLockHeld=${wakeLock?.isHeld}"
                    )
                }
            }
        }
    }

    private fun subscribeToWebSocket() {
        // Guard: only subscribe once
        if (webSocketMessagesJob != null && webSocketStateJob != null) {
            DebugLogger.d(TAG, "Already subscribed to WebSocket")
            return
        }

        // Subscribe to WebSocket messages
        webSocketMessagesJob = serviceScope.launch {
            ConnectionManager.webSocketMessages.collect { message ->
                handleWebSocketMessage(message)
            }
        }

        // Subscribe to WebSocket state for auto-reconnect handling
        webSocketStateJob = serviceScope.launch {
            ConnectionManager.webSocketState.collectLatest { state ->
                handleWebSocketState(state)
            }
        }

        DebugLogger.d(TAG, "Subscribed to ConnectionManager WebSocket")
    }

    /**
     * Handle incoming WebSocket messages.
     * Look for generation completion events matching our pending promptId.
     */
    private fun handleWebSocketMessage(message: WebSocketMessage) {
        val promptId = pendingPromptId
        val ownerId = pendingOwnerId
        val contentType = pendingContentType

        when (message) {
            is WebSocketMessage.ExecutionComplete -> {
                DebugLogger.d(TAG, "WS: ExecutionComplete for promptId=${Obfuscator.promptId(message.promptId)}")
                if (message.promptId == promptId && promptId != null && ownerId != null) {
                    DebugLogger.i(TAG, "Generation complete detected for pending job")
                    showCompletionNotification(ownerId, contentType ?: "IMAGE", promptId)
                }
            }
            is WebSocketMessage.ExecutionSuccess -> {
                DebugLogger.d(TAG, "WS: ExecutionSuccess for promptId=${Obfuscator.promptId(message.promptId)}")
                if (message.promptId == promptId && promptId != null && ownerId != null) {
                    DebugLogger.i(TAG, "Generation success detected for pending job")
                    showCompletionNotification(ownerId, contentType ?: "IMAGE", promptId)
                }
            }
            is WebSocketMessage.ExecutionError -> {
                DebugLogger.i(TAG, "WS: ExecutionError for promptId=${Obfuscator.promptId(message.promptId ?: "")}")
                // If this is our pending job, notify the failure and stop
                if (message.promptId == promptId && promptId != null) {
                    DebugLogger.i(TAG, "Generation error for pending job, stopping service")
                    val decision = KeepAlivePolicy.terminalNotification(
                        succeeded = false,
                        failed = true,
                        alreadyNotified = NotificationHelper.hasNotified(this, promptId)
                    )
                    NotificationHelper.cancelGeneratingNotification(this)
                    NotificationHelper.clearPendingGeneration(this)
                    pendingPromptId = null
                    pendingOwnerId = null
                    pendingContentType = null
                    if (decision == KeepAlivePolicy.TerminalNotification.FAILURE) {
                        NotificationHelper.markNotified(this, promptId)
                        NotificationHelper.showFailureNotification(this, promptId)
                    }
                    stopSelfIfIdle(promptId)
                }
            }
            is WebSocketMessage.Progress -> {
                // Progress carries no promptId; it belongs to whatever is
                // executing, which is our pending job while we are running.
                // Throttled: reposting every second (as the device log
                // showed) wastes battery and risks rate-limiting.
                val percent = KeepAlivePolicy.progressPercent(message.value, message.max)
                val nowMs = System.currentTimeMillis()
                if (percent != null && ownerId != null &&
                    KeepAlivePolicy.shouldUpdateProgressNotification(
                        lastProgressPercent, percent, lastProgressUpdateMs, nowMs
                    )
                ) {
                    lastProgressPercent = percent
                    lastProgressUpdateMs = nowMs
                    NotificationHelper.showGeneratingNotification(
                        this, ownerId, contentType ?: "IMAGE", percent
                    )
                }
            }
            is WebSocketMessage.ExecutionStart -> {
                DebugLogger.d(TAG, "WS: ExecutionStart for promptId=${Obfuscator.promptId(message.promptId)}")
                // If we don't have pending info yet but this matches, update our state
                if (message.promptId == promptId && promptId != null) {
                    DebugLogger.d(TAG, "ExecutionStart matches pending job")
                }
            }
            else -> {
                // Ignore: Status, Executing, PreviewImage, etc.
            }
        }
    }

    /**
     * Handle WebSocket state changes.
     * When connected, ensure we're subscribed. When disconnected, the
     * WorkManager fallback will handle polling.
     */
    private fun handleWebSocketState(state: WebSocketState) {
        when (state) {
            is WebSocketState.Connected -> {
                DebugLogger.d(TAG, "WebSocket connected")
                // Resubscribe to messages if needed
                if (webSocketMessagesJob == null || webSocketMessagesJob?.isActive != true) {
                    subscribeToWebSocket()
                }
            }
            is WebSocketState.Reconnecting -> {
                DebugLogger.d(TAG, "WebSocket reconnecting: attempt ${state.attempt}/${state.maxAttempts}")
            }
            is WebSocketState.Failed -> {
                DebugLogger.w(TAG, "WebSocket failed: ${state.reason}")
                // Don't stop service - WorkManager will eventually poll and show notification
            }
            is WebSocketState.Disconnected -> {
                DebugLogger.d(TAG, "WebSocket disconnected")
            }
            is WebSocketState.Connecting -> {
                DebugLogger.d(TAG, "WebSocket connecting")
            }
        }
    }

    /**
     * Show the foreground "generating..." notification.
     */
    private fun showGeneratingNotification(ownerId: String, contentType: String) {
        NotificationHelper.showGeneratingNotification(this, ownerId, contentType)
    }

    /**
     * Show completion notification and stop the foreground service.
     */
    private fun showCompletionNotification(ownerId: String, contentType: String, promptId: String) {
        // Check if we've already notified for this promptId
        if (NotificationHelper.hasNotified(this, promptId)) {
            DebugLogger.d(TAG, "Already notified for promptId ${Obfuscator.promptId(promptId)}, skipping")
            // Still clear the record, or recovery keeps resurrecting a
            // finished job and the service leaks.
            NotificationHelper.clearPendingGeneration(this)
            pendingPromptId = null
            pendingOwnerId = null
            pendingContentType = null
            stopSelfIfIdle(promptId)
            return
        }

        // Mark as notified to prevent duplicate notifications
        NotificationHelper.markNotified(this, promptId)

        // Cancel the foreground notification
        NotificationHelper.cancelGeneratingNotification(this)

        // Clear pending generation info
        NotificationHelper.clearPendingGeneration(this)
        pendingPromptId = null
        pendingOwnerId = null
        pendingContentType = null

        // Show completion notification
        val isVideo = contentType == "VIDEO"
        NotificationHelper.showCompletionNotification(
            context = this,
            promptId = promptId,
            ownerId = ownerId,
            contentType = contentType,
            isVideo = isVideo
        )

        // Stop the foreground service, unless another job still needs it
        stopSelfIfIdle(promptId)
    }

    /**
     * Stop unless another tracked job is still active (the pending
     * record is a single slot; a queued second job may rely on this
     * service without owning the record).
     */
    private fun stopSelfIfIdle(finishedPromptId: String) {
        val otherActive = JobRegistry.queueState.value.ownJobs.values.count {
            (it.status == JobStatus.PENDING || it.status == JobStatus.EXECUTING) &&
                it.promptId != finishedPromptId
        }
        if (KeepAlivePolicy.shouldStopForegroundService(
                hasPendingGeneration = NotificationHelper.hasPendingGeneration(this),
                otherActiveJobs = otherActive
            )
        ) {
            stopSelf()
        } else {
            DebugLogger.d(TAG, "Keeping service for $otherActive other active job(s)")
            acquireLocks()
        }
    }

    /**
     * Start the service in foreground with an initial notification.
     */
    private fun startForegroundWithNotification() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NotificationConstants.NOTIFICATION_ID_FOREGROUND,
                    createForegroundNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(
                    NotificationConstants.NOTIFICATION_ID_FOREGROUND,
                    createForegroundNotification()
                )
            }
        } catch (e: Exception) {
            // Promotion refused: stop cleanly instead of crashing the
            // process; pending record + recovery still apply.
            DebugLogger.w(TAG, "startForeground refused: ${e::class.simpleName}: ${e.message}")
            stopSelf()
        }
    }

    /**
     * Create the initial foreground notification.
     */
    private fun createForegroundNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NotificationConstants.CHANNEL_ID_FOREGROUND)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notification_generating_progress))
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
    }

    private object Obfuscator {
        fun promptId(id: String): String = if (id.length > 8) "${id.take(4)}...${id.takeLast(4)}" else id
    }
}

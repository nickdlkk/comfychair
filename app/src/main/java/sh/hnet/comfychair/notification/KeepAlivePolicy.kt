package sh.hnet.comfychair.notification

/**
 * Pure decisions behind background keep-alive, kept free of Android types so
 * they can be unit-tested on the JVM.
 */
object KeepAlivePolicy {

    /**
     * Whether a lost WebSocket may reconnect while the app is in the
     * background. Normally reconnecting there only burns attempts (Android
     * cuts background network), but while a generation is pending the
     * foreground service holds wake/Wi-Fi locks, so reconnecting is both
     * possible and necessary to hear the completion event.
     */
    fun shouldReconnectInBackground(hasPendingGeneration: Boolean): Boolean =
        hasPendingGeneration

    /** Reconnect attempts allowed when no generation is pending. */
    const val MAX_RECONNECT_ATTEMPTS_NO_PENDING = 3

    /**
     * How long background reconnect keeps trying while a generation is
     * pending. The attempt count is not capped in that case (a long
     * generation outlasts any small attempt budget at 2/4/6s backoff);
     * this window is the cap instead.
     */
    const val PENDING_RECONNECT_WINDOW_MS = 30 * 60 * 1000L

    /**
     * Attempt budget shown in reconnect state while pending. The real
     * cap is the time window above; this is a bounded display/state
     * value (Int.MAX_VALUE leaked into logs as attempt 1/2147483647).
     * At 30s capped backoff the 30-minute window allows ~65 attempts,
     * so 999 never binds before the window does.
     */
    const val MAX_RECONNECT_ATTEMPTS_PENDING = 999

    fun maxReconnectAttempts(hasPendingGeneration: Boolean): Int =
        if (hasPendingGeneration) MAX_RECONNECT_ATTEMPTS_PENDING
        else MAX_RECONNECT_ATTEMPTS_NO_PENDING

    /**
     * Backoff before reconnect attempt [attempt] (1-based). While a
     * generation is pending: 5/10/20/30s, capped at 30s, so a network
     * that comes back is picked up within half a minute without
     * hammering. Otherwise the original linear 2/4/6s.
     */
    fun reconnectDelayMs(attempt: Int, hasPendingGeneration: Boolean): Long {
        val a = attempt.coerceAtLeast(1)
        return if (hasPendingGeneration) {
            when (a) {
                1 -> 5_000L
                2 -> 10_000L
                3 -> 20_000L
                else -> 30_000L
            }
        } else {
            a * 2_000L
        }
    }

    /**
     * Whether auto-reconnect gives up. Without a pending generation the
     * attempt budget decides; with one, only the time window does, so
     * a generation running for minutes in the background never burns
     * through its reconnects and then sits deaf until foregrounded.
     */
    fun shouldGiveUpReconnect(
        attempts: Int,
        hasPendingGeneration: Boolean,
        elapsedMs: Long
    ): Boolean = if (hasPendingGeneration) {
        elapsedMs >= PENDING_RECONNECT_WINDOW_MS
    } else {
        attempts >= MAX_RECONNECT_ATTEMPTS_NO_PENDING
    }

    /**
     * Whether the foreground service may stop: only when no pending
     * generation record remains and no other tracked job is still
     * active. The pending record is a single slot, so a second queued
     * job can exist without owning it; stopping then would drop
     * keep-alive for that job.
     */
    fun shouldStopForegroundService(
        hasPendingGeneration: Boolean,
        otherActiveJobs: Int
    ): Boolean = !hasPendingGeneration && otherActiveJobs <= 0

    /**
     * Whether a persisted pending generation should be recovered (state
     * restored + /history checked) on foreground/cold start. A job the user
     * already abandoned (manual disconnect/logout/cancel clears the pending
     * record, so [hasPendingGeneration] is false then) is never recovered,
     * and a job already tracked as generating needs no recovery.
     */
    fun shouldRecoverPendingGeneration(
        hasPendingGeneration: Boolean,
        alreadyGenerating: Boolean,
        alreadyNotified: Boolean
    ): Boolean = hasPendingGeneration && !alreadyGenerating && !alreadyNotified

    /**
     * Completion-check alarm cadence. Beta7 used 5 minutes and the
     * 2026-12-31 17:04 device log showed the process frozen ~2 minutes
     * after backgrounding, before the first alarm ever fired — no
     * fallback at all. Beta8 checked at 60s then every 75s, but the
     * 17:54 vivo log (battery exempt, exact alarm granted, locks held)
     * still showed the heartbeat frozen mid-interval and the exact
     * alarm firing ~55s late. Beta9 tightens to 45s flat; 160 attempts
     * span 160*45 = 7200s, the same ~2 hour window as before.
     */
    const val FIRST_COMPLETION_CHECK_DELAY_MS = 45_000L
    const val COMPLETION_CHECK_INTERVAL_MS = 45_000L
    const val MAX_COMPLETION_CHECK_ATTEMPTS = 160

    /** Delay before completion-check alarm [attempt] (1-based). */
    fun completionCheckDelayMs(attempt: Int): Long =
        if (attempt <= 1) FIRST_COMPLETION_CHECK_DELAY_MS
        else COMPLETION_CHECK_INTERVAL_MS

    /**
     * Whether the completion-check alarm may be exact. Before
     * Android 12 exact alarms need no permission; from 12 on they
     * need the user-granted SCHEDULE_EXACT_ALARM allowance, and
     * without it we degrade to inexact setAndAllowWhileIdle.
     */
    fun shouldUseExactAlarm(sdkInt: Int, canScheduleExactAlarms: Boolean): Boolean =
        sdkInt < 31 || canScheduleExactAlarms

    /** Wake-up strength of a completion-check alarm, strongest first. */
    enum class AlarmLevel { ALARM_CLOCK, EXACT, INEXACT }

    /**
     * Degradation order for arming the completion-check alarm.
     * setAlarmClock is the strongest wake-up Android offers (it is
     * meant for user-visible alarm clocks, bypasses Doze, and shows
     * a status-bar icon while armed); the 17:54 vivo log showed even
     * a granted exact alarm landing ~55s late under the OEM freezer,
     * so beta9 tries alarm-clock first. If the system refuses it,
     * fall back to exact (when allowed) and finally inexact
     * setAndAllowWhileIdle, which always arms.
     */
    fun alarmLevelOrder(sdkInt: Int, canScheduleExactAlarms: Boolean): List<AlarmLevel> =
        buildList {
            add(AlarmLevel.ALARM_CLOCK)
            if (shouldUseExactAlarm(sdkInt, canScheduleExactAlarms)) add(AlarmLevel.EXACT)
            add(AlarmLevel.INEXACT)
        }

    /** Minimum interval between foreground-notification progress updates. */
    const val PROGRESS_NOTIFICATION_MIN_INTERVAL_MS = 5_000L

    /**
     * Whether a progress update is worth posting. The device log showed
     * the notification being reposted about every second, which wastes
     * battery and invites system rate-limiting; 5s (or reaching 100%)
     * is plenty for a progress bar.
     */
    fun shouldUpdateProgressNotification(
        lastPercent: Int?,
        percent: Int,
        lastUpdateMs: Long,
        nowMs: Long
    ): Boolean {
        if (percent == lastPercent) return false
        if (percent >= 100) return true
        return nowMs - lastUpdateMs >= PROGRESS_NOTIFICATION_MIN_INTERVAL_MS
    }

    /** Progress percent for the foreground notification, or null for indeterminate. */
    fun progressPercent(value: Int, max: Int): Int? {
        if (max <= 0) return null
        return (value.coerceIn(0, max) * 100 / max).coerceIn(0, 100)
    }

    /** Which terminal notification a finished job gets. */
    enum class TerminalNotification { COMPLETION, FAILURE, NONE }

    fun terminalNotification(
        succeeded: Boolean,
        failed: Boolean,
        alreadyNotified: Boolean
    ): TerminalNotification = when {
        alreadyNotified -> TerminalNotification.NONE
        succeeded -> TerminalNotification.COMPLETION
        failed -> TerminalNotification.FAILURE
        else -> TerminalNotification.NONE
    }
}

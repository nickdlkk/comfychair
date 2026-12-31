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

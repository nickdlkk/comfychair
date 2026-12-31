package sh.hnet.comfychair.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepAlivePolicyTest {

    @Test fun reconnectInBackgroundOnlyWhileGenerationPending() {
        assertTrue(KeepAlivePolicy.shouldReconnectInBackground(hasPendingGeneration = true))
        assertFalse(KeepAlivePolicy.shouldReconnectInBackground(hasPendingGeneration = false))
    }

    @Test fun recoverPendingOnlyWhenNotTrackedAndNotNotified() {
        assertTrue(
            KeepAlivePolicy.shouldRecoverPendingGeneration(
                hasPendingGeneration = true, alreadyGenerating = false, alreadyNotified = false
            )
        )
        // No pending record (never submitted, or abandoned via cancel/disconnect/logout)
        assertFalse(
            KeepAlivePolicy.shouldRecoverPendingGeneration(
                hasPendingGeneration = false, alreadyGenerating = false, alreadyNotified = false
            )
        )
        // Already tracked as the active generation
        assertFalse(
            KeepAlivePolicy.shouldRecoverPendingGeneration(
                hasPendingGeneration = true, alreadyGenerating = true, alreadyNotified = false
            )
        )
        // Completion/failure already notified
        assertFalse(
            KeepAlivePolicy.shouldRecoverPendingGeneration(
                hasPendingGeneration = true, alreadyGenerating = false, alreadyNotified = true
            )
        )
    }

    @Test fun reconnectBackoffWhilePendingCapsAtThirtySeconds() {
        assertEquals(5_000L, KeepAlivePolicy.reconnectDelayMs(1, hasPendingGeneration = true))
        assertEquals(10_000L, KeepAlivePolicy.reconnectDelayMs(2, hasPendingGeneration = true))
        assertEquals(20_000L, KeepAlivePolicy.reconnectDelayMs(3, hasPendingGeneration = true))
        assertEquals(30_000L, KeepAlivePolicy.reconnectDelayMs(4, hasPendingGeneration = true))
        assertEquals(30_000L, KeepAlivePolicy.reconnectDelayMs(50, hasPendingGeneration = true))
        // No pending generation: original linear 2/4/6s
        assertEquals(2_000L, KeepAlivePolicy.reconnectDelayMs(1, hasPendingGeneration = false))
        assertEquals(4_000L, KeepAlivePolicy.reconnectDelayMs(2, hasPendingGeneration = false))
        assertEquals(6_000L, KeepAlivePolicy.reconnectDelayMs(3, hasPendingGeneration = false))
    }

    @Test fun reconnectGivesUpByAttemptsOnlyWithoutPending() {
        // Without pending: the 3-attempt budget decides, elapsed time does not
        assertFalse(KeepAlivePolicy.shouldGiveUpReconnect(2, hasPendingGeneration = false, elapsedMs = 999_999_999L))
        assertTrue(KeepAlivePolicy.shouldGiveUpReconnect(3, hasPendingGeneration = false, elapsedMs = 0L))
        // With pending: attempts never give up inside the window, however many
        assertFalse(KeepAlivePolicy.shouldGiveUpReconnect(100, hasPendingGeneration = true, elapsedMs = 60_000L))
        assertFalse(
            KeepAlivePolicy.shouldGiveUpReconnect(
                100, hasPendingGeneration = true,
                elapsedMs = KeepAlivePolicy.PENDING_RECONNECT_WINDOW_MS - 1
            )
        )
        // ...but the window itself is the cap
        assertTrue(
            KeepAlivePolicy.shouldGiveUpReconnect(
                100, hasPendingGeneration = true,
                elapsedMs = KeepAlivePolicy.PENDING_RECONNECT_WINDOW_MS
            )
        )
        assertEquals(999, KeepAlivePolicy.maxReconnectAttempts(hasPendingGeneration = true))
        assertEquals(3, KeepAlivePolicy.maxReconnectAttempts(hasPendingGeneration = false))
    }

    @Test fun completionCheckAlarmCadenceCoversTwoHours() {
        // 45s flat: beta8's 60/75s still let vivo freeze the process
        // mid-interval and land the exact alarm ~55s late
        assertEquals(45_000L, KeepAlivePolicy.completionCheckDelayMs(1))
        assertEquals(45_000L, KeepAlivePolicy.completionCheckDelayMs(2))
        assertEquals(45_000L, KeepAlivePolicy.completionCheckDelayMs(160))
        // Whole chain spans about two hours, no more
        val total = (1..KeepAlivePolicy.MAX_COMPLETION_CHECK_ATTEMPTS)
            .sumOf { KeepAlivePolicy.completionCheckDelayMs(it) }
        assertTrue(total in 7_000_000L..7_300_000L)
    }

    @Test fun exactAlarmOnlyWithPermissionFromAndroid12() {
        // Before Android 12 exact alarms need no permission
        assertTrue(KeepAlivePolicy.shouldUseExactAlarm(sdkInt = 30, canScheduleExactAlarms = false))
        // Android 12+: only when granted, else degrade to inexact
        assertTrue(KeepAlivePolicy.shouldUseExactAlarm(sdkInt = 31, canScheduleExactAlarms = true))
        assertFalse(KeepAlivePolicy.shouldUseExactAlarm(sdkInt = 31, canScheduleExactAlarms = false))
        assertFalse(KeepAlivePolicy.shouldUseExactAlarm(sdkInt = 36, canScheduleExactAlarms = false))
    }

    @Test fun alarmLevelOrderStartsAtAlarmClockAndDegrades() {
        // Alarm-clock first, exact next when allowed, inexact always last
        assertEquals(
            listOf(
                KeepAlivePolicy.AlarmLevel.ALARM_CLOCK,
                KeepAlivePolicy.AlarmLevel.EXACT,
                KeepAlivePolicy.AlarmLevel.INEXACT
            ),
            KeepAlivePolicy.alarmLevelOrder(sdkInt = 36, canScheduleExactAlarms = true)
        )
        // Without the exact-alarm allowance the exact level is skipped,
        // but alarm-clock is still tried first
        assertEquals(
            listOf(
                KeepAlivePolicy.AlarmLevel.ALARM_CLOCK,
                KeepAlivePolicy.AlarmLevel.INEXACT
            ),
            KeepAlivePolicy.alarmLevelOrder(sdkInt = 36, canScheduleExactAlarms = false)
        )
        // Before Android 12 exact needs no permission
        assertEquals(
            listOf(
                KeepAlivePolicy.AlarmLevel.ALARM_CLOCK,
                KeepAlivePolicy.AlarmLevel.EXACT,
                KeepAlivePolicy.AlarmLevel.INEXACT
            ),
            KeepAlivePolicy.alarmLevelOrder(sdkInt = 30, canScheduleExactAlarms = false)
        )
    }

    @Test fun foregroundServiceStopsOnlyWhenNothingElseActive() {
        assertTrue(KeepAlivePolicy.shouldStopForegroundService(hasPendingGeneration = false, otherActiveJobs = 0))
        assertFalse(KeepAlivePolicy.shouldStopForegroundService(hasPendingGeneration = true, otherActiveJobs = 0))
        assertFalse(KeepAlivePolicy.shouldStopForegroundService(hasPendingGeneration = false, otherActiveJobs = 1))
        assertFalse(KeepAlivePolicy.shouldStopForegroundService(hasPendingGeneration = true, otherActiveJobs = 2))
    }

    @Test fun progressPercentClampsAndHandlesUnknownMax() {
        assertEquals(0, KeepAlivePolicy.progressPercent(0, 25))
        assertEquals(40, KeepAlivePolicy.progressPercent(10, 25))
        assertEquals(100, KeepAlivePolicy.progressPercent(25, 25))
        assertEquals(100, KeepAlivePolicy.progressPercent(30, 25))
        assertEquals(0, KeepAlivePolicy.progressPercent(-1, 25))
        assertNull(KeepAlivePolicy.progressPercent(5, 0))
        assertNull(KeepAlivePolicy.progressPercent(5, -1))
    }

    @Test fun terminalNotificationSelection() {
        assertEquals(
            KeepAlivePolicy.TerminalNotification.COMPLETION,
            KeepAlivePolicy.terminalNotification(succeeded = true, failed = false, alreadyNotified = false)
        )
        assertEquals(
            KeepAlivePolicy.TerminalNotification.FAILURE,
            KeepAlivePolicy.terminalNotification(succeeded = false, failed = true, alreadyNotified = false)
        )
        assertEquals(
            KeepAlivePolicy.TerminalNotification.NONE,
            KeepAlivePolicy.terminalNotification(succeeded = true, failed = false, alreadyNotified = true)
        )
        assertEquals(
            KeepAlivePolicy.TerminalNotification.NONE,
            KeepAlivePolicy.terminalNotification(succeeded = false, failed = true, alreadyNotified = true)
        )
        assertEquals(
            KeepAlivePolicy.TerminalNotification.NONE,
            KeepAlivePolicy.terminalNotification(succeeded = false, failed = false, alreadyNotified = false)
        )
    }
}

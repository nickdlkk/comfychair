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

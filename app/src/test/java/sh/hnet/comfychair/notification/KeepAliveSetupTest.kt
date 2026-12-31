package sh.hnet.comfychair.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepAliveSetupTest {

    @Test fun vendorDetection() {
        assertEquals(KeepAliveSetup.Vendor.XIAOMI, KeepAliveSetup.vendorFor("Xiaomi", "Redmi"))
        assertEquals(KeepAliveSetup.Vendor.XIAOMI, KeepAliveSetup.vendorFor("Xiaomi", "POCO"))
        assertEquals(KeepAliveSetup.Vendor.HUAWEI, KeepAliveSetup.vendorFor("HUAWEI", "HUAWEI"))
        assertEquals(KeepAliveSetup.Vendor.HUAWEI, KeepAliveSetup.vendorFor("HONOR", "HONOR"))
        assertEquals(KeepAliveSetup.Vendor.OPPO, KeepAliveSetup.vendorFor("OPPO", "OPPO"))
        assertEquals(KeepAliveSetup.Vendor.OPPO, KeepAliveSetup.vendorFor("OnePlus", "OnePlus"))
        assertEquals(KeepAliveSetup.Vendor.OPPO, KeepAliveSetup.vendorFor("realme", "realme"))
        assertEquals(KeepAliveSetup.Vendor.VIVO, KeepAliveSetup.vendorFor("vivo", "vivo"))
        assertEquals(KeepAliveSetup.Vendor.VIVO, KeepAliveSetup.vendorFor("vivo", "iQOO"))
        assertEquals(KeepAliveSetup.Vendor.SAMSUNG, KeepAliveSetup.vendorFor("samsung", "samsung"))
        assertEquals(KeepAliveSetup.Vendor.OTHER, KeepAliveSetup.vendorFor("Google", "Pixel"))
        assertEquals(KeepAliveSetup.Vendor.OTHER, KeepAliveSetup.vendorFor(null, null))
    }

    @Test fun autostartComponentsPerVendor() {
        for (vendor in KeepAliveSetup.Vendor.entries) {
            val components = KeepAliveSetup.autostartComponents(vendor)
            if (vendor == KeepAliveSetup.Vendor.OTHER) {
                assertTrue(components.isEmpty())
            } else {
                assertTrue("$vendor should have autostart candidates", components.isNotEmpty())
                components.forEach { (pkg, cls) ->
                    assertTrue(pkg.isNotBlank())
                    assertTrue(cls.startsWith(pkg) || cls.contains('.'))
                }
            }
        }
    }

    @Test fun vivoAutostartCandidatesIncludeKnownEntries() {
        val components = KeepAliveSetup.autostartComponents(KeepAliveSetup.Vendor.VIVO)
        assertTrue(components.any { it.second.endsWith("PurviewTabActivity") })
        assertTrue(components.any { it.second.endsWith("AddWhiteListActivity") })
    }

    @Test fun readinessNeedsNotificationBatteryAndNoRestriction() {
        assertTrue(
            KeepAliveSetup.Status(
                notificationGranted = true, batteryExempt = true,
                standbyBucket = 10, backgroundRestricted = false
            ).isReady
        )
        assertFalse(
            KeepAliveSetup.Status(
                notificationGranted = false, batteryExempt = true,
                standbyBucket = 10, backgroundRestricted = false
            ).isReady
        )
        assertFalse(
            KeepAliveSetup.Status(
                notificationGranted = true, batteryExempt = false,
                standbyBucket = 10, backgroundRestricted = false
            ).isReady
        )
        assertFalse(
            KeepAliveSetup.Status(
                notificationGranted = true, batteryExempt = true,
                standbyBucket = 45, backgroundRestricted = true
            ).isReady
        )
        // Exact alarms are part of readiness from beta8
        assertFalse(
            KeepAliveSetup.Status(
                notificationGranted = true, batteryExempt = true,
                standbyBucket = 10, backgroundRestricted = false,
                exactAlarmGranted = false
            ).isReady
        )
    }

    @Test fun standbyBucketLabels() {
        assertEquals("active", KeepAliveSetup.standbyBucketLabel(10))
        assertEquals("working_set", KeepAliveSetup.standbyBucketLabel(20))
        assertEquals("frequent", KeepAliveSetup.standbyBucketLabel(30))
        assertEquals("rare", KeepAliveSetup.standbyBucketLabel(40))
        assertEquals("restricted", KeepAliveSetup.standbyBucketLabel(45))
        assertEquals("unknown", KeepAliveSetup.standbyBucketLabel(null))
        assertEquals("unknown", KeepAliveSetup.standbyBucketLabel(999))
    }

    @Test fun setupPromptThrottledWeekly() {
        val now = 10_000_000_000L
        // Ready: never prompt
        assertFalse(KeepAliveSetup.shouldPromptSetup(isReady = true, lastPromptMs = 0L, nowMs = now))
        // Not ready, never prompted: prompt
        assertTrue(KeepAliveSetup.shouldPromptSetup(isReady = false, lastPromptMs = 0L, nowMs = now))
        // Prompted yesterday: stay quiet
        assertFalse(
            KeepAliveSetup.shouldPromptSetup(
                isReady = false, lastPromptMs = now - 24 * 60 * 60 * 1000L, nowMs = now
            )
        )
        // Prompted over a week ago: prompt again
        assertTrue(
            KeepAliveSetup.shouldPromptSetup(
                isReady = false,
                lastPromptMs = now - KeepAliveSetup.PROMPT_INTERVAL_MS,
                nowMs = now
            )
        )
    }

    @Test fun progressNotificationThrottledToFiveSeconds() {
        // Same percent: never repost
        assertFalse(
            KeepAlivePolicy.shouldUpdateProgressNotification(
                lastPercent = 40, percent = 40, lastUpdateMs = 0L, nowMs = 999_999L
            )
        )
        // Changed but inside the interval: hold
        assertFalse(
            KeepAlivePolicy.shouldUpdateProgressNotification(
                lastPercent = 40, percent = 44, lastUpdateMs = 10_000L, nowMs = 12_000L
            )
        )
        // Changed and interval elapsed: post
        assertTrue(
            KeepAlivePolicy.shouldUpdateProgressNotification(
                lastPercent = 40, percent = 52, lastUpdateMs = 10_000L, nowMs = 15_000L
            )
        )
        // Completion always posts immediately
        assertTrue(
            KeepAlivePolicy.shouldUpdateProgressNotification(
                lastPercent = 96, percent = 100, lastUpdateMs = 10_000L, nowMs = 10_500L
            )
        )
        // First update posts
        assertTrue(
            KeepAlivePolicy.shouldUpdateProgressNotification(
                lastPercent = null, percent = 4, lastUpdateMs = 0L, nowMs = 10_000L
            )
        )
    }
}

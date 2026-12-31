package sh.hnet.comfychair.notification

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import sh.hnet.comfychair.util.DebugLogger

/**
 * Background keep-alive setup state and the system-settings jumps that
 * fix it. Real-device evidence (2026-12-31 log): with the foreground
 * service and wake/Wi-Fi locks held, an OEM freezer still froze the
 * process for ~48 minutes — no worker, no completion notification —
 * until the user reopened the app. Locks alone don't beat that; the
 * battery-optimization exemption and the vendor autostart/background
 * allowance do, so they are surfaced as a guided checklist in
 * Settings instead of being left for the user to discover.
 *
 * Pure decisions (vendor detection, autostart components, readiness,
 * prompt throttling) are kept Android-free for JVM unit tests; the
 * Android-facing helpers below only read state and fire intents, each
 * with a fallback so a missing vendor activity never crashes.
 */
object KeepAliveSetup {

    private const val TAG = "KeepAliveSetup"
    private const val PREFS_NAME = "KeepAliveSetupPrefs"
    private const val PREF_LAST_PROMPT_MS = "lastSetupPromptMs"

    /** Re-prompt at most weekly when setup is incomplete. */
    const val PROMPT_INTERVAL_MS = 7 * 24 * 60 * 60 * 1000L

    enum class Vendor { XIAOMI, HUAWEI, OPPO, VIVO, SAMSUNG, OTHER }

    fun vendorFor(manufacturer: String?, brand: String?): Vendor {
        val m = (manufacturer ?: "").lowercase()
        val b = (brand ?: "").lowercase()
        return when {
            m.contains("xiaomi") || b.contains("xiaomi") || b.contains("redmi") ||
                b.contains("poco") -> Vendor.XIAOMI
            m.contains("huawei") || b.contains("huawei") || b.contains("honor") ||
                m.contains("honor") -> Vendor.HUAWEI
            m.contains("oppo") || b.contains("oppo") || b.contains("oneplus") ||
                b.contains("realme") -> Vendor.OPPO
            m.contains("vivo") || b.contains("vivo") || b.contains("iqoo") -> Vendor.VIVO
            m.contains("samsung") || b.contains("samsung") -> Vendor.SAMSUNG
            else -> Vendor.OTHER
        }
    }

    /**
     * Known vendor autostart/background-management activities, most
     * specific first. These are undocumented and move between ROM
     * versions, so every launch is try/catch with an app-details
     * fallback; an empty list means "use the fallback".
     */
    fun autostartComponents(vendor: Vendor): List<Pair<String, String>> = when (vendor) {
        Vendor.XIAOMI -> listOf(
            "com.miui.securitycenter" to
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
        )
        Vendor.HUAWEI -> listOf(
            "com.huawei.systemmanager" to
                "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.huawei.systemmanager" to
                "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
            "com.hihonor.systemmanager" to
                "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
        )
        Vendor.OPPO -> listOf(
            "com.coloros.safecenter" to
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.coloros.safecenter" to
                "com.coloros.safecenter.startupapp.StartupAppListActivity",
            "com.oppo.safe" to
                "com.oppo.safe.permission.startup.StartupAppListActivity"
        )
        Vendor.VIVO -> listOf(
            "com.vivo.permissionmanager" to
                "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            "com.vivo.permissionmanager" to
                "com.vivo.permissionmanager.activity.PurviewTabActivity",
            "com.iqoo.secure" to
                "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
            "com.iqoo.secure" to
                "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"
        )
        Vendor.SAMSUNG -> listOf(
            "com.samsung.android.lool" to
                "com.samsung.android.sm.ui.battery.BatteryActivity",
            "com.samsung.android.sm" to
                "com.samsung.android.sm.ui.battery.BatteryActivity"
        )
        Vendor.OTHER -> emptyList()
    }

    data class Status(
        val notificationGranted: Boolean,
        val batteryExempt: Boolean,
        /** UsageStatsManager standby bucket, or null when unreadable. */
        val standbyBucket: Int?,
        val backgroundRestricted: Boolean,
        /** Exact-alarm allowance (always true before Android 12). */
        val exactAlarmGranted: Boolean = true
    ) {
        /**
         * The detectable essentials. Vendor autostart allowance cannot
         * be read back, so it is guided but not part of readiness.
         */
        val isReady: Boolean
            get() = notificationGranted && batteryExempt && !backgroundRestricted &&
                exactAlarmGranted
    }

    /** Human label key for a standby bucket value (see UsageStatsManager). */
    fun standbyBucketLabel(bucket: Int?): String = when (bucket) {
        null -> "unknown"
        5, 10 -> "active"       // EXEMPTED / ACTIVE
        20 -> "working_set"
        30 -> "frequent"
        40 -> "rare"
        45 -> "restricted"
        else -> "unknown"
    }

    fun shouldPromptSetup(isReady: Boolean, lastPromptMs: Long, nowMs: Long): Boolean =
        !isReady && (lastPromptMs <= 0L || nowMs - lastPromptMs >= PROMPT_INTERVAL_MS)

    // --- Android-facing state + intents (all failure-tolerant) ---

    fun status(context: Context): Status {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val batteryExempt = try {
            powerManager?.isIgnoringBatteryOptimizations(context.packageName) ?: false
        } catch (e: Exception) {
            DebugLogger.w(TAG, "battery exemption check failed: ${e.message}")
            false
        }
        val standbyBucket = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val usage = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
                usage?.appStandbyBucket
            } else {
                null
            }
        } catch (e: Exception) {
            DebugLogger.w(TAG, "standby bucket check failed: ${e.message}")
            null
        }
        val backgroundRestricted = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val activityManager =
                    context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                activityManager?.isBackgroundRestricted ?: false
            } else {
                false
            }
        } catch (e: Exception) {
            DebugLogger.w(TAG, "background restriction check failed: ${e.message}")
            false
        }
        val exactAlarmGranted = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val alarmManager =
                    context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                alarmManager?.canScheduleExactAlarms() ?: false
            } else {
                true
            }
        } catch (e: Exception) {
            DebugLogger.w(TAG, "exact alarm check failed: ${e.message}")
            false
        }
        return Status(
            notificationGranted = NotificationPermission.isGranted(context),
            batteryExempt = batteryExempt,
            standbyBucket = standbyBucket,
            backgroundRestricted = backgroundRestricted,
            exactAlarmGranted = exactAlarmGranted
        )
    }

    fun vendor(): Vendor = vendorFor(Build.MANUFACTURER, Build.BRAND)

    private fun tryStart(context: Context, intent: Intent): Boolean = try {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        true
    } catch (e: Exception) {
        DebugLogger.w(TAG, "settings intent failed (${intent.action}/${intent.component}): ${e.message}")
        false
    }

    fun openAppDetails(context: Context): Boolean = tryStart(
        context,
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        )
    )

    fun openNotificationSettings(context: Context): Boolean {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:${context.packageName}"))
        }
        return tryStart(context, intent) || openAppDetails(context)
    }

    /**
     * Ask for the battery-optimization exemption directly; if the
     * direct request is unavailable, open the exemption list, then
     * the app details page (where most ROMs expose the same toggle).
     */
    fun requestBatteryExemption(context: Context): Boolean {
        val direct = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        )
        if (tryStart(context, direct)) return true
        if (tryStart(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) {
            return true
        }
        return openAppDetails(context)
    }

    /**
     * Exact-alarm allowance page (Android 12+). Without it the
     * completion-check alarm degrades to inexact and may land minutes
     * late under Doze/vendor freezing.
     */
    fun openExactAlarmSettings(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val intent = Intent(
                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                Uri.parse("package:${context.packageName}")
            )
            if (tryStart(context, intent)) return true
        }
        return openAppDetails(context)
    }

    /** Vendor autostart/background page, falling back to app details. */
    fun openAutostartSettings(context: Context): Boolean {
        for ((pkg, cls) in autostartComponents(vendor())) {
            val intent = Intent().setComponent(ComponentName(pkg, cls))
            if (tryStart(context, intent)) return true
        }
        return openAppDetails(context)
    }

    fun lastPromptMs(context: Context): Long =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(PREF_LAST_PROMPT_MS, 0L)

    fun markPrompted(context: Context, nowMs: Long = System.currentTimeMillis()) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putLong(PREF_LAST_PROMPT_MS, nowMs).apply()
    }
}

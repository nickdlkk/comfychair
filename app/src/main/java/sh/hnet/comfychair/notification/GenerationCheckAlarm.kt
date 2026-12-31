package sh.hnet.comfychair.notification

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import sh.hnet.comfychair.util.DebugLogger

/**
 * AlarmManager wake-up fallback for a pending generation.
 *
 * Why: on the 2026-12-31 device log the process was frozen by the
 * vendor background manager for ~48 minutes despite the foreground
 * service and wake/Wi-Fi locks — the periodic WorkManager check never
 * ran and no completion notification was sent until the app was
 * reopened. An allow-while-idle alarm is one of the few things
 * that can still wake a frozen process. Beta7 armed it at 5 minutes
 * inexact; the 17:04 log showed the process frozen ~2 minutes after
 * backgrounding, before the first alarm fired. Beta8 checked at 60s
 * then every 75s, exact when granted — but the 17:54 vivo log
 * (battery exempt, exact alarm granted, locks held, standby bucket
 * active) still showed the heartbeat frozen mid-interval and the
 * exact alarm firing ~55s late. Beta9 therefore arms at
 * setAlarmClock level first (strongest wake-up Android offers,
 * bypasses Doze; the status bar shows an alarm icon while armed,
 * removed on completion/cancel), degrading to exact then inexact
 * if refused, every 45s (see KeepAlivePolicy). Honest boundary:
 * a force-stopped
 * app or an aggressive OEM freezer can still suppress it — the real
 * fix is the battery exemption/autostart setup guided in Settings,
 * this only narrows the window when the system cooperates.
 *
 * Each firing enqueues an expedited completion check and, while the
 * pending record remains, re-arms for the next interval (capped).
 */
object GenerationCheckAlarm {

    private const val TAG = "GenCheckAlarm"
    const val ACTION_CHECK = "sh.hnet.comfychair.action.CHECK_PENDING_GENERATION"
    private const val EXTRA_ATTEMPT = "attempt"
    private const val REQUEST_CODE = 4101

    const val MAX_ATTEMPTS = KeepAlivePolicy.MAX_COMPLETION_CHECK_ATTEMPTS

    /** Level the most recent [schedule] actually armed, for evidence logs. */
    @Volatile
    var lastLevel: KeepAlivePolicy.AlarmLevel? = null
        private set

    private fun pendingIntent(context: Context, attempt: Int): PendingIntent {
        val intent = Intent(context, GenerationCheckAlarmReceiver::class.java).apply {
            action = ACTION_CHECK
            putExtra(EXTRA_ATTEMPT, attempt)
        }
        return PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Cancel the armed alarm (and its status-bar alarm icon). Called
     * when keep-alive stops for good — generation completed, failed
     * or cancelled with nothing else active — so the icon never
     * outlives the generation it was guarding.
     */
    fun cancel(context: Context) {
        try {
            val alarmManager =
                context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            // Same request code/action as schedule(); extras do not
            // affect PendingIntent identity, so this matches the
            // armed alarm whatever attempt it was on.
            alarmManager.cancel(pendingIntent(context, 1))
            lastLevel = null
            DebugLogger.d(TAG, "Completion-check alarm cancelled")
        } catch (e: Exception) {
            DebugLogger.w(TAG, "Alarm cancel failed: ${e.message}")
        }
    }

    fun schedule(context: Context, attempt: Int = 1) {
        if (attempt > MAX_ATTEMPTS) {
            DebugLogger.d(TAG, "Alarm chain exhausted after $MAX_ATTEMPTS attempts")
            return
        }
        try {
            val alarmManager =
                context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pendingIntent = pendingIntent(context, attempt)
            val delayMs = KeepAlivePolicy.completionCheckDelayMs(attempt)
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            val canExact = try {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    alarmManager.canScheduleExactAlarms()
            } catch (e: Exception) {
                false
            }
            var armed: KeepAlivePolicy.AlarmLevel? = null
            for (level in KeepAlivePolicy.alarmLevelOrder(Build.VERSION.SDK_INT, canExact)) {
                try {
                    when (level) {
                        KeepAlivePolicy.AlarmLevel.ALARM_CLOCK -> {
                            // Wall-clock trigger; tapping the status-bar
                            // alarm icon opens the app.
                            val showIntent = context.packageManager
                                .getLaunchIntentForPackage(context.packageName)
                                ?.let {
                                    PendingIntent.getActivity(
                                        context, REQUEST_CODE, it,
                                        PendingIntent.FLAG_UPDATE_CURRENT or
                                            PendingIntent.FLAG_IMMUTABLE
                                    )
                                }
                            alarmManager.setAlarmClock(
                                AlarmManager.AlarmClockInfo(
                                    System.currentTimeMillis() + delayMs, showIntent
                                ),
                                pendingIntent
                            )
                        }
                        KeepAlivePolicy.AlarmLevel.EXACT ->
                            alarmManager.setExactAndAllowWhileIdle(
                                AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent
                            )
                        KeepAlivePolicy.AlarmLevel.INEXACT ->
                            alarmManager.setAndAllowWhileIdle(
                                AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent
                            )
                    }
                    armed = level
                    break
                } catch (e: SecurityException) {
                    // Refused at this level (permission revoked between
                    // check and schedule, OEM policy, ...): degrade.
                    DebugLogger.w(TAG, "Alarm level $level denied, degrading")
                }
            }
            lastLevel = armed
            DebugLogger.d(
                TAG,
                "Completion-check alarm armed (attempt $attempt, " +
                    "level=${armed?.name?.lowercase() ?: "none"}, in ${delayMs / 1000}s)"
            )
        } catch (e: Exception) {
            DebugLogger.w(TAG, "Alarm schedule failed: ${e.message}")
        }
    }

    fun attemptOf(intent: Intent?): Int = intent?.getIntExtra(EXTRA_ATTEMPT, 1) ?: 1
}

class GenerationCheckAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != GenerationCheckAlarm.ACTION_CHECK) return
        val attempt = GenerationCheckAlarm.attemptOf(intent)
        if (!NotificationHelper.hasPendingGeneration(context)) {
            DebugLogger.d("GenCheckAlarm", "Alarm fired, no pending generation; chain ends")
            GenerationCheckAlarm.cancel(context)
            return
        }
        DebugLogger.i("GenCheckAlarm", "Alarm fired (attempt $attempt), checking pending generation")
        GenerationCheckWorker.scheduleExpeditedCheck(context)
        // Re-arm while pending remains; the next firing ends the chain
        // by itself once the record is gone (completed/cancelled).
        GenerationCheckAlarm.schedule(context, attempt + 1)
    }
}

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
 * backgrounding, before the first alarm fired. Beta8 checks at 60s
 * then every 75s (see KeepAlivePolicy), exact when the user granted
 * SCHEDULE_EXACT_ALARM in the keep-alive setup guide, inexact
 * otherwise. Honest boundary: a force-stopped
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

    fun schedule(context: Context, attempt: Int = 1) {
        if (attempt > MAX_ATTEMPTS) {
            DebugLogger.d(TAG, "Alarm chain exhausted after $MAX_ATTEMPTS attempts")
            return
        }
        try {
            val alarmManager =
                context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val intent = Intent(context, GenerationCheckAlarmReceiver::class.java).apply {
                action = ACTION_CHECK
                putExtra(EXTRA_ATTEMPT, attempt)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val delayMs = KeepAlivePolicy.completionCheckDelayMs(attempt)
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            val canExact = try {
                Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                    alarmManager.canScheduleExactAlarms()
            } catch (e: Exception) {
                false
            }
            var exact = false
            if (KeepAlivePolicy.shouldUseExactAlarm(Build.VERSION.SDK_INT, canExact)) {
                try {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent
                    )
                    exact = true
                } catch (e: SecurityException) {
                    // Permission revoked between check and schedule
                    DebugLogger.w(TAG, "Exact alarm denied, falling back to inexact")
                }
            }
            if (!exact) {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pendingIntent
                )
            }
            DebugLogger.d(
                TAG,
                "Completion-check alarm armed (attempt $attempt, " +
                    "${if (exact) "exact" else "inexact"}, in ${delayMs / 1000}s)"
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
            return
        }
        DebugLogger.i("GenCheckAlarm", "Alarm fired (attempt $attempt), checking pending generation")
        GenerationCheckWorker.scheduleExpeditedCheck(context)
        // Re-arm while pending remains; the next firing ends the chain
        // by itself once the record is gone (completed/cancelled).
        GenerationCheckAlarm.schedule(context, attempt + 1)
    }
}

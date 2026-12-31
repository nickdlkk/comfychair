package sh.hnet.comfychair.notification

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import sh.hnet.comfychair.util.DebugLogger

/**
 * AlarmManager wake-up fallback for a pending generation.
 *
 * Why: on the 2026-12-31 device log the process was frozen by the
 * vendor background manager for ~48 minutes despite the foreground
 * service and wake/Wi-Fi locks — the periodic WorkManager check never
 * ran and no completion notification was sent until the app was
 * reopened. A setAndAllowWhileIdle alarm is one of the few things
 * that can still wake a frozen process (it needs no exact-alarm
 * permission; inexact is fine here). Honest boundary: a force-stopped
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

    /** First check 5 minutes after submit, then every 5 minutes. */
    const val INTERVAL_MS = 5 * 60 * 1000L

    /** ~2 hours of wake-ups, matching the wake-lock safety cap. */
    const val MAX_ATTEMPTS = 24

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
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + INTERVAL_MS,
                pendingIntent
            )
            DebugLogger.d(TAG, "Completion-check alarm armed (attempt $attempt)")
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

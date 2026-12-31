package sh.hnet.comfychair.notification

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.result.ActivityResultLauncher
import androidx.core.content.ContextCompat
import sh.hnet.comfychair.util.DebugLogger

/**
 * POST_NOTIFICATIONS runtime permission (Android 13+).
 *
 * The permission was declared in the manifest but never requested, so on
 * Android 13+ every generation notification (including the foreground
 * service's) was silently dropped. The launcher is registered by
 * MainContainerActivity; the request itself fires on the first generation,
 * not on app open, so the prompt has obvious context.
 */
object NotificationPermission {

    private const val TAG = "NotifPermission"

    @Volatile
    private var launcher: ActivityResultLauncher<String>? = null

    fun register(launcher: ActivityResultLauncher<String>) {
        this.launcher = launcher
    }

    fun unregister(launcher: ActivityResultLauncher<String>) {
        if (this.launcher === launcher) this.launcher = null
    }

    fun isGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    /** Ask once per generation start if not granted; no-op when granted or no UI is registered. */
    fun requestIfNeeded(context: Context) {
        if (isGranted(context)) return
        val current = launcher
        if (current == null) {
            DebugLogger.w(TAG, "No launcher registered, cannot request POST_NOTIFICATIONS")
            return
        }
        DebugLogger.i(TAG, "Requesting POST_NOTIFICATIONS on generation start")
        current.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}

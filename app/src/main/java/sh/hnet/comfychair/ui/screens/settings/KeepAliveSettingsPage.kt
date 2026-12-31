@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package sh.hnet.comfychair.ui.screens.settings

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import sh.hnet.comfychair.R
import sh.hnet.comfychair.notification.KeepAliveSetup
import sh.hnet.comfychair.notification.NotificationPermission
import sh.hnet.comfychair.ui.components.settings.SettingsDescription
import sh.hnet.comfychair.ui.components.settings.SettingsGroup
import sh.hnet.comfychair.ui.components.settings.SettingsNavigationRow
import sh.hnet.comfychair.ui.components.settings.SettingsPage

/**
 * Background keep-alive guide: the system allowances a generation
 * needs to survive backgrounding (connection stays up, completion
 * notification arrives). Each row shows live state, jumps to the
 * system page that fixes it, and refreshes on return (ON_RESUME).
 */
@Composable
fun KeepAliveSettingsPage(onNavigateBack: () -> Unit) {
    val context = LocalContext.current
    var status by remember { mutableStateOf(KeepAliveSetup.status(context)) }

    // Returning from a system settings page re-reads every state
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                status = KeepAliveSetup.status(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val vendor = remember { KeepAliveSetup.vendor() }
    var notificationRequested by remember { mutableStateOf(false) }

    SettingsPage(stringResource(R.string.title_settings_keepalive), onNavigateBack) {
        SettingsDescription(stringResource(R.string.desc_settings_keepalive))
        SettingsDescription(stringResource(R.string.desc_keepalive_alarm_clock))
        SettingsDescription(
            stringResource(
                if (status.isReady) R.string.label_keepalive_ready
                else R.string.label_keepalive_not_ready
            )
        )
        SettingsGroup {
            row { shapes ->
                SettingsNavigationRow(
                    shapes,
                    ImageVector.vectorResource(R.drawable.ic_info),
                    stringResource(R.string.label_keepalive_notification),
                    supporting = stringResource(
                        if (status.notificationGranted) R.string.label_keepalive_granted
                        else R.string.label_keepalive_not_granted
                    ),
                    badge = if (status.notificationGranted) null
                    else stringResource(R.string.label_keepalive_action_needed)
                ) {
                    if (status.notificationGranted || notificationRequested) {
                        KeepAliveSetup.openNotificationSettings(context)
                    } else {
                        // Direct request first; a second tap goes to the
                        // settings page (the system stops showing the
                        // dialog after a permanent denial)
                        notificationRequested = true
                        NotificationPermission.requestIfNeeded(context)
                    }
                }
            }
            row { shapes ->
                SettingsNavigationRow(
                    shapes,
                    ImageVector.vectorResource(R.drawable.ic_shield),
                    stringResource(R.string.label_keepalive_battery),
                    supporting = stringResource(
                        if (status.batteryExempt) R.string.label_keepalive_exempt
                        else R.string.label_keepalive_not_exempt
                    ),
                    badge = if (status.batteryExempt) null
                    else stringResource(R.string.label_keepalive_action_needed)
                ) { KeepAliveSetup.requestBatteryExemption(context) }
            }
            row { shapes ->
                SettingsNavigationRow(
                    shapes,
                    ImageVector.vectorResource(R.drawable.ic_check_circle),
                    stringResource(R.string.label_keepalive_exact_alarm),
                    supporting = stringResource(
                        if (status.exactAlarmGranted) R.string.label_keepalive_exact_alarm_granted
                        else R.string.label_keepalive_exact_alarm_not_granted
                    ),
                    badge = if (status.exactAlarmGranted) null
                    else stringResource(R.string.label_keepalive_action_needed)
                ) { KeepAliveSetup.openExactAlarmSettings(context) }
            }
            row { shapes ->
                SettingsNavigationRow(
                    shapes,
                    ImageVector.vectorResource(R.drawable.ic_wifi),
                    stringResource(R.string.label_keepalive_autostart),
                    supporting = stringResource(
                        when (vendor) {
                            KeepAliveSetup.Vendor.XIAOMI -> R.string.desc_keepalive_autostart_xiaomi
                            KeepAliveSetup.Vendor.HUAWEI -> R.string.desc_keepalive_autostart_huawei
                            KeepAliveSetup.Vendor.OPPO -> R.string.desc_keepalive_autostart_oppo
                            KeepAliveSetup.Vendor.VIVO -> R.string.desc_keepalive_autostart_vivo
                            KeepAliveSetup.Vendor.SAMSUNG -> R.string.desc_keepalive_autostart_samsung
                            KeepAliveSetup.Vendor.OTHER -> R.string.desc_keepalive_autostart_other
                        }
                    )
                ) { KeepAliveSetup.openAutostartSettings(context) }
            }
            row { shapes ->
                SettingsNavigationRow(
                    shapes,
                    ImageVector.vectorResource(R.drawable.ic_check_circle),
                    stringResource(R.string.label_keepalive_standby),
                    supporting = stringResource(
                        when (KeepAliveSetup.standbyBucketLabel(status.standbyBucket)) {
                            "active" -> R.string.label_keepalive_standby_active
                            "working_set" -> R.string.label_keepalive_standby_working
                            "frequent" -> R.string.label_keepalive_standby_frequent
                            "rare" -> R.string.label_keepalive_standby_rare
                            "restricted" -> R.string.label_keepalive_standby_restricted
                            else -> R.string.label_keepalive_standby_unknown
                        }
                    ) + if (status.backgroundRestricted) {
                        " · " + stringResource(R.string.label_keepalive_background_restricted)
                    } else {
                        ""
                    },
                    badge = if (status.backgroundRestricted) {
                        stringResource(R.string.label_keepalive_action_needed)
                    } else {
                        null
                    }
                ) { KeepAliveSetup.openAppDetails(context) }
            }
        }
        if (vendor == KeepAliveSetup.Vendor.VIVO) {
            // OriginOS/Funtouch freezes background apps aggressively;
            // the generic rows are not enough, spell out every switch.
            SettingsDescription(stringResource(R.string.desc_keepalive_vivo_steps))
            SettingsDescription(stringResource(R.string.desc_keepalive_vivo_note))
        }
        SettingsDescription(stringResource(R.string.desc_keepalive_note))
    }
}

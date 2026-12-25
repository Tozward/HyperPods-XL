package io.github.leset0ng.hyperpodsxl.ui

import android.os.Build
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import io.github.leset0ng.hyperpodsxl.R
import io.github.leset0ng.hyperpodsxl.device.DeviceRepository
import io.github.leset0ng.hyperpodsxl.device.FrameworkBridge
import io.github.leset0ng.hyperpodsxl.device.PodsState
import io.github.leset0ng.hyperpodsxl.device.XiaomiCompensation
import io.github.leset0ng.hyperpodsxl.i18n.Strings

internal fun xiaomiVolumeVisible(state: PodsState) =
    XiaomiCompensation.eligible(Build.DEVICE, Build.VERSION.INCREMENTAL, state.model, state.address, state.connected)

@Composable
internal fun XiaomiVolumeSetting(
    state: PodsState, strings: Strings,
    row: @Composable (String, Boolean, Boolean, (Boolean) -> Unit) -> Unit
) {
    if (!xiaomiVolumeVisible(state)) return
    val context = LocalContext.current
    val service = FrameworkBridge.service
    val prefs = remember(service) { runCatching { service?.getRemotePreferences("device_state") }.getOrNull() }
    var checked by remember(prefs, state.address) { mutableStateOf(XiaomiCompensation.checked(prefs, state.address)) }
    var confirm by remember(prefs, state.address) { mutableStateOf(false) }

    fun save(enable: Boolean) {
        val now = DeviceRepository.state.value
        if (prefs != null && service === FrameworkBridge.service &&
            XiaomiCompensation.save(prefs, Build.DEVICE, Build.VERSION.INCREMENTAL, now.model, now.address, now.connected, state.address, enable)) {
            checked = enable
        } else {
            Toast.makeText(context, strings(R.string.xl_ce_failed), Toast.LENGTH_LONG).show()
        }
    }
    row(strings(R.string.xl_ce_title), checked, prefs != null) { on ->
        if (prefs != null && on != checked) {
            if (on) confirm = true else save(false)
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(strings(R.string.xl_ce_question)) },
        text = { Text(strings(R.string.xl_ce_warning)) },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(strings(android.R.string.cancel)) } },
        confirmButton = { TextButton(onClick = { confirm = false; save(true) }) { Text(strings(R.string.xl_ce_confirm)) } }
    )
}

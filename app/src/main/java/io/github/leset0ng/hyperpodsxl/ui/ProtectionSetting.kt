package io.github.leset0ng.hyperpodsxl.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import io.github.leset0ng.hyperpodsxl.R
import io.github.leset0ng.hyperpodsxl.device.DeviceRepository
import io.github.leset0ng.hyperpodsxl.device.PodsState
import io.github.leset0ng.hyperpodsxl.hook.HearingProtection as PPE
import io.github.leset0ng.hyperpodsxl.i18n.Strings

internal fun protectionVisible(state: PodsState) =
    PPE.visible(state.controls, state.model, state.connected)

internal fun protectionSummary(state: PodsState, strings: Strings): String = strings(
    when (PPE.status(state.controls)) {
        PPE.Status.DISABLED -> R.string.en352_disabled
        PPE.Status.MODE_OFF -> R.string.en352_off
        PPE.Status.ENVIRONMENT_OFF -> R.string.en352_environment
        PPE.Status.CONFIGURED -> R.string.en352_limit
        else -> R.string.en352_unknown
    }
)

@Composable
internal fun ProtectionSetting(
    state: PodsState, strings: Strings,
    row: @Composable (String, Boolean, Boolean, (Boolean) -> Unit) -> Unit
) {
    if (!protectionVisible(state)) return
    val checked = PPE.value(state.controls[PPE.TOGGLE]) == 1
    val enabled = state.address.isNotBlank() && SettingsCatalog.controlEnabled(state, PPE.TOGGLE)
    var confirm by remember(state.address, checked, enabled) { mutableStateOf(false) }

    fun send(target: Int) {
        val now = DeviceRepository.state.value
        if (enabled && state.address == now.address && SettingsCatalog.controlEnabled(now, PPE.TOGGLE)
            && PPE.canSend(now.controls, now.model, now.connected, listOf(target))) {
            DeviceRepository.setControl(PPE.TOGGLE, target)
        }
    }
    row(strings(R.string.en352_title), checked, enabled) { on ->
        if (enabled && on != checked) {
            if (on) send(1) else confirm = true
        }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(strings(R.string.en352_question)) },
        text = { Text(strings(R.string.en352_warning)) },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(strings(android.R.string.cancel)) } },
        confirmButton = { TextButton(onClick = { confirm = false; send(2) }) { Text(strings(R.string.en352_confirm)) } }
    )
}

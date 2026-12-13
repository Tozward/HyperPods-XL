package io.github.leset0ng.hyperpodsxl.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import io.github.leset0ng.hyperpodsxl.device.DeviceRepository
import io.github.leset0ng.hyperpodsxl.device.PodsState
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** A setting observes its own value, without invalidating the theme or page shell. */
@Composable
internal fun <T> rememberDeviceValue(selector: (PodsState) -> T): State<T> {
    val values = remember(selector) { DeviceRepository.state.map(selector).distinctUntilChanged() }
    val initial = remember(selector) { selector(DeviceRepository.state.value) }
    return values.collectAsState(initial = initial)
}

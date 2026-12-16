// Adapted from NEORUAA/HyperPods-X PR #1 (ae9fa5e), GPL-3.0-or-later.
package io.github.leset0ng.hyperpodsxl.device

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import io.github.leset0ng.hyperpodsxl.R
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class MediaVolumeState(
    val level: Int = 0,
    val maximum: Int = 1,
    val routeActive: Boolean = false,
) {
    val fraction: Float get() = level.toFloat() / maximum.coerceAtLeast(1)
}

/** Uses the current media route; earbud chime volume is a separate AACP setting. */
class MediaVolumeController(context: Context) {
    private val context = context.applicationContext
    private val audio = this.context.getSystemService(AudioManager::class.java)
    @Volatile private var targetAddress: String = ""
    private val mutable = MutableStateFlow(read())
    val state = mutable.asStateFlow()
    private var closed = false
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh()
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refresh()
    }

    init {
        this.context.registerReceiver(receiver, IntentFilter().apply {
            addAction("android.media.VOLUME_CHANGED_ACTION")
            addAction("android.media.STREAM_MUTE_CHANGED_ACTION")
            addAction("android.media.STREAM_DEVICES_CHANGED_ACTION")
            addAction("android.bluetooth.a2dp.profile.action.ACTIVE_DEVICE_CHANGED")
        }, Context.RECEIVER_EXPORTED)
        audio.registerAudioDeviceCallback(devices, Handler(Looper.getMainLooper()))
    }

    fun setTargetAddress(address: String) {
        if (targetAddress.equals(address, ignoreCase = true)) return
        targetAddress = address
        refresh()
    }

    private fun read(): MediaVolumeState {
        val maximum = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val level = audio.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maximum)
        return MediaVolumeState(level, maximum, isTargetMediaRouteActive(audio, targetAddress))
    }

    fun refresh() {
        if (!closed) mutable.value = read()
    }

    fun setFraction(value: Float) {
        if (closed || !value.isFinite() || !read().routeActive) return
        val maximum = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val level = (value.coerceIn(0f, 1f) * maximum).roundToInt()
        if (level != audio.getStreamVolume(AudioManager.STREAM_MUSIC)) {
            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0) }
                .onFailure { DeviceRepository.message(R.string.media_volume_failed) }
        }
        refresh()
    }

    fun close() {
        if (closed) return
        closed = true
        context.unregisterReceiver(receiver)
        audio.unregisterAudioDeviceCallback(devices)
    }

    private companion object {
        val MEDIA_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val BLUETOOTH_OUTPUT_TYPES = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        )

        fun isTargetMediaRouteActive(audio: AudioManager, address: String): Boolean {
            if (address.isBlank()) return false
            val outputs = runCatching { audio.getAudioDevicesForAttributes(MEDIA_ATTRIBUTES) }.getOrNull() ?: return false
            return outputs.any { it.type in BLUETOOTH_OUTPUT_TYPES && address.equals(it.address, ignoreCase = true) }
        }
    }
}

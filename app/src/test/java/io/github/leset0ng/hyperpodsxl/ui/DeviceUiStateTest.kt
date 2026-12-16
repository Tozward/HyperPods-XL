package io.github.leset0ng.hyperpodsxl.ui

import io.github.leset0ng.hyperpodsxl.R
import io.github.leset0ng.hyperpodsxl.device.MediaVolumeState
import io.github.leset0ng.hyperpodsxl.device.PodsState
import io.github.leset0ng.hyperpodsxl.device.SpatialMode
import io.github.leset0ng.hyperpodsxl.device.SpatialState
import io.github.leset0ng.hyperpodsxl.device.Controls
import io.github.leset0ng.hyperpodsxl.i18n.TestStrings
import io.github.leset0ng.hyperpodsxl.protocol.ControlCommands
import io.github.leset0ng.hyperpodsxl.protocol.Event
import io.github.leset0ng.hyperpodsxl.protocol.Reading
import io.github.leset0ng.hyperpodsxl.protocol.SmartRoutingSnapshot
import io.github.leset0ng.hyperpodsxl.protocol.WearState
import org.junit.Assert.*
import org.junit.Test

class DeviceUiStateTest {
    private val strings = TestStrings.chinese
    @Test fun wearingDescriptionNeverTreatsMissingReportsAsNotWearing() {
        assertEquals("未连接耳机", wearingDescription(PodsState(), strings = strings))
        assertEquals("等待耳机上报", wearingDescription(PodsState(connected = true), strings = strings))
        assertEquals("双耳已佩戴", wearingDescription(PodsState(connected = true,
            wearing = Event.Wearing(WearState.IN_EAR, WearState.IN_EAR)), strings = strings))
        assertEquals("单耳已佩戴", wearingDescription(PodsState(connected = true,
            wearing = Event.Wearing(WearState.IN_CASE, WearState.IN_EAR)), strings = strings))
        assertEquals("未佩戴", wearingDescription(PodsState(connected = true,
            wearing = Event.Wearing(WearState.OUT_OF_EAR, WearState.DISCONNECTED)), strings = strings))
    }

    @Test fun earAutomationUiIsIndependentOfFirmwareControlAvailability() {
        val state = PodsState(connected = true, earAutomation = true)
        assertEquals("等待耳机上报佩戴状态", earDetectionDescription(state, strings))
        assertEquals(earDetectionDescription(state, strings), earDetectionDescription(state.copy(controls = mapOf(0x0a to listOf(2))), strings))
        assertEquals("自动入耳检测已关闭", earDetectionDescription(state.copy(earAutomation = false), strings))
        assertTrue(SettingsToggle.EAR_AUTOMATION.checked(state.copy(controls = mapOf(0x0a to listOf(2)))))
        assertFalse(SettingsToggle.EAR_AUTOMATION.checked(state.copy(earAutomation = false, controls = mapOf(0x0a to listOf(1)))))
    }

    @Test fun settingsCatalogFiltersMissingReadbacksWithoutReorderingSupportedControls() {
        val state = PodsState(connected = true, controls = linkedMapOf(
            0x23 to listOf(1), 0x25 to listOf(2), 0xff to listOf(1), 0x17 to emptyList(),
        ), pending = setOf(0x25))
        val available = SettingsCatalog.availableControls(state, SettingsCatalog.swipeControls)
        assertEquals(listOf(0x25, 0x23), available.map { it.id })
        assertFalse(SettingsCatalog.controlEnabled(state, available[0]))
        assertTrue(SettingsCatalog.controlEnabled(state, available[1]))
        assertFalse(SettingsCatalog.controlEnabled(state.copy(controlRefreshUntil = 1), available[1]))
        assertFalse(SettingsCatalog.controlEnabled(state.copy(connected = false), available[1]))
        assertFalse(SettingsCatalog.controlEnabled(state, available[1].copy(writable = false)))
        assertTrue(SettingsCatalog.availableControls(state, listOf(0x17, 0xff)).isEmpty())
        assertEquals("耳机侧入耳检测", SettingsCatalog.toggleTitle(Controls.all.first { it.id == 0x0a }, strings))
        assertTrue(SettingsToggle.AUTO_CONNECT.checked(PodsState(autoConnect = true)))
        assertFalse(SettingsToggle.AUTO_CONNECT.checked(PodsState(autoConnect = false)))
        assertTrue(SettingsToggle.STATUS_BAR_BATTERY.checked(PodsState(statusBarBattery = true)))
        assertFalse(SettingsToggle.STATUS_BAR_BATTERY.checked(PodsState(statusBarBattery = false)))
    }

    @Test fun loudSoundReductionRequiresVendorSpoofAndAValidLiveReadback() {
        val id = ControlCommands.LOUD_SOUND_REDUCTION
        val group = SettingsCatalog.loudSoundReduction
        val state = PodsState(connected = true, vendorSpoof = true, cachedControls = mapOf(id to listOf(1)))
        for (hidden in listOf(
            state,
            state.copy(vendorSpoof = false, controls = mapOf(id to listOf(1))),
            state.copy(controls = mapOf(id to emptyList())),
            state.copy(controls = mapOf(id to listOf(0))),
            state.copy(controls = mapOf(id to listOf(3))),
            state.copy(controls = mapOf(id to listOf(1, 2))),
        )) {
            assertFalse(SettingsCatalog.loudSoundReductionAvailable(hidden))
            assertTrue(SettingsCatalog.availableControls(hidden, group).isEmpty())
        }
        for (value in 1..2) {
            val live = state.copy(controls = mapOf(id to listOf(value)))
            assertTrue(SettingsCatalog.loudSoundReductionAvailable(live))
            val spec = SettingsCatalog.availableControls(live, group).single()
            assertEquals(id, spec.id)
            assertTrue(spec.toggle)
            assertTrue(SettingsCatalog.controlEnabled(live, spec))
            assertFalse(SettingsCatalog.controlEnabled(live.copy(pending = setOf(id)), spec))
            assertFalse(SettingsCatalog.controlEnabled(live.copy(connected = false), spec))
            assertFalse(SettingsCatalog.controlEnabled(live.copy(controlRefreshUntil = 1), spec))
        }
    }

    @Test fun pendingReadbackRetainsConversationAwarenessButNeverRestoresStaleLoudSoundReduction() {
        val id = ControlCommands.LOUD_SOUND_REDUCTION
        val confirmed = mapOf(0x28 to listOf(1), id to listOf(2))
        val state = PodsState(connected = true, vendorSpoof = true, pending = setOf(0x28))
        assertEquals(mapOf(0x28 to listOf(1)), SettingsCatalog.controlsDuringReadback(state, confirmed))
        val live = state.copy(controls = mapOf(id to listOf(1)))
        assertEquals(mapOf(0x28 to listOf(1), id to listOf(1)), SettingsCatalog.controlsDuringReadback(live, confirmed))
    }

    @Test fun loudSoundReductionFollowsConversationAwarenessInBothAudioSettingsPages() {
        val group = SettingsCatalog.loudSoundReduction
        assertTrue(group in SettingsCatalog.audioControlGroups)
        val order = SettingsCatalog.audioSectionOrder
        assertEquals(group.key, order[order.indexOf(SettingsCatalog.conversationAwareness.key) + 1])
        assertEquals(SettingsPage.AUDIO.route, SettingsCatalog.parentRoute(SettingsCatalog.controlRoute(group.controlIds.single())))
        val spec = Controls.all.single { it.id == ControlCommands.LOUD_SOUND_REDUCTION }
        assertEquals("Loud Sound Reduction", SettingsCatalog.toggleTitle(spec, TestStrings.english))
        assertEquals("降低高音量", SettingsCatalog.toggleTitle(spec, TestStrings.chinese))
    }

    @Test fun settingsRoutesPreserveExternalAliasesAndDeviceSpecificTitles() {
        val state = PodsState(name = "AirPods", localName = "本机的耳机")
        assertEquals(SettingsPage.MODULE, SettingsCatalog.initialPage("more"))
        assertEquals(SettingsPage.AUDIO, SettingsCatalog.initialPage("advanced"))
        assertEquals(SettingsPage.SPATIAL, SettingsCatalog.initialPage("spatial"))
        assertNull(SettingsCatalog.initialPage("name"))
        assertNull(SettingsCatalog.initialPage("unknown"))
        assertEquals(SettingsPage.AUDIO, SettingsCatalog.page("audio#retained-entry"))
        assertEquals("本机的耳机", SettingsCatalog.title("name", state, strings))
        assertEquals("本机的耳机", SettingsCatalog.title("device", state, strings))
        assertEquals("麦克风", SettingsCatalog.title(SettingsCatalog.controlRoute(0x01), state, strings))
        assertEquals("设置", SettingsCatalog.title("control/255", state, strings))
        assertEquals(SettingsPage.AUDIO.route, SettingsCatalog.parentRoute("control/1"))
        assertEquals(SettingsPage.CONTROLS.route, SettingsCatalog.parentRoute("call/end"))
        assertNull(SettingsCatalog.parentRoute("device"))
    }

    @Test fun localBluetoothAliasTakesPrecedenceOverHeadsetName() {
        assertEquals("AirPods", PodsState().displayName)
        assertEquals("本机的耳机", PodsState(name = "AirPods", localName = "本机的耳机").displayName)
        assertEquals("AirPods", PodsState(localName = " ").displayName)
    }

    @Test fun unknownBatteryIsNotZeroOrCharging() {
        for (reading in listOf(null, Reading(null, true, true, 0), Reading(101, false, true, 0))) {
            val value = batteryPresentation(reading, strings = strings)
            assertEquals("—", value.label)
            assertEquals("未读取", value.note)
            assertNull(value.level)
            assertFalse(value.charging)
        }
    }

    @Test fun approximateCurrentBatteryKeepsItsAccuracyAndChargingState() {
        val value = batteryPresentation(Reading(70, true, false, 0), strings = strings)
        assertEquals("≈70%", value.label)
        assertEquals("充电中", value.note)
        assertTrue(value.charging)
    }

    @Test fun emptyBatteryIsAValidReading() {
        val value = batteryPresentation(Reading(0, false, true, 0), strings = strings)
        assertEquals("0%", value.label)
        assertEquals(0, value.level)
        assertEquals("", value.note)
    }

    @Test fun trackingRequiresConnectionRouteAndBridgeWithoutCalibration() {
        val ready = SpatialState(route = true, bridge = true, available = true, calibrated = false)
        assertTrue(ready.spatialPresentation(true, strings = strings).trackingEnabled)
        assertFalse(ready.spatialPresentation(false, strings = strings).trackingEnabled)
        assertFalse(ready.copy(route = false).spatialPresentation(true, strings = strings).trackingEnabled)
        assertFalse(ready.copy(bridge = false).spatialPresentation(true, strings = strings).trackingEnabled)
        assertFalse(ready.copy(available = false).spatialPresentation(true, strings = strings).trackingEnabled)
        assertTrue(ready.copy(calibrated = true).spatialPresentation(true, strings = strings).trackingEnabled)
        assertFalse(ready.copy(calibrationMode = true).spatialPresentation(true, strings = strings).trackingEnabled)
        assertFalse(ready.copy(stopping = true).spatialPresentation(true, strings = strings).trackingEnabled)
        assertEquals(SpatialMode.OFF, ready.spatialPresentation(true, strings = strings).selected)
    }

    @Test fun activeOrStartingTrackingCanAlwaysBeTurnedOff() {
        for (state in listOf(SpatialState(trackingRequested = true), SpatialState(nativeActive = true))) {
            assertTrue(state.spatialPresentation(false, strings = strings).offEnabled)
        }
    }

    @Test fun fixedOffAndTrackingWorkWithoutManualCalibration() {
        val value = SpatialState(route = true, bridge = true, available = true).spatialPresentation(true, strings = strings)
        assertTrue(value.fixedEnabled)
        assertTrue(value.offEnabled)
        assertTrue(value.trackingEnabled)
    }

    @Test fun selectionReflectsConfirmedDevicePreferenceAndTracker() {
        val off = SpatialState(bridge = true)
        assertEquals(SpatialMode.OFF, off.spatialPresentation(true, strings = strings).selected)
        val fixed = off.copy(compatible = true)
        assertEquals(SpatialMode.FIXED, fixed.spatialPresentation(true, strings = strings).selected)
        assertEquals(SpatialMode.HEAD_TRACKING, fixed.copy(nativeActive = true).spatialPresentation(true, strings = strings).selected)
        assertNull(fixed.copy(bridge = false).spatialPresentation(true, strings = strings).selected)
    }

    @Test fun pendingTrackingDoesNotPretendTheTrackerIsAlreadyRunning() {
        val state = SpatialState(route = true, bridge = true, available = true, calibrated = true, compatible = true,
            trackingRequested = true, trackingStarting = true, requestedMode = SpatialMode.HEAD_TRACKING)
        val value = state.spatialPresentation(true, strings = strings)
        assertEquals(SpatialMode.FIXED, value.selected)
        assertTrue(value.fixedEnabled)
        assertTrue(value.offEnabled)
        assertFalse(value.trackingEnabled)
    }

    @Test fun modeChangesAndCalibrationCannotOverlap() {
        val ready = SpatialState(route = true, bridge = true, available = true, calibrated = true)
        for (state in listOf(ready.copy(modeChanging = true, requestedMode = SpatialMode.FIXED),
            ready.copy(stopping = true), ready.copy(calibrationMode = true))) {
            val value = state.spatialPresentation(true, strings = strings)
            assertFalse(value.fixedEnabled)
            assertFalse(value.offEnabled)
            assertFalse(value.trackingEnabled)
        }
    }

    @Test fun endingTrackingLeavesFixedSpatialAudioSelected() {
        val tracked = SpatialState(bridge = true, compatible = true, nativeActive = true)
        assertEquals(SpatialMode.FIXED, tracked.copy(nativeActive = false).spatialPresentation(true, strings = strings).selected)
        assertEquals(SpatialMode.OFF, tracked.copy(nativeActive = false, compatible = false).spatialPresentation(true, strings = strings).selected)
    }

    @Test fun capabilitiesNameOnlyWhatFailed() {
        assertEquals("✓ 2 项已生效", capabilitySummary(mapOf("State hub" to "", "Apple advertisement relay" to ""), strings = strings))
        assertEquals("✗ Widget headset battery：NoSuchMethodException",
            capabilitySummary(mapOf("State hub" to "", "Widget headset battery" to "NoSuchMethodException"), strings = strings))
    }

    @Test fun volumeControlDisabledWhenPlayingOnAnotherDeviceOrNotRouted() {
        val activeVolume = MediaVolumeState(level = 7, maximum = 15, routeActive = true)
        val inactiveVolume = MediaVolumeState(level = 7, maximum = 15, routeActive = false)
        val local = PodsState(address = "AA:BB:CC:DD:EE:FF", connected = true)
        assertTrue(local.canControlVolume(activeVolume))
        assertFalse(local.canControlVolume(inactiveVolume))
        assertTrue(local.copy(spatial = SpatialState(route = true)).canControlVolume(inactiveVolume))
        assertFalse(local.copy(address = "").canControlVolume(activeVolume))
        assertFalse(local.copy(smartRoutingState = SmartRoutingSnapshot(yieldedToPeer = true)).canControlVolume(activeVolume))
        assertFalse(local.copy(smartRoutingState = SmartRoutingSnapshot(ownsConnection = false)).canControlVolume(activeVolume))
        assertFalse(local.copy(smartRoutingState = SmartRoutingSnapshot(audioSourceIsRemote = true)).canControlVolume(activeVolume))
    }
}

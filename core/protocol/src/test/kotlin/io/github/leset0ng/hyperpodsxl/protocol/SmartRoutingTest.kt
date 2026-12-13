package io.github.leset0ng.hyperpodsxl.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartRoutingTest {
    private val selfMac = "AA:BB:CC:DD:EE:FF"
    private val peerMac = "11:22:33:44:55:66"

    @Test
    fun decodesAudioSourceWithReversedMac() {
        val packet = Aacp.header + byteArrayOf(
            0x0E, 0x00,
            0x66, 0x55, 0x44, 0x33, 0x22, 0x11,
            0x02,
        )
        val frames = AacpFramer().feed(packet)
        assertEquals(1, frames.size)
        val event = Aacp.decode(frames[0]) as? Event.AudioSource
        assertNotNull(event)
        assertEquals(2, event!!.state)
        assertEquals(peerMac, event.mac)
        assertFalse(event.toString().contains(peerMac))
    }

    @Test
    fun decodesConnectedDevicesFrame() {
        val packet = Aacp.header + byteArrayOf(
            0x2E, 0x00, 0x00, 0x00, 0x02,
            0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte(), 0x01, 0x02,
            0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x03, 0x04,
        )
        val frames = AacpFramer().feed(packet)
        assertEquals(1, frames.size)
        val event = Aacp.decode(frames[0]) as? Event.ConnectedDevices
        assertNotNull(event)
        assertEquals(2, event!!.devices.size)
        assertEquals(selfMac, event.devices[0].mac)
        assertEquals(peerMac, event.devices[1].mac)
        assertEquals(3, event.devices[1].info1)
        assertEquals(4, event.devices[1].info2)
    }

    @Test
    fun decodesSmartRoutingResponseAndExtractsFlags() {
        val payload = "btNameMacBook\u0000audioRoutingSetOwnershipToFalse\u0001ReverseBannerTapped".toByteArray(Charsets.ISO_8859_1)
        val packet = Aacp.header + byteArrayOf(
            0x11, 0x00,
            0x66, 0x55, 0x44, 0x33, 0x22, 0x11,
            (payload.size and 0xFF).toByte(),
            ((payload.size ushr 8) and 0xFF).toByte(),
        ) + payload
        val frames = AacpFramer().feed(packet)
        assertEquals(1, frames.size)
        val event = Aacp.decode(frames[0]) as? Event.SmartRouting
        assertNotNull(event)
        assertEquals(peerMac, event!!.senderMac)
        assertTrue(event.setOwnershipToFalse)
        assertTrue(event.reverseBannerTapped)
        assertEquals("Mac", event.deviceHint)
    }

    @Test
    fun smartRoutingCodecWritesExactPayloadLengthAndReversedTargetMac() {
        val packets = listOf(
            SmartRoutingCodec.addTiPiDevice(selfMac, peerMac),
            SmartRoutingCodec.mediaInfoNewDevice(selfMac, peerMac),
            SmartRoutingCodec.mediaInfo(selfMac, peerMac, streaming = true),
            SmartRoutingCodec.showNearbyUi(peerMac),
            SmartRoutingCodec.hijackRequest(peerMac),
            SmartRoutingCodec.hijackReversed(peerMac),
        )
        for (packet in packets) {
            assertTrue(Aacp.hasDataHeader(packet))
            assertEquals(0x10, packet.u(4))
            assertEquals(0x00, packet.u(5))
            // Reversed peer MAC 66:55:44:33:22:11
            assertEquals(0x66, packet.u(6))
            assertEquals(0x11, packet.u(11))
            val declaredLen = packet.u(12) or (packet.u(13) shl 8)
            assertEquals(packet.size - 14, declaredLen)
        }
    }

    @Test
    fun policyRegistersNewPeerYieldsOnHijackAndReclaimsOnTakeOver() {
        val policy = SmartRoutingPolicy()

        // 1. Peer joins -> emits mediaInfoNewDevice + addTiPiDevice
        val joinActions = policy.onConnectedDevices(
            selfMac,
            Event.ConnectedDevices(
                listOf(
                    ConnectedPeer(selfMac, 0, 0),
                    ConnectedPeer(peerMac, 1, 0),
                )
            ),
        )
        assertEquals(1, joinActions.size)
        val sendJoin = joinActions[0] as SmartRoutingAction.Send
        assertEquals(2, sendJoin.packets.size)

        // Duplicate report does not re-send registration
        assertTrue(
            policy.onConnectedDevices(
                selfMac,
                Event.ConnectedDevices(
                    listOf(
                        ConnectedPeer(selfMac, 0, 0),
                        ConnectedPeer(peerMac, 1, 0),
                    )
                ),
            ).isEmpty()
        )

        // 2. Peer hijacks with ReverseBannerTapped -> yields and blocks automatic reclaim
        val hijackActions = policy.onSmartRouting(
            Event.SmartRouting(
                senderMac = peerMac,
                setOwnershipToFalse = true,
                reverseBannerTapped = true,
                showNearbyUi = false,
                deviceHint = "iPad",
            )
        )
        assertTrue(hijackActions.any { it is SmartRoutingAction.DisconnectAudio })
        assertTrue(hijackActions.any { it is SmartRoutingAction.PauseLocalMedia })
        val yielded = hijackActions.filterIsInstance<SmartRoutingAction.YieldedToPeer>().single()
        assertEquals("iPad", yielded.peerHint)
        assertTrue(yielded.reversed)

        // Automatic takeover blocked after reverse
        assertTrue(policy.requestTakeOver(selfMac, manual = false).isEmpty())

        // Manual takeover succeeds and sends ownership + mediaInfo + showNearbyUi + hijackRequest
        val reclaim = policy.requestTakeOver(selfMac, manual = true)
        val reclaimSend = reclaim.filterIsInstance<SmartRoutingAction.Send>().single()
        assertEquals(4, reclaimSend.packets.size)
        assertTrue(reclaim.any { it is SmartRoutingAction.ConnectAudio })
        assertTrue(reclaim.any { it is SmartRoutingAction.ClaimedAudio })
        assertEquals(true, policy.snapshot(selfMac).ownsConnection)

        // Automatic takeover still triggers if local A2DP audio is disconnected even when ownsConnection was true
        assertTrue(policy.requestTakeOver(selfMac, manual = false, localAudioConnected = true).isEmpty())
        val reconnectTakeOver = policy.requestTakeOver(selfMac, manual = false, localAudioConnected = false)
        assertTrue(reconnectTakeOver.any { it is SmartRoutingAction.ConnectAudio })
        assertTrue(reconnectTakeOver.any { it is SmartRoutingAction.Send })
    }

    @Test
    fun ownershipControlDisconnectsOnlyWhenLosingActiveOwnership() {
        val policy = SmartRoutingPolicy()

        // Initial handshake reporting OWNS_CONNECTION = 0 records state without disconnecting audio
        val initialFalse = policy.onControl(Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, listOf(0)))
        assertTrue(initialFalse.isEmpty())
        assertEquals(false, policy.snapshot(selfMac).ownsConnection)
        assertFalse(policy.snapshot(selfMac).yieldedToPeer)

        // Gaining ownership clears yield state without emitting actions
        assertTrue(policy.onControl(Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, listOf(1))).isEmpty())
        assertEquals(true, policy.snapshot(selfMac).ownsConnection)

        // Losing active ownership pauses media and disconnects audio profiles
        val lostOwnership = policy.onControl(Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, listOf(0)))
        assertTrue(lostOwnership.any { it is SmartRoutingAction.PauseLocalMedia })
        assertTrue(lostOwnership.any { it is SmartRoutingAction.DisconnectAudio })
        assertTrue(lostOwnership.any { it is SmartRoutingAction.YieldedToPeer })
        assertTrue(policy.snapshot(selfMac).yieldedToPeer)

        // Repeated OWNS_CONNECTION = 0 does not emit duplicate disconnect actions
        assertTrue(policy.onControl(Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, listOf(0))).isEmpty())
    }

    @Test
    fun remoteAudioSourceDisconnectsLocalAudioWithoutDuplicateSpam() {
        val policy = SmartRoutingPolicy()

        // Initial handshake while peer is already playing: OWNS_CONNECTION=0 stays idle until remote audio source arrives
        assertTrue(policy.onControl(Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, listOf(0))).isEmpty())

        // Remote audio source becomes active while local A2DP is still connected -> disconnect local audio silently without yield banner
        val yieldActions = policy.onAudioSource(selfMac, Event.AudioSource(2, peerMac), localAudioConnected = true)
        assertTrue(yieldActions.any { it is SmartRoutingAction.DisconnectAudio })
        assertTrue(yieldActions.any { it is SmartRoutingAction.PauseLocalMedia })
        assertFalse(yieldActions.any { it is SmartRoutingAction.YieldedToPeer })
        assertTrue(policy.snapshot(selfMac).yieldedToPeer)

        // Duplicate 0x0E packet while disconnect is in flight does not emit duplicate actions
        assertTrue(policy.onAudioSource(selfMac, Event.AudioSource(2, peerMac), localAudioConnected = true).isEmpty())

        // Peer pauses and resumes while local A2DP is already disconnected -> stays quiet
        assertTrue(policy.onAudioSource(selfMac, Event.AudioSource(0, ""), localAudioConnected = false).isEmpty())
        assertTrue(policy.onAudioSource(selfMac, Event.AudioSource(2, peerMac), localAudioConnected = false).isEmpty())

        // If local A2DP reconnects while peer is still actively playing -> yield silently again
        val lateConnect = policy.onLocalAudioConnected(selfMac)
        assertTrue(lateConnect.any { it is SmartRoutingAction.DisconnectAudio })
        assertFalse(lateConnect.any { it is SmartRoutingAction.YieldedToPeer })
    }

    @Test
    fun remoteAudioSourceSuppressesYieldDuringTakeOverGraceAndReclaimsOwnershipLoss() {
        val policy = SmartRoutingPolicy()
        assertTrue(policy.onControl(Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, listOf(1))).isEmpty())

        // Stale remote 0x0E during takeover grace does not abort takeover
        assertTrue(
            policy.onAudioSource(
                selfMac,
                Event.AudioSource(2, peerMac),
                localAudioConnected = true,
                suppressYield = true,
            ).isEmpty()
        )
        assertEquals(true, policy.snapshot(selfMac).ownsConnection)

        // Outside grace window, active remote audio while owning connection releases ownership, disconnects audio, and notifies yield
        val yieldActions = policy.onAudioSource(selfMac, Event.AudioSource(2, peerMac), localAudioConnected = true)
        assertTrue(yieldActions.any { it is SmartRoutingAction.Send })
        assertTrue(yieldActions.any { it is SmartRoutingAction.DisconnectAudio })
        assertTrue(yieldActions.any { it is SmartRoutingAction.YieldedToPeer })
        assertEquals(false, policy.snapshot(selfMac).ownsConnection)
        assertTrue(policy.snapshot(selfMac).yieldedToPeer)
    }

    @Test
    fun lateLocalAudioConnectWhileUnownedDisconnectsWithoutYieldBanner() {
        val policy = SmartRoutingPolicy()

        assertTrue(policy.onControl(Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, listOf(0))).isEmpty())
        assertTrue(policy.onAudioSource(selfMac, Event.AudioSource(2, peerMac), localAudioConnected = false).isEmpty())

        val lateConnect = policy.onLocalAudioConnected(selfMac)
        assertTrue(lateConnect.any { it is SmartRoutingAction.PauseLocalMedia })
        assertTrue(lateConnect.any { it is SmartRoutingAction.DisconnectAudio })
        assertFalse(lateConnect.any { it is SmartRoutingAction.YieldedToPeer })
        assertTrue(policy.snapshot(selfMac).yieldedToPeer)
    }

    @Test
    fun decodesOpackBtNameFromSmartRoutingPayload() {
        val opackName = "iPhone 16 Pro"
        val payload = byteArrayOf(0x01, 0xE5.toByte(), 0x46) +
            "btName".toByteArray(Charsets.UTF_8) +
            byteArrayOf((0x40 + opackName.length).toByte()) +
            opackName.toByteArray(Charsets.UTF_8) +
            byteArrayOf(0x52) +
            "SmartRoutingKeyShowNearbyUI".toByteArray(Charsets.UTF_8)
        val packet = Aacp.header + byteArrayOf(
            0x11, 0x00,
            0x66, 0x55, 0x44, 0x33, 0x22, 0x11,
            (payload.size and 0xFF).toByte(),
            ((payload.size ushr 8) and 0xFF).toByte(),
        ) + payload
        val event = Aacp.decode(packet) as? Event.SmartRouting
        assertNotNull(event)
        assertEquals(opackName, event!!.deviceHint)
        assertTrue(event.showNearbyUi)
    }

    @Test
    fun yieldBannerDeduplicatesUpgradesPeerNameAndSuppressesReverse() {
        val banner = SmartRoutingYieldBanner(dedupWindowMs = 2_500L)

        // First yield without peer hint shows generic island
        assertEquals(SmartRoutingBannerEffect.Show(null), banner.onYield(null, reversed = false, nowMs = 1_000L))

        // Duplicate empty yield within window is ignored
        assertEquals(SmartRoutingBannerEffect.None, banner.onYield(null, reversed = false, nowMs = 1_200L))

        // Follow-up packet with concrete peer name upgrades active island
        assertEquals(SmartRoutingBannerEffect.Show("iPhone"), banner.onYield("iPhone", reversed = false, nowMs = 1_400L))

        // Same peer within window is deduplicated
        assertEquals(SmartRoutingBannerEffect.None, banner.onYield("iPhone", reversed = false, nowMs = 2_000L))

        // Reverse-triggered yield dismisses instead of showing undo loop
        assertEquals(SmartRoutingBannerEffect.Dismiss, banner.onYield("iPhone", reversed = true, nowMs = 2_100L))
        assertEquals(SmartRoutingBannerEffect.None, banner.onYield("iPhone", reversed = true, nowMs = 2_200L))

        // New yield shows again and reclaim dismisses once
        assertEquals(SmartRoutingBannerEffect.Show("MacBook"), banner.onYield("MacBook", reversed = false, nowMs = 5_000L))
        assertEquals(SmartRoutingBannerEffect.Dismiss, banner.onReclaimedOrDisconnected())
        assertEquals(SmartRoutingBannerEffect.None, banner.onReclaimedOrDisconnected())
    }

    @Test
    fun autoTakeOverSkipsActiveRemoteCallWhileManualTakeOverStillAllowed() {
        val policy = SmartRoutingPolicy()
        assertTrue(policy.onControl(Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, listOf(0))).isEmpty())
        assertTrue(policy.onAudioSource(selfMac, Event.AudioSource(SmartRoutingPolicy.AUDIO_SOURCE_CALL, peerMac), localAudioConnected = false).isEmpty())
        assertTrue(policy.requestTakeOver(selfMac, manual = false, localAudioConnected = false).isEmpty())
        val manualActions = policy.requestTakeOver(selfMac, manual = true, localAudioConnected = false)
        assertTrue(manualActions.any { it is SmartRoutingAction.ConnectAudio })
    }

    @Test
    fun mediaInfoEncodesLowercaseAppleKeysAndDynamicScoresRoundTrip() {
        for ((score, streaming) in listOf(
            SmartRoutingCodec.SCORE_IDLE to false,
            SmartRoutingCodec.SCORE_NOTICE to true,
            SmartRoutingCodec.SCORE_MEDIA to true,
            SmartRoutingCodec.SCORE_RINGTONE to true,
            SmartRoutingCodec.SCORE_CALL to true,
            SmartRoutingCodec.SCORE_EMERGENCY to true,
        )) {
            val packet = SmartRoutingCodec.mediaInfo(
                selfMac = selfMac,
                targetMac = peerMac,
                streaming = streaming,
                deviceName = "Pixel 9",
                audioScore = score,
            )
            val text = packet.copyOfRange(14, packet.size).toString(Charsets.ISO_8859_1)
            assertTrue("Expected lowercase playingApp", "playingApp" in text)
            assertTrue("Expected lowercase hostStreamingState", "hostStreamingState" in text)
            assertTrue("Expected streaming value", (if (streaming) "YES" else "NO") in text)

            // Re-frame as incoming 0x11 packet to verify OPACK decoder extracts category and btName.
            val incoming = packet.copyOf()
            incoming[4] = 0x11
            val decoded = Aacp.decode(incoming) as? Event.SmartRouting
            assertNotNull(decoded)
            assertEquals(score, decoded!!.otherDeviceAudioCategory)
            assertEquals("Pixel 9", decoded.deviceHint)
        }
    }

    @Test
    fun localAudioScoreChangesBroadcastRealTimeCategoryToPeers() {
        val policy = SmartRoutingPolicy()

        // Playing music before peer appears -> peer registration immediately advertises 301 + YES.
        assertTrue(policy.onLocalAudioScoreChanged(selfMac, SmartRoutingCodec.SCORE_MEDIA, streaming = true).isEmpty())
        val join = policy.onConnectedDevices(
            selfMac,
            Event.ConnectedDevices(listOf(ConnectedPeer(selfMac, 0, 0), ConnectedPeer(peerMac, 1, 0))),
            deviceName = "Xiaomi 15",
        )
        val joinSend = join.filterIsInstance<SmartRoutingAction.Send>().single()
        val mediaFrame = joinSend.packets[0].copyOf().also { it[4] = 0x11 }
        val decodedJoin = Aacp.decode(mediaFrame) as Event.SmartRouting
        assertEquals(SmartRoutingCodec.SCORE_MEDIA, decodedJoin.otherDeviceAudioCategory)
        assertEquals("Xiaomi 15", decodedJoin.deviceHint)

        // Duplicate score emits no redundant traffic.
        assertTrue(policy.onLocalAudioScoreChanged(selfMac, SmartRoutingCodec.SCORE_MEDIA, streaming = true).isEmpty())

        // Entering call broadcasts 501; returning to idle broadcasts 100.
        val callBroadcast = policy.onLocalAudioScoreChanged(selfMac, SmartRoutingCodec.SCORE_CALL, streaming = true)
        val callPacket = callBroadcast.filterIsInstance<SmartRoutingAction.Send>().single().packets.single()
            .copyOf().also { it[4] = 0x11 }
        assertEquals(SmartRoutingCodec.SCORE_CALL, (Aacp.decode(callPacket) as Event.SmartRouting).otherDeviceAudioCategory)

        val idleBroadcast = policy.onLocalAudioScoreChanged(selfMac, SmartRoutingCodec.SCORE_IDLE, streaming = false)
        val idlePacket = idleBroadcast.filterIsInstance<SmartRoutingAction.Send>().single().packets.single()
            .copyOf().also { it[4] = 0x11 }
        assertEquals(SmartRoutingCodec.SCORE_IDLE, (Aacp.decode(idlePacket) as Event.SmartRouting).otherDeviceAudioCategory)
    }

    @Test
    fun arbitratesIncomingHijackRequestsUsingStandardAppleScores() {
        val policy = SmartRoutingPolicy()
        policy.onControl(Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, listOf(1)))
        policy.onLocalAudioScoreChanged(selfMac, SmartRoutingCodec.SCORE_MEDIA, streaming = true)

        // Peer sends lower-priority 201 (Notice/Mixable) hijack request while Android plays 301 media -> reject with 3.
        val lowPriorityReq = Event.SmartRouting(
            senderMac = peerMac,
            setOwnershipToFalse = false,
            reverseBannerTapped = false,
            showNearbyUi = false,
            deviceHint = "Mac",
            hijackRequest = true,
            hijackRequestId = 42,
            audioRoutingScore = SmartRoutingCodec.SCORE_NOTICE,
        )
        val rejectActions = policy.onSmartRouting(lowPriorityReq)
        assertFalse(rejectActions.any { it is SmartRoutingAction.DisconnectAudio })
        assertFalse(rejectActions.any { it is SmartRoutingAction.PauseLocalMedia })
        assertEquals(true, policy.snapshot(selfMac).ownsConnection)
        val rejectPackets = rejectActions.filterIsInstance<SmartRoutingAction.Send>().single().packets
        assertEquals(1, rejectPackets.size)
        val rejectText = rejectPackets[0].copyOfRange(14, rejectPackets[0].size).toString(Charsets.ISO_8859_1)
        assertTrue("audioRoutingHijackAnswer" in rejectText)
        assertTrue("audioRoutingRequestID" in rejectText)

        // Peer sends 501 call hijack request while Android plays 301 media -> allow (1) and yield.
        val callReq = lowPriorityReq.copy(hijackRequestId = 43, audioRoutingScore = SmartRoutingCodec.SCORE_CALL)
        val allowActions = policy.onSmartRouting(callReq)
        assertTrue(allowActions.any { it is SmartRoutingAction.DisconnectAudio })
        assertTrue(allowActions.any { it is SmartRoutingAction.PauseLocalMedia })
        assertEquals(false, policy.snapshot(selfMac).ownsConnection)

        // Concurrent 501 vs 501 call -> ambiguous (2), does not disconnect active call.
        policy.onControl(Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, listOf(1)))
        policy.onLocalAudioScoreChanged(selfMac, SmartRoutingCodec.SCORE_CALL, streaming = true)
        val ambiguousActions = policy.onSmartRouting(callReq.copy(hijackRequestId = 44))
        assertFalse(ambiguousActions.any { it is SmartRoutingAction.DisconnectAudio })
        assertEquals(true, policy.snapshot(selfMac).ownsConnection)
    }

    @Test
    fun autoTakeOverEnforcesStandardPriorityAgainstRemotePeerScore() {
        val policy = SmartRoutingPolicy()
        policy.onConnectedDevices(
            selfMac,
            Event.ConnectedDevices(listOf(ConnectedPeer(selfMac, 0, 0), ConnectedPeer(peerMac, 1, 0))),
        )
        policy.onControl(Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, listOf(0)))

        // Peer reports 301 media active.
        policy.onSmartRouting(
            Event.SmartRouting(
                senderMac = peerMac,
                setOwnershipToFalse = false,
                reverseBannerTapped = false,
                showNearbyUi = false,
                deviceHint = "Mac",
                otherDeviceAudioCategory = SmartRoutingCodec.SCORE_MEDIA,
            )
        )

        // Local 100 (system sound) and 201 (notification) must NOT hijack peer's 301 media.
        assertTrue(
            policy.requestTakeOver(selfMac, manual = false, localAudioConnected = false, localScore = SmartRoutingCodec.SCORE_IDLE).isEmpty()
        )
        assertTrue(
            policy.requestTakeOver(selfMac, manual = false, localAudioConnected = false, localScore = SmartRoutingCodec.SCORE_NOTICE).isEmpty()
        )

        // Local 301 (media) or 401 (ringtone) meets >= 301 and takes over.
        val takeOver = policy.requestTakeOver(
            selfMac,
            manual = false,
            localAudioConnected = false,
            localScore = SmartRoutingCodec.SCORE_MEDIA,
        )
        assertTrue(takeOver.any { it is SmartRoutingAction.ConnectAudio })

        // Peer reports 501 call active -> local 301 media, 401 ringtone, and 501 ambiguous call do not auto-hijack; manual does.
        policy.onControl(Event.Control(SmartRoutingCodec.OWNS_CONNECTION_ID, listOf(0)))
        policy.onAudioSource(selfMac, Event.AudioSource(SmartRoutingPolicy.AUDIO_SOURCE_CALL, peerMac), localAudioConnected = false)
        assertTrue(
            policy.requestTakeOver(selfMac, manual = false, localAudioConnected = false, localScore = SmartRoutingCodec.SCORE_MEDIA).isEmpty()
        )
        assertTrue(
            policy.requestTakeOver(selfMac, manual = false, localAudioConnected = false, localScore = SmartRoutingCodec.SCORE_RINGTONE).isEmpty()
        )
        assertTrue(
            policy.requestTakeOver(selfMac, manual = false, localAudioConnected = false, localScore = SmartRoutingCodec.SCORE_CALL).isEmpty()
        )
        val manual = policy.requestTakeOver(selfMac, manual = true, localAudioConnected = false, localScore = SmartRoutingCodec.SCORE_IDLE)
        val manualPackets = manual.filterIsInstance<SmartRoutingAction.Send>().single().packets
        assertTrue(manualPackets.any { "ManualRoute" in it.toString(Charsets.ISO_8859_1) })
    }
}

package io.github.leset0ng.hyperpodsxl.protocol

import kotlin.test.*

class ProtocolTest {
    @Test fun batteryComponentsAreIdentifiedWithoutAssumingOrder() {
        val p = Aacp.header + byteArrayOf(4,0,3, 2,0,81,2,0, 4,0,0,1,0, 8,0,-1,4,0)
        val event = Aacp.decode(p) as Event.Batteries
        assertEquals(81, event.values.first { it.component == 2 }.level)
        assertEquals(0, event.values.first { it.component == 4 }.level)
        assertNull(event.values.first { it.component == 8 }.level)
    }
    @Test fun shortAndMalformedBatteryFramesAreRejected() {
        assertNull(Aacp.decode(byteArrayOf(4,0,4)))
        assertNull(Aacp.decode(Aacp.header + byteArrayOf(4,0,3,2,0,50)))
        assertNull(Aacp.decode(Aacp.header + byteArrayOf(4,0,-1)))
    }
    @Test fun controlWireFormatIsExact() {
        assertContentEquals(byteArrayOf(4,0,4,0,9,0,13,2,0,0,0), Aacp.control(13, listOf(2)))
        assertFailsWith<IllegalArgumentException> { Aacp.control(13, listOf(300)) }
    }
    @Test fun settingsRequestNegotiatesBeforeSubscribing() {
        val request = Aacp.settingsRequest()
        assertEquals(3, request.size)
        assertContentEquals(byteArrayOf(0,0,4,0,1,0,3,0,0,0,0,0,0,0,0,0), request[0])
        assertContentEquals(Aacp.features(), request[1])
        assertContentEquals(Aacp.notifications(), request[2])
    }
    @Test fun fragmentedAndConcatenatedControlPacketsArePreserved() {
        val a = Aacp.control(13,listOf(2)); val b = Aacp.control(10,listOf(1))
        val f = AacpFramer()
        assertTrue(f.feed(a.copyOf(5)).isEmpty())
        val frames = f.feed(a.drop(5).toByteArray() + b)
        assertEquals(2, frames.size); assertContentEquals(a, frames[0]); assertContentEquals(b, frames[1])
    }
    @Test fun nativeReportsSurviveTheConnectionResponseAndSplitReads() {
        val stream = AacpReports()
        val response = byteArrayOf(1, 0, 4, 0, 0, 0)
        val mode = Aacp.control(0x0d, listOf(2))
        assertTrue(stream.feed(response).isEmpty())
        assertTrue(stream.feed(mode.copyOf(5)).isEmpty())
        assertContentEquals(mode, stream.feed(mode.copyOfRange(5, mode.size)).single())
        assertContentEquals(mode, stream.snapshot().single())
    }

    @Test fun motionFramesStayOutOfTheReplaySnapshot() {
        val stream = AacpReports()
        val blob = ByteArray(58).also { p -> p[0] = 1; p[9] = 3; p[20] = 100 }
        val nested = byteArrayOf(8, 16) + byteArrayOf(0x1a, blob.size.toByte()) + blob
        val body = byteArrayOf(0x3a, nested.size.toByte()) + nested
        val motion = Aacp.header + byteArrayOf(0x17, 0, 0, 0, 16, 0, body.size.toByte(), 0) + body
        val mode = Aacp.control(0x0d, listOf(2))
        assertEquals(2, stream.feed(motion + mode).size)
        assertContentEquals(mode, stream.snapshot().single())
    }
    @Test fun nativeSnapshotReplaysLatestStateAndOmitsTransientReports() {
        val stream = AacpReports()
        val mode = Aacp.control(0x0d, listOf(4))
        val wearing = Aacp.header + byteArrayOf(6, 0, 0, 1)
        val conversation = Aacp.header + byteArrayOf(0x4b, 0, 2, 0, 1, 2)
        stream.feed(Aacp.control(0x0d, listOf(2)) + wearing)
        assertEquals(2, stream.feed(mode + conversation).size)
        val snapshot = stream.snapshot()
        assertEquals(2, snapshot.size)
        assertContentEquals(mode, snapshot[0])
        assertContentEquals(wearing, snapshot[1])
        assertTrue(AacpReports().snapshot().isEmpty())
    }

    @Test fun nativeSnapshotKeepsIdentityKeysForLateSubscribers() {
        val stream = AacpReports()
        val irk = Aacp.header + byteArrayOf(0x31, 0, 1, 1, 0, 16, 0) + ByteArray(16) { (it + 1).toByte() }
        val enc = Aacp.header + byteArrayOf(0x31, 0, 1, 4, 0, 16, 0) + ByteArray(16) { (it + 17).toByte() }

        assertEquals(2, stream.feed(irk + enc).size)
        val snapshot = stream.snapshot()
        assertEquals(2, snapshot.size)
        assertContentEquals(irk, snapshot[0])
        assertContentEquals(enc, snapshot[1])
        assertTrue(snapshot.all { Aacp.decode(it) is Event.Keys })
    }

    @Test fun keysAreBoundedAndNeverPrinted() {
        val p = Aacp.header + byteArrayOf(0x31,0,1,1,0,16,0) + ByteArray(16) { it.toByte() }
        val e = Aacp.decode(p) as Event.Keys
        assertEquals(16,e.values[1]!!.size); assertEquals("Keys(redacted)",e.toString())
        assertNull(Aacp.decode(p.copyOf(15)))
    }
    @Test fun unknownBatteryDoesNotBecomeZero() {
        val p = ByteArray(27).also { it[0]=7;it[1]=25;it[6]=-1;it[7]=15 }
        assertTrue(ProximityCodec.decode(p)!!.batteries.all { it.level == null })
    }
    @Test fun proximityDecodesEarCaseSourceCountAndAudioState() {
        val p = ByteArray(27).also {
            it[0] = 7
            it[1] = 25
            it[3] = 0x27
            it[4] = 0x20
            it[5] = 0x13 // primaryInEar + secondaryInCase
            it[6] = 0xAA.toByte()
            it[7] = 0x98.toByte()
            it[8] = 0x31 // lid open
            it[10] = 0x05 // sourceCount=1, audioState=1 (A2DP)
        }
        val decoded = ProximityCodec.decode(p)!!
        assertTrue(decoded.lidOpen)
        assertTrue(decoded.inEar)
        assertFalse(decoded.primaryInCase)
        assertTrue(decoded.secondaryInCase)
        assertEquals(1, decoded.sourceCount)
        assertEquals(1, decoded.audioState)
        assertTrue(decoded.remoteAudioActive)
        assertEquals("", decoded.lastConnectSuffix)
    }
    @Test fun rpaIdentityMatchesTheResolvableHash() {
        val irk = ByteArray(16) { (it * 11 + 7).toByte() }
        // Mirror the reference derivation exactly: rpa = reverse(addr), block = rpa[3..6],
        // cipher input = reverse(block), hash = reverse(ciphertext)[0..2].
        val a0 = 0x43; val a1 = 0x22; val a2 = 0x11
        val rpa = byteArrayOf(0, 0, 0, a2.toByte(), a1.toByte(), a0.toByte())
        val block = ByteArray(16).also { rpa.copyInto(it, 0, 3, 6) }
        val cipher = javax.crypto.Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(irk.reversedArray(), "AES"))
        val hash = cipher.doFinal(block.reversedArray()).reversedArray().copyOf(3)
        val address = "%02X:%02X:%02X:%02X:%02X:%02X".format(a0, a1, a2, hash[2], hash[1], hash[0])
        assertTrue(ProximityCodec.matchesIdentity(address, irk))
        assertFalse(ProximityCodec.matchesIdentity(address, ByteArray(16) { 9 }))
    }
    @Test fun malformedAddressesAndKeysNeverCrashScanning() {
        assertFalse(ProximityCodec.matchesIdentity("invalid",ByteArray(16)))
        assertFalse(ProximityCodec.matchesIdentity("AA:BB:CC:DD:EE:FF",ByteArray(2)))
        assertNull(ProximityCodec.decode(ByteArray(4)))
    }
    @Test fun onlyRecentReopenCreditsDeliveryAndAlwaysKeepsHalfTheSettle() {
        fun delay(age: Long, enabled: Boolean, closed: Boolean): Long? {
            val session = LidSession(3000, 300, 15000)
            if (closed) session.observe(false, 1000, 1000, enabled)
            session.observe(true, 6000, 6000 + age, enabled)
            return session.confirmationDelay(6000 + age)
        }
        assertEquals(300L, delay(100, false, true))
        assertEquals(300L, delay(100, true, false))
        assertEquals(200L, delay(100, true, true))
        assertEquals(150L, delay(200, true, true))
        assertEquals(300L, delay(301, true, true))
        assertNull(delay(15001, true, true))
        assertNull(delay(-1, true, true))
    }
    @Test fun creditedReopenStillHonorsCloseCooldownAndOrdering() {
        val session = LidSession(3000, 300, 15000)
        session.observe(false, 1000, 1000, true)
        session.observe(true, 6000, 6200, true)
        assertFalse(session.confirm(6349))
        session.observe(false, 6320, 6349, true)
        assertFalse(session.confirm(6350))
        assertFalse(session.observe(true, 6300, 6400, true))
        session.observe(true, 7000, 7100, true)
        assertFalse(session.confirm(7299))
        assertTrue(session.confirm(7300))
        assertFalse(session.confirm(7301))
        session.observe(false, 7500, 7500, true)
        session.observe(true, 7900, 8000, true)
        assertFalse(session.confirm(8500))
    }
    @Test fun addressRotationAndSilenceDoNotDuplicatePopup() {
        val session = LidSession()
        assertTrue(session.observe(true,10000,10000))
        assertFalse(session.confirm(10899))
        assertTrue(session.confirm(10900))
        session.observe(true,11000,11000)
        assertFalse(session.confirm(11900))
        session.expire()
        session.observe(true,20000,20000)
        assertFalse(session.confirm(20900))
        session.observe(false,21000,21000)
        session.observe(true,22000,22000)
        assertTrue(session.confirm(22900))
    }
    @Test fun outOfOrderOpenFrameCannotOverrideLatestClosedFrame() {
        val session=LidSession()
        session.observe(true,10000,16000)
        session.observe(false,15000,16000)
        assertFalse(session.observe(true,12000,16000))
        assertEquals(false,session.open)
        assertNull(session.confirmationDelay(16000))
        assertFalse(session.confirm(17000))
    }
    @Test fun briefOpenDuringClosingBatchDoesNotShowCard() {
        val session=LidSession()
        session.observe(false,10000,15000)
        session.observe(true,11000,15000)
        session.observe(false,14000,15000)
        assertFalse(session.confirm(16000))
        session.observe(true,30000,35000)
        assertFalse(session.confirm(35899))
        assertTrue(session.confirm(35900))
        assertFalse(session.confirm(36000))
    }
    @Test fun repeatedSamplesDoNotPostponeConfirmationAndStaleFramesAreIgnored() {
        val session=LidSession()
        assertFalse(session.observe(true,10000,26000))
        assertFalse(session.observe(true,30000,29000))
        assertNull(session.open)
        session.observe(true,30000,31000)
        session.observe(true,30500,31500)
        assertEquals(400L,session.confirmationDelay(31500))
        assertTrue(session.confirm(31900))
        session.observe(false,32000,32000)
        session.observe(true,32500,32500)
        assertFalse(session.confirm(34000))
    }
    @Test fun equalizerWireRoundtripAndBounds() {
        val packet=Aacp.equalizer(listOf(2,60,50,40))
        assertEquals(Event.Equalizer(2,60,50,40),Aacp.decode(packet))
        assertNull(Aacp.decode(packet.copyOf(11)))
        assertFailsWith<IllegalArgumentException>{Aacp.equalizer(listOf(2,101,0,0))}
    }
    @Test fun equalizerAndControlPacketsCanBeConcatenated() {
        val f=AacpFramer()
        val frames=f.feed(Aacp.equalizer(listOf(1,50,50,50))+Aacp.control(13,listOf(2)))
        assertEquals(2,frames.size)
        assertTrue(Aacp.decode(frames[0]) is Event.Equalizer)
        assertTrue(Aacp.decode(frames[1]) is Event.Control)
    }
    @Test fun proximityMessageCanFollowAnotherContinuityMessage() {
        val proximity=ByteArray(27).also{it[0]=7;it[1]=25}
        val frames=AppleAdvertisement.proximityMessages(byteArrayOf(16,2,1,0)+proximity+byteArrayOf(18,1,0))
        assertEquals(1,frames.size)
        assertContentEquals(proximity,frames.single())
        assertTrue(AppleAdvertisement.proximityMessages(byteArrayOf(16,10,0,7,25)).isEmpty())
        assertNull(ProximityCodec.decode(proximity+byteArrayOf(18,1,0)))
    }
    @Test fun renameUsesUtf8LengthAndGuestKeysAreNotOwnerKeys() {
        val name="耳机"
        assertContentEquals(Aacp.header+byteArrayOf(0x1a,0,1,6,0)+name.toByteArray(),Aacp.rename(name))
        assertFailsWith<IllegalArgumentException>{Aacp.rename("bad\u0000name")}
        val guest=Aacp.header+byteArrayOf(0x31,0,1,1,1,16,0)+ByteArray(16)
        assertTrue((Aacp.decode(guest) as Event.Keys).values.isEmpty())
    }
}

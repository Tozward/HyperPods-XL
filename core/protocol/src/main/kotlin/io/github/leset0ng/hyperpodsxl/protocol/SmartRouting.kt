/* SPDX-License-Identifier: GPL-3.0-or-later
 * Smart Routing / TiPi AACP packets derived from LibrePods, Copyright (C) 2025 LibrePods contributors.
 * HyperPods-XL: pure-Kotlin bounded codec and deterministic routing policy, 2026.
 * See THIRD_PARTY.md and LICENSE for attribution and license terms.
 */
package io.github.leset0ng.hyperpodsxl.protocol

import java.io.ByteArrayOutputStream

/** Encodes Apple AACP Smart Routing (opcode 0x10) and ownership (control 0x06) packets. */
object SmartRoutingCodec {
    const val OWNS_CONNECTION_ID = 0x06
    const val OPCODE_SMART_ROUTING: Byte = 0x10

    // Standard Apple Tipi audio priority scores (InterruptionPriorityForTipi.plist / audioaccessoryd).
    const val SCORE_IDLE = 100
    const val SCORE_HIJACK_MIN = 200
    const val SCORE_NOTICE = 201
    const val SCORE_MEDIA = 301
    const val SCORE_RINGTONE = 401
    const val SCORE_CALL = 501
    const val SCORE_EMERGENCY = 601

    // Apple audioRoutingHijackAnswer values (-[BTSmartRoutingDaemon _mediaRouteHijackResponse:...]).
    const val HIJACK_ANSWER_ALLOW = 1
    const val HIJACK_ANSWER_AMBIGUOUS = 2
    const val HIJACK_ANSWER_LOWER_PRIORITY = 3

    fun isValidMac(mac: String): Boolean {
        if (mac.length != 17) return false
        // Hand-written check avoids the regex engine on every scan and policy call.
        for (i in 0 until 17) {
            val c = mac[i]
            if (i % 3 == 2) {
                if (c != ':') return false
            } else if (!(c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F')) {
                return false
            }
        }
        return true
    }

    fun ownsConnection(owns: Boolean): ByteArray =
        Aacp.control(OWNS_CONNECTION_ID, listOf(if (owns) 1 else 0))

    fun addTiPiDevice(selfMac: String, targetMac: String, deviceName: String = "Android"): ByteArray {
        require(isValidMac(selfMac) && isValidMac(targetMac))
        val name = sanitizedName(deviceName)
        return smartRoutingFrame(targetMac) {
            write(byteArrayOf(0x01, 0xE5.toByte()))
            putOpackString("idleTime")
            write(0x08)
            putOpackString("newTipi")
            write(0x01)
            putOpackString("btAddress")
            putOpackString(selfMac.uppercase())
            putOpackString("btName")
            putOpackString(name)
            putOpackString("nearbyAudioScore")
            write(0x0E)
        }
    }

    fun mediaInfoNewDevice(
        selfMac: String,
        targetMac: String,
        deviceName: String = "Android",
        streaming: Boolean = false,
        audioScore: Int = SCORE_IDLE,
        playingApp: String = "NA",
    ): ByteArray = mediaInfo(
        selfMac = selfMac,
        targetMac = targetMac,
        streaming = streaming,
        deviceName = deviceName,
        audioScore = audioScore,
        playingApp = playingApp,
    )

    fun mediaInfo(
        selfMac: String,
        targetMac: String,
        streaming: Boolean = false,
        deviceName: String = "Android",
        audioScore: Int = if (streaming) SCORE_MEDIA else SCORE_IDLE,
        playingApp: String = if (streaming) "android.media" else "NA",
    ): ByteArray {
        require(isValidMac(selfMac) && isValidMac(targetMac))
        val name = sanitizedName(deviceName)
        val app = sanitizedName(playingApp.ifBlank { if (streaming) "android.media" else "NA" })
        return smartRoutingFrame(targetMac) {
            write(byteArrayOf(0x01, 0xE5.toByte()))
            putOpackString("playingApp")
            putOpackString(app)
            putOpackString("hostStreamingState")
            putOpackString(if (streaming) "YES" else "NO")
            putOpackString("btAddress")
            putOpackString(selfMac.uppercase())
            putOpackString("btName")
            putOpackString(name)
            putOpackString("otherDeviceAudioCategory")
            putOpackInt(audioScore.coerceAtLeast(SCORE_IDLE))
        }
    }

    fun showNearbyUi(
        targetMac: String,
        audioScore: Int = SCORE_MEDIA,
        remoteScore: Int = SCORE_IDLE,
    ): ByteArray {
        require(isValidMac(targetMac))
        return smartRoutingFrame(targetMac) {
            write(byteArrayOf(0x01, 0xE6.toByte()))
            putOpackString("SmartRoutingKeyShowNearbyUI")
            write(0x01)
            putOpackString("localscore")
            putOpackInt(remoteScore.coerceAtLeast(0))
            putOpackString("reason")
            putOpackString("hijackv2")
            putOpackString("audioRoutingScore")
            putOpackInt(audioScore.coerceAtLeast(SCORE_MEDIA))
            putOpackString("audioRoutingSetOwnershipToFalse")
            write(0x01)
            putOpackString("remotescore")
            putOpackInt(audioScore.coerceAtLeast(SCORE_MEDIA))
        }
    }

    fun hijackRequest(
        targetMac: String,
        audioScore: Int = SCORE_MEDIA,
        remoteScore: Int = SCORE_IDLE,
        reason: String = "Hijackv2",
    ): ByteArray {
        require(isValidMac(targetMac))
        return smartRoutingFrame(targetMac) {
            write(byteArrayOf(0x01, 0xE5.toByte()))
            putOpackString("localscore")
            putOpackInt(remoteScore.coerceAtLeast(0))
            putOpackString("reason")
            putOpackString(sanitizedName(reason))
            putOpackString("audioRoutingScore")
            putOpackInt(audioScore.coerceAtLeast(SCORE_HIJACK_MIN))
            putOpackString("audioRoutingSetOwnershipToFalse")
            write(0x01)
            putOpackString("remotescore")
            putOpackInt(audioScore.coerceAtLeast(SCORE_HIJACK_MIN))
        }
    }

    fun hijackAnswer(
        targetMac: String,
        requestId: Int,
        answer: Int,
        localScore: Int,
    ): ByteArray {
        require(isValidMac(targetMac))
        return smartRoutingFrame(targetMac) {
            write(byteArrayOf(0x01, 0xE3.toByte()))
            putOpackString("audioRoutingRequestID")
            putOpackInt(requestId)
            putOpackString("remotescore")
            putOpackInt(localScore.coerceAtLeast(0))
            putOpackString("audioRoutingHijackAnswer")
            putOpackInt(answer)
        }
    }

    fun hijackReversed(targetMac: String): ByteArray {
        require(isValidMac(targetMac))
        return smartRoutingFrame(targetMac) {
            write(byteArrayOf(0x01, 0xE3.toByte()))
            putOpackString("audioRoutingSetOwnershipToFalse")
            write(0x01)
            putOpackString("audioRoutingShowReverseUI")
            write(0x01)
            putOpackString("reason")
            putOpackString("ReverseBannerTapped")
        }
    }

    private fun smartRoutingFrame(targetMac: String, buildPayload: ByteArrayOutputStream.() -> Unit): ByteArray {
        val payload = ByteArrayOutputStream().apply(buildPayload).toByteArray()
        require(payload.size in 1..1024)
        val out = ByteArrayOutputStream(14 + payload.size)
        out.write(Aacp.header)
        out.write(OPCODE_SMART_ROUTING.toInt() and 0xFF)
        out.write(0x00)
        out.write(reversedMacBytes(targetMac))
        out.write(payload.size and 0xFF)
        out.write((payload.size ushr 8) and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.putOpackString(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 255) { "OPACK string must be <= 255 bytes: $value" }
        if (bytes.size <= 31) {
            write(0x40 + bytes.size)
        } else {
            write(0x61)
            write(bytes.size)
        }
        write(bytes)
    }

    private fun ByteArrayOutputStream.putOpackInt(value: Int) {
        when {
            value in 0..39 -> write(0x08 + value)
            value in 40..0xFF -> {
                write(0x30)
                write(value)
            }
            value in 0x100..0xFFFF -> {
                write(0x31)
                write(value and 0xFF)
                write((value ushr 8) and 0xFF)
            }
            else -> {
                write(0x32)
                write(value and 0xFF)
                write((value ushr 8) and 0xFF)
                write((value ushr 16) and 0xFF)
                write((value ushr 24) and 0xFF)
            }
        }
    }

    private fun reversedMacBytes(mac: String): ByteArray {
        val out = ByteArray(6)
        for (i in 0 until 6) {
            val base = i * 3
            out[5 - i] = ((hexDigit(mac[base]) shl 4) or hexDigit(mac[base + 1])).toByte()
        }
        return out
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        else -> c - 'A' + 10
    }

    private fun sanitizedName(name: String): String {
        val trimmed = name.trim().ifEmpty { "Android" }
        val bytes = trimmed.toByteArray(Charsets.UTF_8)
        if (bytes.size <= 31) return trimmed
        var end = 31
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) end--
        return String(bytes, 0, end, Charsets.UTF_8)
    }
}

sealed interface SmartRoutingAction {
    data class Send(val packets: List<ByteArray>) : SmartRoutingAction
    data object DisconnectAudio : SmartRoutingAction
    data object ConnectAudio : SmartRoutingAction
    data object PauseLocalMedia : SmartRoutingAction
    data class YieldedToPeer(val peerHint: String?, val reversed: Boolean) : SmartRoutingAction
    data object ClaimedAudio : SmartRoutingAction
}

data class SmartRoutingSnapshot(
    val ownsConnection: Boolean? = null,
    val remotePeerCount: Int = 0,
    val peerHint: String? = null,
    val audioSourceState: Int = 0,
    val audioSourceIsRemote: Boolean = false,
    val yieldedToPeer: Boolean = false,
    val blockedByReverse: Boolean = false,
)

/**
 * Pure-Kotlin state machine for AirPods multipoint / Smart Routing.
 * Coordinates TiPi peer registration, yielding when another Apple device hijacks audio,
 * and reclaiming audio ownership when local playback or a call begins.
 */
class SmartRoutingPolicy {
    private var ownsConnection: Boolean? = null
    private val knownPeers = linkedMapOf<String, String?>() // uppercase MAC -> optional device hint
    private val peerAudioScores = linkedMapOf<String, Int>() // uppercase MAC -> last reported Apple Tipi score
    private var audioSourceState: Int = 0
    private var audioSourceMac: String = ""
    private var localAudioScore: Int = SmartRoutingCodec.SCORE_IDLE
    private var localStreaming: Boolean = false
    private var yieldedToPeer: Boolean = false
    private var blockedByReverse: Boolean = false

    fun reset() {
        ownsConnection = null
        knownPeers.clear()
        peerAudioScores.clear()
        audioSourceState = 0
        audioSourceMac = ""
        localAudioScore = SmartRoutingCodec.SCORE_IDLE
        localStreaming = false
        yieldedToPeer = false
        blockedByReverse = false
    }

    fun snapshot(selfMac: String): SmartRoutingSnapshot {
        var remoteCount = 0
        var hint: String? = null
        for ((mac, peerHint) in knownPeers) {
            if (!mac.equals(selfMac, ignoreCase = true)) {
                remoteCount++
                if (hint == null && !peerHint.isNullOrBlank()) hint = peerHint
            }
        }
        return SmartRoutingSnapshot(
            ownsConnection = ownsConnection,
            remotePeerCount = remoteCount,
            peerHint = hint,
            audioSourceState = audioSourceState,
            audioSourceIsRemote = isRemoteSourceActive(selfMac),
            yieldedToPeer = yieldedToPeer,
            blockedByReverse = blockedByReverse,
        )
    }

    /**
     * Updates the local Android audio priority score and broadcasts the new
     * {@code otherDeviceAudioCategory} / {@code hostStreamingState} to all remote TiPi peers.
     */
    fun onLocalAudioScoreChanged(
        selfMac: String,
        score: Int,
        streaming: Boolean = score >= SmartRoutingCodec.SCORE_HIJACK_MIN,
        deviceName: String = "Android",
        playingApp: String = if (streaming) "android.media" else "NA",
    ): List<SmartRoutingAction> {
        val normalizedScore = score.coerceAtLeast(SmartRoutingCodec.SCORE_IDLE)
        val changed = normalizedScore != localAudioScore || streaming != localStreaming
        localAudioScore = normalizedScore
        localStreaming = streaming
        if (!changed) return emptyList()
        val normalizedSelf = selfMac.uppercase()
        if (!SmartRoutingCodec.isValidMac(normalizedSelf)) return emptyList()
        val remotePeers = remotePeerMacs(normalizedSelf)
        if (remotePeers.isEmpty()) return emptyList()
        val packets = remotePeers.map { peer ->
            SmartRoutingCodec.mediaInfo(
                selfMac = normalizedSelf,
                targetMac = peer,
                streaming = localStreaming,
                deviceName = deviceName,
                audioScore = localAudioScore,
                playingApp = playingApp,
            )
        }
        return listOf(SmartRoutingAction.Send(packets))
    }

    fun onConnectedDevices(
        selfMac: String,
        event: Event.ConnectedDevices,
        deviceName: String = "Android",
    ): List<SmartRoutingAction> {
        val normalizedSelf = selfMac.uppercase()
        val previous = knownPeers.keys.toSet()
        val currentMacs = event.devices.map { it.mac.uppercase() }.toSet()
        knownPeers.keys.retainAll(currentMacs)
        peerAudioScores.keys.retainAll(currentMacs)
        if (audioSourceMac.isNotEmpty() && audioSourceMac !in currentMacs) {
            audioSourceState = 0
            audioSourceMac = ""
        }
        for (peer in event.devices) {
            val mac = peer.mac.uppercase()
            if (mac !in knownPeers) knownPeers[mac] = null
        }
        if (!SmartRoutingCodec.isValidMac(normalizedSelf)) return emptyList()
        val packets = mutableListOf<ByteArray>()
        for (peer in event.devices) {
            val mac = peer.mac.uppercase()
            if (mac != normalizedSelf && mac !in previous && SmartRoutingCodec.isValidMac(mac)) {
                packets += SmartRoutingCodec.mediaInfoNewDevice(
                    selfMac = normalizedSelf,
                    targetMac = mac,
                    deviceName = deviceName,
                    streaming = localStreaming,
                    audioScore = localAudioScore,
                )
                packets += SmartRoutingCodec.addTiPiDevice(normalizedSelf, mac, deviceName = deviceName)
            }
        }
        return if (packets.isEmpty()) emptyList() else listOf(SmartRoutingAction.Send(packets))
    }

    fun onControl(event: Event.Control): List<SmartRoutingAction> {
        if (event.id != SmartRoutingCodec.OWNS_CONNECTION_ID || event.value.isEmpty()) return emptyList()
        val nowOwns = event.value[0] == 1
        val previouslyOwned = ownsConnection
        ownsConnection = nowOwns
        if (!nowOwns && previouslyOwned == true) {
            return standbyDisconnect(notifyYield = true, hint = peerHint())
        }
        if (nowOwns) {
            yieldedToPeer = false
            blockedByReverse = false
        }
        return emptyList()
    }

    fun onAudioSource(
        selfMac: String,
        event: Event.AudioSource,
        localAudioConnected: Boolean = true,
        suppressYield: Boolean = false,
    ): List<SmartRoutingAction> {
        val normalizedSelf = selfMac.uppercase()
        val wasRemoteActive = isRemoteSourceActive(normalizedSelf)
        audioSourceState = event.state
        audioSourceMac = event.mac.uppercase()
        val remoteActive = isRemoteSourceActive(normalizedSelf)
        if (!remoteActive || suppressYield) return emptyList()

        val previouslyOwned = ownsConnection
        val actions = mutableListOf<SmartRoutingAction>()
        if (previouslyOwned == true) {
            ownsConnection = false
            actions += SmartRoutingAction.Send(listOf(SmartRoutingCodec.ownsConnection(false)))
        }
        val shouldDisconnect = previouslyOwned == true || (localAudioConnected && (!yieldedToPeer || !wasRemoteActive))
        if (shouldDisconnect) {
            actions += standbyDisconnect(
                notifyYield = previouslyOwned == true,
                hint = peerHint(audioSourceMac),
            )
        }
        return actions
    }

    fun onLocalAudioConnected(selfMac: String): List<SmartRoutingAction> {
        if (!isRemoteSourceActive(selfMac) || ownsConnection == true) return emptyList()
        return standbyDisconnect(notifyYield = false, hint = null)
    }

    fun onSmartRouting(event: Event.SmartRouting): List<SmartRoutingAction> {
        val sender = event.senderMac.uppercase()
        if (!event.deviceHint.isNullOrBlank()) {
            knownPeers[sender] = event.deviceHint
        }
        if (event.otherDeviceAudioCategory != null) {
            peerAudioScores[sender] = event.otherDeviceAudioCategory
        } else if (event.audioRoutingScore != null && event.setOwnershipToFalse) {
            peerAudioScores[sender] = event.audioRoutingScore
        }
        val hint = knownPeers[sender] ?: event.deviceHint
        val actions = mutableListOf<SmartRoutingAction>()
        if (event.hijackRequest && SmartRoutingCodec.isValidMac(sender)) {
            val remoteScore = event.audioRoutingScore ?: 0
            val reqId = event.hijackRequestId ?: 0
            val ambiguousCall = remoteScore == SmartRoutingCodec.SCORE_CALL &&
                localAudioScore == SmartRoutingCodec.SCORE_CALL
            val allowed = remoteScore >= SmartRoutingCodec.SCORE_HIJACK_MIN &&
                remoteScore >= localAudioScore &&
                !ambiguousCall
            val answer = when {
                allowed -> SmartRoutingCodec.HIJACK_ANSWER_ALLOW
                ambiguousCall -> SmartRoutingCodec.HIJACK_ANSWER_AMBIGUOUS
                else -> SmartRoutingCodec.HIJACK_ANSWER_LOWER_PRIORITY
            }
            val replyPackets = mutableListOf<ByteArray>()
            if (allowed) {
                ownsConnection = false
                replyPackets += SmartRoutingCodec.ownsConnection(false)
            }
            replyPackets += SmartRoutingCodec.hijackAnswer(
                targetMac = sender,
                requestId = reqId,
                answer = answer,
                localScore = localAudioScore,
            )
            actions += SmartRoutingAction.Send(replyPackets)
            if (allowed) {
                actions += standbyDisconnect(notifyYield = true, hint = hint, reversed = false)
            }
            return actions
        }
        if (event.setOwnershipToFalse) {
            ownsConnection = false
            if (event.reverseBannerTapped) blockedByReverse = true
            actions += SmartRoutingAction.Send(listOf(SmartRoutingCodec.ownsConnection(false)))
            actions += standbyDisconnect(
                notifyYield = true,
                hint = hint,
                reversed = event.reverseBannerTapped,
            )
        } else if (event.showNearbyUi) {
            actions += SmartRoutingAction.YieldedToPeer(hint, reversed = false)
        }
        return actions
    }

    fun requestTakeOver(
        selfMac: String,
        manual: Boolean = false,
        reverse: Boolean = false,
        localAudioConnected: Boolean = true,
        localScore: Int = SmartRoutingCodec.SCORE_MEDIA,
        deviceName: String = "Android",
    ): List<SmartRoutingAction> {
        val normalizedSelf = selfMac.uppercase()
        if (!SmartRoutingCodec.isValidMac(normalizedSelf)) return emptyList()
        if (blockedByReverse && !manual && !reverse) return emptyList()

        val effectiveLocalScore = if (manual || reverse) {
            maxOf(localScore, localAudioScore, SmartRoutingCodec.SCORE_MEDIA)
        } else {
            localScore
        }
        if (!manual && !reverse) {
            if (effectiveLocalScore < SmartRoutingCodec.SCORE_HIJACK_MIN) return emptyList()
            val remoteScore = activeRemoteScore(normalizedSelf)
            if (effectiveLocalScore < remoteScore) return emptyList()
            if (effectiveLocalScore == SmartRoutingCodec.SCORE_CALL && remoteScore == SmartRoutingCodec.SCORE_CALL) {
                return emptyList()
            }
        }

        val remoteActive = isRemoteSourceActive(normalizedSelf)
        val needsTakeOver = reverse || manual || !localAudioConnected || ownsConnection != true || remoteActive || yieldedToPeer
        if (!needsTakeOver) return emptyList()

        val streamingNow = localScore >= SmartRoutingCodec.SCORE_HIJACK_MIN || localStreaming
        val advertisedScore = if (streamingNow) {
            maxOf(localScore, localAudioScore, SmartRoutingCodec.SCORE_HIJACK_MIN)
        } else {
            localAudioScore
        }
        localAudioScore = advertisedScore
        localStreaming = streamingNow

        val remotePeers = remotePeerMacs(normalizedSelf)
        val packets = mutableListOf<ByteArray>()
        packets += SmartRoutingCodec.ownsConnection(true)
        val reason = if (manual) "ManualRoute" else "Hijackv2"
        for (peer in remotePeers) {
            val peerScore = peerAudioScores[peer] ?: SmartRoutingCodec.SCORE_IDLE
            packets += SmartRoutingCodec.mediaInfo(
                selfMac = normalizedSelf,
                targetMac = peer,
                streaming = streamingNow,
                deviceName = deviceName,
                audioScore = advertisedScore,
            )
            if (reverse) {
                packets += SmartRoutingCodec.hijackReversed(peer)
            } else {
                packets += SmartRoutingCodec.showNearbyUi(
                    targetMac = peer,
                    audioScore = effectiveLocalScore,
                    remoteScore = peerScore,
                )
                packets += SmartRoutingCodec.hijackRequest(
                    targetMac = peer,
                    audioScore = effectiveLocalScore,
                    remoteScore = peerScore,
                    reason = reason,
                )
            }
        }
        ownsConnection = true
        yieldedToPeer = false
        blockedByReverse = false
        return listOf(
            SmartRoutingAction.Send(packets),
            SmartRoutingAction.ConnectAudio,
            SmartRoutingAction.ClaimedAudio,
        )
    }

    fun isRemoteCallActive(selfMac: String): Boolean =
        isRemoteSourceActive(selfMac) && audioSourceState == AUDIO_SOURCE_CALL

    fun activeRemoteScore(selfMac: String): Int {
        val normalizedSelf = selfMac.uppercase()
        if (isRemoteSourceActive(normalizedSelf)) {
            val reported = peerAudioScores[audioSourceMac] ?: SmartRoutingCodec.SCORE_IDLE
            val floor = when (audioSourceState) {
                AUDIO_SOURCE_CALL -> SmartRoutingCodec.SCORE_CALL
                AUDIO_SOURCE_MEDIA -> SmartRoutingCodec.SCORE_MEDIA
                else -> SmartRoutingCodec.SCORE_IDLE
            }
            return maxOf(reported, floor)
        }
        if (ownsConnection == true) return SmartRoutingCodec.SCORE_IDLE
        return peerAudioScores
            .filterKeys { !it.equals(normalizedSelf, ignoreCase = true) }
            .values
            .maxOrNull() ?: SmartRoutingCodec.SCORE_IDLE
    }

    private fun remotePeerMacs(normalizedSelf: String): List<String> =
        knownPeers.keys.filter {
            !it.equals(normalizedSelf, ignoreCase = true) && SmartRoutingCodec.isValidMac(it)
        }

    private fun isRemoteSourceActive(selfMac: String): Boolean =
        audioSourceState != AUDIO_SOURCE_NONE && audioSourceMac.isNotEmpty() &&
            selfMac.isNotEmpty() && !audioSourceMac.equals(selfMac, ignoreCase = true)

    companion object {
        const val AUDIO_SOURCE_NONE = 0
        const val AUDIO_SOURCE_CALL = 1
        const val AUDIO_SOURCE_MEDIA = 2
    }

    private fun peerHint(preferredMac: String = ""): String? =
        knownPeers[preferredMac]?.takeIf { it.isNotBlank() }
            ?: knownPeers.values.firstOrNull { !it.isNullOrBlank() }

    private fun standbyDisconnect(
        notifyYield: Boolean,
        hint: String?,
        reversed: Boolean = false,
    ): List<SmartRoutingAction> {
        yieldedToPeer = true
        return buildList {
            add(SmartRoutingAction.PauseLocalMedia)
            add(SmartRoutingAction.DisconnectAudio)
            if (notifyYield) add(SmartRoutingAction.YieldedToPeer(hint, reversed = reversed))
        }
    }
}

sealed interface SmartRoutingBannerEffect {
    data class Show(val peerHint: String?) : SmartRoutingBannerEffect
    data object Dismiss : SmartRoutingBannerEffect
    data object None : SmartRoutingBannerEffect
}

/**
 * Pure state tracker for the Smart Routing yield island.
 * Suppresses reverse-triggered yields to prevent ping-pong loops, deduplicates rapid
 * multi-packet notifications from the same switch, and updates an active island if a
 * later packet supplies a concrete peer name.
 */
class SmartRoutingYieldBanner(private val dedupWindowMs: Long = 2_500L) {
    private var active: Boolean = false
    private var shownAtMs: Long = Long.MIN_VALUE
    private var lastPeerHint: String? = null

    fun onYield(peerHint: String?, reversed: Boolean, nowMs: Long): SmartRoutingBannerEffect {
        val normalized = peerHint?.trim()?.takeIf { it.isNotEmpty() }
        if (reversed) {
            val wasActive = active
            reset()
            return if (wasActive) SmartRoutingBannerEffect.Dismiss else SmartRoutingBannerEffect.None
        }
        val withinWindow = active && nowMs >= shownAtMs && (nowMs - shownAtMs) < dedupWindowMs
        if (withinWindow) {
            if (normalized != null && normalized != lastPeerHint) {
                lastPeerHint = normalized
                return SmartRoutingBannerEffect.Show(normalized)
            }
            return SmartRoutingBannerEffect.None
        }
        active = true
        shownAtMs = nowMs
        lastPeerHint = normalized
        return SmartRoutingBannerEffect.Show(normalized)
    }

    fun onReclaimedOrDisconnected(): SmartRoutingBannerEffect {
        if (!active) return SmartRoutingBannerEffect.None
        reset()
        return SmartRoutingBannerEffect.Dismiss
    }

    fun reset() {
        active = false
        shownAtMs = Long.MIN_VALUE
        lastPeerHint = null
    }
}

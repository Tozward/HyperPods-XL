package io.github.leset0ng.hyperpodsxl.protocol

/** Session-local state. Calls are serialized on the AACP handler. */
class AdaptiveVolumePolicy {
    private var enabled: Boolean? = null
    private var owned: Boolean? = null
    private var claiming = false
    private var target: Event.AdaptiveVolume? = null
    private var expiresAt = 0L
    private var manualUntil = 0L
    private val echoes = ArrayDeque<Change>()
    private var lastApplied: Level? = null
    var drcEnabled: Boolean? = null
        private set
    var drcCoef: Int? = null
        private set
    private data class Level(val category: Int, val index: Int, val percent: Int)
    private data class Change(val category: Int, val before: Int, val after: Int, val until: Long)

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) clear()
    }

    fun beginClaim() {
        clear()
        owned = null
        claiming = true
    }

    // A local stream report may arrive before control 0x06. Never reverse an explicit yield.
    fun confirmSource(): Boolean = claiming && setOwned(true)

    fun setOwned(value: Boolean): Boolean {
        if (owned == value) return false
        claiming = false
        owned = value
        if (!value) clear()
        return true
    }

    private fun clear() {
        target = null
        echoes.clear()
        lastApplied = null
        manualUntil = 0L
        drcEnabled = null
        drcCoef = null
    }

    fun receiveDrc(event: Event.VolumeDrc) {
        if (event.version == 0) drcEnabled = event.mode == 1
        else if (event.version == 1) drcCoef = event.mode
    }

    fun receive(event: Event.AdaptiveVolume, now: Long) {
        if (enabled == false || owned == false || now < manualUntil) return
        target = event
        expiresAt = now + TARGET_TTL_MS
    }

    fun pending(now: Long): Event.AdaptiveVolume? {
        if (now >= expiresAt) target = null
        return target.takeIf { enabled == true && owned != false && !claiming }
    }

    fun discardTarget() { target = null }

    fun applied(category: Int, before: Int, after: Int, now: Long, accepted: Boolean = true) {
        // The headset's scalar is more precise than the quantized Android index.
        lastApplied = target?.takeIf { accepted }?.let {
            val pct = when (category) {
                MEDIA -> it.media
                CALL -> it.telephony
                VOICE -> it.voice
                else -> return@let null
            }
            Level(category, after, pct)
        }
        target = null
        if (before == after) return
        if (echoes.size == 8) echoes.removeFirst()
        echoes.addLast(Change(category, before, after, now + ECHO_TTL_MS))
    }

    fun rampEnd(category: Int, currentIndex: Int, max: Int, reason: Int = RAMP_END_ACHIEVED): ByteArray? {
        if (enabled != true || owned == false || claiming) return null
        if (category !in MEDIA..VOICE || max <= 0 || currentIndex !in 0..max) return null
        val pct = lastApplied?.takeIf { it.category == category && it.index == currentIndex }?.percent
            ?: percent(currentIndex, max)
        return Aacp.rampEnd(category, pct, reason)
    }

    // The OS reports our own changes asynchronously, sometimes after the next target arrived.
    fun localChange(category: Int, before: Int, after: Int, max: Int, now: Long): ByteArray? {
        if (category !in MEDIA..VOICE || max <= 0 || before !in 0..max || after !in 0..max || before == after) return null
        while (echoes.isNotEmpty() && echoes.first().until <= now) echoes.removeFirst()
        val echo = echoes.indexOfFirst { it.category == category && it.before == before && it.after == after }
        if (echo >= 0) {
            echoes.removeAt(echo)
            return null
        }
        val previous = lastApplied?.takeIf { it.category == category && it.index == before }?.percent
        lastApplied = null
        target = null
        echoes.clear()
        if (enabled != true || owned == false || claiming) return null
        manualUntil = now + MANUAL_SETTLE_MS
        return Aacp.manualVolume(category, previous ?: percent(before, max), percent(after, max), false)
    }

    companion object {
        const val MEDIA = 1
        const val CALL = 2
        const val VOICE = 3
        const val RAMP_END_IN_EAR_CHANGED = 3
        const val RAMP_END_ACHIEVED = 4
        const val RAMP_END_CATEGORY_CHANGED = 5
        const val TARGET_TTL_MS = 1500L
        private const val ECHO_TTL_MS = 1000L
        private const val MANUAL_SETTLE_MS = 250L
        private fun percent(index: Int, max: Int) = (index.toLong() * 100 / max).toInt()

        // bluetoothd truncates the scalar multiplied by 127. Android maps back to its nearest step.
        @JvmStatic fun absolute(percent: Int): Int {
            require(percent in 0..100)
            return percent * 127 / 100
        }

        @JvmStatic fun mediaIndex(absolute: Int, max: Int): Int {
            require(absolute in 0..127 && max > 0)
            return ((absolute.toLong() * max + 63) / 127).toInt()
        }
    }
}

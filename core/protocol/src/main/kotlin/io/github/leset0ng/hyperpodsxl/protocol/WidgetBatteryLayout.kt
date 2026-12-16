/* SPDX-License-Identifier: GPL-3.0-or-later
 * HyperPods-XL: how the bound AirPods fill the battery widget's free device rings.
 */
package io.github.leset0ng.hyperpodsxl.protocol

import kotlin.math.abs

/** One ring: [type] is the MAML device type, [level] 0..100, [charging] the bolt flag. */
data class WidgetBatteryPart(val type: Int, val level: Int, val charging: Boolean)

/**
 * Lays the AirPods out over the rings the widget has left after the phone and any other paired
 * device. Both earbuds share one ring when their readings read alike, as on the control center
 * card; when rings run short the layout merges or drops parts instead of losing the case.
 *
 * A charging earbud counts as docked and a discharging one as out, so the charging flags alone
 * decide which earbud is being worn.
 */
object WidgetBatteryLayout {
    /** Earbud type the widget's own icon already carries. */
    const val TYPE_HEADSET = 3
    // A private range, far above the ROM's 0..5, so a future Xiaomi type cannot collide with ours.
    const val TYPE_LEFT = 60
    const val TYPE_RIGHT = 61
    const val TYPE_CASE = 62
    const val TYPE_PAIR = 63
    const val TYPE_PRO_LEFT = 64
    const val TYPE_PRO_RIGHT = 65
    const val TYPE_PRO_CASE = 66
    const val TYPE_PRO_PAIR = 67
    /** Earbuds this close read as one level, as the control center card decides. */
    const val MERGE_DIFF = 5
    const val UNKNOWN = -1

    /**
     * @param freeSlots rings left for the AirPods after the phone and other devices, 0..3
     * @param left right box battery level, [UNKNOWN] when not reported
     * @param charging bit 0 left, bit 1 right, bit 2 box
     */
    @JvmStatic
    @JvmOverloads
    fun select(
        freeSlots: Int,
        left: Int,
        right: Int,
        box: Int,
        charging: Int,
        pro: Boolean = false,
    ): List<WidgetBatteryPart> {
        if (freeSlots <= 0) return emptyList()
        val tLeft = if (pro) TYPE_PRO_LEFT else TYPE_LEFT
        val tRight = if (pro) TYPE_PRO_RIGHT else TYPE_RIGHT
        val tCase = if (pro) TYPE_PRO_CASE else TYPE_CASE
        val tPair = if (pro) TYPE_PRO_PAIR else TYPE_PAIR
        val hasLeft = left in 0..100
        val hasRight = right in 0..100
        val hasBox = box in 0..100
        val leftCharging = charging and 1 != 0
        val rightCharging = charging and 2 != 0
        val boxCharging = charging and 4 != 0
        val alike = hasLeft && hasRight && abs(left - right) <= MERGE_DIFF && leftCharging == rightCharging
        val case = if (hasBox) WidgetBatteryPart(tCase, box, boxCharging) else null
        val pair = pair(tPair, left, right, hasLeft, hasRight, leftCharging, rightCharging)
        // Only one earbud out, or only one with a reading: that side shows on its own.
        val out = (if (hasLeft && !leftCharging) 1 else 0) + (if (hasRight && !rightCharging) 1 else 0)
        val single = out == 1 || hasLeft != hasRight
        val earbud = if (single) {
            singleOut(tLeft, tRight, tPair, left, right, hasLeft, hasRight, leftCharging, rightCharging)
        } else {
            pair
        }

        if (freeSlots >= 3) {
            val parts = ArrayList<WidgetBatteryPart>(3)
            if (alike) parts += pair!!
            else {
                if (hasLeft) parts += WidgetBatteryPart(tLeft, left, leftCharging)
                if (hasRight) parts += WidgetBatteryPart(tRight, right, rightCharging)
            }
            if (case != null) parts += case
            return parts
        }

        if (freeSlots == 2) return listOfNotNull(earbud, case)
        // One ring: an earbud out of the case wins, the case answers when both are docked.
        val worn = out > 0 || hasLeft != hasRight
        return listOfNotNull(if (worn) earbud ?: case else case ?: earbud)
    }

    /** Both earbuds on one ring: the lower reading, charging if either charges. */
    private fun pair(
        typePair: Int,
        left: Int, right: Int, hasLeft: Boolean, hasRight: Boolean,
        leftCharging: Boolean, rightCharging: Boolean,
    ): WidgetBatteryPart? = when {
        hasLeft && hasRight -> WidgetBatteryPart(typePair, minOf(left, right), leftCharging || rightCharging)
        hasLeft -> WidgetBatteryPart(typePair, left, leftCharging)
        hasRight -> WidgetBatteryPart(typePair, right, rightCharging)
        else -> null
    }

    /** The earbud out of the case, or the only earbud with a reading. */
    private fun singleOut(
        typeLeft: Int, typeRight: Int, typePair: Int,
        left: Int, right: Int, hasLeft: Boolean, hasRight: Boolean,
        leftCharging: Boolean, rightCharging: Boolean,
    ): WidgetBatteryPart? = when {
        hasLeft && !hasRight -> WidgetBatteryPart(typeLeft, left, leftCharging)
        hasRight && !hasLeft -> WidgetBatteryPart(typeRight, right, rightCharging)
        hasLeft && hasRight && !leftCharging -> WidgetBatteryPart(typeLeft, left, false)
        hasLeft && hasRight && !rightCharging -> WidgetBatteryPart(typeRight, right, false)
        else -> pair(typePair, left, right, hasLeft, hasRight, leftCharging, rightCharging)
    }
}

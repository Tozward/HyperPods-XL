package io.github.leset0ng.hyperpodsxl.protocol

import io.github.leset0ng.hyperpodsxl.protocol.WidgetBatteryLayout.TYPE_CASE
import io.github.leset0ng.hyperpodsxl.protocol.WidgetBatteryLayout.TYPE_LEFT
import io.github.leset0ng.hyperpodsxl.protocol.WidgetBatteryLayout.TYPE_PAIR
import io.github.leset0ng.hyperpodsxl.protocol.WidgetBatteryLayout.TYPE_PRO_CASE
import io.github.leset0ng.hyperpodsxl.protocol.WidgetBatteryLayout.TYPE_PRO_LEFT
import io.github.leset0ng.hyperpodsxl.protocol.WidgetBatteryLayout.TYPE_PRO_PAIR
import io.github.leset0ng.hyperpodsxl.protocol.WidgetBatteryLayout.TYPE_PRO_RIGHT
import io.github.leset0ng.hyperpodsxl.protocol.WidgetBatteryLayout.TYPE_RIGHT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WidgetBatteryLayoutTest {
    private fun select(slots: Int, left: Int = -1, right: Int = -1, box: Int = -1, charging: Int = 0) =
        WidgetBatteryLayout.select(slots, left, right, box, charging)

    private fun part(type: Int, level: Int, charging: Boolean = false) = WidgetBatteryPart(type, level, charging)

    @Test fun threeSlotsMergeAlikeEarbudsAndKeepTheCase() {
        assertEquals(listOf(part(TYPE_PAIR, 80), part(TYPE_CASE, 60)), select(3, 80, 82, 60))
    }

    @Test fun threeSlotsSplitEarbudsThatReadApart() {
        assertEquals(
            listOf(part(TYPE_LEFT, 80), part(TYPE_RIGHT, 40), part(TYPE_CASE, 60)),
            select(3, 80, 40, 60),
        )
    }

    @Test fun threeSlotsSplitWhenOnlyOneEarbudCharges() {
        assertEquals(
            listOf(part(TYPE_LEFT, 80, true), part(TYPE_RIGHT, 80), part(TYPE_CASE, 60)),
            select(3, 80, 80, 60, charging = 1),
        )
    }

    @Test fun twoSlotsMergeBothEarbudsWhenBothAreOut() {
        assertEquals(listOf(part(TYPE_PAIR, 40), part(TYPE_CASE, 60)), select(2, 80, 40, 60))
    }

    @Test fun twoSlotsMergeBothEarbudsWhenBothAreDocked() {
        assertEquals(listOf(part(TYPE_PAIR, 40, true), part(TYPE_CASE, 60)), select(2, 80, 40, 60, charging = 3))
    }

    @Test fun twoSlotsKeepOnlyTheOutEarbudWhenOneIsDocked() {
        // The right earbud charges, so it is docked and the left is out.
        assertEquals(listOf(part(TYPE_LEFT, 80), part(TYPE_CASE, 60)), select(2, 80, 40, 60, charging = 2))
        assertEquals(listOf(part(TYPE_RIGHT, 40), part(TYPE_CASE, 60)), select(2, 80, 40, 60, charging = 1))
    }

    @Test fun oneSlotShowsTheEarbudWhileOneIsOut() {
        assertEquals(listOf(part(TYPE_PAIR, 40)), select(1, 80, 40, 60))
        assertEquals(listOf(part(TYPE_LEFT, 80)), select(1, 80, 40, 60, charging = 2))
        assertEquals(listOf(part(TYPE_RIGHT, 40)), select(1, 80, 40, 60, charging = 1))
    }

    @Test fun oneSlotShowsTheCaseWhenBothEarbudsAreDocked() {
        assertEquals(listOf(part(TYPE_CASE, 60)), select(1, 80, 40, 60, charging = 3))
    }

    @Test fun oneSlotKeepsTheEarbudWhenTheCaseIsUnread() {
        assertEquals(listOf(part(TYPE_PAIR, 40)), select(1, 80, 40, -1))
    }

    @Test fun aSingleEarbudReadingKeepsItsOwnSide() {
        assertEquals(listOf(part(TYPE_LEFT, 80), part(TYPE_CASE, 60)), select(3, left = 80, box = 60))
        assertEquals(listOf(part(TYPE_RIGHT, 40), part(TYPE_CASE, 60)), select(2, right = 40, box = 60))
        assertEquals(listOf(part(TYPE_LEFT, 80)), select(1, left = 80, box = -1))
    }

    @Test fun noSlotsOrNoReadingsLeavesTheWidgetAlone() {
        assertTrue(select(0, 80, 40, 60).isEmpty())
        assertTrue(select(3).isEmpty())
    }

    @Test fun proModelsUseProIconTypes() {
        assertEquals(
            listOf(part(TYPE_PRO_LEFT, 80), part(TYPE_PRO_RIGHT, 40), part(TYPE_PRO_CASE, 60)),
            WidgetBatteryLayout.select(3, 80, 40, 60, 0, pro = true),
        )
        assertEquals(
            listOf(part(TYPE_PRO_PAIR, 40), part(TYPE_PRO_CASE, 60)),
            WidgetBatteryLayout.select(2, 80, 40, 60, 0, pro = true),
        )
    }
}

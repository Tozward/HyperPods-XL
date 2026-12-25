package io.github.leset0ng.hyperpodsxl.protocol

import kotlin.test.*

class PpeTest {
    @Test fun onlyToggleIsWritable() {
        for (v in 0..255) {
            assertEquals(v in 1..2, ControlCommands.allowed(0x37, listOf(v)))
            assertFalse(ControlCommands.allowed(0x38, listOf(v)))
        }
        assertFalse(ControlCommands.allowed(0x37, listOf(1, 0)))
        assertEquals(listOf(2), ControlCommands.valuesForWrite(0x37, 2, listOf(1, 7, 8, 9)))
    }
}

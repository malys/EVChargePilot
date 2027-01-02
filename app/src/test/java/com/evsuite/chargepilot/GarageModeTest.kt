package com.evsuite.chargepilot

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GarageModeTest {
    @Test
    fun `enter and exit set the state`() {
        assertTrue(GarageMode.after("enter", false))
        assertTrue(GarageMode.after("enter", true))
        assertFalse(GarageMode.after("exit", true))
        assertFalse(GarageMode.after("exit", false))
    }

    @Test
    fun `status, unknown and missing commands change nothing`() {
        for (command in listOf("status", "later", "", null)) {
            assertTrue(GarageMode.after(command, true))
            assertFalse(GarageMode.after(command, false))
        }
    }

    /** Names other developers rely on: a rename would silently cut this app off. */
    @Test
    fun `the public protocol is pinned`() {
        assertEquals("command", GarageMode.EXTRA_COMMAND)
        assertEquals(1, GarageMode.ON)
        assertEquals(2, GarageMode.OFF)
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("\"${GarageMode.ACTION}\""))
    }
}

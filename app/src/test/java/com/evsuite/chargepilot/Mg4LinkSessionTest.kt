package com.evsuite.chargepilot

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** CP-101: MG4Link's session state decides; the linked phone only when MG4Link never answered. */
class Mg4LinkSessionTest {

    @Test
    fun `MG4Link's answer wins over the linked phone`() {
        assertTrue(Mg4LinkSession.androidAutoUp(true) { false })
        assertFalse(Mg4LinkSession.androidAutoUp(false) { true })
    }

    @Test
    fun `an older MG4Link falls back to the linked phone`() {
        assertTrue(Mg4LinkSession.androidAutoUp(null) { true })
        assertFalse(Mg4LinkSession.androidAutoUp(null) { false })
    }
}

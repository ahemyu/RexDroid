package dev.rexdroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VtScreenTest {
    @Test
    fun altScreenMouseForwarding() {
        val e = VtScreen(80, 24)
        assertEquals("", e.wheel(true, 1, 1))
        e.feed("\u001b[?1049h\u001b[?1000h\u001b[?1006hready\r\n")
        assertTrue(e.altScreen)
        assertTrue(e.mouseReporting)
        assertTrue(e.sgrMouse)
        assertTrue(e.history.isEmpty())
        assertEquals("\u001b[<64;5;10M", e.wheel(true, 5, 10))
        assertEquals("\u001b[<65;5;10M", e.wheel(false, 5, 10))
        e.feed("\u001b[?1000l")
        assertFalse(e.mouseReporting)
    }

    @Test
    fun mainScreenScrollback() {
        val e = VtScreen(20, 3)
        e.feed("one\r\ntwo\r\nthree\r\nfour")
        assertFalse(e.altScreen)
        assertFalse(e.mouseReporting)
        assertEquals(1, e.history.size)
        assertEquals("one", (0 until 3).joinToString("") { e.history[0][it].text }.trimEnd())
    }
}

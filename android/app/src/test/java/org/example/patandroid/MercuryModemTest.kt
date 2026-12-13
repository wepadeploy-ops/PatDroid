package org.example.patandroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MercuryModemTest {
    @Test fun driveSetsThePeakLevel() {
        assertEquals(-15, MercuryModem.peakDb(-15))
        assertEquals(0, MercuryModem.peakDb(0))
        assertEquals(-22, MercuryModem.peakDb(-30)) // as low as Mercury goes
    }

    @Test fun configHasGainAndLead() {
        val c = MercuryModem.config(-15, 250)
        assertTrue(c, c.contains("tx_gain_db = -13.0\n"))
        assertTrue(c, c.contains("tx_delay_ms = 250\n"))
        assertTrue(c, c.lines().none { it.startsWith(" ") })
    }
}

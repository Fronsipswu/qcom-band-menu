package dev.qcom.bandmenu.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RadioFrequenciesTest {

    @Test
    fun lteBand66_pairedUlAndUnpairedSdlExtension() {
        // First B66 channel: DL 2110.0, UL 1710.0
        val start = lteFrequenciesForEarfcn(66436)!!
        assertEquals(2110.0, start.downlinkMhz, 1e-6)
        assertEquals(1710.0, start.uplinkMhz!!, 1e-6)

        // Last paired UL channel (offset 699 -> 69.9 MHz): DL 2179.9, UL 1779.9
        val lastPaired = lteFrequenciesForEarfcn(67135)!!
        assertEquals(2179.9, lastPaired.downlinkMhz, 1e-6)
        assertEquals(1779.9, lastPaired.uplinkMhz!!, 1e-6)

        // First SDL-only channel (offset 700 -> 70.0 MHz): DL 2180.0, UL null
        val firstSdl = lteFrequenciesForEarfcn(67136)!!
        assertEquals(2180.0, firstSdl.downlinkMhz, 1e-6)
        assertNull(firstSdl.uplinkMhz)

        // Top of B66: DL 2199.9, UL null (never out-of-band 1799.9)
        val top = lteFrequenciesForEarfcn(67335)!!
        assertEquals(2199.9, top.downlinkMhz, 1e-6)
        assertNull(top.uplinkMhz)
    }

    @Test
    fun lteBand70_pairedUlAndUnpairedDlExtension() {
        // Last paired UL channel (offset 149 -> 14.9 MHz): DL 2009.9, UL 1709.9
        val lastPaired = lteFrequenciesForEarfcn(68485)!!
        assertEquals(2009.9, lastPaired.downlinkMhz, 1e-6)
        assertEquals(1709.9, lastPaired.uplinkMhz!!, 1e-6)

        // Unpaired DL channel (offset 150 -> 15.0 MHz): DL 2010.0, UL null
        val unpaired = lteFrequenciesForEarfcn(68486)!!
        assertEquals(2010.0, unpaired.downlinkMhz, 1e-6)
        assertNull(unpaired.uplinkMhz)
    }

    @Test
    fun symmetricFddAndSdlBandsUnchanged() {
        val b3 = lteFrequenciesForEarfcn(1300)!!
        assertEquals(1815.0, b3.downlinkMhz, 1e-6)
        assertEquals(1720.0, b3.uplinkMhz!!, 1e-6)

        val b29 = lteFrequenciesForEarfcn(9715)!!
        assertEquals(722.5, b29.downlinkMhz, 1e-6)
        assertNull(b29.uplinkMhz)
    }
}

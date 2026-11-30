package dev.qcom.bandmenu.network

import org.junit.Assert.assertEquals
import org.junit.Test

/** Only the rate arithmetic; the HTTP streams need a device, not a JVM test. */
class TrafficTestTest {
    private val step = 100_000_000L
    private val window = RateWindow(2_000_000_000L)
    private var bytes = 0L

    /** 1.25 MB every 100 ms is 12.5 MB/s, or 100 Mbps. */
    private fun addSamples(from: Int, to: Int) {
        for (i in from..to) {
            bytes += 1_250_000
            window.add(i * step, bytes)
        }
    }

    @Test
    fun startupWindowUsesTheTimeThatHasPassed() {
        val fresh = RateWindow(2_000_000_000L)
        assertEquals(0.0, fresh.add(0, 0), 0.0)
        // Half a second in, a partial window still reports the real rate
        // instead of a value scaled up to a full window.
        assertEquals(100.0, fresh.add(500_000_000L, 6_250_000), 1e-9)
    }

    @Test
    fun windowAveragesTheLastTwoSecondsAndSmoothsShortStalls() {
        assertEquals(0.0, window.add(0, 0), 0.0)
        addSamples(1, 30)
        val steady = window.add(31 * step, bytes + 1_250_000)
        bytes += 1_250_000
        assertEquals(100.0, steady, 1e-9)

        // A 200 ms stall moves a two-second window by 10%, not to zero as a
        // one-second window would.
        assertEquals(90.0, window.add(33 * step, bytes), 1e-9)

        // After the stall leaves the window the reading returns to the real rate.
        addSamples(34, 60)
        assertEquals(100.0, window.add(61 * step, bytes + 1_250_000), 1e-9)
    }

    @Test
    fun aStallLongerThanTheWindowReadsZero() {
        assertEquals(0.0, window.add(0, 0), 0.0)
        addSamples(1, 30)
        // Nothing arrives for two and a half seconds: every sample in the
        // window holds the same byte count.
        assertEquals(0.0, window.add(55 * step, bytes), 0.0)
    }
}

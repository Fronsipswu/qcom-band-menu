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

    @Test
    fun uploadMeterIgnoresSendBufferPrefillBurst() {
        var tx = 10_000_000L // pre-existing UID traffic before start
        val meter = UploadMeter(2_000_000_000L) { tx }
        val ms = 1_000_000L
        meter.start(0L, 0L)

        // Real link is 50 Mbps (3.125 MB per 500 ms), while 6 sockets prefill
        // 8 MB into kernel SO_SNDBUF immediately at t=500ms.
        tx += 3_125_000L
        assertEquals(50.0, meter.sample(500 * ms, 11_125_000L), 1e-6)
        tx += 3_125_000L
        assertEquals(50.0, meter.sample(1000 * ms, 14_250_000L), 1e-6)
        tx += 3_125_000L
        assertEquals(50.0, meter.sample(1500 * ms, 17_375_000L), 1e-6)
        tx += 3_125_000L
        assertEquals(50.0, meter.sample(2000 * ms, 20_500_000L), 1e-6)
    }

    @Test
    fun uploadMeterSmoothsOneSecondCacheAndDecaysOnRealStall() {
        var tx = 0L
        val meter = UploadMeter(2_000_000_000L) { tx }
        val ms = 1_000_000L
        meter.start(0L, 0L)

        // 500ms: cache hit (still 0) -> stays 0
        assertEquals(0.0, meter.sample(500 * ms, 8_000_000L), 1e-6)
        // 1000ms: cache refreshes with 6.25 MB (50 Mbps over 1s)
        tx = 6_250_000L
        assertEquals(50.0, meter.sample(1000 * ms, 12_000_000L), 1e-6)
        // 1500ms: cache hit (unchanged) -> holds 50 Mbps without dipping
        assertEquals(50.0, meter.sample(1500 * ms, 15_000_000L), 1e-6)
        // 2000ms: cache refreshes with 12.5 MB
        tx = 12_500_000L
        assertEquals(50.0, meter.sample(2000 * ms, 18_000_000L), 1e-6)
        // Real stall from 2000ms onward: stays held during <2s, drops to 0 at 4000ms
        assertEquals(50.0, meter.sample(3500 * ms, 18_000_000L), 1e-6)
        assertEquals(0.0, meter.sample(4000 * ms, 18_000_000L), 1e-6)
    }

    @Test
    fun uploadMeterFallsBackWhenUnsupportedOrStuckConstant() {
        val ms = 1_000_000L
        // 1. UNSUPPORTED (-1L): immediate fallback to writtenBytes
        val unsupported = UploadMeter(2_000_000_000L) { -1L }
        unsupported.start(0L, 0L)
        assertEquals(50.0, unsupported.sample(500 * ms, 3_125_000L), 1e-6)

        // 2. Stuck constant 0 on an actively uploading link: falls back cleanly at 2s
        val stuck = UploadMeter(2_000_000_000L) { 0L }
        stuck.start(0L, 0L)
        assertEquals(0.0, stuck.sample(500 * ms, 8_000_000L), 1e-6)
        assertEquals(0.0, stuck.sample(1000 * ms, 11_125_000L), 1e-6)
        assertEquals(0.0, stuck.sample(1500 * ms, 14_250_000L), 1e-6)
        // At 2000ms, writtenBytes grew past the 1000ms reference -> switches & re-baselines
        assertEquals(0.0, stuck.sample(2000 * ms, 17_375_000L), 1e-6)
        // Next sample measures steady 50 Mbps without the initial 8 MB prefill
        assertEquals(50.0, stuck.sample(2500 * ms, 20_500_000L), 1e-6)
    }
}

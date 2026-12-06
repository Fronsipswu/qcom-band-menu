package dev.qcom.bandmenu

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Date

class AppLogTest {

    @Before
    fun setUp() {
        AppLog.clear()
        AppLog.debugEnabled = false
    }

    @After
    fun tearDown() {
        AppLog.clear()
        AppLog.debugEnabled = false
    }

    @Test
    fun keepsInfoWarnErrorAlwaysAndDebugOnlyWhenEnabled() {
        AppLog.i("QcomBand", "startup")
        AppLog.d("QcomBand", "hidden-debug")
        AppLog.w("QcomBand", "warn-line")
        AppLog.e("QcomBand", "err-line", IllegalStateException("boom"))

        val before = AppLog.text()
        assertTrue(before.contains("I QcomBand: startup"))
        assertFalse(before.contains("hidden-debug"))
        assertTrue(before.contains("W QcomBand: warn-line"))
        assertTrue(before.contains("E QcomBand: err-line (IllegalStateException: boom)"))
        assertTrue(before.contains("at dev.qcom.bandmenu.AppLogTest"))

        AppLog.debugEnabled = true
        AppLog.d("QcomBand", "kept-debug")
        AppLog.d("QcomBand", "polling-debug", keep = false)

        val after = AppLog.text()
        assertTrue(after.contains("D QcomBand: kept-debug"))
        assertFalse(after.contains("polling-debug"))
    }

    @Test
    fun formatsStructuredDebugReport() {
        val report = DebugLogExporter.formatReport(
            deviceHeader = "App: QBM 7.1.0",
            modemSummary = "SIM1: ACTIVE",
            networkSummary = "SIM1: mode=NR_NSA",
            daemonStderr = "qcom-bandlockd v5.0.1 starting.",
            diagStderr = "efs_lock: open failed",
            appLog = "03:35:00.000 I QcomBand: ready"
        )
        assertTrue(report.contains("=== QBM Debug Log ==="))
        assertTrue(report.contains("=== Modem State ==="))
        assertTrue(report.contains("=== Latest Network / DIAG Snapshot ==="))
        assertTrue(report.contains("=== qcom-bandlockd stderr ==="))
        assertTrue(report.contains("=== qbm-diagd stderr ==="))
        assertTrue(report.contains("efs_lock: open failed"))
        assertTrue(report.contains("=== App Log ==="))
        assertTrue(report.contains("03:35:00.000 I QcomBand: ready"))
    }

    @Test
    fun defaultFileNameHasTxtExtension() {
        val name = DebugLogExporter.defaultFileName(Date(0))
        assertTrue(name.startsWith("qbm-debug-"))
        assertTrue(name.endsWith(".txt"))
    }
}

package dev.qcom.bandmenu

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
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

    @Test
    fun truncatesOversizedLinesAndEnforcesCharBudget() {
        val huge = "x".repeat(AppLog.MAX_KEEP_LINE_CHARS + 500)
        AppLog.i("QcomBand", huge)
        val kept = AppLog.text()
        assertTrue(kept.contains("… (truncated, ${huge.length} chars)"))
        assertTrue(kept.length < huge.length)

        AppLog.clear()
        val chunk = "y".repeat(AppLog.MAX_KEEP_LINE_CHARS)
        // Push well over MAX_TOTAL_CHARS to ensure oldest entries are evicted.
        repeat(600) { idx ->
            AppLog.i("QcomBand", "line-$idx-$chunk")
        }
        val text = AppLog.text()
        assertTrue("Expected total chars <= budget, got ${text.length}", text.length <= AppLog.MAX_TOTAL_CHARS + AppLog.lineCount())
        assertTrue(text.contains("line-599-"))
        assertFalse(text.contains("line-0-"))
    }

    @Test
    fun readTailCapsLargeFilesAndHandlesSplitUtf8() {
        val tmp = File.createTempFile("qbm-tail-test-", ".log")
        try {
            // 3-byte UTF-8 character repeated past 32 KB so truncation splits a sequence.
            val payload = "中".repeat(15_000) + "TAIL_MARKER"
            tmp.writeText(payload, Charsets.UTF_8)
            val tail = DebugLogExporter.readTail(tmp)!!
            assertTrue(tail.startsWith("...(truncated)...\n"))
            assertTrue(tail.endsWith("TAIL_MARKER"))
            assertTrue(tail.toByteArray(Charsets.UTF_8).size <= 32 * 1024 + 64)
        } finally {
            tmp.delete()
        }
    }
}

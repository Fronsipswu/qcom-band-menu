package dev.qcom.bandmenu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

class QbmStorageTest {
    @Test
    fun folderLayoutUsesQbmAtStorageRoot() {
        val root = File("/storage/emulated/0")
        assertEquals(File(root, "QBM/Debug"), QbmStorage.dir(QbmStorage.DEBUG_DIR, root))
        assertEquals(File(root, "QBM/replay"), QbmStorage.dir(QbmStorage.REPLAY_DIR, root))
        assertEquals("QBM/Debug/qbm-debug-1.txt", QbmStorage.displayPath(QbmStorage.DEBUG_DIR, "qbm-debug-1.txt"))
        assertEquals("QBM/replay/session-1.ndjson", QbmStorage.displayPath(QbmStorage.REPLAY_DIR, "session-1.ndjson"))
    }

    @Test
    fun rejectsTraversalAndBlankNames() {
        assertThrows(IllegalArgumentException::class.java) { QbmStorage.validateSubDir("") }
        assertThrows(IllegalArgumentException::class.java) { QbmStorage.validateSubDir("/etc") }
        assertThrows(IllegalArgumentException::class.java) { QbmStorage.validateSubDir("../Download") }
        assertThrows(IllegalArgumentException::class.java) { QbmStorage.validateFileName("") }
        assertThrows(IllegalArgumentException::class.java) { QbmStorage.validateFileName("a/b.txt") }
        assertThrows(IllegalArgumentException::class.java) { QbmStorage.validateFileName("../x.txt") }
    }

    @Test
    fun shellQuoteEscapesSingleQuotes() {
        assertEquals("'/storage/emulated/0/QBM/Debug/a.txt'", QbmStorage.shellQuote("/storage/emulated/0/QBM/Debug/a.txt"))
        assertEquals("'it'\\''s.txt'", QbmStorage.shellQuote("it's.txt"))
    }

    @Test
    fun parseRootListingFiltersSortsNewestFirstAndHandlesSpaces() {
        val lines = listOf(
            "1700000100 /storage/emulated/0/QBM/replay/older.csv",
            "1700000300 /storage/emulated/0/QBM/replay/newest log.CSV",
            "1700000200 /storage/emulated/0/QBM/replay/ignore.txt",
            "not-a-timestamp /storage/emulated/0/QBM/replay/bad.csv",
            "1700000250 /storage/emulated/0/QBM/replay/middle.csv"
        )
        assertEquals(
            listOf("newest log.CSV", "middle.csv", "older.csv"),
            QbmStorage.parseRootListing(lines, ".csv")
        )
    }
}

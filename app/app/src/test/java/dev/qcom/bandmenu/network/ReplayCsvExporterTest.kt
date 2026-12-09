package dev.qcom.bandmenu.network

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.TimeZone

class ReplayCsvExporterTest {

    @Test
    fun normalizeFileNameSanitizesAndAddsCsvExtension() {
        assertEquals("drive-test", ReplayCsvExporter.normalizeBaseName("drive-test.ndjson", "fallback"))
        assertEquals("drive-test", ReplayCsvExporter.normalizeBaseName("drive-test.csv", "fallback"))
        assertEquals("drive-test", ReplayCsvExporter.normalizeBaseName("drive-test.zip", "fallback"))
        assertEquals("drive-test.csv", ReplayCsvExporter.normalizeFileName("drive-test", "fallback"))
        assertEquals("drive-test.csv", ReplayCsvExporter.normalizeFileName("drive-test.csv", "fallback"))
        assertEquals("drive-test.csv", ReplayCsvExporter.normalizeFileName("drive-test.CSV", "fallback"))
        assertEquals("fallback.csv", ReplayCsvExporter.normalizeFileName("   ", "fallback"))
        assertEquals("a_b_c.csv", ReplayCsvExporter.normalizeFileName("a/b:c", "fallback"))
        assertEquals("__etc_passwd.csv", ReplayCsvExporter.normalizeFileName("../etc/passwd", "fallback"))
    }

    @Test
    fun csvEscapeQuotesSpecialCharacters() {
        assertEquals("", ReplayCsvExporter.csvEscape(""))
        assertEquals("LTE", ReplayCsvExporter.csvEscape("LTE"))
        assertEquals("\"AIS, 5G\"", ReplayCsvExporter.csvEscape("AIS, 5G"))
        assertEquals("\"a\"\"b\"", ReplayCsvExporter.csvEscape("a\"b"))
    }

    @Test
    fun exportAndImportRoundTripsExactSnapshotWithMultiCarrierData() {
        val keys = listOf(NetworkReads.SYS, NetworkReads.SIG, NetworkReads.LOC)
        val reads = JSONArray()
            .put(JSONObject().put("status", "timeout").put("rx", ""))
            .put(JSONObject().put("status", "timeout").put("rx", ""))
            .put(JSONObject().put("status", "timeout").put("rx", ""))
        val diagJson = JSONObject()
            .put("ms", 1000)
            .put(
                "carriers",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("slot", 0).put("earfcn", 1850L).put("pci", 101).put("band", 3).put("bw", 20.0).put("state", 2)
                            .put("mbps_sched", 42.5).put("ul_mbps", 8.25)
                            .put("mcs", 18.5).put("mod", "64QAM").put("rbs", 50.0).put("bler", 1.2)
                            .put("ul_mcs", 12.0).put("ul_mod", "16QAM").put("ul_rbs", 20.0).put("ul_pwr", 15.5)
                    )
                    .put(
                        JSONObject()
                            .put("slot", 1).put("earfcn", 300L).put("pci", 102).put("band", 1).put("bw", 15.0).put("state", 2)
                            .put("mbps_sched", 31.0).put("mcs", 16.0).put("mod", "64QAM").put("rbs", 40.0)
                    )
            )
            .put(
                "nr",
                JSONArray().put(
                    JSONObject()
                        .put("cc", 0).put("pcell", true).put("pci", 456).put("arfcn", 632000L)
                        .put("band", 78).put("bw", 100).put("scs", 30)
                        .put("mbps", 250.0).put("ul_mbps", 22.0).put("mcs", 21.0).put("mod", "256QAM")
                )
            )
        val line1 = ReplayFormat.encode(1, 10_000L, 100, "AIS, TH", setOf(78), keys, reads, diagJson)
        val line2 = ReplayFormat.encode(1, 12_500L, 100, "AIS, TH", setOf(78), keys, reads, null)
        val session = ReplaySession(
            listOf(
                ReplaySession.Entry(10_000L, line1.toByteArray(Charsets.UTF_8)),
                ReplaySession.Entry(12_500L, line2.toByteArray(Charsets.UTF_8))
            )
        )

        val wallOffset = 1_700_000_000_000L
        // 1. NDJSON export + import: 100% lossless round-trip of exact snapshots & wall time.
        val ndjson = ReplayCsvExporter.exportNdjson(session, wallOffsetMs = wallOffset)
        val loaded = ReplayCsvImporter.import(ndjson, "multi.ndjson", wallOffsetMs = 0L, timeZone = TimeZone.getTimeZone("UTC"))
        assertEquals("multi.ndjson", loaded.fileName)
        assertEquals(2, loaded.size)
        val loadedRow0 = loaded.row(0)
        assertNotNull(loadedRow0)
        assertEquals(session.round(0)!!.snapshot(), loadedRow0!!.snapshot)
        assertEquals("AIS, TH", loadedRow0.operatorName)
        assertEquals(session.round(1)!!.snapshot(), loaded.row(1)!!.snapshot)
        // Wall-clock time is preserved from qbm_meta (independent of current uptime).
        assertEquals(wallOffset + 10_000L, loaded.wallTimeAt(0))
        // Throughput matches combined DL/UL across all LTE + NR carriers.
        val pts = loaded.thputBetween(9_000L, 13_000L)
        assertEquals(1, pts.size)
        assertEquals(42.5 + 31.0 + 250.0, pts[0].mbps, 0.001)
        assertEquals(8.25 + 22.0, pts[0].ulMbps, 0.001)

        // 2. Clean CSV export for Excel/Sheets (no Raw_Round bloat).
        val csv = ReplayCsvExporter.export(session, wallOffsetMs = wallOffset, timeZone = TimeZone.getTimeZone("UTC"))
        val rows = ReplayCsvImporter.parseCsv(csv)
        assertEquals(3, rows.size)
        val headers = rows[0]
        assertTrue(headers.contains("DL_Mbps"))
        assertTrue(headers.contains("UL_Mbps"))
        assertTrue(!headers.contains("Raw_Round"))
    }

    @Test
    fun importerHandlesLegacyCsvWithoutRawRound() {
        val csv = """
            Time,Elapsed_s,SIM,Mode,Mode_Label,Operator,PLMN,Roaming,RRC,RAT,Band,Channel,Bandwidth_MHz,PCI,TAC,TA,Cell_ID,RSRP_dBm,RSRQ_dB,SINR_dB,RSSI_dBm,SCG_RAT,SCG_Band,SCG_Channel,SCG_Bandwidth_MHz,SCG_PCI,SCG_RSRP_dBm,SCG_RSRQ_dB,SCG_SINR_dB,DL_Mbps,UL_Mbps,LTE_Carriers,NR_Carriers,CA_Carriers,DL_MCS,DL_Modulation,DL_RBs,DL_BLER_pct,DL_Layers,UL_MCS,UL_Modulation,UL_RBs,UL_BLER_pct,UL_PUSCH_dBm,UL_PUCCH_dBm,TX_Power_dBm
            2026-12-07 04:00:00,0.0,1,NR_NSA,5G NSA,"AIS, TH",520-03,No,RRC: Connected,LTE,3,1850,20,123,4567,10,12345/1,-85.0,-9.5,15.2,-60.0,NR,n78,632000,100,456,-90.0,-11.0,12.5,350.25,45.50,2,1,B3(20MHz)+B1(15MHz)+n78(100MHz),22.0,256QAM,100.0,1.5,4.00,15.0,64QAM,40.0,0.5,18.0,10.0,18.0
            2026-12-07 04:00:02,2.0,1,LTE,LTE,AIS,520-03,No,RRC: Idle,LTE,3,1850,20,123,4567,,12345/1,-88.0,-10.0,12.0,,,,,,,,,,,10.00,2.00,1,,B3(20MHz),,,,,,,,,,,
        """.trimIndent()

        val loaded = ReplayCsvImporter.import(csv, "drive-test.csv", wallOffsetMs = 1_700_000_000_000L, timeZone = TimeZone.getTimeZone("UTC"))
        assertEquals("drive-test.csv", loaded.fileName)
        assertEquals(2, loaded.size)
        val r0 = loaded.row(0)!!
        assertEquals("AIS, TH", r0.operatorName)
        assertEquals(ServiceMode.NR_NSA, r0.snapshot.mode)
        assertEquals(2, r0.snapshot.cells.size)
        assertEquals(2, r0.snapshot.carrierGroups.size)
        val pts = loaded.thputBetween(loaded.elapsedAt(0) - 1000L, loaded.elapsedAt(1) + 1000L)
        assertEquals(2, pts.size)
        assertEquals(350.25, pts[0].mbps, 0.001)
    }

    @Test
    fun zipArchiveBundlesNdjsonAndCsvAndPrefersNdjsonOnLoad() {
        val keys = listOf(NetworkReads.SYS, NetworkReads.SIG, NetworkReads.LOC)
        val reads = JSONArray()
            .put(JSONObject().put("status", "timeout").put("rx", ""))
            .put(JSONObject().put("status", "timeout").put("rx", ""))
            .put(JSONObject().put("status", "timeout").put("rx", ""))
        val diagJson = JSONObject()
            .put("ms", 1000)
            .put("carriers", JSONArray().put(JSONObject().put("slot", 0).put("mbps_sched", 55.0).put("ul_mbps", 12.0)))
        val line1 = ReplayFormat.encode(1, 10_000L, 100, "AIS", emptySet(), keys, reads, diagJson)
        val session = ReplaySession(listOf(ReplaySession.Entry(10_000L, line1.toByteArray(Charsets.UTF_8))))

        val wallOffset = 1_700_000_000_000L
        val ndjsonBytes = ReplayCsvExporter.exportNdjson(session, wallOffset).toByteArray(Charsets.UTF_8)
        val csvBytes = ReplayCsvExporter.export(session, wallOffset, timeZone = TimeZone.getTimeZone("UTC")).toByteArray(Charsets.UTF_8)

        // 1. Archive with both CSV (first) and NDJSON (second): loader must prefer lossless NDJSON.
        val bothZip = ReplayCsvExporter.exportZip(listOf("log.csv" to csvBytes, "log.ndjson" to ndjsonBytes))
        val loadedBoth = ReplayCsvImporter.importBytes(bothZip, "log.zip", wallOffsetMs = 0L, timeZone = TimeZone.getTimeZone("UTC"))
        assertEquals("log.zip", loadedBoth.fileName)
        assertEquals(1, loadedBoth.size)
        assertEquals(session.round(0)!!.snapshot(), loadedBoth.row(0)!!.snapshot)
        assertEquals(wallOffset + 10_000L, loadedBoth.wallTimeAt(0))

        // 2. Archive with CSV only: still loads cleanly.
        val csvOnlyZip = ReplayCsvExporter.exportZip(listOf("log.csv" to csvBytes))
        val loadedCsv = ReplayCsvImporter.importBytes(csvOnlyZip, "only-csv.zip", wallOffsetMs = 0L, timeZone = TimeZone.getTimeZone("UTC"))
        assertEquals("only-csv.zip", loadedCsv.fileName)
        assertEquals(1, loadedCsv.size)
        assertEquals(55.0, loadedCsv.thputBetween(loadedCsv.elapsedAt(0) - 1000L, loadedCsv.elapsedAt(0) + 1000L)[0].mbps, 0.001)

        // 3. Archive with an empty NDJSON before a valid CSV: must fall back to CSV.
        val emptyNdjsonZip = ReplayCsvExporter.exportZip(listOf("log.ndjson" to ByteArray(0), "log.csv" to csvBytes))
        val loadedFallback = ReplayCsvImporter.importBytes(emptyNdjsonZip, "empty-ndjson.zip", wallOffsetMs = 0L, timeZone = TimeZone.getTimeZone("UTC"))
        assertEquals(1, loadedFallback.size)
    }

    @Test
    fun nrSaWithoutDiagTableExportsUnderNrColumnsNotLte() {
        // Build QMI SYS_INFO (NR in service, primary NR-ARFCN 632000) + ARFCN_LIST (2 NR serving channels).
        fun tlv(tag: Int, vararg v: Int) =
            byteArrayOf(tag.toByte(), (v.size and 0xFF).toByte(), (v.size shr 8).toByte()) +
                ByteArray(v.size) { v[it].toByte() }
        fun le32(v: Int) = intArrayOf(v and 0xFF, (v shr 8) and 0xFF, (v shr 16) and 0xFF, (v ushr 24) and 0xFF)
        fun frameHex(msg: Int, vararg tlvs: ByteArray): String {
            val body = tlv(0x02, 0, 0, 0, 0) + tlvs.fold(ByteArray(0)) { a, b -> a + b }
            val raw = byteArrayOf(2, 1, 0, (msg and 0xFF).toByte(), (msg shr 8).toByte(),
                (body.size and 0xFF).toByte(), (body.size shr 8).toByte()) + body
            return raw.joinToString("") { "%02x".format(it) }
        }
        val sysHex = frameHex(NasMsg.SYS_INFO, tlv(0x4A, 2, 2), tlv(0x60, *le32(632000)))
        val arfcnHex = frameHex(NasMsg.ARFCN_LIST, tlv(0x1C, 2, *le32(632000), *le32(156000)))

        val keys = listOf(NetworkReads.SYS, NetworkReads.ARFCN)
        val reads = JSONArray()
            .put(JSONObject().put("status", "ok").put("rx", sysHex))
            .put(JSONObject().put("status", "ok").put("rx", arfcnHex))
        val line = ReplayFormat.encode(1, 1000L, 50, "AIS", setOf(28, 78), keys, reads, null)
        val session = ReplaySession(listOf(ReplaySession.Entry(1000L, line.toByteArray(Charsets.UTF_8))))

        val res = ReplayCsvExporter.exportWithStats(session, wallOffsetMs = 1_700_000_000_000L, timeZone = TimeZone.getTimeZone("UTC"))
        assertEquals(1, res.exportedRows)
        assertEquals(0, res.skippedRows)
        val rows = ReplayCsvImporter.parseCsv(res.csv)
        val headers = rows[0]
        assertFalse("NR SA SCell must not export under LTE1_Role", headers.contains("LTE1_Role"))
        assertTrue("NR SA SCell must export under NR1_Role", headers.contains("NR1_Role"))
        val nrCarriersCol = headers.indexOf("NR_Carriers")
        val lteCarriersCol = headers.indexOf("LTE_Carriers")
        assertEquals("1", rows[1][nrCarriersCol])
        assertEquals("", rows[1][lteCarriersCol])
    }

    @Test
    fun exportWithStatsCountsCorruptedRoundsAndImportStreamEnforcesCap() {
        val corrupted = ReplaySession(listOf(ReplaySession.Entry(1000L, "{not-valid-json}".toByteArray())))
        val res = ReplayCsvExporter.exportWithStats(corrupted, wallOffsetMs = 0L, timeZone = TimeZone.getTimeZone("UTC"))
        assertEquals(0, res.exportedRows)
        assertEquals(1, res.skippedRows)

        val oversized = ByteArrayInputStream(ByteArray(2048))
        assertThrows(IllegalArgumentException::class.java) {
            ReplayCsvImporter.importStream(oversized, "huge.csv", wallOffsetMs = 0L, maxBytes = 1024)
        }
    }
}

package dev.qcom.bandmenu.network

import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Exports a [ReplaySession] as an RFC 4180 CSV table (one row per recorded
 * polling round) designed for direct analysis in Excel / Google Sheets:
 * bare numbers in numeric columns (units in headers), blank cells for
 * unavailable values, summary columns up front, followed by per-carrier
 * columns (`LTE1_*`..`LTEk_*` and `NR1_*`..`NRm_*`) for every carrier seen
 * in the session so multi-carrier LTE CA, NR CA, and ENDC replay losslessly.
 * Android-free so it is unit-tested.
 */
object ReplayCsvExporter {

    private val BASE_HEADER = listOf(
        "Time",
        "Elapsed_s",
        "SIM",
        "Mode",
        "Mode_Label",
        "Operator",
        "PLMN",
        "Roaming",
        "RRC",
        "RAT",
        "Band",
        "Channel",
        "Bandwidth_MHz",
        "PCI",
        "TAC",
        "TA",
        "Cell_ID",
        "RSRP_dBm",
        "RSRQ_dB",
        "SINR_dB",
        "RSSI_dBm",
        "SCG_RAT",
        "SCG_Band",
        "SCG_Channel",
        "SCG_Bandwidth_MHz",
        "SCG_PCI",
        "SCG_RSRP_dBm",
        "SCG_RSRQ_dB",
        "SCG_SINR_dB",
        "DL_Mbps",
        "UL_Mbps",
        "LTE_Carriers",
        "NR_Carriers",
        "CA_Carriers",
        "TX_Power_dBm"
    )

    private val LTE_CARRIER_SUFFIXES = listOf(
        "Role", "Band", "EARFCN", "BW_MHz", "PCI", "State",
        "RSRP_dBm", "RSRQ_dB", "SINR_dB",
        "DL_Mbps", "UL_Mbps", "MCS", "Mod", "RBs", "BLER_pct", "Layers", "Rank",
        "UL_MCS", "UL_Mod", "UL_RBs", "UL_BLER_pct", "PUSCH_dBm", "PUCCH_dBm"
    )

    private val NR_CARRIER_SUFFIXES = listOf(
        "Role", "Band", "NARFCN", "BW_MHz", "SCS_kHz", "PCI", "State",
        "RSRP_dBm", "RSRQ_dB", "SINR_dB", "CSI_SINR_dB",
        "DL_Mbps", "UL_Mbps", "MCS", "Mod", "RBs", "BLER_pct", "Layers", "CQI", "RI",
        "UL_MCS", "UL_Mod", "UL_RBs", "UL_BLER_pct", "PUSCH_dBm", "PUCCH_dBm"
    )

    private val UNSAFE_FILE_CHARS = Regex("""[/\\:*?"<>|\p{Cntrl}]""")

    fun defaultBaseName(now: Date = Date()): String =
        "replay-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)

    /**
     * Turns user input into a safe base filename without path separators or extension.
     * Blank or fully invalid input falls back to [fallbackBase].
     */
    fun normalizeBaseName(input: String, fallbackBase: String = defaultBaseName()): String {
        var cleaned = input.trim()
            .replace("..", "_")
            .replace(UNSAFE_FILE_CHARS, "_")
            .trim('.', ' ')
        for (ext in listOf(".ndjson", ".jsonl", ".csv", ".zip")) {
            if (cleaned.endsWith(ext, ignoreCase = true)) {
                cleaned = cleaned.dropLast(ext.length).trimEnd('.', ' ')
                break
            }
        }
        return cleaned.ifEmpty { fallbackBase }
    }

    /**
     * Turns user input into a safe `.csv` filename without path separators.
     * Blank or fully invalid input falls back to [fallbackBase].
     */
    fun normalizeFileName(input: String, fallbackBase: String = defaultBaseName()): String =
        "${normalizeBaseName(input, fallbackBase)}.csv"

    /**
     * Exports [session] as compact NDJSON (one raw recorded round per line),
     * prefixed with a single metadata line carrying [wallOffsetMs] so original
     * wall-clock timestamps survive device reboots when loaded back.
     */
    fun exportNdjson(session: ReplaySession, wallOffsetMs: Long): String {
        val sb = StringBuilder(maxOf(256, session.size * 512))
        sb.append("{\"qbm_meta\":1,\"wall_offset_ms\":").append(wallOffsetMs).append("}\n")
        for (i in 0 until session.size) {
            sb.append(session.rawLineAt(i)).append('\n')
        }
        return sb.toString()
    }

    /** Packs one or more `(entryName, bytes)` files into a DEFLATE level-9 ZIP archive. */
    fun exportZip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.setLevel(Deflater.BEST_COMPRESSION)
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    /**
     * Converts every decodable round in [session] into CSV text.
     * [wallOffsetMs] is `System.currentTimeMillis() - SystemClock.elapsedRealtime()`.
     */
    data class CsvExportResult(
        val csv: String,
        val exportedRows: Int,
        val skippedRows: Int
    )

    fun export(
        session: ReplaySession,
        wallOffsetMs: Long,
        gnbBits: Int = 22,
        timeZone: TimeZone = TimeZone.getDefault()
    ): String = exportWithStats(session, wallOffsetMs, gnbBits, timeZone).csv

    fun exportWithStats(
        session: ReplaySession,
        wallOffsetMs: Long,
        gnbBits: Int = 22,
        timeZone: TimeZone = TimeZone.getDefault()
    ): CsvExportResult {
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            this.timeZone = timeZone
        }
        val decoded = ArrayList<Quad>(session.size)
        var skipped = 0
        var maxLte = 0
        var maxNr = 0
        for (i in 0 until session.size) {
            val round = session.round(i)
            if (round == null) {
                skipped++
                continue
            }
            val snap = round.snapshot()
            val lte = lteCarriersOf(snap)
            val nr = nrCarriersOf(snap)
            if (lte.size > maxLte) maxLte = lte.size
            if (nr.size > maxNr) maxNr = nr.size
            decoded += Quad(round, lte, nr, session.rawLineAt(i))
        }

        val header = buildList {
            addAll(BASE_HEADER)
            for (i in 1..maxLte) {
                for (suf in LTE_CARRIER_SUFFIXES) add("LTE${i}_$suf")
            }
            for (i in 1..maxNr) {
                for (suf in NR_CARRIER_SUFFIXES) add("NR${i}_$suf")
            }
        }

        val sb = StringBuilder(maxOf(256, decoded.size * 260))
        appendRow(sb, header)
        if (decoded.isEmpty()) return CsvExportResult(sb.toString(), exportedRows = 0, skippedRows = skipped)

        val firstElapsedMs = decoded[0].round.elapsedMs
        for ((round, lteCarriers, nrCarriers, _) in decoded) {
            val snap = round.snapshot()
            val primary = snap.cells.firstOrNull()
            val scg = snap.cells.getOrNull(1)
            val diag = round.diag

            val wallMs = wallOffsetMs + round.elapsedMs
            val elapsedSec = (round.elapsedMs - firstElapsedMs) / 1000.0
            val rrcText = snap.rrc.joinToString("; ") { "${it.label}: ${it.value}" }
            val caSummary = formatCaCarriers(lteCarriers, nrCarriers)
            val txPower = snap.antennas.firstNotNullOfOrNull { it.txPower }

            val row = ArrayList<String>(header.size)
            row += timeFmt.format(Date(wallMs))
            row += fmt1(elapsedSec)
            row += snap.sim.toString()
            row += snap.mode.name
            row += snap.modeLabel
            row += round.operatorName.orEmpty()
            row += snap.plmn?.toString().orEmpty()
            row += when (snap.roaming) {
                true -> "Yes"
                false -> "No"
                null -> ""
            }
            row += rrcText
            // Primary serving cell
            row += primary?.rat?.name.orEmpty()
            row += cellField(primary, "Band")
            row += cellField(primary, "EARFCN", "NARFCN", "UARFCN", "ARFCN")
            row += cleanBw(cellField(primary, "Bandwidth"))
            row += cellField(primary, "PCI", "PSC", "BSIC")
            row += cellField(primary, "TAC", "LAC")
            row += cellField(primary, "TA")
            row += primaryCellId(primary, gnbBits)
            row += metricVal(primary, MetricKind.RSRP, MetricKind.RSCP)
            row += metricVal(primary, MetricKind.RSRQ, MetricKind.ECIO)
            row += metricVal(primary, MetricKind.SINR)
            row += metricVal(primary, MetricKind.RSSI)
            // Secondary serving cell (NSA NR SCG)
            row += scg?.rat?.name.orEmpty()
            row += cellField(scg, "Band")
            row += cellField(scg, "NARFCN", "EARFCN")
            row += cleanBw(cellField(scg, "Bandwidth"))
            row += cellField(scg, "PCI")
            row += metricVal(scg, MetricKind.RSRP)
            row += metricVal(scg, MetricKind.RSRQ)
            row += metricVal(scg, MetricKind.SINR)
            // Combined PHY throughput & summary
            row += diag?.let { fmt2(it.totalMbps) }.orEmpty()
            row += diag?.let { fmt2(it.totalUlMbps) }.orEmpty()
            row += if (lteCarriers.isNotEmpty()) lteCarriers.size.toString() else ""
            row += if (nrCarriers.isNotEmpty()) nrCarriers.size.toString() else ""
            row += caSummary
            row += txPower?.let(::fmt1).orEmpty()

            // Per-carrier LTE columns
            for (i in 0 until maxLte) {
                appendLteCarrier(row, lteCarriers.getOrNull(i))
            }
            // Per-carrier NR columns
            for (i in 0 until maxNr) {
                appendNrCarrier(row, nrCarriers.getOrNull(i))
            }
            appendRow(sb, row)
        }
        return CsvExportResult(sb.toString(), exportedRows = decoded.size, skippedRows = skipped)
    }

    internal const val RAW_ROUND_COL = "Raw_Round"

    private data class Quad(
        val round: ReplayRound,
        val lte: List<Carrier>,
        val nr: List<Carrier>,
        val rawLine: String
    )

    private fun isNrCarrierGroup(g: CarrierGroup): Boolean =
        g.nrTable || g.title.equals("NR aggregation", ignoreCase = true)

    private fun lteCarriersOf(snap: NetworkSnapshot): List<Carrier> =
        snap.carrierGroups.firstOrNull { !isNrCarrierGroup(it) && !it.endc }?.carriers.orEmpty()

    private fun nrCarriersOf(snap: NetworkSnapshot): List<Carrier> {
        snap.carrierGroups.firstOrNull { isNrCarrierGroup(it) }?.carriers?.let { return it }
        val endc = snap.endc ?: return emptyList()
        val scgIdx = endc.carriers.indexOfFirst { it.role == "SCG" }
        return if (scgIdx >= 0) endc.carriers.subList(scgIdx, endc.carriers.size) else emptyList()
    }

    private fun appendLteCarrier(row: MutableList<String>, c: Carrier?) {
        if (c == null) {
            repeat(LTE_CARRIER_SUFFIXES.size) { row += "" }
            return
        }
        val d = c.diag
        row += c.role
        row += c.band.orEmpty()
        row += c.channel
        row += (d?.bandwidthMhz ?: c.bandwidthMhz)?.let(::fmtTrim).orEmpty()
        row += (d?.pci ?: c.pci)?.toString().orEmpty()
        row += c.state.orEmpty()
        row += (d?.rsrp ?: c.rsrp)?.let(::fmt1).orEmpty()
        row += (d?.rsrq ?: c.rsrq)?.let(::fmt1).orEmpty()
        row += (d?.sinr ?: c.sinr)?.let(::fmt1).orEmpty()
        row += d?.let { fmt2(it.mbps) }.orEmpty()
        row += d?.ulMbps?.let(::fmt2).orEmpty()
        row += d?.mcs?.let(::fmt1).orEmpty()
        row += d?.modulation.orEmpty()
        row += d?.rbs?.let(::fmt1).orEmpty()
        row += d?.bler?.let(::fmt1).orEmpty()
        row += d?.layers?.let(::fmt2).orEmpty()
        row += d?.rank?.toString().orEmpty()
        row += d?.ulMcs?.let(::fmt1).orEmpty()
        row += d?.ulModulation.orEmpty()
        row += d?.ulRbs?.let(::fmt1).orEmpty()
        row += d?.ulBler?.let(::fmt1).orEmpty()
        row += d?.ulPower?.let(::fmt1).orEmpty()
        row += d?.ulPucch?.let(::fmt1).orEmpty()
    }

    private fun appendNrCarrier(row: MutableList<String>, c: Carrier?) {
        if (c == null) {
            repeat(NR_CARRIER_SUFFIXES.size) { row += "" }
            return
        }
        val d = c.nr
        row += c.role
        row += c.band.orEmpty()
        row += c.channel
        row += (d?.bandwidthMhz?.toDouble() ?: c.bandwidthMhz)?.let(::fmtTrim).orEmpty()
        row += d?.scsKhz?.toString().orEmpty()
        row += (d?.pci ?: c.pci)?.toString().orEmpty()
        row += c.state.orEmpty()
        row += (d?.rsrp ?: c.rsrp)?.let(::fmt1).orEmpty()
        row += (d?.rsrq ?: c.rsrq)?.let(::fmt1).orEmpty()
        row += (d?.sinr ?: c.sinr)?.let(::fmt1).orEmpty()
        row += d?.csiSinr?.let(::fmt1).orEmpty()
        row += d?.let { fmt2(it.mbps) }.orEmpty()
        row += d?.ulMbps?.let(::fmt2).orEmpty()
        row += d?.mcs?.let(::fmt1).orEmpty()
        row += d?.modulation.orEmpty()
        row += d?.rbs?.let(::fmt1).orEmpty()
        row += d?.bler?.let(::fmt1).orEmpty()
        row += d?.layers?.let(::fmt2).orEmpty()
        row += d?.cqi?.toString().orEmpty()
        row += d?.ri?.toString().orEmpty()
        row += d?.ulMcs?.let(::fmt1).orEmpty()
        row += d?.ulModulation.orEmpty()
        row += d?.ulRbs?.let(::fmt1).orEmpty()
        row += d?.ulBler?.let(::fmt1).orEmpty()
        row += d?.ulPower?.let(::fmt1).orEmpty()
        row += d?.ulPucch?.let(::fmt1).orEmpty()
    }

    private fun primaryCellId(cell: CellCard?, gnbBits: Int): String {
        if (cell == null) return ""
        cell.nci?.let { return formatNrNci(it, gnbBits) }
        return cellField(cell, "eNB/Cell", "gNB / Cell", "Cell ID")
    }

    private fun cellField(cell: CellCard?, vararg labels: String): String {
        if (cell == null) return ""
        for (label in labels) {
            val v = cell.fields.firstOrNull { it.label == label }?.value
            if (!v.isNullOrBlank() && v != "–" && v != "—") return v
        }
        return ""
    }

    private fun cleanBw(bw: String): String = bw.removeSuffix(" MHz").trim()

    private fun metricVal(cell: CellCard?, vararg kinds: MetricKind): String {
        if (cell == null) return ""
        for (kind in kinds) {
            val m = cell.metrics.firstOrNull { it.kind == kind }
            val v = m?.value
            if (v != null) return fmt1(v)
        }
        return ""
    }

    private fun formatCaCarriers(lte: List<Carrier>, nr: List<Carrier>): String {
        val parts = ArrayList<String>(lte.size + nr.size)
        for (c in lte + nr) {
            val band = c.band?.takeIf { it.isNotBlank() && it != "–" } ?: c.channel
            val bw = (c.diag?.bandwidthMhz ?: c.nr?.bandwidthMhz?.toDouble() ?: c.bandwidthMhz)
                ?.let { "${fmtTrim(it)}MHz" }
            parts += if (bw != null) "$band($bw)" else band
        }
        return parts.joinToString("+")
    }

    private fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)
    private fun fmt2(v: Double): String = String.format(Locale.US, "%.2f", v)
    private fun fmtTrim(v: Double): String =
        if (v % 1.0 == 0.0) v.toLong().toString() else String.format(Locale.US, "%.1f", v)

    private fun appendRow(sb: StringBuilder, values: List<String>) {
        for (i in values.indices) {
            if (i > 0) sb.append(',')
            sb.append(csvEscape(values[i]))
        }
        sb.append("\r\n")
    }

    internal fun csvEscape(value: String): String {
        if (value.isEmpty()) return ""
        val needsQuote = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        if (!needsQuote) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }
}

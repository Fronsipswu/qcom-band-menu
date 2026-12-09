package dev.qcom.bandmenu.network

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipInputStream

/** One row from a loaded replay CSV file, ready for the Network page UI. */
class LoadedReplayRow(
    val elapsedMs: Long,
    val operatorName: String?,
    val snapshot: NetworkSnapshot
)

/** A CSV replay file loaded into memory for playback on the Network page. */
class LoadedReplay private constructor(
    val fileName: String,
    private val session: ReplaySession?,
    private val rows: List<LoadedReplayRow>,
    private val thputPoints: List<ThputPoint>,
    private val wallOffsetMs: Long?
) {
    constructor(fileName: String, session: ReplaySession, wallOffsetMs: Long?) :
        this(fileName, session, emptyList(), emptyList(), wallOffsetMs)

    constructor(fileName: String, rows: List<LoadedReplayRow>, thputPoints: List<ThputPoint>, wallOffsetMs: Long? = null) :
        this(fileName, null, rows, thputPoints, wallOffsetMs)

    val size: Int get() = session?.size ?: rows.size

    fun elapsedAt(i: Int): Long = session?.elapsedAt(i) ?: rows[i].elapsedMs

    /** Original wall-clock ms for sample [i] when recorded in the CSV, or null. */
    fun wallTimeAt(i: Int): Long? = wallOffsetMs?.let { it + elapsedAt(i) }

    fun row(i: Int): LoadedReplayRow? {
        session?.let { s ->
            val r = s.round(i) ?: return null
            return LoadedReplayRow(r.elapsedMs, r.operatorName, r.snapshot())
        }
        return rows.getOrNull(i)
    }

    fun indexAt(elapsedMs: Long): Int {
        session?.let { return it.indexAt(elapsedMs) }
        if (rows.isEmpty()) return 0
        var lo = 0
        var hi = rows.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (rows[mid].elapsedMs <= elapsedMs) lo = mid else hi = mid - 1
        }
        return lo
    }

    fun nearestIndexAt(elapsedMs: Long): Int {
        session?.let { return it.nearestIndexAt(elapsedMs) }
        if (rows.isEmpty() || elapsedMs <= rows[0].elapsedMs) return 0
        val i = indexAt(elapsedMs)
        if (i + 1 < rows.size && rows[i + 1].elapsedMs - elapsedMs < elapsedMs - rows[i].elapsedMs) {
            return i + 1
        }
        return i
    }

    fun thputBetween(fromMs: Long, toMs: Long): List<ThputPoint> {
        session?.let { return it.thputBetween(fromMs, toMs) }
        if (thputPoints.isEmpty()) return emptyList()
        return thputPoints.filter { it.t in fromMs..toMs }
    }
}

/**
 * Parses a CSV exported by [ReplayCsvExporter] back into a [LoadedReplay] so
 * it can be scrubbed, played, and inspected on the Network page.
 * Supports full per-carrier columns (`LTE1_*`..`LTEk_*`, `NR1_*`..`NRm_*`)
 * including separate LTE/NR CA tables and combined ENDC, as well as legacy
 * summary-only CSVs. Android-free so it is unit-tested.
 */
object ReplayCsvImporter {

    private val CA_TOKEN = Regex("""^([^(]+)(?:\(([0-9.]+)MHz\))?$""")
    private val LTE_COL_INDEX = Regex("""^LTE(\d+)_Role$""")
    private val NR_COL_INDEX = Regex("""^NR(\d+)_Role$""")
    private const val MAX_EXTRACTED_BYTES = 128 * 1024 * 1024
    internal const val MAX_IMPORT_BYTES = 64 * 1024 * 1024

    /**
     * Reads at most [maxBytes] from [ins] into a byte array, throwing
     * [IllegalArgumentException] if the stream exceeds the cap.
     */
    internal fun readBoundedBytes(ins: InputStream, maxBytes: Int = MAX_IMPORT_BYTES): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = ins.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalArgumentException("Replay file exceeds ${maxBytes / (1024 * 1024)} MB limit")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Bounded stream entrypoint to prevent OOM when loading arbitrary user-picked files. */
    fun importStream(
        ins: InputStream,
        fileName: String,
        wallOffsetMs: Long,
        timeZone: TimeZone = TimeZone.getDefault(),
        maxBytes: Int = MAX_IMPORT_BYTES
    ): LoadedReplay = importBytes(readBoundedBytes(ins, maxBytes), fileName, wallOffsetMs, timeZone)

    /**
     * Loads a saved replay from raw bytes: auto-detects ZIP archives (preferring
     * an embedded `.ndjson` over `.csv` when both are packed together), plain
     * NDJSON, or plain CSV.
     */
    fun importBytes(
        bytes: ByteArray,
        fileName: String,
        wallOffsetMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): LoadedReplay {
        if (bytes.size > MAX_EXTRACTED_BYTES) {
            throw IllegalArgumentException("Replay file exceeds maximum size")
        }
        if (isZip(bytes)) {
            return importZip(bytes, fileName, wallOffsetMs, timeZone)
        }
        return import(bytes.toString(Charsets.UTF_8), fileName, wallOffsetMs, timeZone)
    }

    private fun isZip(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            (bytes[2] == 0x03.toByte() || bytes[2] == 0x05.toByte())

    private fun importZip(
        bytes: ByteArray,
        fileName: String,
        wallOffsetMs: Long,
        timeZone: TimeZone
    ): LoadedReplay {
        var ndjsonText: String? = null
        var csvText: String? = null
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                if (!entry.isDirectory && !name.startsWith("__MACOSX/")) {
                    val lower = name.lowercase(Locale.US)
                    val isNdjson = lower.endsWith(".ndjson") || lower.endsWith(".jsonl") || lower.endsWith(".json")
                    val isCsv = lower.endsWith(".csv")
                    if (isNdjson && ndjsonText.isNullOrBlank()) {
                        val candidate = readBoundedUtf8(zis)
                        if (candidate.isNotBlank()) {
                            ndjsonText = candidate
                            zis.closeEntry()
                            break // Non-empty NDJSON is lossless; no need to extract CSV too.
                        }
                    } else if (isCsv && csvText.isNullOrBlank()) {
                        val candidate = readBoundedUtf8(zis)
                        if (candidate.isNotBlank()) {
                            csvText = candidate
                        }
                    }
                }
                zis.closeEntry()
            }
        }
        val text = ndjsonText?.takeIf { it.isNotBlank() }
            ?: csvText?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("ZIP archive contains no .ndjson or .csv replay")
        return import(text, fileName, wallOffsetMs, timeZone)
    }

    private fun readBoundedUtf8(zis: ZipInputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = zis.read(buf)
            if (n <= 0) break
            total += n
            if (total > MAX_EXTRACTED_BYTES) {
                throw IllegalArgumentException("Replay entry exceeds maximum size")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray().toString(Charsets.UTF_8)
    }

    fun import(
        csvText: String,
        fileName: String,
        wallOffsetMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): LoadedReplay {
        val trimmedStart = csvText.removePrefix("\uFEFF").trimStart()
        if (trimmedStart.startsWith("{")) {
            return importNdjson(trimmedStart, fileName)
        }

        val parsed = parseCsv(csvText)
        if (parsed.size < 2) {
            throw IllegalArgumentException("CSV has no data rows")
        }
        val header = parsed[0].mapIndexed { idx, name -> name.trim().removePrefix("\uFEFF") to idx }.toMap()
        if ("Time" !in header && "Mode" !in header) {
            throw IllegalArgumentException("Unrecognized CSV format")
        }

        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            this.timeZone = timeZone
        }

        // Lossless path: if the CSV carries Raw_Round, rebuild the exact ReplaySession
        // so every card, CA/ENDC table, antenna chain, and neighbour matches normal replay.
        val rawCol = header[ReplayCsvExporter.RAW_ROUND_COL]
        if (rawCol != null) {
            val entries = ArrayList<ReplaySession.Entry>(parsed.size - 1)
            val timeCol = header["Time"]
            var recordedWallOffset: Long? = null
            for (r in 1 until parsed.size) {
                val cols = parsed[r]
                val raw = cols.getOrNull(rawCol)?.trim().orEmpty()
                if (raw.isEmpty()) continue
                val bytes = raw.toByteArray(Charsets.UTF_8)
                val h = ReplayFormat.head(bytes) ?: continue
                if (recordedWallOffset == null && timeCol != null) {
                    val tStr = cols.getOrNull(timeCol)?.trim().orEmpty()
                    val wall = if (tStr.isNotEmpty()) runCatching { timeFmt.parse(tStr)?.time }.getOrNull() else null
                    if (wall != null) recordedWallOffset = wall - h.first
                }
                entries += ReplaySession.Entry(h.first, bytes)
            }
            if (entries.isNotEmpty()) {
                return LoadedReplay(fileName, ReplaySession(entries), recordedWallOffset)
            }
        }

        val lteSlots = header.keys.mapNotNull { LTE_COL_INDEX.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }.sorted()
        val nrSlots = header.keys.mapNotNull { NR_COL_INDEX.matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }.sorted()
        val hasPerCarrierCols = lteSlots.isNotEmpty() || nrSlots.isNotEmpty()

        val rows = ArrayList<LoadedReplayRow>(parsed.size - 1)
        val thput = ArrayList<ThputPoint>(parsed.size - 1)
        var baseWallMs: Long? = null

        for (r in 1 until parsed.size) {
            val cols = parsed[r]
            if (cols.all { it.isBlank() }) continue
            fun col(name: String): String = header[name]?.let { cols.getOrNull(it)?.trim() }.orEmpty()
            fun dbl(name: String): Double? = col(name).toDoubleOrNull()
            fun integer(name: String): Int? = col(name).toIntOrNull()

            val timeStr = col("Time")
            val parsedWall = if (timeStr.isNotEmpty()) runCatching { timeFmt.parse(timeStr)?.time }.getOrNull() else null
            val elapsedSec = dbl("Elapsed_s")
            val wallMs = when {
                parsedWall != null -> {
                    if (baseWallMs == null) baseWallMs = parsedWall - ((elapsedSec ?: 0.0) * 1000.0).toLong()
                    parsedWall
                }
                elapsedSec != null -> (baseWallMs ?: wallOffsetMs) + (elapsedSec * 1000.0).toLong()
                else -> (baseWallMs ?: wallOffsetMs) + rows.size * 1000L
            }
            val elapsedMs = wallMs - wallOffsetMs

            val sim = integer("SIM") ?: 1
            val mode = runCatching { ServiceMode.valueOf(col("Mode")) }.getOrDefault(ServiceMode.UNKNOWN)
            val modeLabel = col("Mode_Label").ifEmpty { mode.label }
            val operatorName = col("Operator").ifEmpty { null }
            val plmn = parsePlmn(col("PLMN"))
            val roaming = when (col("Roaming").lowercase(Locale.US)) {
                "yes", "true", "1" -> true
                "no", "false", "0" -> false
                else -> null
            }
            val rrc = col("RRC")
                .split(";")
                .mapNotNull { part ->
                    val idx = part.indexOf(':')
                    if (idx <= 0) null
                    else Field(part.substring(0, idx).trim(), part.substring(idx + 1).trim())
                }

            val cells = buildList {
                buildPrimaryCell(mode, ::col, ::dbl)?.let(::add)
                buildScgCell(::col, ::dbl)?.let(::add)
            }

            val dlMbps = dbl("DL_Mbps")
            val ulMbps = dbl("UL_Mbps")
            if (dlMbps != null || ulMbps != null) {
                thput += ThputPoint(elapsedMs, dlMbps ?: 0.0, ulMbps ?: 0.0)
            }

            val (carrierGroups, endcGroup) = if (hasPerCarrierCols) {
                buildPerCarrierGroups(mode, lteSlots, nrSlots, ::col, ::dbl, ::integer)
            } else {
                buildLegacyCarrierGroups(mode, ::col, ::dbl, dlMbps, ulMbps)
            }

            val txPower = dbl("TX_Power_dBm")
            val antennas = if (txPower != null) {
                val rat = cells.firstOrNull()?.rat ?: Rat.LTE
                listOf(AntennaGroup(rat = rat, chains = emptyList(), inTraffic = true, txPower = txPower))
            } else {
                emptyList()
            }

            val snap = NetworkSnapshot(
                sim = sim,
                takenAtElapsedMs = elapsedMs,
                roundMs = 0,
                mode = mode,
                modeLabel = modeLabel,
                plmn = plmn,
                roaming = roaming,
                rrc = rrc,
                cells = cells,
                carrierGroups = carrierGroups,
                endc = endcGroup,
                neighbors = emptyList(),
                antennas = antennas,
                failedReads = emptyList()
            )
            rows += LoadedReplayRow(elapsedMs, operatorName, snap)
        }

        if (rows.isEmpty()) {
            throw IllegalArgumentException("CSV has no valid rows")
        }
        return LoadedReplay(fileName, rows, thput)
    }

    private fun importNdjson(text: String, fileName: String): LoadedReplay {
        val entries = ArrayList<ReplaySession.Entry>()
        var recordedWallOffset: Long? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (recordedWallOffset == null && line.contains("\"qbm_meta\"")) {
                runCatching {
                    val o = JSONObject(line)
                    if (o.has("wall_offset_ms")) recordedWallOffset = o.getLong("wall_offset_ms")
                }
                continue
            }
            val bytes = line.toByteArray(Charsets.UTF_8)
            val h = ReplayFormat.head(bytes) ?: continue
            entries += ReplaySession.Entry(h.first, bytes)
        }
        if (entries.isEmpty()) {
            throw IllegalArgumentException("NDJSON has no valid rounds")
        }
        return LoadedReplay(fileName, ReplaySession(entries), recordedWallOffset)
    }

    private fun parsePlmn(s: String): Plmn? {
        if (s.isEmpty()) return null
        val parts = s.split("-")
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) return null
        return Plmn(parts[0], parts[1])
    }

    private fun buildPrimaryCell(
        mode: ServiceMode,
        col: (String) -> String,
        dbl: (String) -> Double?
    ): CellCard? {
        val ratStr = col("RAT")
        val rat = runCatching { Rat.valueOf(ratStr) }.getOrNull()
            ?: when (mode) {
                ServiceMode.LTE, ServiceMode.NR_NSA -> Rat.LTE
                ServiceMode.NR_SA -> Rat.NR
                ServiceMode.WCDMA -> Rat.WCDMA
                ServiceMode.GSM -> Rat.GSM
                else -> return null
            }

        val band = col("Band")
        val channel = col("Channel")
        val bw = col("Bandwidth_MHz").takeIf { it.isNotEmpty() }?.let { "$it MHz" }
        val pci = col("PCI")
        val tac = col("TAC")
        val ta = col("TA")
        val cellId = col("Cell_ID")

        val fields = buildList {
            if (band.isNotEmpty()) add(Field("Band", band))
            if (bw != null) add(Field("Bandwidth", bw))
            if (channel.isNotEmpty()) {
                val chLabel = when (rat) {
                    Rat.NR -> "NARFCN"
                    Rat.WCDMA -> "UARFCN"
                    Rat.GSM -> "ARFCN"
                    else -> "EARFCN"
                }
                add(Field(chLabel, channel))
            }
            if (pci.isNotEmpty()) {
                val pciLabel = when (rat) {
                    Rat.WCDMA -> "PSC"
                    Rat.GSM -> "BSIC"
                    else -> "PCI"
                }
                add(Field(pciLabel, pci))
            }
            if (tac.isNotEmpty()) {
                add(Field(if (rat == Rat.WCDMA || rat == Rat.GSM) "LAC" else "TAC", tac))
            }
            if (ta.isNotEmpty()) add(Field("TA", ta))
            if (cellId.isNotEmpty()) {
                val idLabel = when (rat) {
                    Rat.NR -> "gNB / Cell"
                    Rat.LTE -> "eNB/Cell"
                    else -> "Cell ID"
                }
                add(Field(idLabel, cellId))
            }
        }

        val rsrp = dbl("RSRP_dBm")
        val rsrq = dbl("RSRQ_dB")
        val sinr = dbl("SINR_dB")
        val rssi = dbl("RSSI_dBm")
        val metrics = buildList {
            if (rsrp != null) {
                val label = when (rat) {
                    Rat.NR -> "SS-RSRP"
                    Rat.WCDMA -> "RSCP"
                    else -> "RSRP"
                }
                val kind = if (rat == Rat.WCDMA) MetricKind.RSCP else MetricKind.RSRP
                add(Metric(label, kind, rat, rsrp, "dBm"))
            }
            if (rsrq != null) {
                val label = when (rat) {
                    Rat.NR -> "SS-RSRQ"
                    Rat.WCDMA -> "Ec/Io"
                    else -> "RSRQ"
                }
                val kind = if (rat == Rat.WCDMA) MetricKind.ECIO else MetricKind.RSRQ
                add(Metric(label, kind, rat, rsrq, "dB"))
            }
            if (sinr != null) {
                val label = if (rat == Rat.NR) "SS-SINR" else "SINR"
                add(Metric(label, MetricKind.SINR, rat, sinr, "dB"))
            }
            if (rssi != null) {
                add(Metric("RSSI", MetricKind.RSSI, rat, rssi, "dBm"))
            }
        }

        if (fields.isEmpty() && metrics.isEmpty()) return null
        val title = when (rat) {
            Rat.NR -> "NR serving cell"
            Rat.LTE -> "LTE serving cell"
            Rat.WCDMA -> "WCDMA serving cell"
            Rat.GSM -> "GSM serving cell"
        }
        return CellCard(title = title, rat = rat, fields = fields, metrics = metrics)
    }

    private fun buildScgCell(col: (String) -> String, dbl: (String) -> Double?): CellCard? {
        val band = col("SCG_Band")
        val channel = col("SCG_Channel")
        val bw = col("SCG_Bandwidth_MHz").takeIf { it.isNotEmpty() }?.let { "$it MHz" }
        val pci = col("SCG_PCI")
        val rsrp = dbl("SCG_RSRP_dBm")
        val rsrq = dbl("SCG_RSRQ_dB")
        val sinr = dbl("SCG_SINR_dB")
        if (band.isEmpty() && channel.isEmpty() && pci.isEmpty() && rsrp == null && rsrq == null && sinr == null) {
            return null
        }
        val fields = buildList {
            if (band.isNotEmpty()) add(Field("Band", band))
            if (channel.isNotEmpty()) add(Field("NARFCN", channel))
            if (bw != null) add(Field("Bandwidth", bw))
            if (pci.isNotEmpty()) add(Field("PCI", pci))
        }
        val metrics = buildList {
            if (rsrp != null) add(Metric("SS-RSRP", MetricKind.RSRP, Rat.NR, rsrp, "dBm"))
            if (rsrq != null) add(Metric("SS-RSRQ", MetricKind.RSRQ, Rat.NR, rsrq, "dB"))
            if (sinr != null) add(Metric("SS-SINR", MetricKind.SINR, Rat.NR, sinr, "dB"))
        }
        return CellCard(title = "NR SCG", rat = Rat.NR, fields = fields, metrics = metrics)
    }

    private fun buildPerCarrierGroups(
        mode: ServiceMode,
        lteSlots: List<Int>,
        nrSlots: List<Int>,
        col: (String) -> String,
        dbl: (String) -> Double?,
        integer: (String) -> Int?
    ): Pair<List<CarrierGroup>, CarrierGroup?> {
        val lteCarriers = ArrayList<Carrier>(lteSlots.size)
        for ((idx, slotNum) in lteSlots.withIndex()) {
            val p = "LTE${slotNum}_"
            val role = col("${p}Role")
            val band = col("${p}Band").ifEmpty { null }
            val earfcn = col("${p}EARFCN")
            val bw = dbl("${p}BW_MHz")
            val pci = integer("${p}PCI")
            val state = col("${p}State").ifEmpty { null }
            val rsrp = dbl("${p}RSRP_dBm")
            val rsrq = dbl("${p}RSRQ_dB")
            val sinr = dbl("${p}SINR_dB")
            val dlMbps = dbl("${p}DL_Mbps")
            val ulMbps = dbl("${p}UL_Mbps")
            val mcs = dbl("${p}MCS")
            val mod = col("${p}Mod").ifEmpty { null }
            val rbs = dbl("${p}RBs")
            val bler = dbl("${p}BLER_pct")
            val layers = dbl("${p}Layers")
            val rank = integer("${p}Rank")
            val ulMcs = dbl("${p}UL_MCS")
            val ulMod = col("${p}UL_Mod").ifEmpty { null }
            val ulRbs = dbl("${p}UL_RBs")
            val ulBler = dbl("${p}UL_BLER_pct")
            val ulPusch = dbl("${p}PUSCH_dBm")
            val ulPucch = dbl("${p}PUCCH_dBm")

            if (role.isEmpty() && band == null && earfcn.isEmpty() && pci == null && dlMbps == null) continue
            val hasDiag = dlMbps != null || ulMbps != null || mcs != null || mod != null ||
                rbs != null || bler != null || layers != null || rank != null ||
                ulMcs != null || ulMod != null || ulRbs != null || ulBler != null ||
                ulPusch != null || ulPucch != null
            val diagCarrier = if (hasDiag) {
                DiagCarrier(
                    slot = idx,
                    earfcn = earfcn.toLongOrNull(),
                    pci = pci,
                    band = band?.removePrefix("B")?.toIntOrNull(),
                    bandwidthMhz = bw,
                    state = when (state) {
                        "Active" -> 2
                        "Configured" -> 1
                        else -> null
                    },
                    rsrp = rsrp,
                    rsrq = rsrq,
                    sinr = sinr,
                    transportBlocks = 0,
                    mbps = dlMbps ?: 0.0,
                    ulMbps = ulMbps,
                    bler = bler,
                    mcs = mcs,
                    rbs = rbs,
                    modulation = mod,
                    rank = rank,
                    transmissionMode = null,
                    txAntennas = null,
                    rxAntennas = null,
                    layers = layers,
                    ulRbs = ulRbs,
                    ulMcs = ulMcs,
                    ulModulation = ulMod,
                    ulPower = ulPusch,
                    ulPucch = ulPucch,
                    ulBler = ulBler
                )
            } else null

            lteCarriers += Carrier(
                role = role.ifEmpty { if (idx == 0) "P" else "S$idx" },
                band = band,
                channel = earfcn,
                bandwidthMhz = bw,
                state = state,
                pci = pci,
                rsrp = rsrp,
                rsrq = rsrq,
                sinr = sinr,
                diag = diagCarrier
            )
        }

        val nrCarriers = ArrayList<Carrier>(nrSlots.size)
        for ((idx, slotNum) in nrSlots.withIndex()) {
            val p = "NR${slotNum}_"
            val role = col("${p}Role")
            val band = col("${p}Band").ifEmpty { null }
            val narfcn = col("${p}NARFCN")
            val bw = dbl("${p}BW_MHz")
            val scs = integer("${p}SCS_kHz")
            val pci = integer("${p}PCI")
            val state = col("${p}State").ifEmpty { null }
            val rsrp = dbl("${p}RSRP_dBm")
            val rsrq = dbl("${p}RSRQ_dB")
            val sinr = dbl("${p}SINR_dB")
            val csiSinr = dbl("${p}CSI_SINR_dB")
            val dlMbps = dbl("${p}DL_Mbps")
            val ulMbps = dbl("${p}UL_Mbps")
            val mcs = dbl("${p}MCS")
            val mod = col("${p}Mod").ifEmpty { null }
            val rbs = dbl("${p}RBs")
            val bler = dbl("${p}BLER_pct")
            val layers = dbl("${p}Layers")
            val cqi = integer("${p}CQI")
            val ri = integer("${p}RI")
            val ulMcs = dbl("${p}UL_MCS")
            val ulMod = col("${p}UL_Mod").ifEmpty { null }
            val ulRbs = dbl("${p}UL_RBs")
            val ulBler = dbl("${p}UL_BLER_pct")
            val ulPusch = dbl("${p}PUSCH_dBm")
            val ulPucch = dbl("${p}PUCCH_dBm")

            if (role.isEmpty() && band == null && narfcn.isEmpty() && pci == null && dlMbps == null) continue
            val hasDiag = dlMbps != null || ulMbps != null || mcs != null || mod != null ||
                rbs != null || bler != null || layers != null || cqi != null || ri != null ||
                csiSinr != null || ulMcs != null || ulMod != null || ulRbs != null ||
                ulBler != null || ulPusch != null || ulPucch != null
            val nrDiag = if (hasDiag) {
                DiagNrCarrier(
                    cc = idx,
                    pcell = idx == 0,
                    pci = pci ?: 0,
                    arfcn = narfcn.toLongOrNull() ?: 0L,
                    dlArfcn = null,
                    band = band?.removePrefix("n")?.toIntOrNull(),
                    bandwidthMhz = bw?.toInt(),
                    scsKhz = scs,
                    maxLayers = null,
                    rsrp = rsrp,
                    rsrq = rsrq,
                    sinr = sinr,
                    cqi = cqi,
                    ri = ri,
                    transportBlocks = 0,
                    mbps = dlMbps ?: 0.0,
                    ulMbps = ulMbps,
                    bler = bler,
                    mcs = mcs,
                    rbs = rbs,
                    layers = layers,
                    modulation = mod,
                    rxAntennas = null,
                    csiSinr = csiSinr,
                    ulRbs = ulRbs,
                    ulMcs = ulMcs,
                    ulModulation = ulMod,
                    ulPower = ulPusch,
                    ulPucch = ulPucch,
                    ulBler = ulBler
                )
            } else null

            nrCarriers += Carrier(
                role = role.ifEmpty { if (idx == 0) "P" else "S$idx" },
                band = band,
                channel = narfcn,
                bandwidthMhz = bw,
                state = state,
                pci = pci,
                rsrp = rsrp,
                rsrq = rsrq,
                sinr = sinr,
                nr = nrDiag
            )
        }

        val lteHasDiag = lteCarriers.any { it.diag != null }
        val nrHasDiag = nrCarriers.any { it.nr != null }
        val groups = buildList {
            if (lteCarriers.isNotEmpty()) {
                add(
                    CarrierGroup(
                        title = "LTE aggregation",
                        summary = "${lteCarriers.size}xCA",
                        carriers = lteCarriers,
                        table = true,
                        diag = lteHasDiag
                    )
                )
            }
            if (nrCarriers.isNotEmpty()) {
                add(
                    CarrierGroup(
                        title = "NR aggregation",
                        summary = "${nrCarriers.size}xCA",
                        carriers = nrCarriers,
                        table = true,
                        diag = nrHasDiag,
                        nrTable = true
                    )
                )
            }
        }

        val endc = if (mode == ServiceMode.NR_NSA && lteCarriers.isNotEmpty() && nrCarriers.isNotEmpty()) {
            val lteS = lteCarriers.drop(1)
            val nrS = nrCarriers.drop(1)
            CarrierGroup(
                title = "ENDC",
                summary = "",
                table = true,
                diag = lteHasDiag || nrHasDiag,
                endc = true,
                carriers = listOf(lteCarriers.first().copy(role = "MCG")) +
                    lteS.mapIndexed { i, c -> c.copy(role = "S${i + 1}") } +
                    nrCarriers.take(1).map { it.copy(role = "SCG") } +
                    nrS.mapIndexed { i, c -> c.copy(role = "S${lteS.size + i + 1}") }
            )
        } else null

        return groups to endc
    }

    /** Backwards-compatible fallback for older CSVs without `LTE1_*` / `NR1_*` columns. */
    private fun buildLegacyCarrierGroups(
        mode: ServiceMode,
        col: (String) -> String,
        dbl: (String) -> Double?,
        dlMbps: Double?,
        ulMbps: Double?
    ): Pair<List<CarrierGroup>, CarrierGroup?> {
        val caStr = col("CA_Carriers")
        val dlMcs = dbl("DL_MCS")
        val dlMod = col("DL_Modulation").ifEmpty { null }
        val dlRbs = dbl("DL_RBs")
        val dlBler = dbl("DL_BLER_pct")
        val dlLayers = dbl("DL_Layers")
        val ulMcs = dbl("UL_MCS")
        val ulMod = col("UL_Modulation").ifEmpty { null }
        val ulRbs = dbl("UL_RBs")
        val ulBler = dbl("UL_BLER_pct")
        val ulPusch = dbl("UL_PUSCH_dBm")
        val ulPucch = dbl("UL_PUCCH_dBm")
        val hasDiag = dlMbps != null || ulMbps != null || dlMcs != null || ulMcs != null || ulPusch != null

        val lteCarriers = ArrayList<Carrier>()
        val nrCarriers = ArrayList<Carrier>()
        if (caStr.isNotEmpty()) {
            val tokens = caStr.split("+").map { it.trim() }.filter { it.isNotEmpty() }
            for (tok in tokens) {
                val m = CA_TOKEN.matchEntire(tok)
                val bandLabel = m?.groupValues?.get(1)?.trim() ?: tok
                val bw = m?.groupValues?.get(2)?.toDoubleOrNull()
                if (bandLabel.startsWith("n", ignoreCase = true)) {
                    val idx = nrCarriers.size
                    val nrDiag = if (idx == 0 && hasDiag && (mode == ServiceMode.NR_SA || mode == ServiceMode.NR_NSA)) {
                        DiagNrCarrier(
                            cc = 0, pcell = true, pci = col("SCG_PCI").toIntOrNull() ?: col("PCI").toIntOrNull() ?: 0,
                            arfcn = col("SCG_Channel").toLongOrNull() ?: col("Channel").toLongOrNull() ?: 0L,
                            dlArfcn = null, band = bandLabel.removePrefix("n").toIntOrNull(),
                            bandwidthMhz = bw?.toInt(), scsKhz = null, maxLayers = null,
                            rsrp = dbl("SCG_RSRP_dBm") ?: dbl("RSRP_dBm"),
                            rsrq = dbl("SCG_RSRQ_dB") ?: dbl("RSRQ_dB"),
                            sinr = dbl("SCG_SINR_dB") ?: dbl("SINR_dB"),
                            cqi = null, ri = null, transportBlocks = 0,
                            mbps = dlMbps ?: 0.0, ulMbps = ulMbps,
                            bler = dlBler, mcs = dlMcs, rbs = dlRbs, layers = dlLayers,
                            modulation = dlMod, rxAntennas = null,
                            ulRbs = ulRbs, ulMcs = ulMcs, ulModulation = ulMod,
                            ulPower = ulPusch, ulPucch = ulPucch, ulBler = ulBler
                        )
                    } else null
                    nrCarriers += Carrier(
                        role = if (idx == 0) "P" else "S$idx", band = bandLabel,
                        channel = if (idx == 0) (col("SCG_Channel").ifEmpty { col("Channel") }) else "",
                        bandwidthMhz = bw, state = "Active",
                        pci = if (idx == 0) (col("SCG_PCI").toIntOrNull() ?: col("PCI").toIntOrNull()) else null,
                        rsrp = if (idx == 0) (dbl("SCG_RSRP_dBm") ?: dbl("RSRP_dBm")) else null,
                        rsrq = if (idx == 0) (dbl("SCG_RSRQ_dB") ?: dbl("RSRQ_dB")) else null,
                        sinr = if (idx == 0) (dbl("SCG_SINR_dB") ?: dbl("SINR_dB")) else null,
                        nr = nrDiag
                    )
                } else {
                    val idx = lteCarriers.size
                    val lteDiag = if (idx == 0 && hasDiag && mode != ServiceMode.NR_SA) {
                        DiagCarrier(
                            slot = 0, earfcn = col("Channel").toLongOrNull(), pci = col("PCI").toIntOrNull(),
                            band = bandLabel.removePrefix("B").toIntOrNull(), bandwidthMhz = bw, state = 2,
                            rsrp = dbl("RSRP_dBm"), rsrq = dbl("RSRQ_dB"), sinr = dbl("SINR_dB"),
                            transportBlocks = 0, mbps = dlMbps ?: 0.0, ulMbps = ulMbps,
                            bler = dlBler, mcs = dlMcs, rbs = dlRbs, modulation = dlMod,
                            rank = null, transmissionMode = null, txAntennas = null, rxAntennas = null,
                            layers = dlLayers, ulRbs = ulRbs, ulMcs = ulMcs, ulModulation = ulMod,
                            ulPower = ulPusch, ulPucch = ulPucch, ulBler = ulBler
                        )
                    } else null
                    lteCarriers += Carrier(
                        role = if (idx == 0) "P" else "S$idx", band = bandLabel,
                        channel = if (idx == 0) col("Channel") else "",
                        bandwidthMhz = bw, state = "Active",
                        pci = if (idx == 0) col("PCI").toIntOrNull() else null,
                        rsrp = if (idx == 0) dbl("RSRP_dBm") else null,
                        rsrq = if (idx == 0) dbl("RSRQ_dB") else null,
                        sinr = if (idx == 0) dbl("SINR_dB") else null,
                        diag = lteDiag
                    )
                }
            }
        }
        val groups = buildList {
            if (lteCarriers.isNotEmpty()) {
                add(CarrierGroup("LTE aggregation", "${lteCarriers.size}xCA", lteCarriers, table = true, diag = hasDiag && mode != ServiceMode.NR_SA))
            }
            if (nrCarriers.isNotEmpty()) {
                add(CarrierGroup("NR aggregation", "${nrCarriers.size}xCA", nrCarriers, table = true, diag = hasDiag, nrTable = true))
            }
        }
        return groups to null
    }

    /** RFC 4180 CSV parser supporting quoted fields, embedded commas, and doubled quotes. */
    internal fun parseCsv(text: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var inQuotes = false
        var i = 0
        val n = text.length
        while (i < n) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < n && text[i + 1] == '"') {
                        cell.append('"')
                        i += 2
                        continue
                    } else {
                        inQuotes = false
                    }
                } else {
                    cell.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        row.add(cell.toString())
                        cell.setLength(0)
                    }
                    '\r' -> {
                        row.add(cell.toString())
                        cell.setLength(0)
                        rows.add(row)
                        row = ArrayList()
                        if (i + 1 < n && text[i + 1] == '\n') i++
                    }
                    '\n' -> {
                        row.add(cell.toString())
                        cell.setLength(0)
                        rows.add(row)
                        row = ArrayList()
                    }
                    else -> cell.append(ch)
                }
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) {
            row.add(cell.toString())
            rows.add(row)
        }
        return rows
    }
}

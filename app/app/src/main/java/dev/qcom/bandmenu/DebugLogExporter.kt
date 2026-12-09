package dev.qcom.bandmenu

import android.content.Context
import android.os.Build
import dev.qcom.bandmenu.network.NetworkMonitor
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Builds a self-contained `.txt` debug report covering app/device info,
 * current modem & band/cell-lock state, latest QMI/DIAG monitoring snapshot,
 * native daemon & DIAG helper stderr logs, and the in-app [AppLog] buffer.
 */
object DebugLogExporter {

    private const val MAX_STDERR_BYTES = 32 * 1024

    fun defaultFileName(now: Date = Date()): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)
        return "qbm-debug-$stamp.txt"
    }

    fun build(
        context: Context,
        daemonManager: DaemonManager,
        networkMonitor: NetworkMonitor,
        diagClient: dev.qcom.bandmenu.network.DiagClient,
        modemState: ModemState?,
        earfcnOnlyLocks: Map<Int, Int>,
        activeDataSlot: Int?
    ): String {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date())
        val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else "n/a"
        val deviceHeader = buildString {
            appendLine("App: QBM ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) ${BuildConfig.APPLICATION_ID}")
            appendLine("Time: $now")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE} / ${Build.PRODUCT})")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), SoC: $soc, ABI: ${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}")
            appendLine("Daemon: ready=${daemonManager.isReady.value}, launchError=${daemonManager.launchError.value ?: "none"}")
            val net = networkMonitor.state.value
            appendLine("NetworkMonitor: sim=${net.sim}, diagEnabled=${net.diagEnabled}, diagError=${net.diagError ?: "none"}, error=${net.error ?: "none"}")
            appendLine("ActiveDataSlot: ${activeDataSlot?.let { "SIM ${it + 1}" } ?: "unknown"}")
        }.trimEnd()

        val stateSummary = formatModemState(modemState, earfcnOnlyLocks)
        val netSummary = formatNetworkSummary(networkMonitor.state.value, diagClient.lastStatsJson?.toString())
        val daemonStderr = readTail(File(context.cacheDir, "daemon_stderr.log"))
        val diagStderr = readTail(File(context.cacheDir, "diagd_stderr.log"))
        val appLog = AppLog.text()

        return formatReport(
            deviceHeader = deviceHeader,
            modemSummary = stateSummary,
            networkSummary = netSummary,
            daemonStderr = daemonStderr,
            diagStderr = diagStderr,
            appLog = appLog
        )
    }

    internal fun formatReport(
        deviceHeader: String,
        modemSummary: String,
        networkSummary: String,
        daemonStderr: String?,
        diagStderr: String?,
        appLog: String
    ): String = buildString {
        appendLine("=== QBM Debug Log ===")
        appendLine(deviceHeader)
        appendLine()
        appendLine("=== Modem State ===")
        appendLine(modemSummary)
        appendLine()
        appendLine("=== Latest Network / DIAG Snapshot ===")
        appendLine(networkSummary)
        if (!daemonStderr.isNullOrBlank()) {
            appendLine()
            appendLine("=== qcom-bandlockd stderr ===")
            appendLine(daemonStderr.trimEnd())
        }
        if (!diagStderr.isNullOrBlank()) {
            appendLine()
            appendLine("=== qbm-diagd stderr ===")
            appendLine(diagStderr.trimEnd())
        }
        appendLine()
        appendLine("=== App Log ===")
        appendLine(appLog.ifBlank { "(empty)" })
    }

    internal fun formatModemState(state: ModemState?, earfcnOnlyLocks: Map<Int, Int>): String {
        if (state == null) return "(not initialized)"
        return buildString {
            appendLine("SIM1: status=${state.sim1Status}, available=${state.sim1Available}")
            appendLine("SIM2: status=${state.sim2Status}, available=${state.sim2Available}")
            appendLine("NR independent lock supported: ${state.nrIndependentSupported}")
            appendLine(
                "Hardware bands: GSM=${state.hardware.gsm.size}, WCDMA=${state.hardware.wcdma.size}, " +
                    "LTE=${state.hardware.lte.size}, NR=${state.hardware.nr.size}"
            )
            appendLine(formatSim("SIM1", state.sim1, state.sim1CellLock, state.sim1PlmnLock, earfcnOnlyLocks[1]))
            if (state.sim2Available) {
                appendLine(formatSim("SIM2", state.sim2, state.sim2CellLock, state.sim2PlmnLock, earfcnOnlyLocks[2]))
            }
        }.trimEnd()
    }

    private fun formatSim(
        label: String,
        s: SimState,
        cl: CellLockState,
        plmn: PlmnLockState,
        earfcnOnly: Int?
    ): String = buildString {
        append("$label: RAT=${s.ratMask.joinToString(",") { it.name }}")
        append(" nrMode=${s.nrMode}")
        if (s.usageMode != UsageMode.UNKNOWN) append(" usage=${s.usageMode}")
        append(" bands(G=${s.gsmBands.size},W=${s.wcdmaBands.size},L=${s.lteBands.size},NSA=${s.nrNsaBands.size},SA=${s.nrSaBands.size})")
        if (cl.lte.valid && cl.lte.locks.isNotEmpty()) {
            append(" lteLock=${cl.lte.locks.joinToString(",") { "${it.earfcn}:${it.pci}" }}")
        }
        if (cl.nr.valid && cl.nr.type != "none") {
            append(" nrLock=${cl.nr.type}")
            cl.nr.pciLock?.let { append("(arfcn=${it.arfcn},pci=${it.pci},scs=${it.scsKhz},bands=${it.bands})") }
            cl.nr.arfcnLock?.takeIf { it.isNotEmpty() }?.let { list ->
                append("(arfcn=${list.joinToString(",") { "${it.arfcn}@${it.scsKhz}" }})")
            }
        }
        if (earfcnOnly != null) append(" earfcnOnlyEfs=$earfcnOnly")
        if (plmn.valid && plmn.mode == "manual") {
            val lp = plmn.lockedPlmn
            val plmnStr = if (lp != null) "${lp.mcc}-${lp.mncDisplay}" else "${plmn.mcc}-${plmn.mnc}"
            append(" plmnLock=$plmnStr")
        }
    }

    private fun formatNetworkSummary(net: NetworkMonitor.State, lastDiagJson: String?): String = buildString {
        if (net.lastBySim.isEmpty()) {
            appendLine("(no network readings yet)")
        } else {
            net.lastBySim.toSortedMap().forEach { (sim, reading) ->
                val snap = reading.snapshot
                appendLine(
                    "SIM$sim: mode=${snap.mode} (${snap.modeLabel}), plmn=${snap.plmn?.let { "${it.mcc}-${it.mnc}" } ?: "-"}, " +
                        "operator=${reading.operatorName ?: "-"}, failedReads=${snap.failedReads}"
                )
                snap.cells.forEach { card ->
                    val fields = card.fields.take(6).joinToString(", ") { "${it.label}=${it.value}" }
                    appendLine("  ${card.title}: $fields")
                }
            }
        }
        if (!lastDiagJson.isNullOrBlank()) {
            appendLine("Last DIAG JSON: $lastDiagJson")
        }
    }.trimEnd()

    internal fun readTail(file: File): String? {
        if (!file.exists() || !file.isFile) return null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val len = raf.length()
                if (len <= 0L) return null
                val truncated = len > MAX_STDERR_BYTES
                val toRead = minOf(len, MAX_STDERR_BYTES.toLong()).toInt()
                if (truncated) raf.seek(len - toRead)
                val buf = ByteArray(toRead)
                var offset = 0
                while (offset < toRead) {
                    val n = raf.read(buf, offset, toRead - offset)
                    if (n <= 0) break
                    offset += n
                }
                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(CodingErrorAction.REPLACE)
                val text = decoder.decode(ByteBuffer.wrap(buf, 0, offset)).toString()
                if (truncated) "...(truncated)...\n$text" else text
            }
        } catch (e: Exception) {
            "(failed to read ${file.name}: ${e.message})"
        }
    }
}

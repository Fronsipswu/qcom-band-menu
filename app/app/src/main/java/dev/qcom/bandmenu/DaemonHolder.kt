package dev.qcom.bandmenu

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.qcom.bandmenu.network.DiagClient
import dev.qcom.bandmenu.network.NetworkMonitor
import dev.qcom.bandmenu.network.ReplayRecorder
import dev.qcom.bandmenu.network.SimSlotStatus
import dev.qcom.bandmenu.ui.CellLockResult
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex

/**
 * Owns the [DaemonManager] and loaded [ModemState] across activity recreation
 * (configuration changes), so the daemon, its socket, and the queried modem
 * state survive instead of being reset and re-initialized.
 * Cleared only when the activity really finishes.
 */
class DaemonHolder(val daemonManager: DaemonManager, val diagClient: DiagClient, replayDir: File) : ViewModel() {
    val scope: CoroutineScope get() = viewModelScope

    /** Serializes multi-request modem sequences (SIM select + commands). Lives
     *  here, not in the composition, so an operation still running in a
     *  destroyed activity and the new activity's init can never interleave. */
    val modemLock = Mutex()

    /** Network page poller; here so a configuration change keeps one poller. */
    val networkMonitor = NetworkMonitor(daemonManager, diagClient, viewModelScope, ReplayRecorder(replayDir))

    val modemState = mutableStateOf<ModemState?>(null)
    val isLoading = mutableStateOf(true)
    val showRootDenied = mutableStateOf(false)
    val showErrorDialog = mutableStateOf(false)
    val errorTitle = mutableStateOf("")
    val errorMessage = mutableStateOf("")
    val snackbarMessage = mutableStateOf<String?>(null)
    val snackbarIsError = mutableStateOf(false)
    /** A partial success (yellow), e.g. bands applied but not the NR mode; reset once shown. */
    val snackbarIsWarning = mutableStateOf(false)
    val refreshingSlots = mutableStateOf(emptySet<Int>())
    val refreshKey0 = mutableIntStateOf(0)
    val refreshKey1 = mutableIntStateOf(0)
    val cellLockResult = mutableStateOf<CellLockResult?>(null)
    /** The EARFCN-only lock (EFS) per SIM: its EARFCN; absent = none or not read yet. */
    val earfcnOnlyLocks = mutableStateOf<Map<Int, Int>>(emptyMap())
    val cellLockRefreshing = mutableStateOf(false)
    val cellLockRefreshKey = mutableIntStateOf(0)
    val cellLockSelectedSim = mutableIntStateOf(0)
    val nrIndependentSupported = mutableStateOf<Boolean?>(null)
    /** Slots whose modem rejected an NR mode change (the X55 reports the
     *  mode but can't set it): that SIM's Bands page NR mode row becomes read-only. */
    val nrModeRejectedSlots = mutableStateOf<Set<Int>>(emptySet())
    /** True while a Bands Apply operation is queued/running (prevents double-tap queues). */
    val applyInFlight = mutableStateOf(false)
    val initGeneration = mutableIntStateOf(0)
    val sim2BindRetries = mutableIntStateOf(0)
    val simLabels = mutableStateOf(listOf("SIM 1", "SIM 2"))
    /** Default mobile-data SIM slot (0 = SIM 1, 1 = SIM 2, null = unknown). */
    val activeDataSlot = mutableStateOf<Int?>(null)
    /** Slots powered down via QBM whose UIM status dropped to NO_SIM (Android 10 fallback). */
    val poweredOffByApp = mutableStateOf<Set<Int>>(emptySet())
    var dataSlotVerifyJob: Job? = null
    var loadedSimLabelsKey: Triple<SimSlotStatus, SimSlotStatus, Boolean>? = null
    var initInFlight = false
    /** A re-init was requested (a SIM enabled, or SIM 2's status flipped) while
     *  one is already running; the next effect keying runs it. */
    var reinitPending = false

    override fun onCleared() {
        // Off the main thread: stopBlocking() waits briefly for any in-flight
        // request, sends shutdown and kills our owned daemon PID. A no-op if
        // Back already stopped it. Both stops run independently so a failure in
        // one never skips stopping the other.
        Thread {
            runCatching { networkMonitor.stopDiagBlocking() }
                .onFailure { AppLog.w("QcomBand", "onCleared: stopDiagBlocking failed", it) }
            runCatching { daemonManager.stopBlocking() }
                .onFailure { AppLog.w("QcomBand", "onCleared: stopBlocking failed", it) }
        }.start()
    }
}

package dev.qcom.bandmenu

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.compose.runtime.mutableStateOf
import com.topjohnwu.superuser.Shell
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException

class DaemonManager(private val context: Context) {

    companion object {
        private const val TAG = "QcomBand"
        private const val BINARY_NAME = "qcom-bandlockd"
        private const val SOCKET_NAME = "qcom_bandlockd"
        private const val EXPECTED_DAEMON_VERSION = "5.0.1"
        private const val AUTH_PREFS = "daemon_auth"
        private const val AUTH_TOKEN_KEY = "token"
        private const val AUTH_TOKEN_FILE = "auth_token"
        private val POLLING_CMDS = setOf("nas_read")
    }

    var isReady = mutableStateOf(false)
        private set

    @Volatile
    var hasConnectedOnce = false
        private set

    var isRootDenied = mutableStateOf(false)
        private set

    var launchError = mutableStateOf<String?>(null)
        private set

    @Volatile
    private var socket: LocalSocket? = null
    @Volatile
    private var writer: BufferedWriter? = null
    @Volatile
    private var reader: BufferedReader? = null
    private var requestId = 0

    @Volatile
    private var consecutiveFailures = 0

    @Volatile
    private var connectedDaemonVersion: String? = null

    /** F3: true when the last tryConnect() reached a socket that spoke JSON but
     *  could not prove it was our daemon (missing/wrong "auth"). Used to avoid
     *  tripping the SELinux permissive fallback for a hostile squatter. */
    @Volatile
    private var lastConnectAuthFailure = false

    /** F3: true when a socket actually accepted our connect() during this
     *  launch attempt but never produced an authenticated response (closed,
     *  timed out, non-JSON, or auth mismatch). Set once and never reset per
     *  retry; reset only at the start of launchAndConnect. A hostile squatter
     *  must not be able to force the SELinux permissive fallback, so the
     *  fallback runs only when nothing accepted the connection at all. */
    @Volatile
    private var socketPeerUnauthenticated = false

    /** F3: stable 128-bit shared token, generated once and reused across
     *  restarts (persisted in app-private SharedPreferences). */
    private val token: String by lazy { loadOrCreateToken() }

    @Volatile
    var onConnectionEvent: ((Boolean) -> Unit)? = null

    // Launch callbacks are re-bound by every start() call, so an activity
    // recreated while a launch is in flight still gets the outcome, and
    // retry() reports failures through the same UI as the first attempt.
    @Volatile
    private var onDenied: () -> Unit = {}
    @Volatile
    private var onLaunchFailed: (String) -> Unit = {}

    @Volatile
    private var launching = false

    @Volatile
    private var stopped = false

    @Volatile
    private var sessionGen = 0

    private fun isAborted(gen: Int): Boolean = stopped || sessionGen != gen

    /** Cleanup for a launch that was aborted. After stop() nothing else owns
     *  the daemon or the socket, so what this launch may have started goes.
     *  Superseded by a newer session (stop then start again), it leaves both
     *  alone: the socket and the daemon's process name are shared, and the new
     *  session reuses a running daemon of the right version. */
    private fun abandon() {
        if (!stopped) return
        disconnect()
        Shell.cmd(killCmd).exec()
    }

    /** Kills any running daemon by exact process name (not a command-line
     *  substring match, which could hit unrelated processes). */
    private val killCmd = "pkill -9 -x $BINARY_NAME 2>/dev/null; true"

    /** The token must never reach logcat. */
    private fun redact(s: String): String = s.replace(token, "<token>")

    private fun loadOrCreateToken(): String {
        val prefs = context.getSharedPreferences(AUTH_PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(AUTH_TOKEN_KEY, null)
        if (existing != null && DaemonAuth.isValidToken(existing)) return existing
        val created = DaemonAuth.newToken()
        prefs.edit().putString(AUTH_TOKEN_KEY, created).apply()
        return created
    }

    /** Writes the token to an owner-only file in filesDir and returns it, for
     *  passing to the daemon as `-tokenfile`. */
    private fun writeTokenFile(): File {
        val f = File(context.filesDir, AUTH_TOKEN_FILE)
        // Owner-only read; leave owner write in place so the next launch can
        // rewrite it (the daemon runs as root and can read it regardless).
        f.writeText(token)
        f.setReadable(true, true)
        return f
    }

    /** Starts (or adopts) the daemon. Only re-binds the callbacks when a
     *  launch is already in flight or a connection exists, e.g. after the
     *  activity was recreated by a configuration change. */
    fun start(onDenied: () -> Unit, onLaunchFailed: (String) -> Unit = {}) {
        this.onDenied = onDenied
        this.onLaunchFailed = onLaunchFailed
        if (launching || socket != null) {
            AppLog.d(TAG, "start: already launching/connected, callbacks re-bound")
            return
        }
        launch()
    }

    private fun launch() {
        AppLog.d(TAG, "start: requesting shell...")
        val gen = ++sessionGen
        launching = true
        stopped = false
        launchError.value = null
        Shell.getShell { shell ->
            if (isAborted(gen)) {
                launching = false
                return@getShell
            }
            AppLog.d(TAG, "start: shell obtained, isRoot=${shell.isRoot}, status=${shell.status}")
            if (shell.isRoot) {
                Thread {
                    try {
                        launchAndConnect(gen) { msg -> onLaunchFailed(msg) }
                    } catch (t: Throwable) {
                        if (!isAborted(gen)) {
                            AppLog.e(TAG, "start: launchAndConnect crashed", t)
                            val msg = "Daemon launch failed: ${t.message ?: t.javaClass.simpleName}"
                            launchError.value = msg
                            Handler(Looper.getMainLooper()).post {
                                if (!isAborted(gen)) {
                                    isReady.value = false
                                    onLaunchFailed(msg)
                                }
                            }
                        }
                    } finally {
                        if (sessionGen == gen) {
                            launching = false
                        }
                    }
                }.start()
            } else {
                AppLog.e(TAG, "start: root denied")
                if (sessionGen == gen) {
                    launching = false
                }
                Handler(Looper.getMainLooper()).post {
                    if (!isAborted(gen)) {
                        isRootDenied.value = true
                        onDenied()
                    }
                }
            }
        }
    }

    private fun launchAndConnect(gen: Int, onLaunchFailed: (String) -> Unit) {
        if (isAborted(gen)) return
        // F3: reset the per-launch auth signals once here (never per retry), so
        // a squatter that accepts then drops/closes cannot clear its own trace.
        lastConnectAuthFailure = false
        socketPeerUnauthenticated = false
        // Try connecting to an existing daemon first — avoids ETXTBSY when
        // overwriting a binary that's still being executed by a running daemon.
        AppLog.i(TAG, "launchAndConnect: trying existing daemon...")
        if (tryConnect()) {
            if (isAborted(gen)) {
                abandon()
                return
            }
            if (connectedDaemonVersion == EXPECTED_DAEMON_VERSION) {
                AppLog.i(TAG, "launchAndConnect: connected to existing daemon (v$connectedDaemonVersion)")
                hasConnectedOnce = true
                Handler(Looper.getMainLooper()).post {
                    if (!isAborted(gen)) isReady.value = true
                }
                return
            }
            AppLog.i(TAG, "launchAndConnect: existing daemon v$connectedDaemonVersion != expected v$EXPECTED_DAEMON_VERSION, redeploying")
            try { socket?.close() } catch (_: Exception) {}
            socket = null
            writer = null
            reader = null
        }
        if (isAborted(gen)) return
        AppLog.i(TAG, "launchAndConnect: no existing daemon, starting fresh")

        // No existing daemon reachable — kill any stale process before copying.
        // Use SIGKILL (-9) since the daemon may not handle SIGTERM. No fixed
        // sleep: copyBinary() retries while a dying daemon still holds the file
        // busy, so the usual cold start (nothing running) does not wait at all.
        Shell.cmd(killCmd).exec()
        if (isAborted(gen)) return

        try {
            val destFile = File(context.filesDir, BINARY_NAME)
            copyBinary(destFile, gen)
            destFile.setExecutable(true)
            AppLog.i(TAG, "launchAndConnect: binary copied, size=${destFile.length()}")
        } catch (e: Exception) {
            if (isAborted(gen)) return
            AppLog.e(TAG, "launchAndConnect: failed to copy binary", e)
            val msg = "Failed to copy daemon binary: ${e.message}"
            launchError.value = msg
            Handler(Looper.getMainLooper()).post {
                if (!isAborted(gen)) {
                    isReady.value = false
                    onLaunchFailed(msg)
                }
            }
            return
        }

        if (isAborted(gen)) return
        val uid = Process.myUid()
        val path = File(context.filesDir, BINARY_NAME).absolutePath
        // F3: hand the daemon our shared token via an owner-only file.
        val tokenPath = writeTokenFile().absolutePath
        val stderrFile = File(context.cacheDir, "daemon_stderr.log")
        if (stderrFile.exists()) stderrFile.delete()
        AppLog.i(TAG, "launchAndConnect: launching daemon: $path -uid $uid -tokenfile <file>")
        // </dev/null prevents the daemon from inheriting the shell's stdin,
        // which would cause exec() to block waiting for the pipe to close.
        Shell.cmd("setsid '$path' -uid $uid -tokenfile '$tokenPath' </dev/null >/dev/null 2>'${stderrFile.absolutePath}' &").exec()
        AppLog.i(TAG, "launchAndConnect: daemon launch command returned")
        if (isAborted(gen)) {
            abandon()
            return
        }

        for (i in 1..12) {
            Thread.sleep(250)
            if (isAborted(gen)) {
                abandon()
                return
            }
            if (tryConnect()) {
                if (isAborted(gen)) {
                    abandon()
                    return
                }
                AppLog.i(TAG, "launchAndConnect: connected after ${(i * 250)}ms")
                hasConnectedOnce = true
                Handler(Looper.getMainLooper()).post {
                    if (!isAborted(gen)) isReady.value = true
                }
                return
            }
        }

        if (isAborted(gen)) return
        AppLog.e(TAG, "launchAndConnect: failed to connect after 3s")

        // Usually the root solution's policy denies apps connectto on a root
        // socket (connect() "Permission denied"). Add only that rule before
        // touching enforcement, which some kernels can't change at all
        // (setenforce 0 fails on stock OnePlus). A squatter gains nothing from
        // it: the token check still refuses it.
        if (RootSocketRule.allow(TAG)) {
            for (i in 1..8) {
                Thread.sleep(250)
                if (isAborted(gen)) {
                    abandon()
                    return
                }
                if (tryConnect()) {
                    if (isAborted(gen)) {
                        abandon()
                        return
                    }
                    AppLog.i(TAG, "launchAndConnect: connected after the connectto rule (${i * 250}ms)")
                    hasConnectedOnce = true
                    Handler(Looper.getMainLooper()).post {
                        if (!isAborted(gen)) isReady.value = true
                    }
                    return
                }
            }
            AppLog.e(TAG, "launchAndConnect: still failed after the connectto rule")
        }
        if (isAborted(gen)) return

        if (lastConnectAuthFailure || socketPeerUnauthenticated) {
            // F3: something answered on the socket but could not prove it is
            // our daemon (or accepted then closed/timed out). Never trip
            // SELinux permissive for a squatter — only a launch where nothing
            // accepted the connection at all may use the fallback.
            val msg = "Another process is listening on the daemon socket but did " +
                "not authenticate. Refusing to continue (SELinux left enforcing)."
            AppLog.e(TAG, "launchAndConnect: $msg")
            launchError.value = msg
            Handler(Looper.getMainLooper()).post {
                if (!isAborted(gen)) {
                    isReady.value = false
                    onLaunchFailed(msg)
                }
            }
            return
        }

        AppLog.e(TAG, "launchAndConnect: trying SELinux fallback...")

        val selinuxMode = Shell.cmd("getenforce").exec().out.firstOrNull()?.trim() ?: ""
        if (selinuxMode.equals("Enforcing", ignoreCase = true)) {
            AppLog.i(TAG, "launchAndConnect: SELinux is Enforcing, trying permissive...")
            // F2: whatever happens below — success, exception, or falling
            // through — enforcement is restored exactly once, and only if we
            // were the ones who turned it off.
            var permissiveSet = false
            try {
                val rc0 = Shell.cmd("setenforce 0").exec()
                permissiveSet = (rc0.code == 0)
                if (!permissiveSet) {
                    AppLog.e(TAG, "launchAndConnect: setenforce 0 failed (exit=${rc0.code}), skipping permissive relaunch")
                } else {
                if (stderrFile.exists()) stderrFile.delete()
                Shell.cmd("setsid '$path' -uid $uid -tokenfile '$tokenPath' </dev/null >/dev/null 2>'${stderrFile.absolutePath}' &").exec()

                for (i in 1..20) {
                    Thread.sleep(250)
                    if (isAborted(gen)) {
                        abandon()
                        return
                    }
                    if (tryConnect()) {
                        if (isAborted(gen)) {
                            abandon()
                            return
                        }
                        AppLog.i(TAG, "launchAndConnect: connected after SELinux permissive (${i * 250}ms)")
                        hasConnectedOnce = true
                        Handler(Looper.getMainLooper()).post {
                            if (!isAborted(gen)) isReady.value = true
                        }
                        return
                    }
                }

                AppLog.e(TAG, "launchAndConnect: still failed after SELinux permissive")
                }
            } finally {
                if (permissiveSet) {
                    val rc = Shell.cmd("setenforce 1").exec()
                    AppLog.i(TAG, "launchAndConnect: SELinux restored to Enforcing (exit=${rc.code})")
                }
            }
        }

        if (isAborted(gen)) return
        AppLog.e(TAG, "launchAndConnect: failed to connect")
        val stderr = if (stderrFile.exists()) stderrFile.readText().trim() else ""
        val msg = if (stderr.isNotEmpty()) {
            "Daemon failed to start. stderr:\n$stderr"
        } else {
            "Daemon failed to start (no stderr output)"
        }
        launchError.value = msg
        if (stderrFile.exists()) stderrFile.delete()
        Handler(Looper.getMainLooper()).post {
            if (!isAborted(gen)) {
                isReady.value = false
                onLaunchFailed(msg)
            }
        }
    }

    /** Copies the bundled daemon binary. A daemon that was just killed can
     *  keep the old file busy (ETXTBSY) for a moment, so retry briefly
     *  (max ~2 s) rather than sleeping before every launch. */
    private fun copyBinary(dest: File, gen: Int) {
        var attempt = 0
        while (true) {
            if (isAborted(gen)) throw IOException("Launch aborted")
            try {
                context.assets.open(BINARY_NAME).use { input ->
                    dest.outputStream().use { output -> input.copyTo(output) }
                }
                return
            } catch (e: IOException) {
                if (isAborted(gen) || ++attempt >= 40) throw e
                Thread.sleep(50)
            }
        }
    }

    private fun tryConnect(): Boolean {
        val s = LocalSocket()
        // F3: do NOT reset the launch-level auth flags here — a squatter must
        // not be able to clear its own trace by failing a later retry. They are
        // reset once per launch in launchAndConnect().
        var connected = false
        return try {
            val addr = LocalSocketAddress(SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT)
            AppLog.i(TAG, "tryConnect: connecting to abstract '$SOCKET_NAME'...")
            // NOTE: connect(addr, timeout) throws UnsupportedOperationException on some
            // Android versions for abstract namespace sockets. Use the no-timeout
            // overload instead. The retry loop in launchAndConnect handles the
            // case where the daemon isn't ready yet.
            s.connect(addr)
            // F3: from here on the socket accepted us; any failure below means
            // a peer answered but did not authenticate as our daemon.
            connected = true
            AppLog.i(TAG, "tryConnect: connected, setting up streams")
            s.soTimeout = 5000
            socket = s
            writer = s.outputStream.bufferedWriter()
            reader = s.inputStream.bufferedReader()
            // Verify the connection is truly usable: send a query and read
            // the response. A stale daemon with a different -uid will accept
            // the TCP connection then immediately close it (UID mismatch),
            // so a bare connect() is not sufficient.
            val probe = JsonRequestBuilder.query()
            probe.put("id", ++requestId)
            probe.put("token", token)
            val reqStr = probe.toString()
            AppLog.d(TAG, "tryConnect: sending probe: ${redact(reqStr)}")
            writer!!.write(reqStr)
            writer!!.write("\n")
            writer!!.flush()
            AppLog.i(TAG, "tryConnect: probe sent, waiting for response...")
            val line = reader!!.readLine()
            if (line == null) {
                AppLog.i(TAG, "tryConnect: probe failed (connection closed by daemon)")
                throw IOException("Daemon closed connection (uid mismatch?)")
            }
            AppLog.i(TAG, "tryConnect: probe response (${line.length} chars)")
            // Parse to verify it's valid JSON
            val resp = JSONObject(line)
            // F3: only trust a peer that echoes our token back. A squatter on
            // the abstract socket cannot, so it must not be adopted.
            val respAuth = resp.optString("auth", "")
            if (respAuth != token) {
                lastConnectAuthFailure = true
                throw IOException("Daemon did not authenticate (auth mismatch)")
            }
            connectedDaemonVersion = resp.optString("version", "")
            // Connection is good — upgrade to full 15s timeout
            s.soTimeout = 15000
            if (consecutiveFailures >= 3) {
                onConnectionEvent?.invoke(true)
            }
            consecutiveFailures = 0
            true
        } catch (e: Exception) {
            AppLog.i(TAG, "tryConnect: failed: ${e.javaClass.name}: ${e.message}")
            if (connected) socketPeerUnauthenticated = true
            try { s.close() } catch (_: Exception) {}
            socket = null
            writer = null
            reader = null
            false
        }
    }

    /**
     * Attempts to reconnect to the daemon. On success, sends a query to resync
     * state (per spec §3). Returns true if reconnected and resynced.
     */
    @Synchronized
    fun reconnect(): Boolean {
        if (stopped) return false
        AppLog.d(TAG, "reconnect")
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        writer = null
        reader = null
        return if (tryConnect()) {
            hasConnectedOnce = true
            isReady.value = true
            // Resync by sending a query
            try {
                sendRequest(JsonRequestBuilder.query())
                true
            } catch (e: Exception) {
                AppLog.w(TAG, "reconnect: query after reconnect failed", e)
                try { socket?.close() } catch (_: Exception) {}
                socket = null
                writer = null
                reader = null
                isReady.value = false
                false
            }
        } else {
            isReady.value = false
            false
        }
    }

    @Synchronized
    fun sendRequest(request: JSONObject): JSONObject {
        val id = ++requestId
        request.put("id", id)
        // F3: every request carries the shared token centrally.
        request.put("token", token)

        // C1: Attempt reconnect if writer/reader is null
        if (writer == null || reader == null) {
            if (!reconnect()) {
                consecutiveFailures++
                if (consecutiveFailures == 3) {
                    onConnectionEvent?.invoke(false)
                }
                throw IOException("Not connected")
            }
        }

        val w = writer ?: throw IOException("Not connected")
        val r = reader ?: throw IOException("Not connected")

        val reqStr = request.toString()
        val cmdName = request.optString("cmd")
        // Once-a-second Network page reads stay logcat-only so they don't push
        // startup, band-lock, and cell-lock logs out of the in-app buffer.
        val keepInApp = cmdName !in POLLING_CMDS
        AppLog.d(TAG, "sendRequest: ${redact(reqStr)}", keep = keepInApp)
        try {
            w.write(reqStr)
            w.write("\n")
            w.flush()
        } catch (e: IOException) {
            disconnect()
            throw e
        }

        val responseLine = try {
            r.readLine()
        } catch (e: IOException) {
            disconnect()
            throw e
        }

        if (responseLine == null) {
            disconnect()
            throw IOException("Connection closed")
        }

        AppLog.d(TAG, "sendRequest: response: ${redact(responseLine)}", keep = keepInApp)

        // I4: Catch malformed JSON, treat as connection error
        val resp = try {
            JSONObject(responseLine)
        } catch (e: JSONException) {
            AppLog.w(TAG, "sendRequest: malformed JSON: ${redact(responseLine)}", e)
            disconnect()
            throw IOException("Malformed JSON response: ${redact(responseLine)}")
        }

        if (!resp.optBoolean("ok", true)) {
            val errObj = resp.optJSONObject("error")
            AppLog.w(TAG, "sendRequest[$cmdName]: not ok (${errObj ?: "no error object"})")
        }

        // M9: Verify response id matches request id
        val respId = resp.optInt("id", -1)
        if (respId != id) {
            AppLog.w(TAG, "sendRequest: id mismatch (expected $id, got $respId)")
        }

        if (consecutiveFailures >= 3) {
            onConnectionEvent?.invoke(true)
        }
        consecutiveFailures = 0
        return resp
    }

    /**
     * Tears down the connection and resets state. Called from within
     * sendRequest (which holds the lock) when an I/O error occurs.
     */
    private fun disconnect() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        writer = null
        reader = null
        isReady.value = false
    }

    fun query(): JSONObject = sendRequest(JsonRequestBuilder.query())
    fun refresh(): JSONObject = sendRequest(JsonRequestBuilder.refresh())
    fun simSet(sim: Int): JSONObject = sendRequest(JsonRequestBuilder.simSet(sim))
    fun nasRead(sim: Int, reads: List<String>): JSONObject = sendRequest(JsonRequestBuilder.nasRead(sim, reads))
    fun uimCardStatus(): JSONObject = sendRequest(JsonRequestBuilder.uimCardStatus())
    fun ratSet(rats: Set<RatType>): JSONObject = sendRequest(JsonRequestBuilder.ratSet(rats))
    fun gsmSet(bands: Set<Int>): JSONObject = sendRequest(JsonRequestBuilder.gsmSet(bands))
    fun wcdmaSet(bands: Set<Int>): JSONObject = sendRequest(JsonRequestBuilder.wcdmaSet(bands))
    fun lteSet(bands: Set<Int>): JSONObject = sendRequest(JsonRequestBuilder.lteSet(bands))
    fun nrSaSet(bands: Set<Int>): JSONObject = sendRequest(JsonRequestBuilder.nrSaSet(bands))
    fun nrNsaSet(bands: Set<Int>): JSONObject = sendRequest(JsonRequestBuilder.nrNsaSet(bands))
    fun nrSet(bands: Set<Int>): JSONObject = sendRequest(JsonRequestBuilder.nrSet(bands))
    fun modeSet(mode: NrMode): JSONObject = sendRequest(JsonRequestBuilder.modeSet(mode))
    fun usagePrefSet(mode: UsageMode): JSONObject = sendRequest(JsonRequestBuilder.usagePrefSet(mode))
    fun reset(): JSONObject = sendRequest(JsonRequestBuilder.reset())
    fun attach(): JSONObject = sendRequest(JsonRequestBuilder.attach())
    fun detach(): JSONObject = sendRequest(JsonRequestBuilder.detach())
    fun reattach(): JSONObject = sendRequest(JsonRequestBuilder.reattach())
    fun verboseSet(verbose: Boolean): JSONObject = sendRequest(JsonRequestBuilder.verboseSet(verbose))

    fun lteCellLockSet(earfcn: Int, pci: Int): JSONObject =
        sendRequest(JsonRequestBuilder.lteCellLockSet(earfcn, pci))
    fun lteCellLockMultiPciSet(earfcn: Int, pciList: List<Int>): JSONObject =
        sendRequest(JsonRequestBuilder.lteCellLockMultiPciSet(earfcn, pciList))
    fun lteCellLockClear(): JSONObject = sendRequest(JsonRequestBuilder.lteCellLockClear())
    fun nrCellLockPciSet(arfcn: Int, pci: Int, scsKhz: Int, band: Int): JSONObject =
        sendRequest(JsonRequestBuilder.nrCellLockPciSet(arfcn, pci, scsKhz, band))
    fun nrCellLockArfcnSet(arfcn: Int, scsKhz: Int): JSONObject =
        sendRequest(JsonRequestBuilder.nrCellLockArfcnSet(arfcn, scsKhz))
    fun nrCellLockMultiPciSet(arfcn: Int, scsKhz: Int, band: Int, pciList: List<Int>): JSONObject =
        sendRequest(JsonRequestBuilder.nrCellLockMultiPciSet(arfcn, scsKhz, band, pciList))
    fun nrCellLockGnbSet(idBits: Int, gnbIds: List<Long>): JSONObject =
        sendRequest(JsonRequestBuilder.nrCellLockGnbSet(idBits, gnbIds))
    fun nrCellLockClear(): JSONObject = sendRequest(JsonRequestBuilder.nrCellLockClear())
    fun queryLteCellLock(): JSONObject = sendRequest(JsonRequestBuilder.queryLteCellLock())
    fun queryNrCellLock(): JSONObject = sendRequest(JsonRequestBuilder.queryNrCellLock())

    fun plmnLockSet(mcc: Int, mnc: Int): JSONObject =
        sendRequest(JsonRequestBuilder.plmnLockSet(mcc, mnc))

    fun plmnLockClear(): JSONObject = sendRequest(JsonRequestBuilder.plmnLockClear())

    @Synchronized
    fun stop() {
        if (stopped) return
        stopped = true
        sessionGen++
        launching = false
        hasConnectedOnce = false
        AppLog.i(TAG, "stop: sending shutdown...")
        var sentShutdown = false
        try {
            writer?.let { w ->
                w.write(JsonRequestBuilder.shutdown().put("token", token).toString())
                w.write("\n")
                w.flush()
                sentShutdown = true
            }
            if (sentShutdown) Thread.sleep(300)
        } catch (e: Exception) {
            AppLog.w(TAG, "stop: shutdown send failed", e)
        }
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        writer = null
        reader = null
        isReady.value = false
        // Fallback: ensure the daemon process is killed even if the
        // shutdown command didn't reach it.
        Thread {
            try {
                Shell.cmd(killCmd).exec()
                AppLog.i(TAG, "stop: pkill fallback done")
            } catch (e: Exception) {
                AppLog.w(TAG, "stop: pkill fallback failed", e)
            }
        }.start()
    }

    /**
     * Synchronous version of stop() — blocks the calling thread until the
     * daemon is confirmed dead. Use from onBackPressedDispatcher to ensure
     * the daemon is killed before the activity finishes.
     */
    @Synchronized
    fun stopBlocking() {
        if (stopped) return
        stopped = true
        sessionGen++
        launching = false
        hasConnectedOnce = false
        AppLog.i(TAG, "stopBlocking: sending shutdown...")
        var sentShutdown = false
        try {
            writer?.let { w ->
                w.write(JsonRequestBuilder.shutdown().put("token", token).toString())
                w.write("\n")
                w.flush()
                sentShutdown = true
            }
            if (sentShutdown) Thread.sleep(300)
        } catch (e: Exception) {
            AppLog.w(TAG, "stopBlocking: shutdown send failed", e)
        }
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        writer = null
        reader = null
        isReady.value = false
        // Synchronous pkill — blocks until confirmed dead
        try {
            Shell.cmd(killCmd).exec()
            AppLog.i(TAG, "stopBlocking: pkill done, daemon should be dead")
        } catch (e: Exception) {
            AppLog.w(TAG, "stopBlocking: pkill failed", e)
        }
    }

    fun retry() {
        AppLog.d(TAG, "retry")
        sessionGen++
        hasConnectedOnce = false
        isReady.value = false
        isRootDenied.value = false
        consecutiveFailures = 0
        try { socket?.close() } catch (_: Exception) {}
        socket = null
        writer = null
        reader = null
        // libsu caches the main shell. After a denial that cached shell is a
        // non-root one and getShell() would hand it back without asking su
        // again, so close it to make the retry actually re-request root.
        Shell.getCachedShell()?.let { cached ->
            if (!cached.isRoot) {
                try { cached.close() } catch (_: IOException) {}
            }
        }
        launch()
    }
}

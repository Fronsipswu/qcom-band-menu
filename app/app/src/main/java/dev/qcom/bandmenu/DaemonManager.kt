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
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class DaemonManager(private val context: Context) {

    companion object {
        private const val TAG = "QcomBand"
        private const val BINARY_NAME = "qcom-bandlockd"
        private const val SOCKET_NAME = "qcom_bandlockd"
        private const val EXPECTED_DAEMON_VERSION = "5.0.1"
        private const val AUTH_PREFS = "daemon_auth"
        private const val AUTH_TOKEN_KEY = "token"
        private const val AUTH_TOKEN_FILE = "auth_token"
        private const val AUTO_RELAUNCH_COOLDOWN_NS = 15_000_000_000L
        private const val STOP_LOCK_TIMEOUT_MS = 500L
        private const val SELINUX_WATCHDOG_SECS = 10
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

    /**
     * Brief lock protecting lifecycle flags (launching, stopped, sessionGen,
     * ownedPid, lastAutoRelaunchNs). Never held across I/O, shell calls, or
     * sleeps, and never acquires [ioLock] while held (preventing deadlocks and
     * keeping Main-thread calls to start()/retry() non-blocking).
     */
    private val lifecycleLock = Any()

    /**
     * Serializes all socket I/O and connection state transitions
     * (socket/writer/reader/requestId/consecutiveFailures). Reentrant so
     * reconnect() -> launchAndConnect() -> tryConnect() and reconnect() ->
     * sendRequest(query) work seamlessly on the same thread.
     */
    private val ioLock = ReentrantLock()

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
    private var connectionLostNotified = false

    @Volatile
    private var connectedDaemonVersion: String? = null

    /** F3: true when the last tryConnect() reached a socket that spoke JSON but
     *  could not prove it was our daemon (missing/wrong "auth"). Used to avoid
     *  tripping the SELinux permissive fallback for a hostile squatter. */
    @Volatile
    private var lastConnectAuthFailure = false

    /** F3: true when a socket actually accepted our connect() during this
     *  launch attempt but never produced an authenticated response (closed,
     *  timed out, non-JSON, or auth mismatch). Set once per deploy phase;
     *  reset at start of launchAndConnect and after killing/redeploying our
     *  own stale daemon. A hostile squatter is not killed by pkill -x
     *  qcom-bandlockd, so the post-deploy probe re-flags it and prevents
     *  tripping the SELinux permissive fallback. */
    @Volatile
    private var socketPeerUnauthenticated = false

    /** F3: stable 128-bit shared token, generated once and reused across
     *  restarts (persisted in app-private SharedPreferences, canonical lowercase). */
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

    /** PID of the daemon instance owned by this session (from SO_PEERCRED or
     *  spawn `echo $!`). Shutdown kills only this PID (after verifying
     *  `/proc/$pid/comm`) so an exiting session can never kill a newer
     *  session's daemon. */
    private var ownedPid: Int? = null

    /** Monotonic timestamp (System.nanoTime) of the last auto-relaunch attempt
     *  from reconnect(), used to bound root shell retries during 1s polling. */
    private var lastAutoRelaunchNs: Long = 0L

    private fun isAborted(gen: Int): Boolean = synchronized(lifecycleLock) {
        stopped || sessionGen != gen
    }

    private fun isStopped(): Boolean = synchronized(lifecycleLock) { stopped }

    private fun isLaunching(): Boolean = synchronized(lifecycleLock) { launching }

    private fun setOwnedPid(pid: Int?) {
        synchronized(lifecycleLock) { ownedPid = pid }
    }

    private fun takeOwnedPid(): Int? = synchronized(lifecycleLock) {
        val pid = ownedPid
        ownedPid = null
        pid
    }

    private fun clearLaunchingIfCurrent(gen: Int) {
        synchronized(lifecycleLock) {
            if (sessionGen == gen) {
                launching = false
            }
        }
    }

    /** Kills only the specific daemon PID owned by this session after verifying
     *  its `/proc/<pid>/comm` still matches our binary name. */
    private fun killOwnedPid(pid: Int) {
        val cmd = "if [ \"\$(cat /proc/$pid/comm 2>/dev/null)\" = \"$BINARY_NAME\" ]; then kill -9 $pid 2>/dev/null; fi; true"
        try {
            Shell.cmd(cmd).exec()
            AppLog.i(TAG, "killOwnedPid: cleaned up pid=$pid")
        } catch (e: Exception) {
            AppLog.w(TAG, "killOwnedPid: failed for pid=$pid", e)
        }
    }

    /** Cleanup for a launch that was aborted. After stop() nothing else owns
     *  the daemon or the socket, so what this launch may have started goes.
     *  Superseded by a newer session (stop then start again), it leaves both
     *  alone: the socket and the daemon's process name are shared, and the new
     *  session reuses a running daemon of the right version. */
    private fun abandon() {
        if (!isStopped()) return
        if (ioLock.tryLock(200, TimeUnit.MILLISECONDS)) {
            try {
                disconnectLocked()
            } finally {
                ioLock.unlock()
            }
        } else {
            try { socket?.close() } catch (_: Exception) {}
        }
        takeOwnedPid()?.let { killOwnedPid(it) }
    }

    /** Kills any stale/mismatched daemon by exact process name before copying
     *  a fresh binary (avoids ETXTBSY). Used ONLY during fresh deploy, never
     *  during normal session shutdown. */
    private val staleKillCmd = "pkill -9 -x $BINARY_NAME 2>/dev/null; true"

    /** The token must never reach logcat. */
    private fun redact(s: String): String = s.replace(token, "<token>")

    private fun loadOrCreateToken(): String {
        val prefs = context.getSharedPreferences(AUTH_PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(AUTH_TOKEN_KEY, null)
        val normalized = DaemonAuth.normalizeToken(existing)
        if (normalized != null) {
            if (normalized != existing) {
                prefs.edit().putString(AUTH_TOKEN_KEY, normalized).apply()
            }
            return normalized
        }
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
     *  launch is already in flight or a live connection exists, e.g. after the
     *  activity was recreated by a configuration change. */
    fun start(onDenied: () -> Unit, onLaunchFailed: (String) -> Unit = {}) {
        this.onDenied = onDenied
        this.onLaunchFailed = onLaunchFailed
        val gen = synchronized(lifecycleLock) {
            if (launching || (isReady.value && socket != null)) {
                AppLog.d(TAG, "start: already launching/connected, callbacks re-bound")
                return
            }
            stopped = false
            launching = true
            ++sessionGen
        }
        launchError.value = null
        launchWithGen(gen, resetOldConnection = false)
    }

    private fun launchWithGen(gen: Int, resetOldConnection: Boolean) {
        AppLog.d(TAG, "start: requesting shell...")
        Shell.getShell { shell ->
            if (isAborted(gen)) {
                clearLaunchingIfCurrent(gen)
                return@getShell
            }
            AppLog.d(TAG, "start: shell obtained, isRoot=${shell.isRoot}, status=${shell.status}")
            if (shell.isRoot) {
                Thread {
                    try {
                        if (resetOldConnection) {
                            ioLock.withLock {
                                disconnectLocked()
                                consecutiveFailures = 0
                                connectionLostNotified = false
                            }
                        }
                        launchAndConnect(gen, isAutoRelaunch = false) { msg -> onLaunchFailed(msg) }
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
                        clearLaunchingIfCurrent(gen)
                    }
                }.start()
            } else {
                AppLog.e(TAG, "start: root denied")
                clearLaunchingIfCurrent(gen)
                Handler(Looper.getMainLooper()).post {
                    if (!isAborted(gen)) {
                        isRootDenied.value = true
                        onDenied()
                    }
                }
            }
        }
    }

    private fun spawnDaemon(path: String, uid: Int, tokenPath: String, stderrFile: File) {
        // </dev/null prevents the daemon from inheriting the shell's stdin,
        // which would cause exec() to block waiting for the pipe to close.
        val pathQ = QbmStorage.shellQuote(path)
        val tokenQ = QbmStorage.shellQuote(tokenPath)
        val stderrQ = QbmStorage.shellQuote(stderrFile.absolutePath)
        val res = Shell.cmd(
            "setsid $pathQ -uid $uid -tokenfile $tokenQ </dev/null >/dev/null 2>$stderrQ & echo \$!"
        ).exec()
        val pid = res.out.firstOrNull()?.trim()?.toIntOrNull()?.takeIf { it > 1 }
        if (pid != null) {
            setOwnedPid(pid)
            AppLog.i(TAG, "launchAndConnect: daemon launched (pid=$pid)")
        } else {
            AppLog.i(TAG, "launchAndConnect: daemon launch command returned")
        }
    }

    private fun readStderrSnippet(stderrFile: File): String {
        if (!stderrFile.exists()) return ""
        return runCatching {
            val text = DebugLogExporter.readTail(stderrFile) ?: return ""
            text.trim()
        }.getOrDefault("")
    }

    private fun notifyConnected(gen: Int, isAutoRelaunch: Boolean) {
        hasConnectedOnce = true
        if (!isAutoRelaunch) {
            ioLock.withLock { recordSuccessLocked() }
            Handler(Looper.getMainLooper()).post {
                if (!isAborted(gen)) isReady.value = true
            }
        }
    }

    private fun launchAndConnect(
        gen: Int,
        isAutoRelaunch: Boolean,
        onLaunchFailed: (String) -> Unit
    ): Boolean {
        if (isAborted(gen)) return false
        // F3: reset the per-launch auth signals once here (never per retry), so
        // a squatter that accepts then drops/closes cannot clear its own trace.
        lastConnectAuthFailure = false
        socketPeerUnauthenticated = false
        // Try connecting to an existing daemon first — avoids ETXTBSY when
        // overwriting a binary that's still being executed by a running daemon.
        // Skip on auto-relaunch because reconnect() just proved tryConnect() failed.
        if (!isAutoRelaunch) {
            AppLog.i(TAG, "launchAndConnect: trying existing daemon...")
            if (tryConnect(gen)) {
                if (isAborted(gen)) {
                    abandon()
                    return false
                }
                if (connectedDaemonVersion == EXPECTED_DAEMON_VERSION) {
                    AppLog.i(TAG, "launchAndConnect: connected to existing daemon (v$connectedDaemonVersion)")
                    notifyConnected(gen, isAutoRelaunch = false)
                    return true
                }
                AppLog.i(TAG, "launchAndConnect: existing daemon v$connectedDaemonVersion != expected v$EXPECTED_DAEMON_VERSION, redeploying")
                ioLock.withLock { disconnectLocked() }
                setOwnedPid(null)
            }
        }
        if (isAborted(gen)) return false
        AppLog.i(TAG, "launchAndConnect: no existing daemon, starting fresh (autoRelaunch=$isAutoRelaunch)")

        // No existing daemon reachable — kill any stale process before copying.
        // Use SIGKILL (-9) since the daemon may not handle SIGTERM. No fixed
        // sleep: copyBinary() retries while a dying daemon still holds the file
        // busy, so the usual cold start (nothing running) does not wait at all.
        setOwnedPid(null)
        Shell.cmd(staleKillCmd).exec()
        if (isAborted(gen)) return false

        try {
            val destFile = File(context.filesDir, BINARY_NAME)
            copyBinary(destFile, gen)
            destFile.setExecutable(true)
            AppLog.i(TAG, "launchAndConnect: binary copied, size=${destFile.length()}")
        } catch (e: Exception) {
            if (isAborted(gen)) return false
            AppLog.e(TAG, "launchAndConnect: failed to copy binary", e)
            val msg = "Failed to copy daemon binary: ${e.message}"
            if (!isAutoRelaunch) {
                launchError.value = msg
                Handler(Looper.getMainLooper()).post {
                    if (!isAborted(gen)) {
                        isReady.value = false
                        onLaunchFailed(msg)
                    }
                }
            }
            return false
        }

        if (isAborted(gen)) return false
        val uid = Process.myUid()
        val path = File(context.filesDir, BINARY_NAME).absolutePath
        // F3: hand the daemon our shared token via an owner-only file.
        val tokenPath = writeTokenFile().absolutePath
        val stderrFile = File(context.cacheDir, "daemon_stderr.log")
        if (stderrFile.exists()) stderrFile.delete()
        AppLog.i(TAG, "launchAndConnect: launching daemon: $path -uid $uid -tokenfile <file>")
        spawnDaemon(path, uid, tokenPath, stderrFile)
        if (isAborted(gen)) {
            abandon()
            return false
        }

        // Clear auth-failure flags left by any stale/wrong-UID qcom-bandlockd
        // we just killed above. A hostile non-qcom-bandlockd squatter survives
        // pkill -x and will immediately re-trigger these flags on the loop below.
        lastConnectAuthFailure = false
        socketPeerUnauthenticated = false

        for (i in 1..12) {
            Thread.sleep(250)
            if (isAborted(gen)) {
                abandon()
                return false
            }
            if (tryConnect(gen)) {
                if (isAborted(gen)) {
                    abandon()
                    return false
                }
                AppLog.i(TAG, "launchAndConnect: connected after ${(i * 250)}ms")
                notifyConnected(gen, isAutoRelaunch)
                return true
            }
        }

        if (isAborted(gen)) return false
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
                    return false
                }
                if (tryConnect(gen)) {
                    if (isAborted(gen)) {
                        abandon()
                        return false
                    }
                    AppLog.i(TAG, "launchAndConnect: connected after the connectto rule (${i * 250}ms)")
                    notifyConnected(gen, isAutoRelaunch)
                    return true
                }
            }
            AppLog.e(TAG, "launchAndConnect: still failed after the connectto rule")
        }
        if (isAborted(gen)) return false

        if (lastConnectAuthFailure || socketPeerUnauthenticated) {
            // F3: something answered on the socket but could not prove it is
            // our daemon (or accepted then closed/timed out). Never trip
            // SELinux permissive for a squatter — only a launch where nothing
            // accepted the connection at all may use the fallback.
            val stderr = readStderrSnippet(stderrFile)
            val baseMsg = "Another process is listening on the daemon socket but did " +
                "not authenticate. Refusing to continue (SELinux left enforcing)."
            val msg = if (stderr.isNotEmpty()) "$baseMsg\n\nDaemon stderr:\n$stderr" else baseMsg
            AppLog.e(TAG, "launchAndConnect: $msg")
            if (!isAutoRelaunch) {
                launchError.value = msg
                Handler(Looper.getMainLooper()).post {
                    if (!isAborted(gen)) {
                        isReady.value = false
                        onLaunchFailed(msg)
                    }
                }
            }
            return false
        }

        AppLog.e(TAG, "launchAndConnect: trying SELinux fallback...")

        val selinuxMode = Shell.cmd("getenforce").exec().out.firstOrNull()?.trim() ?: ""
        if (selinuxMode.equals("Enforcing", ignoreCase = true)) {
            AppLog.i(TAG, "launchAndConnect: SELinux is Enforcing, trying permissive...")
            // F2: whatever happens below — success, exception, falling through,
            // or even SIGKILL of the app — enforcement is restored. A root-side
            // watchdog polls our PID and restores Enforcing within 1s of death
            // (or after SELINUX_WATCHDOG_SECS), while finally restores it
            // immediately and clears the sentinel file.
            val selinuxFlag = File(context.cacheDir, "selinux_permissive.lock")
            val flagQ = QbmStorage.shellQuote(selinuxFlag.absolutePath)
            val appPid = Process.myPid()
            var permissiveSet = false
            try {
                val rc0 = Shell.cmd(
                    "touch $flagQ && setenforce 0 && { " +
                        "(i=0; while [ \$i -lt $SELINUX_WATCHDOG_SECS ]; do " +
                            "sleep 1; [ -f $flagQ ] || exit 0; [ -d /proc/$appPid ] || break; i=\$((i+1)); " +
                        "done; [ -f $flagQ ] && setenforce 1; rm -f $flagQ) </dev/null >/dev/null 2>&1 & }"
                ).exec()
                permissiveSet = (rc0.code == 0)
                if (!permissiveSet) {
                    Shell.cmd("rm -f $flagQ").exec()
                    AppLog.e(TAG, "launchAndConnect: setenforce 0 failed (exit=${rc0.code}), skipping permissive relaunch")
                } else {
                    if (stderrFile.exists()) stderrFile.delete()
                    spawnDaemon(path, uid, tokenPath, stderrFile)
                    if (isAborted(gen)) {
                        abandon()
                        return false
                    }

                    for (i in 1..20) {
                        Thread.sleep(250)
                        if (isAborted(gen)) {
                            abandon()
                            return false
                        }
                        if (tryConnect(gen)) {
                            if (isAborted(gen)) {
                                abandon()
                                return false
                            }
                            AppLog.i(TAG, "launchAndConnect: connected after SELinux permissive (${i * 250}ms)")
                            notifyConnected(gen, isAutoRelaunch)
                            return true
                        }
                    }

                    AppLog.e(TAG, "launchAndConnect: still failed after SELinux permissive")
                }
            } finally {
                if (permissiveSet) {
                    val rc = Shell.cmd("rm -f $flagQ; setenforce 1").exec()
                    val after = Shell.cmd("getenforce").exec().out.firstOrNull()?.trim() ?: ""
                    if (rc.code != 0 || !after.equals("Enforcing", ignoreCase = true)) {
                        AppLog.e(TAG, "launchAndConnect: failed to restore SELinux Enforcing (exit=${rc.code}, mode='$after')")
                    } else {
                        AppLog.i(TAG, "launchAndConnect: SELinux restored to Enforcing")
                    }
                }
            }
        }

        if (isAborted(gen)) return false
        AppLog.e(TAG, "launchAndConnect: failed to connect")
        val stderr = readStderrSnippet(stderrFile)
        val msg = if (stderr.isNotEmpty()) {
            "Daemon failed to start. stderr:\n$stderr"
        } else {
            "Daemon failed to start (no stderr output)"
        }
        if (stderrFile.exists()) stderrFile.delete()
        if (!isAutoRelaunch) {
            launchError.value = msg
            Handler(Looper.getMainLooper()).post {
                if (!isAborted(gen)) {
                    isReady.value = false
                    onLaunchFailed(msg)
                }
            }
        }
        return false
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

    private fun tryConnect(gen: Int? = null): Boolean = ioLock.withLock {
        if ((gen != null && isAborted(gen)) || isStopped()) return false
        val s = LocalSocket()
        // F3: do NOT reset the launch-level auth flags here — a squatter must
        // not be able to clear its own trace by failing a later retry. They are
        // reset once per deploy phase in launchAndConnect().
        var connected = false
        try {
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
            val w = s.outputStream.bufferedWriter()
            val r = s.inputStream.bufferedReader()
            // Verify the connection is truly usable: send a query and read
            // the response. A stale daemon with a different -uid will accept
            // the connection then immediately close it (UID mismatch),
            // so a bare connect() is not sufficient.
            val probe = JsonRequestBuilder.query()
            probe.put("id", ++requestId)
            probe.put("token", token)
            val reqStr = probe.toString()
            AppLog.d(TAG, "tryConnect: sending probe: ${redact(reqStr)}")
            w.write(reqStr)
            w.write("\n")
            w.flush()
            AppLog.i(TAG, "tryConnect: probe sent, waiting for response...")
            val line = r.readLine()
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
            if ((gen != null && isAborted(gen)) || isStopped()) {
                try { s.close() } catch (_: Exception) {}
                return false
            }
            val peerPid = runCatching { s.peerCredentials?.pid }.getOrNull()?.takeIf { it > 1 }
            // Connection is good — upgrade to full 15s timeout and publish under ioLock.
            s.soTimeout = 15000
            try { socket?.close() } catch (_: Exception) {}
            socket = s
            writer = w
            reader = r
            connectedDaemonVersion = resp.optString("version", "")
            if (peerPid != null) setOwnedPid(peerPid)
            true
        } catch (e: Exception) {
            AppLog.i(TAG, "tryConnect: failed: ${e.javaClass.name}: ${e.message}")
            if (connected) socketPeerUnauthenticated = true
            try { s.close() } catch (_: Exception) {}
            false
        }
    }

    /**
     * Attempts to reconnect to the daemon (and, on cooldown, relaunches it if
     * it crashed or exited after its idle timeout). On success, sends a query
     * to resync state (per spec §3). Returns true if reconnected and resynced.
     */
    fun reconnect(): Boolean = ioLock.withLock {
        if (isStopped() || isLaunching()) return false
        AppLog.d(TAG, "reconnect")
        disconnectLocked()
        var connected = tryConnect()
        if (!connected && !isStopped()) {
            connected = tryAutoRelaunchLocked()
        }
        return if (connected) {
            hasConnectedOnce = true
            isReady.value = true
            // Resync by sending a query (no nested reconnect, failure counted by outer caller)
            try {
                sendRequestInternal(JsonRequestBuilder.query(), allowReconnect = false, countFailure = false)
                true
            } catch (e: Exception) {
                AppLog.w(TAG, "reconnect: query after reconnect failed", e)
                disconnectLocked()
                false
            }
        } else {
            isReady.value = false
            false
        }
    }

    /**
     * Cooldown-gated relaunch when the daemon died while the app was open
     * (crash, LMK kill, or 900 s idle timeout). Runs synchronously inside
     * [reconnect] on a background I/O thread.
     */
    private fun tryAutoRelaunchLocked(): Boolean {
        val nowNs = System.nanoTime()
        val relaunchGen = synchronized(lifecycleLock) {
            if (stopped || launching) return false
            if (lastAutoRelaunchNs != 0L && (nowNs - lastAutoRelaunchNs) < AUTO_RELAUNCH_COOLDOWN_NS) {
                return false
            }
            lastAutoRelaunchNs = nowNs
            launching = true
            ++sessionGen
        }
        return try {
            val shell = runCatching { Shell.getShell() }.getOrNull()
            if (shell == null || !shell.isRoot) {
                AppLog.w(TAG, "reconnect: skipping auto-relaunch (no root shell)")
                false
            } else {
                AppLog.i(TAG, "reconnect: daemon unreachable, attempting auto-relaunch...")
                launchAndConnect(relaunchGen, isAutoRelaunch = true) {}
            }
        } catch (t: Throwable) {
            AppLog.e(TAG, "reconnect: auto-relaunch crashed", t)
            false
        } finally {
            clearLaunchingIfCurrent(relaunchGen)
        }
    }

    fun sendRequest(request: JSONObject): JSONObject =
        sendRequestInternal(request, allowReconnect = true, countFailure = true)

    private fun sendRequestInternal(
        request: JSONObject,
        allowReconnect: Boolean,
        countFailure: Boolean
    ): JSONObject = ioLock.withLock {
        val id = ++requestId
        request.put("id", id)
        // F3: every request carries the shared token centrally.
        request.put("token", token)

        // C1: Attempt reconnect if writer/reader is null
        if (writer == null || reader == null) {
            if (!allowReconnect || !reconnect()) {
                if (countFailure && !isStopped()) recordFailureLocked()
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
            disconnectLocked()
            if (countFailure && !isStopped()) recordFailureLocked()
            throw e
        }

        val responseLine = try {
            r.readLine()
        } catch (e: IOException) {
            disconnectLocked()
            if (countFailure && !isStopped()) recordFailureLocked()
            throw e
        }

        if (responseLine == null) {
            disconnectLocked()
            if (countFailure && !isStopped()) recordFailureLocked()
            throw IOException("Connection closed")
        }

        AppLog.d(TAG, "sendRequest: response: ${redact(responseLine)}", keep = keepInApp)

        // I4: Catch malformed JSON, treat as connection error
        val resp = try {
            JSONObject(responseLine)
        } catch (e: JSONException) {
            AppLog.w(TAG, "sendRequest: malformed JSON: ${redact(responseLine)}", e)
            disconnectLocked()
            if (countFailure && !isStopped()) recordFailureLocked()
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

        recordSuccessLocked()
        return resp
    }

    private fun recordFailureLocked() {
        consecutiveFailures++
        if (consecutiveFailures >= 3 && !connectionLostNotified) {
            connectionLostNotified = true
            onConnectionEvent?.invoke(false)
        }
    }

    private fun recordSuccessLocked() {
        if (connectionLostNotified) {
            connectionLostNotified = false
            onConnectionEvent?.invoke(true)
        }
        consecutiveFailures = 0
    }

    /**
     * Tears down the connection and resets state. Caller must hold [ioLock].
     */
    private fun disconnectLocked() {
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

    fun stop() {
        shutdownInternal(asyncKill = true)
    }

    /**
     * Synchronous version of stop() — blocks briefly to send graceful shutdown
     * and kill our owned daemon PID without stalling behind a 15 s QMI timeout.
     */
    fun stopBlocking() {
        shutdownInternal(asyncKill = false)
    }

    private fun shutdownInternal(asyncKill: Boolean) {
        val label = if (asyncKill) "stop" else "stopBlocking"
        val shouldStop = synchronized(lifecycleLock) {
            if (stopped) return
            stopped = true
            sessionGen++
            launching = false
            hasConnectedOnce = false
            true
        }
        if (!shouldStop) return

        AppLog.i(TAG, "$label: sending shutdown...")
        val locked = try {
            ioLock.tryLock(STOP_LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (locked) {
            try {
                val w = writer
                val r = reader
                val s = socket
                if (w != null && s != null) {
                    try {
                        s.soTimeout = 500
                        w.write(JsonRequestBuilder.shutdown().put("token", token).toString())
                        w.write("\n")
                        w.flush()
                        // Wait briefly for the daemon's shutdown reply (~5ms)
                        try { r?.readLine() } catch (_: Exception) {}
                    } catch (e: Exception) {
                        AppLog.w(TAG, "$label: shutdown send failed", e)
                    }
                }
                disconnectLocked()
            } finally {
                ioLock.unlock()
            }
        } else {
            // An in-flight QMI read or launch is still holding ioLock; close
            // the socket immediately so Back never stalls for 15 seconds.
            AppLog.w(TAG, "$label: ioLock busy, forcing socket close")
            try { socket?.close() } catch (_: Exception) {}
            isReady.value = false
        }

        val pid = takeOwnedPid()
        if (pid != null) {
            if (asyncKill) {
                Thread { killOwnedPid(pid) }.start()
            } else {
                killOwnedPid(pid)
            }
        }
    }

    fun retry() {
        AppLog.d(TAG, "retry")
        val gen = synchronized(lifecycleLock) {
            if (launching) {
                AppLog.d(TAG, "retry: launch already in flight, ignoring")
                return
            }
            stopped = false
            launching = true
            hasConnectedOnce = false
            lastAutoRelaunchNs = 0L
            ++sessionGen
        }
        isReady.value = false
        isRootDenied.value = false
        launchError.value = null
        // libsu caches the main shell. After a denial that cached shell is a
        // non-root one and getShell() would hand it back without asking su
        // again, so close it to make the retry actually re-request root.
        Shell.getCachedShell()?.let { cached ->
            if (!cached.isRoot) {
                try { cached.close() } catch (_: IOException) {}
            }
        }
        launchWithGen(gen, resetOldConnection = true)
    }
}

package dev.qcom.bandmenu

import android.content.Context
import android.telephony.SubscriptionManager
import com.topjohnwu.superuser.Shell

/**
 * Reads and switches Android's default mobile-data SIM slot (0 = SIM 1, 1 = SIM 2).
 *
 * Reading uses public `SubscriptionManager` APIs (no root or phone permission needed).
 * Switching invokes [DataSimHelper] via `app_process` in a root shell so `ISub` is
 * called with `MODIFY_PHONE_STATE` and resolved dynamically from `framework.jar`.
 */
object ActiveDataSim {

    private const val TAG = "QcomBand"
    private const val HELPER_TIMEOUT_SEC = 15
    private const val EXIT_TIMEOUT = 124

    /** Broadcast sent by Android when the default data subscription changes. */
    const val ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED =
        "android.intent.action.ACTION_DEFAULT_DATA_SUBSCRIPTION_CHANGED"

    data class SwitchResult(
        val ok: Boolean,
        val subId: Int? = null,
        val error: String? = null
    )

    /** Returns 0 (SIM 1), 1 (SIM 2), or null if the default data slot cannot be determined. */
    fun readActiveDataSlot(): Int? = runCatching {
        val subId = SubscriptionManager.getDefaultDataSubscriptionId()
        if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return null
        val slot = SubscriptionManager.getSlotIndex(subId)
        if (slot in 0..1) slot else null
    }.onFailure {
        AppLog.w(TAG, "ActiveDataSim: readActiveDataSlot failed", it)
    }.getOrNull()

    /** Builds the root shell command that runs [DataSimHelper] for [targetSlot]. */
    internal fun buildSwitchCommand(apkPath: String, targetSlot: Int): String {
        require(targetSlot in 0..1) { "targetSlot must be 0 or 1, got $targetSlot" }
        val escapedApk = "'" + apkPath.replace("'", "'\\''") + "'"
        return "CLASSPATH=$escapedApk /system/bin/app_process /system/bin ${DataSimHelper::class.java.name} $targetSlot"
    }

    /** Builds the root shell command that enables or disables [targetSlot] (0 = SIM 1, 1 = SIM 2). */
    internal fun buildPowerCommand(apkPath: String, targetSlot: Int, enabled: Boolean): String {
        require(targetSlot in 0..1) { "targetSlot must be 0 or 1, got $targetSlot" }
        val escapedApk = "'" + apkPath.replace("'", "'\\''") + "'"
        val state = if (enabled) 1 else 0
        return "CLASSPATH=$escapedApk /system/bin/app_process /system/bin ${DataSimHelper::class.java.name} ${DataSimHelper.POWER_CMD} $targetSlot $state"
    }

    /** Wraps a shell command with `timeout` when available so a wedged binder call cannot hang modemLock forever. */
    internal fun withTimeout(cmd: String, seconds: Int = HELPER_TIMEOUT_SEC): String {
        val quoted = QbmStorage.shellQuote(cmd)
        return "if command -v timeout >/dev/null 2>&1; then timeout $seconds sh -c $quoted; else $cmd; fi"
    }

    /** Parses the exit code and output streams of [DataSimHelper]. */
    internal fun parseHelperOutput(
        exitCode: Int,
        stdout: List<String>,
        stderr: List<String>
    ): SwitchResult {
        val combined = stdout + stderr
        val okLine = combined.lastOrNull { it.startsWith(DataSimHelper.OK_PREFIX) }
        if (exitCode == 0 && okLine != null) {
            val subId = okLine.removePrefix(DataSimHelper.OK_PREFIX).trim().toIntOrNull()?.takeIf { it >= 0 }
            return SwitchResult(ok = true, subId = subId)
        }
        val errLine = combined.lastOrNull { it.startsWith(DataSimHelper.ERR_PREFIX) }
        if (errLine != null) {
            val msg = errLine.removePrefix(DataSimHelper.ERR_PREFIX).trim()
                .ifEmpty { "exit code $exitCode" }
            return SwitchResult(ok = false, error = msg)
        }
        if (exitCode == EXIT_TIMEOUT) {
            return SwitchResult(ok = false, error = "timed out after ${HELPER_TIMEOUT_SEC}s")
        }
        val fallback = combined.map { it.trim() }.lastOrNull { it.isNotEmpty() }
            ?: "exit code $exitCode"
        return SwitchResult(ok = false, error = fallback)
    }

    /** Switches default mobile data to [targetSlot] (0 = SIM 1, 1 = SIM 2). Must run off the main thread. */
    fun switchDataSlot(context: Context, targetSlot: Int): SwitchResult {
        if (targetSlot !in 0..1) {
            return SwitchResult(ok = false, error = "invalid slot $targetSlot")
        }
        val apkPath = context.applicationInfo.sourceDir
        if (apkPath.isNullOrBlank()) {
            return SwitchResult(ok = false, error = "APK path unavailable")
        }
        val cmd = withTimeout(buildSwitchCommand(apkPath, targetSlot))
        AppLog.i(TAG, "ActiveDataSim: switching default data to SIM ${targetSlot + 1}")
        val stdout = mutableListOf<String>()
        val stderr = mutableListOf<String>()
        val res = Shell.cmd(cmd).to(stdout, stderr).exec()
        (stdout + stderr).forEach { line ->
            if (line.startsWith(DataSimHelper.LOG_PREFIX)) {
                AppLog.d(TAG, "ActiveDataSim: ${line.removePrefix(DataSimHelper.LOG_PREFIX)}")
            }
        }
        val parsed = parseHelperOutput(res.code, stdout, stderr)
        if (parsed.ok) {
            AppLog.i(TAG, "ActiveDataSim: switched to SIM ${targetSlot + 1} (subId=${parsed.subId})")
        } else {
            AppLog.e(TAG, "ActiveDataSim: switch to SIM ${targetSlot + 1} failed: ${parsed.error}")
        }
        return parsed
    }

    /** Enables or disables SIM [targetSlot] (0 = SIM 1, 1 = SIM 2). Must run off the main thread. */
    fun setSimEnabled(context: Context, targetSlot: Int, enabled: Boolean): SwitchResult {
        if (targetSlot !in 0..1) {
            return SwitchResult(ok = false, error = "invalid slot $targetSlot")
        }
        val apkPath = context.applicationInfo.sourceDir
        if (apkPath.isNullOrBlank()) {
            return SwitchResult(ok = false, error = "APK path unavailable")
        }
        val cmd = withTimeout(buildPowerCommand(apkPath, targetSlot, enabled))
        val action = if (enabled) "enabling" else "disabling"
        AppLog.i(TAG, "ActiveDataSim: $action SIM ${targetSlot + 1}")
        val stdout = mutableListOf<String>()
        val stderr = mutableListOf<String>()
        val res = Shell.cmd(cmd).to(stdout, stderr).exec()
        (stdout + stderr).forEach { line ->
            if (line.startsWith(DataSimHelper.LOG_PREFIX)) {
                AppLog.d(TAG, "ActiveDataSim: ${line.removePrefix(DataSimHelper.LOG_PREFIX)}")
            }
        }
        val parsed = parseHelperOutput(res.code, stdout, stderr)
        if (parsed.ok) {
            AppLog.i(TAG, "ActiveDataSim: SIM ${targetSlot + 1} ${if (enabled) "enabled" else "disabled"} (subId=${parsed.subId})")
        } else {
            AppLog.e(TAG, "ActiveDataSim: $action SIM ${targetSlot + 1} failed: ${parsed.error}")
        }
        return parsed
    }
}

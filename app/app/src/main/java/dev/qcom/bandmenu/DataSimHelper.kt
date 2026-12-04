package dev.qcom.bandmenu

import android.os.IBinder
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import kotlin.system.exitProcess

/**
 * Root CLI entrypoint invoked via `app_process` to switch Android's default
 * data SIM through `ISub.setDefaultDataSubId(subId)`.
 *
 * Running inside `app_process` resolves `ISub` from the device's own
 * `framework.jar`, avoiding fragile hardcoded binder transaction codes that
 * shift across Android versions and OEM ROMs.
 *
 * Usage:
 *   CLASSPATH=<base.apk> app_process /system/bin dev.qcom.bandmenu.DataSimHelper <slotIndex>
 *
 * Kept by ProGuard/R8 rules in `proguard-rules.pro`.
 */
object DataSimHelper {

    internal const val OK_PREFIX = "QBM_DATASIM_OK:"
    internal const val ERR_PREFIX = "QBM_DATASIM_ERR:"
    private const val OPLUS_PRIMARY_SLOT_KEY = "oplus_customize_multi_sim_network_primary_slot"

    @JvmStatic
    fun main(args: Array<String>) {
        val exitCode = try {
            if (args.size != 1) {
                println("${ERR_PREFIX}expected 1 argument (slot 0 or 1)")
                1
            } else {
                val targetSlot = args[0].toIntOrNull()
                if (targetSlot == null || targetSlot !in 0..1) {
                    println("${ERR_PREFIX}invalid slot index: ${args[0]}")
                    1
                } else {
                    val subId = switchDefaultDataSlot(targetSlot)
                    println("${OK_PREFIX}$subId")
                    0
                }
            }
        } catch (t: Throwable) {
            val cause = unwrap(t)
            val msg = cause.message?.takeIf { it.isNotBlank() } ?: cause.javaClass.simpleName
            println("${ERR_PREFIX}$msg")
            1
        }
        System.out.flush()
        // Binder threads started by ServiceManager would otherwise keep the VM alive.
        exitProcess(exitCode)
    }

    private fun switchDefaultDataSlot(targetSlot: Int): Int {
        val iSub = getISubService()
        val subId = resolveActiveSubIdForSlot(iSub, targetSlot)
            ?: throw IllegalStateException("No active subscription for SIM ${targetSlot + 1}")

        // Apply OEM-specific primary-slot hooks before ISub.setDefaultDataSubId so
        // vendor monitors do not revert the switch back to the previous slot.
        applyOemPrimarySlotHooks(targetSlot)

        val setDefault = iSub.javaClass.getMethod("setDefaultDataSubId", Int::class.javaPrimitiveType)
        setDefault.invoke(iSub, subId)
        return subId
    }

    private fun getISubService(): Any {
        val smClass = Class.forName("android.os.ServiceManager")
        val getService = smClass.getMethod("getService", String::class.java)
        val binder = getService.invoke(null, "isub") as? IBinder
            ?: throw IllegalStateException("isub binder service unavailable")
        val stubClass = Class.forName("com.android.internal.telephony.ISub\$Stub")
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        return asInterface.invoke(null, binder)
            ?: throw IllegalStateException("ISub.Stub.asInterface returned null")
    }

    private fun resolveActiveSubIdForSlot(iSub: Any, targetSlot: Int): Int? {
        // 1. Android 10–16+: getActiveSubIdList(visibleOnly) + getSlotIndex(subId).
        val activeIds = runCatching {
            iSub.javaClass.getMethod("getActiveSubIdList", Boolean::class.javaPrimitiveType)
                .invoke(iSub, true) as? IntArray
        }.getOrNull() ?: runCatching {
            iSub.javaClass.getMethod("getActiveSubIdList").invoke(iSub) as? IntArray
        }.getOrNull()

        if (activeIds != null) {
            for (subId in activeIds) {
                if (subId < 0) continue
                if (slotIndexOf(iSub, subId) == targetSlot) return subId
            }
        }

        // 2. Android 10–13 fallback: ISub.getSubId(slotIndex) -> int[].
        val slotSubIds = runCatching {
            iSub.javaClass.getMethod("getSubId", Int::class.javaPrimitiveType)
                .invoke(iSub, targetSlot) as? IntArray
        }.getOrNull()
        slotSubIds?.firstOrNull { it >= 0 }?.let { return it }

        // 3. Fallback: getActiveSubscriptionInfoForSimSlotIndex (3-arg on API 30+, 2-arg on API 29).
        val info = runCatching {
            iSub.javaClass.getMethod(
                "getActiveSubscriptionInfoForSimSlotIndex",
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java
            ).invoke(iSub, targetSlot, "com.android.shell", null) as? SubscriptionInfo
        }.getOrNull() ?: runCatching {
            iSub.javaClass.getMethod(
                "getActiveSubscriptionInfoForSimSlotIndex",
                Int::class.javaPrimitiveType,
                String::class.java
            ).invoke(iSub, targetSlot, "com.android.shell") as? SubscriptionInfo
        }.getOrNull()

        return info?.subscriptionId?.takeIf { it >= 0 }
    }

    private fun slotIndexOf(iSub: Any, subId: Int): Int {
        runCatching {
            val slot = iSub.javaClass.getMethod("getSlotIndex", Int::class.javaPrimitiveType)
                .invoke(iSub, subId) as? Int
            if (slot != null && slot >= 0) return slot
        }
        return runCatching { SubscriptionManager.getSlotIndex(subId) }.getOrDefault(-1)
    }

    /**
     * Secondary hooks for OEM telephony frameworks that override stock
     * `ISub.setDefaultDataSubId`. Each hook checks whether its OEM setting
     * already exists on the device before writing, so unrelated ROMs stay untouched.
     */
    private fun applyOemPrimarySlotHooks(targetSlot: Int) {
        // OnePlus / OPPO / Realme (OxygenOS / ColorOS / RealmeUI):
        // OplusPrimarySubManager watches `oplus_customize_multi_sim_network_primary_slot`
        // and reverts `defaultDataSubId` back to that slot a few seconds after a change.
        val oplusCurrent = runSettings("get", "global", OPLUS_PRIMARY_SLOT_KEY)?.trim()
        if (oplusCurrent == "0" || oplusCurrent == "1") {
            runSettings("put", "global", OPLUS_PRIMARY_SLOT_KEY, targetSlot.toString())
        }
    }

    private fun runSettings(vararg args: String): String? {
        return runCatching {
            val proc = ProcessBuilder(listOf("/system/bin/settings", *args))
                .redirectErrorStream(false)
                .start()
            val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readText() }
            proc.waitFor()
            if (proc.exitValue() == 0) out else null
        }.getOrNull()
    }

    private fun unwrap(t: Throwable): Throwable {
        var cur = t
        while (cur is InvocationTargetException && cur.targetException != null) {
            cur = cur.targetException
        }
        return cur
    }
}

package dev.qcom.bandmenu

import android.os.IBinder
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Root CLI entrypoint invoked via `app_process` to switch Android's default
 * data SIM through `ISub.setDefaultDataSubId(subId)` or toggle SIM power.
 *
 * Running inside `app_process` resolves `ISub` from the device's own
 * `framework.jar`, avoiding fragile hardcoded binder transaction codes that
 * shift across Android versions and OEM ROMs.
 *
 * Usage:
 *   CLASSPATH=<base.apk> app_process /system/bin dev.qcom.bandmenu.DataSimHelper <slotIndex>
 *   CLASSPATH=<base.apk> app_process /system/bin dev.qcom.bandmenu.DataSimHelper power <slotIndex> <0|1>
 *
 * Kept by ProGuard/R8 rules in `proguard-rules.pro`.
 */
object DataSimHelper {

    internal const val OK_PREFIX = "QBM_DATASIM_OK:"
    internal const val ERR_PREFIX = "QBM_DATASIM_ERR:"
    internal const val LOG_PREFIX = "QBM_DATASIM_LOG:"
    internal const val POWER_CMD = "power"
    private const val OPLUS_PRIMARY_SLOT_KEY = "oplus_customize_multi_sim_network_primary_slot"
    // AOSP UiccSlotInfo.CARD_STATE_INFO_PRESENT == 2 (1=ABSENT, 2=PRESENT, 3=ERROR, 4=RESTRICTED).
    private const val CARD_STATE_PRESENT = 2
    private const val CARD_POWER_DOWN = 0
    private const val CARD_POWER_UP = 1
    private const val UNKNOWN_SUB_ID = -1
    private const val SETTINGS_TIMEOUT_SEC = 5L
    // When running as uid 0 (root via su), passing "com.android.shell" fails
    // AppOpsManager.checkPackage(0, "com.android.shell") on Android 11+.
    // Passing null (or "root") succeeds for ROOT_UID; keep "com.android.shell"
    // as a fallback for shell-UID invocations.
    private val CALLING_PACKAGES: List<String?> = listOf(null, "root", "android", "com.android.shell")

    private fun log(msg: String) {
        println("$LOG_PREFIX$msg")
    }

    /**
     * Evaluates the reflected return value of a telephony binder method.
     * Void methods are treated as completed (caller/settle loop verifies state);
     * non-void methods must explicitly return `Boolean true` or the expected
     * integer success code (`== 0` when [zeroMeansSuccess], else `> 0`).
     */
    internal fun interpretInvokeResult(
        returnType: Class<*>,
        result: Any?,
        zeroMeansSuccess: Boolean = false
    ): Boolean {
        if (returnType == Void.TYPE || returnType == Void::class.java) return true
        return when (result) {
            is Boolean -> result
            is Int -> if (zeroMeansSuccess) result == 0 else result > 0
            else -> false
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val exitCode = try {
            when {
                args.size == 1 -> {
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
                args.size == 3 && args[0] == POWER_CMD -> {
                    val targetSlot = args[1].toIntOrNull()
                    val enableArg = args[2].toIntOrNull()
                    if (targetSlot == null || targetSlot !in 0..1) {
                        println("${ERR_PREFIX}invalid slot index: ${args[1]}")
                        1
                    } else if (enableArg != 0 && enableArg != 1) {
                        println("${ERR_PREFIX}invalid power state: ${args[2]}")
                        1
                    } else {
                        val subId = setSimEnabled(targetSlot, enableArg == 1)
                        println("${OK_PREFIX}$subId")
                        0
                    }
                }
                else -> {
                    println("${ERR_PREFIX}expected <slot> or power <slot> <0|1>")
                    1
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

    private fun setSimEnabled(targetSlot: Int, enable: Boolean): Int {
        val iSub = getISubService()
        val iTelephony = runCatching { getITelephonyService() }.getOrNull()
        val subId = resolveAnySubIdForSlot(iSub, iTelephony, targetSlot)
        val errors = mutableListOf<String>()

        if (subId != null) {
            // 1. Android 14+ (API 34+) and QTI/OEM Android 13+: ISub.setSubscriptionEnabled(boolean, int)
            //    handles both physical SIMs and eSIM profiles cleanly.
            val subEnabledMethod = findBooleanIntMethod(iSub.javaClass, "setSubscriptionEnabled")
            if (subEnabledMethod != null) {
                try {
                    val res = invokeBooleanInt(subEnabledMethod, iSub, enable, subId)
                    log("setSubscriptionEnabled(enable=$enable, subId=$subId) -> $res (ret=${subEnabledMethod.returnType.simpleName})")
                    if (interpretInvokeResult(subEnabledMethod.returnType, res, zeroMeansSuccess = false)) {
                        return subId
                    }
                    errors += "setSubscriptionEnabled returned $res"
                } catch (t: Throwable) {
                    val c = unwrap(t)
                    val msg = "setSubscriptionEnabled: ${c.message ?: c.javaClass.simpleName}"
                    log(msg)
                    errors += msg
                }
            }

            // 2. Android 11-13 (API 30-33): ISub.setUiccApplicationsEnabled(boolean, int)
            //    returns the number of updated subscription DB rows (> 0 on success) and
            //    matches Android Settings' "Enable SIM" toggle (CARD_PRESENT + disabled).
            val uiccEnabledMethod = findBooleanIntMethod(iSub.javaClass, "setUiccApplicationsEnabled")
            if (uiccEnabledMethod != null) {
                try {
                    val res = invokeBooleanInt(uiccEnabledMethod, iSub, enable, subId)
                    log("setUiccApplicationsEnabled(enable=$enable, subId=$subId) -> $res (ret=${uiccEnabledMethod.returnType.simpleName})")
                    if (interpretInvokeResult(uiccEnabledMethod.returnType, res, zeroMeansSuccess = false)) {
                        return subId
                    }
                    errors += "setUiccApplicationsEnabled returned $res"
                } catch (t: Throwable) {
                    val c = unwrap(t)
                    val msg = "setUiccApplicationsEnabled: ${c.message ?: c.javaClass.simpleName}"
                    log(msg)
                    errors += msg
                }
            }
        } else {
            log("resolveAnySubIdForSlot(slot=$targetSlot) returned null")
            errors += "no subscription found for SIM ${targetSlot + 1}"
        }

        val (physicalSlot, isMultiPort) = iTelephony?.let { resolvePhysicalSlotInfo(it, targetSlot) }
            ?: (targetSlot to false)
        if (!enable && isMultiPort) {
            val msg = "refusing card-level power-down on multi-port eSIM slot $physicalSlot"
            log(msg)
            errors += msg
            throw IllegalStateException(errors.joinToString("; "))
        }

        // 3. Fallback: Qualcomm IExtTelephony.activateUiccCard / deactivateUiccCard.
        runCatching { getIExtTelephonyService() }.getOrNull()?.let { ext ->
            val methodName = if (enable) "activateUiccCard" else "deactivateUiccCard"
            runCatching { ext.javaClass.getMethod(methodName, Int::class.javaPrimitiveType) }.getOrNull()?.let { m ->
                try {
                    val res = m.invoke(ext, physicalSlot)
                    log("IExtTelephony.$methodName(physicalSlot=$physicalSlot) -> $res (ret=${m.returnType.simpleName})")
                    if (interpretInvokeResult(m.returnType, res, zeroMeansSuccess = true)) {
                        return subId ?: UNKNOWN_SUB_ID
                    }
                    errors += "$methodName returned $res"
                } catch (t: Throwable) {
                    val c = unwrap(t)
                    val msg = "$methodName: ${c.message ?: c.javaClass.simpleName}"
                    log(msg)
                    errors += msg
                }
            }
        }

        // 4. Fallback: ITelephony.setSimPowerStateForSlot(physicalSlot, CARD_POWER_UP/DOWN).
        //    Void method: caller verifies actual transition via UIM card status polling.
        if (iTelephony != null) {
            runCatching {
                iTelephony.javaClass.getMethod(
                    "setSimPowerStateForSlot",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()?.let { m ->
                try {
                    val state = if (enable) CARD_POWER_UP else CARD_POWER_DOWN
                    val res = m.invoke(iTelephony, physicalSlot, state)
                    log("ITelephony.setSimPowerStateForSlot(physicalSlot=$physicalSlot, state=$state) -> $res (unverified void)")
                    if (interpretInvokeResult(m.returnType, res, zeroMeansSuccess = true)) {
                        return subId ?: UNKNOWN_SUB_ID
                    }
                    errors += "setSimPowerStateForSlot returned $res"
                } catch (t: Throwable) {
                    val c = unwrap(t)
                    val msg = "setSimPowerStateForSlot: ${c.message ?: c.javaClass.simpleName}"
                    log(msg)
                    errors += msg
                }
            }
        }

        throw IllegalStateException(
            errors.joinToString("; ").ifBlank { "Unable to toggle SIM ${targetSlot + 1}" }
        )
    }

    private fun findBooleanIntMethod(clazz: Class<*>, name: String): java.lang.reflect.Method? =
        runCatching { clazz.getMethod(name, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType) }.getOrNull()
            ?: runCatching { clazz.getMethod(name, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType) }.getOrNull()

    private fun invokeBooleanInt(
        method: java.lang.reflect.Method,
        target: Any,
        flag: Boolean,
        id: Int
    ): Any? = if (method.parameterTypes[0] == Boolean::class.javaPrimitiveType) {
        method.invoke(target, flag, id)
    } else {
        method.invoke(target, id, flag)
    }

    private fun getITelephonyService(): Any {
        val smClass = Class.forName("android.os.ServiceManager")
        val getService = smClass.getMethod("getService", String::class.java)
        val binder = getService.invoke(null, "phone") as? IBinder
            ?: throw IllegalStateException("phone binder service unavailable")
        val stubClass = Class.forName("com.android.internal.telephony.ITelephony\$Stub")
        return stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: throw IllegalStateException("ITelephony.Stub.asInterface returned null")
    }

    private fun getIExtTelephonyService(): Any? {
        val smClass = Class.forName("android.os.ServiceManager")
        val getService = smClass.getMethod("getService", String::class.java)
        val binder = (getService.invoke(null, "qti.radio.extphone") as? IBinder)
            ?: (getService.invoke(null, "extphone") as? IBinder)
            ?: return null
        val stubClass = Class.forName("org.codeaurora.internal.IExtTelephony\$Stub")
        return stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }

    /**
     * Resolves the subscription ID for [targetSlot] whether the SIM is currently
     * enabled (active) or disabled (inactive with simSlotIndex == -1).
     */
    private fun resolveAnySubIdForSlot(iSub: Any, iTelephony: Any?, targetSlot: Int): Int? {
        // Active subscription first (fast path when disabling an enabled SIM).
        resolveActiveSubIdForSlot(iSub, targetSlot)?.let { return it }

        // Inactive/disabled SIM: read the card's ICCID from UiccSlotInfo and match
        // against available / all SubscriptionInfo records.
        val slotIccId = iTelephony?.let { resolveSlotIccId(it, targetSlot) }
        val candidates = collectAllSubInfos(iSub)
        log("resolveAnySubIdForSlot(slot=$targetSlot): slotIccPresent=${!slotIccId.isNullOrBlank()} candidates=${candidates.size}")

        if (!slotIccId.isNullOrBlank()) {
            val wanted = normalizeIccId(slotIccId)
            val matching = candidates.filter { info ->
                matchesIccId(info, wanted)
            }
            if (matching.size > 1) {
                log("multiple ICCID matches for slot=$targetSlot: ${matching.map { "sub=${it.subscriptionId}@slot${it.simSlotIndex}" }}")
            }
            if (matching.isNotEmpty()) {
                val exactSlot = matching.firstOrNull { it.simSlotIndex == targetSlot }
                val picked = exactSlot ?: matching.maxByOrNull { it.subscriptionId }
                if (picked != null) {
                    log("matched slot=$targetSlot -> subId=${picked.subscriptionId} (simSlotIndex=${picked.simSlotIndex})")
                    return picked.subscriptionId
                }
            }
        }

        // Last resort if UiccSlotInfo didn't carry an ICCID: check if any record still
        // carries simSlotIndex == targetSlot.
        return candidates.firstOrNull { it.simSlotIndex == targetSlot }?.subscriptionId
    }

    private fun portsOf(slotInfo: Any): List<Any> {
        val ports = runCatching {
            slotInfo.javaClass.getMethod("getPorts").invoke(slotInfo) as? Collection<*>
        }.getOrNull() ?: return emptyList()
        return ports.filterNotNull()
    }

    private fun portLogicalSlotIndex(port: Any): Int? = runCatching {
        port.javaClass.getMethod("getLogicalSlotIndex").invoke(port) as? Int
    }.getOrNull()

    private fun portIccId(port: Any): String? = runCatching {
        port.javaClass.getMethod("getIccId").invoke(port) as? String
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun resolvePhysicalSlotInfo(iTelephony: Any, targetSlot: Int): Pair<Int, Boolean> {
        val slots = fetchUiccSlotsInfo(iTelephony) ?: return targetSlot to false
        for ((idx, slotInfo) in slots.withIndex()) {
            if (slotInfo == null) continue
            val ports = portsOf(slotInfo)
            if (ports.any { portLogicalSlotIndex(it) == targetSlot }) {
                return idx to (ports.size > 1)
            }
            val logicalIdx = runCatching {
                slotInfo.javaClass.getMethod("getLogicalSlotIdx").invoke(slotInfo) as? Int
            }.getOrNull()
            if (logicalIdx == targetSlot) {
                return idx to (ports.size > 1)
            }
        }
        val direct = slots.getOrNull(targetSlot) ?: return targetSlot to false
        return targetSlot to (portsOf(direct).size > 1)
    }

    private fun resolveSlotIccId(iTelephony: Any, targetSlot: Int): String? {
        val slots = fetchUiccSlotsInfo(iTelephony) ?: return null

        // Pass 1: match by logical slot index (ports on API 33+, getLogicalSlotIdx on API 29-32).
        for (slotInfo in slots) {
            if (slotInfo == null) continue
            val portIcc = extractPortIccIdForLogicalSlot(slotInfo, targetSlot)
            if (!portIcc.isNullOrBlank()) return portIcc
            val logicalIdx = runCatching {
                slotInfo.javaClass.getMethod("getLogicalSlotIdx").invoke(slotInfo) as? Int
            }.getOrNull()
            if (logicalIdx == targetSlot && portsOf(slotInfo).size <= 1) {
                extractSlotCardId(slotInfo)?.let { return it }
            }
        }

        // Pass 2: physical slot index fallback (when a disabled slot's logical index is -1).
        val direct = slots.getOrNull(targetSlot) ?: return null
        val cardState = runCatching {
            direct.javaClass.getMethod("getCardStateInfo").invoke(direct) as? Int
        }.getOrNull()
        if (cardState != null && cardState != CARD_STATE_PRESENT) return null
        val ports = portsOf(direct)
        if (ports.size > 1) {
            // Multi-port eSIM (MEP): never guess between multiple unmapped ports.
            val unmappedIccs = ports.mapNotNull { port ->
                val lIdx = portLogicalSlotIndex(port)
                if (lIdx == null || lIdx < 0 || lIdx == targetSlot) portIccId(port) else null
            }.distinct()
            return unmappedIccs.singleOrNull()
        }
        val singlePort = ports.firstOrNull()
        if (singlePort != null) {
            val lIdx = portLogicalSlotIndex(singlePort)
            if (lIdx != null && lIdx >= 0 && lIdx != targetSlot) return null
            portIccId(singlePort)?.let { return it }
        }
        return extractSlotCardId(direct)
    }

    private fun slotsHaveUsableIds(slots: Array<*>): Boolean = slots.any { slotInfo ->
        if (slotInfo == null) return@any false
        portsOf(slotInfo).any { portIccId(it) != null } || extractSlotCardId(slotInfo) != null
    }

    private fun fetchUiccSlotsInfo(iTelephony: Any): Array<*>? {
        var bestFallback: Array<*>? = null
        runCatching {
            iTelephony.javaClass.getMethod("getUiccSlotsInfo").invoke(iTelephony) as? Array<*>
        }.getOrNull()?.let { arr ->
            if (arr.isNotEmpty()) {
                if (slotsHaveUsableIds(arr)) return arr
                bestFallback = arr
            }
        }

        val oneArg = runCatching {
            iTelephony.javaClass.getMethod("getUiccSlotsInfo", String::class.java)
        }.getOrNull()
        if (oneArg != null) {
            for (pkg in CALLING_PACKAGES) {
                val arr = runCatching { oneArg.invoke(iTelephony, pkg) as? Array<*> }.getOrNull() ?: continue
                if (arr.isEmpty()) continue
                if (slotsHaveUsableIds(arr)) return arr
                if (bestFallback == null) bestFallback = arr
            }
        }
        return bestFallback
    }

    private fun extractPortIccIdForLogicalSlot(slotInfo: Any, targetSlot: Int): String? {
        val ports = portsOf(slotInfo)
        if (ports.isEmpty()) return null
        for (port in ports) {
            if (portLogicalSlotIndex(port) == targetSlot) {
                portIccId(port)?.let { return it }
                // Card-level ID is only unambiguous on single-port cards (not MEP eSIM).
                if (ports.size <= 1) return extractSlotCardId(slotInfo)
                return null
            }
        }
        return null
    }

    private fun extractSlotCardId(slotInfo: Any): String? = runCatching {
        slotInfo.javaClass.getMethod("getCardId").invoke(slotInfo) as? String
    }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun hasUsableIccId(info: SubscriptionInfo): Boolean {
        val icc = runCatching { info.iccId }.getOrNull()
        if (!icc.isNullOrBlank()) return true
        val cardStr = runCatching {
            info.javaClass.getMethod("getCardString").invoke(info) as? String
        }.getOrNull()
        return !cardStr.isNullOrBlank()
    }

    private fun collectAllSubInfos(iSub: Any): List<SubscriptionInfo> {
        val out = LinkedHashMap<Int, SubscriptionInfo>()
        fun merge(list: List<*>?): Boolean {
            val infos = list?.filterIsInstance<SubscriptionInfo>() ?: return false
            var sawUsableIcc = false
            for (info in infos) {
                if (info.subscriptionId < 0) continue
                val usable = hasUsableIccId(info)
                if (usable) sawUsableIcc = true
                val prev = out[info.subscriptionId]
                if (prev == null || (!hasUsableIccId(prev) && usable)) {
                    out[info.subscriptionId] = info
                }
            }
            return infos.isNotEmpty() && sawUsableIcc
        }
        val methods = listOf(
            "getAvailableSubscriptionInfoList",
            "getSelectableSubscriptionInfoList",
            "getAllSubInfoList"
        )
        for (name in methods) {
            val twoArg = runCatching {
                iSub.javaClass.getMethod(name, String::class.java, String::class.java)
            }.getOrNull()
            if (twoArg != null) {
                for (pkg in CALLING_PACKAGES) {
                    val res = runCatching { twoArg.invoke(iSub, pkg, null) as? List<*> }.getOrNull()
                    if (merge(res)) break
                }
                continue
            }
            val oneArg = runCatching {
                iSub.javaClass.getMethod(name, String::class.java)
            }.getOrNull()
            if (oneArg != null) {
                for (pkg in CALLING_PACKAGES) {
                    val res = runCatching { oneArg.invoke(iSub, pkg) as? List<*> }.getOrNull()
                    if (merge(res)) break
                }
            }
        }
        return out.values.toList()
    }

    private fun matchesIccId(info: SubscriptionInfo, wantedNormalized: String): Boolean {
        val icc = runCatching { info.iccId }.getOrNull()
        if (!icc.isNullOrBlank() && normalizeIccId(icc) == wantedNormalized) return true
        val cardStr = runCatching {
            info.javaClass.getMethod("getCardString").invoke(info) as? String
        }.getOrNull()
        if (!cardStr.isNullOrBlank() && normalizeIccId(cardStr) == wantedNormalized) return true
        return false
    }

    internal fun normalizeIccId(raw: String): String =
        raw.trim().uppercase().trimEnd('F')

    private fun switchDefaultDataSlot(targetSlot: Int): Int {
        val iSub = getISubService()
        val subId = resolveActiveSubIdForSlot(iSub, targetSlot)
            ?: throw IllegalStateException("No active subscription for SIM ${targetSlot + 1}")

        // Apply OEM-specific primary-slot hooks before ISub.setDefaultDataSubId so
        // vendor monitors do not revert the switch back to the previous slot;
        // roll back if setDefaultDataSubId or readback verification fails.
        val prevOplus = applyOemPrimarySlotHooks(targetSlot)
        try {
            val setDefault = iSub.javaClass.getMethod("setDefaultDataSubId", Int::class.javaPrimitiveType)
            setDefault.invoke(iSub, subId)
            verifyDefaultDataSubId(iSub, subId)
        } catch (t: Throwable) {
            if (prevOplus != null) {
                runSettings("put", "global", OPLUS_PRIMARY_SLOT_KEY, prevOplus)
                log("rolled back $OPLUS_PRIMARY_SLOT_KEY to $prevOplus")
            }
            throw t
        }
        return subId
    }

    private fun verifyDefaultDataSubId(iSub: Any, expectedSubId: Int) {
        val getter = runCatching { iSub.javaClass.getMethod("getDefaultDataSubId") }.getOrNull()
            ?: return
        var lastActual: Int? = null
        for (attempt in 1..5) {
            val actual = runCatching { getter.invoke(iSub) as? Int }.getOrNull()
            lastActual = actual
            if (actual == expectedSubId) {
                log("defaultDataSubId verified=$actual (attempt=$attempt)")
                return
            }
            if (attempt < 5) Thread.sleep(200)
        }
        if (lastActual != null && lastActual >= 0 && lastActual != expectedSubId) {
            throw IllegalStateException(
                "Default data subscription did not change (still subId=$lastActual, expected $expectedSubId)"
            )
        }
        log("defaultDataSubId readback inconclusive (actual=$lastActual, expected=$expectedSubId)")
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
        val oneArgList = runCatching {
            iSub.javaClass.getMethod("getActiveSubIdList", Boolean::class.javaPrimitiveType)
        }.getOrNull()
        val idLists = buildList {
            if (oneArgList != null) {
                runCatching { oneArgList.invoke(iSub, true) as? IntArray }.getOrNull()?.let { add(it) }
                runCatching { oneArgList.invoke(iSub, false) as? IntArray }.getOrNull()?.let { add(it) }
            }
            runCatching {
                iSub.javaClass.getMethod("getActiveSubIdList").invoke(iSub) as? IntArray
            }.getOrNull()?.let { add(it) }
        }
        for (activeIds in idLists) {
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
        val threeArg = runCatching {
            iSub.javaClass.getMethod(
                "getActiveSubscriptionInfoForSimSlotIndex",
                Int::class.javaPrimitiveType,
                String::class.java,
                String::class.java
            )
        }.getOrNull()
        if (threeArg != null) {
            for (pkg in CALLING_PACKAGES) {
                val info = runCatching { threeArg.invoke(iSub, targetSlot, pkg, null) as? SubscriptionInfo }.getOrNull()
                if (info != null && info.subscriptionId >= 0) return info.subscriptionId
            }
        }
        val twoArg = runCatching {
            iSub.javaClass.getMethod(
                "getActiveSubscriptionInfoForSimSlotIndex",
                Int::class.javaPrimitiveType,
                String::class.java
            )
        }.getOrNull()
        if (twoArg != null) {
            for (pkg in CALLING_PACKAGES) {
                val info = runCatching { twoArg.invoke(iSub, targetSlot, pkg) as? SubscriptionInfo }.getOrNull()
                if (info != null && info.subscriptionId >= 0) return info.subscriptionId
            }
        }

        // 4. Fallback: getActiveSubscriptionInfoList filtered by simSlotIndex.
        val listTwoArg = runCatching {
            iSub.javaClass.getMethod("getActiveSubscriptionInfoList", String::class.java, String::class.java)
        }.getOrNull()
        if (listTwoArg != null) {
            for (pkg in CALLING_PACKAGES) {
                val list = runCatching { listTwoArg.invoke(iSub, pkg, null) as? List<*> }.getOrNull()
                list?.filterIsInstance<SubscriptionInfo>()
                    ?.firstOrNull { it.subscriptionId >= 0 && it.simSlotIndex == targetSlot }
                    ?.let { return it.subscriptionId }
            }
        }
        val listOneArg = runCatching {
            iSub.javaClass.getMethod("getActiveSubscriptionInfoList", String::class.java)
        }.getOrNull()
        if (listOneArg != null) {
            for (pkg in CALLING_PACKAGES) {
                val list = runCatching { listOneArg.invoke(iSub, pkg) as? List<*> }.getOrNull()
                list?.filterIsInstance<SubscriptionInfo>()
                    ?.firstOrNull { it.subscriptionId >= 0 && it.simSlotIndex == targetSlot }
                    ?.let { return it.subscriptionId }
            }
        }

        return null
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
     * Returns the previous value if written (for rollback on failure), else null.
     */
    private fun applyOemPrimarySlotHooks(targetSlot: Int): String? {
        // OnePlus / OPPO / Realme (OxygenOS / ColorOS / RealmeUI):
        // OplusPrimarySubManager watches `oplus_customize_multi_sim_network_primary_slot`
        // and reverts `defaultDataSubId` back to that slot a few seconds after a change.
        val oplusCurrent = runSettings("get", "global", OPLUS_PRIMARY_SLOT_KEY)?.trim()
        if (oplusCurrent == "0" || oplusCurrent == "1" || oplusCurrent == "-1") {
            val targetStr = targetSlot.toString()
            if (oplusCurrent != targetStr) {
                runSettings("put", "global", OPLUS_PRIMARY_SLOT_KEY, targetStr)
                return oplusCurrent
            }
        }
        return null
    }

    private fun runSettings(vararg args: String): String? {
        return runCatching {
            val proc = ProcessBuilder(listOf("/system/bin/settings", *args))
                .redirectErrorStream(true)
                .start()
            val out = StringBuilder()
            val reader = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { br ->
                        val buf = CharArray(1024)
                        while (true) {
                            val n = br.read(buf)
                            if (n < 0) break
                            if (out.length < 4096) {
                                out.append(buf, 0, minOf(n, 4096 - out.length))
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val finished = proc.waitFor(SETTINGS_TIMEOUT_SEC, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                reader.join(200)
                log("settings ${args.joinToString(" ")} timed out after ${SETTINGS_TIMEOUT_SEC}s")
                return null
            }
            reader.join(500)
            if (proc.exitValue() == 0) out.toString() else null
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

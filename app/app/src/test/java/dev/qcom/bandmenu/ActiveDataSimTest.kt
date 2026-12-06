package dev.qcom.bandmenu

import dev.qcom.bandmenu.network.SimSlotStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveDataSimTest {

    @Test
    fun buildSwitchCommand_escapesApkPathAndTargetsHelper() {
        val cmd = ActiveDataSim.buildSwitchCommand("/data/app/a'b/base.apk", 1)
        assertEquals(
            "CLASSPATH='/data/app/a'\\''b/base.apk' /system/bin/app_process /system/bin dev.qcom.bandmenu.DataSimHelper 1",
            cmd
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun buildSwitchCommand_rejectsOutOfRangeSlot() {
        ActiveDataSim.buildSwitchCommand("/data/app/base.apk", 2)
    }

    @Test
    fun buildPowerCommand_formatsEnableAndDisableArgs() {
        assertEquals(
            "CLASSPATH='/data/app/base.apk' /system/bin/app_process /system/bin dev.qcom.bandmenu.DataSimHelper power 0 0",
            ActiveDataSim.buildPowerCommand("/data/app/base.apk", 0, false)
        )
        assertEquals(
            "CLASSPATH='/data/app/base.apk' /system/bin/app_process /system/bin dev.qcom.bandmenu.DataSimHelper power 1 1",
            ActiveDataSim.buildPowerCommand("/data/app/base.apk", 1, true)
        )
    }

    @Test
    fun normalizeIccId_trimsWhitespaceAndTrailingFs() {
        assertEquals("8966040221234567890", DataSimHelper.normalizeIccId(" 8966040221234567890fF "))
    }

    @Test
    fun parseHelperOutput_parsesOkDespiteNoisyLogs() {
        val result = ActiveDataSim.parseHelperOutput(
            exitCode = 0,
            stdout = listOf("W/Binder: something noisy", "${DataSimHelper.OK_PREFIX}35"),
            stderr = emptyList()
        )
        assertTrue(result.ok)
        assertEquals(35, result.subId)
        assertNull(result.error)
    }

    @Test
    fun parseHelperOutput_parsesStructuredError() {
        val result = ActiveDataSim.parseHelperOutput(
            exitCode = 1,
            stdout = listOf("${DataSimHelper.ERR_PREFIX}No active subscription for SIM 2"),
            stderr = listOf("some stderr")
        )
        assertFalse(result.ok)
        assertEquals("No active subscription for SIM 2", result.error)
    }

    @Test
    fun parseHelperOutput_fallsBackToStderrOnCrash() {
        val result = ActiveDataSim.parseHelperOutput(
            exitCode = 139,
            stdout = emptyList(),
            stderr = listOf("Segmentation fault")
        )
        assertFalse(result.ok)
        assertEquals("Segmentation fault", result.error)
    }

    @Test
    fun parseHelperOutput_nonZeroExitWithOkLineStillFails() {
        val result = ActiveDataSim.parseHelperOutput(
            exitCode = 1,
            stdout = listOf("${DataSimHelper.OK_PREFIX}1"),
            stderr = emptyList()
        )
        assertFalse(result.ok)
    }

    @Test
    fun modemState_bothSimsActive_trueOnlyWhenBothSlotsUsable() {
        assertTrue(
            ModemState(
                sim1Status = SimSlotStatus.ACTIVE,
                sim2Status = SimSlotStatus.ACTIVE,
                sim2Available = true
            ).bothSimsActive
        )
        assertFalse(
            ModemState(
                sim1Status = SimSlotStatus.DISABLED,
                sim2Status = SimSlotStatus.ACTIVE,
                sim2Available = true
            ).bothSimsActive
        )
        assertFalse(
            ModemState(
                sim1Status = SimSlotStatus.NO_SIM,
                sim2Status = SimSlotStatus.ACTIVE,
                sim2Available = true
            ).bothSimsActive
        )
        assertFalse(
            ModemState(
                sim1Status = SimSlotStatus.ACTIVE,
                sim2Status = SimSlotStatus.DISABLED,
                sim2Available = false
            ).bothSimsActive
        )
        assertFalse(
            ModemState(
                sim1Status = SimSlotStatus.ACTIVE,
                sim2Status = SimSlotStatus.NO_SIM,
                sim2Available = false
            ).bothSimsActive
        )
        assertFalse(
            ModemState(
                sim1Status = SimSlotStatus.UNKNOWN,
                sim2Status = SimSlotStatus.UNKNOWN,
                sim2Available = false
            ).bothSimsActive
        )
    }
}

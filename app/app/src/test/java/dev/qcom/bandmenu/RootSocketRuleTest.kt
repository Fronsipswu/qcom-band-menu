package dev.qcom.bandmenu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RootSocketRuleTest {

    @Test
    fun parsesStandardAndroidSelinuxDomains() {
        assertEquals(
            "untrusted_app_32",
            RootSocketRule.parseSelinuxDomain("u:r:untrusted_app_32:s0:c201,c256,c512,c768\u0000")
        )
        assertEquals(
            "untrusted_app",
            RootSocketRule.parseSelinuxDomain("u:r:untrusted_app:s0:c100,c256\n")
        )
        assertEquals("su", RootSocketRule.parseSelinuxDomain("u:r:su:s0"))
        assertEquals("magisk", RootSocketRule.parseSelinuxDomain("u:r:magisk:s0"))
    }

    @Test
    fun rejectsMalformedOrUnsafeContexts() {
        assertNull(RootSocketRule.parseSelinuxDomain(null))
        assertNull(RootSocketRule.parseSelinuxDomain(""))
        assertNull(RootSocketRule.parseSelinuxDomain("u:r"))
        assertNull(RootSocketRule.parseSelinuxDomain("u:r:su;rm -rf /:s0"))
        assertNull(RootSocketRule.parseSelinuxDomain("u:r:untrusted'app:s0"))
    }
}

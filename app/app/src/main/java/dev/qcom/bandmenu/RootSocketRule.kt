package dev.qcom.bandmenu

import com.topjohnwu.superuser.Shell
import java.io.File

/**
 * Some root solutions' SELinux policy doesn't let apps connect to a root
 * process's socket (KernelSU on the Xperia 1 IV; a OnePlus whose kernel can't
 * go permissive): connect() fails with "Permission denied" while the daemon or
 * DIAG helper runs. This adds only `allow <app domain> <root domain>
 * unix_stream_socket connectto`, live until reboot, through the root
 * solution's own policy tool. Both root processes accept only this app's uid.
 */
object RootSocketRule {
    /** Fallback SELinux domains root processes run in: "su" on KernelSU,
     *  "magisk" on Magisk (Magisk 26 on the OnePlus Nord: the "su" rule is
     *  accepted but doesn't apply, so all candidate domains are patched). */
    private val FALLBACK_ROOT_DOMAINS = listOf("su", "magisk")
    private const val FALLBACK_APP_DOMAIN = "untrusted_app"
    private val DOMAIN_PATTERN = Regex("^[a-zA-Z0-9_]+$")

    /**
     * Extracts the SELinux type (3rd colon-separated field) from a procfs
     * `/proc/<pid>/attr/current` string such as
     * `u:r:untrusted_app_32:s0:c201,c256,c512,c768\u0000`.
     * Returns null if missing, malformed, or containing unexpected characters.
     */
    internal fun parseSelinuxDomain(attrCurrent: String?): String? {
        if (attrCurrent.isNullOrBlank()) return null
        val cleaned = attrCurrent.trim { it <= ' ' || it == '\u0000' }
        val parts = cleaned.split(':')
        if (parts.size < 3) return null
        val domain = parts[2]
        return domain.takeIf { DOMAIN_PATTERN.matches(it) }
    }

    private fun readAppDomain(): String {
        val raw = runCatching { File("/proc/self/attr/current").readText() }.getOrNull()
        return parseSelinuxDomain(raw) ?: FALLBACK_APP_DOMAIN
    }

    private fun readRootDomains(): List<String> {
        val detected = runCatching {
            Shell.cmd("cat /proc/self/attr/current 2>/dev/null").exec().out.firstOrNull()
        }.getOrNull()?.let { parseSelinuxDomain(it) }
        val domains = LinkedHashSet<String>()
        if (detected != null) domains.add(detected)
        domains.addAll(FALLBACK_ROOT_DOMAINS)
        return domains.toList()
    }

    /** True if a policy tool accepted the rule for at least one domain. */
    fun allow(tag: String): Boolean {
        val appDomain = readAppDomain()
        val targetDomains = readRootDomains()
        val added = mutableListOf<String>()
        val errors = mutableListOf<String>()

        for (domain in targetDomains) {
            val rule = "allow $appDomain $domain unix_stream_socket connectto"
            val out = mutableListOf<String>()
            val err = mutableListOf<String>()
            // A subshell: libsu's root shell is persistent, so a bare exit would end it.
            val res = Shell.cmd(
                "(for t in ksud /data/adb/ksud /data/adb/ksu/bin/ksud; do " +
                    "command -v \$t >/dev/null 2>&1 && \$t sepolicy patch '$rule' && exit 0; done; " +
                "for t in magiskpolicy /data/adb/magisk/magiskpolicy; do " +
                    "command -v \$t >/dev/null 2>&1 && \$t --live '$rule' && exit 0; done; exit 1)"
            ).to(out, err).exec()
            if (res.isSuccess) {
                added.add(domain)
            } else {
                val detail = (err + out).joinToString(" ").trim()
                if (detail.isNotEmpty()) errors.add("$domain: $detail")
            }
        }
        val errNote = if (errors.isNotEmpty()) " (errors: ${errors.joinToString("; ")})" else ""
        AppLog.i(
            tag,
            "SELinux connectto rule ($appDomain -> $targetDomains): " +
                "${if (added.isEmpty()) "no tool accepted it" else "added for $added"}$errNote"
        )
        return added.isNotEmpty()
    }
}

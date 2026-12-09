package dev.qcom.bandmenu

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import com.topjohnwu.superuser.Shell
import java.io.File
import java.io.IOException

/**
 * Shared storage layout under `<storage root>/QBM/` (same level as `Download`):
 * - `QBM/Debug/`  — exported debug reports
 * - `QBM/replay/` — saved network replay logs (for future use)
 *
 * Writes directly when the app has filesystem access, and otherwise copies
 * through the root shell (on Android 10+ scoped storage, custom top-level
 * folders cannot be created through MediaStore).
 */
object QbmStorage {
    const val ROOT_DIR = "QBM"
    const val DEBUG_DIR = "Debug"
    const val REPLAY_DIR = "replay"

    /** `<storage root>/QBM/<subDir>` (e.g. `/storage/emulated/0/QBM/Debug`). */
    fun dir(subDir: String, externalRoot: File = Environment.getExternalStorageDirectory()): File {
        validateSubDir(subDir)
        return File(File(externalRoot, ROOT_DIR), subDir)
    }

    /** Display-friendly relative path, e.g. `QBM/Debug/qbm-debug-20261207-041000.txt`. */
    fun displayPath(subDir: String, fileName: String): String {
        validateSubDir(subDir)
        validateFileName(fileName)
        return "$ROOT_DIR/$subDir/$fileName"
    }

    /**
     * Saves [bytes] to `<storage root>/QBM/<subDir>/<fileName>`, creating the
     * directories if needed, and triggers a media scan so file managers and MTP
     * see the new file immediately.
     *
     * Throws [IOException] if neither direct storage access nor the root shell
     * could write the file.
     */
    fun saveBytes(
        context: Context,
        subDir: String,
        fileName: String,
        bytes: ByteArray,
        mimeType: String? = null
    ): File {
        validateSubDir(subDir)
        validateFileName(fileName)
        val targetDir = dir(subDir)
        val targetFile = File(targetDir, fileName)

        // Try direct write first (works if All Files Access is granted or on permissive storage).
        val directOk = try {
            if (targetDir.exists() || targetDir.mkdirs()) {
                targetFile.writeBytes(bytes)
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }

        // Fall back to copying from app cache into /storage/emulated/0/QBM/... via root shell.
        // FUSE manages ownership/permissions on /storage/emulated/0, so no chmod is needed.
        if (!directOk) {
            val tmp = File(context.cacheDir, "qbm-export-${System.nanoTime()}.tmp")
            try {
                tmp.writeBytes(bytes)
                val shell = Shell.getShell()
                if (!shell.isRoot) {
                    throw IOException("Root access not available")
                }
                val dirQuoted = shellQuote(targetDir.absolutePath)
                val srcQuoted = shellQuote(tmp.absolutePath)
                val dstQuoted = shellQuote(targetFile.absolutePath)
                val res = Shell.cmd("mkdir -p $dirQuoted && cp $srcQuoted $dstQuoted").exec()
                if (!res.isSuccess) {
                    val err = (res.err + res.out).joinToString(" ").trim()
                    throw IOException(err.ifEmpty { "exit ${res.code}" })
                }
            } finally {
                tmp.delete()
            }
        }

        runCatching {
            MediaScannerConnection.scanFile(
                context.applicationContext,
                arrayOf(targetFile.absolutePath),
                mimeType?.let { arrayOf(it) },
                null
            )
        }
        return targetFile
    }

    /**
     * Lists file names in `<storage root>/QBM/<subDir>` matching [extension]
     * (case-insensitive), newest first. Returns empty list when the folder does
     * not exist or cannot be read.
     */
    fun listFiles(subDir: String, extension: String = ".csv"): List<String> {
        validateSubDir(subDir)
        val targetDir = dir(subDir)
        val direct = try {
            targetDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(extension, ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                ?.map { it.name }
        } catch (_: Exception) {
            null
        }
        // Under Android 10+ scoped storage / FUSE, listFiles() can return a
        // non-null empty array even when root-written files exist, so fall back
        // to root whenever the direct listing is null or empty.
        if (!direct.isNullOrEmpty()) return direct

        val shell = Shell.getShell()
        if (!shell.isRoot) return direct ?: emptyList()
        val dirQuoted = shellQuote(targetDir.absolutePath)
        val res = Shell.cmd(
            "[ -d $dirQuoted ] || exit 0; " +
                "for f in $dirQuoted/*; do [ -f \"\$f\" ] || continue; stat -c '%Y %n' \"\$f\" 2>/dev/null; done"
        ).exec()
        if (!res.isSuccess) return direct ?: emptyList()
        return parseRootListing(res.out, extension)
    }

    internal fun parseRootListing(lines: List<String>, extension: String): List<String> {
        return lines.mapNotNull { raw ->
            val line = raw.trim()
            val space = line.indexOf(' ')
            if (space <= 0) return@mapNotNull null
            val mtime = line.substring(0, space).toLongOrNull() ?: return@mapNotNull null
            val path = line.substring(space + 1)
            val name = path.substringAfterLast('/')
            if (name.isEmpty() || name.contains('/') || name.contains('\u0000')) return@mapNotNull null
            if (!name.endsWith(extension, ignoreCase = true)) return@mapNotNull null
            mtime to name
        }
            .sortedWith(compareByDescending<Pair<Long, String>> { it.first }.thenBy { it.second })
            .map { it.second }
    }

    /**
     * Reads `<storage root>/QBM/<subDir>/<fileName>` directly or through root
     * shell fallback. Throws [IOException] on failure.
     */
    fun readBytes(context: Context, subDir: String, fileName: String): ByteArray {
        validateSubDir(subDir)
        validateFileName(fileName)
        val targetFile = File(dir(subDir), fileName)
        try {
            if (targetFile.isFile && targetFile.canRead()) {
                return targetFile.readBytes()
            }
        } catch (_: Exception) {
            // Fall through to root shell.
        }

        val tmp = File(context.cacheDir, "qbm-import-${System.nanoTime()}.tmp")
        try {
            val shell = Shell.getShell()
            if (!shell.isRoot) {
                throw IOException("Root access not available")
            }
            val srcQuoted = shellQuote(targetFile.absolutePath)
            val dstQuoted = shellQuote(tmp.absolutePath)
            val res = Shell.cmd("cp $srcQuoted $dstQuoted && chmod 644 $dstQuoted").exec()
            if (!res.isSuccess) {
                val err = (res.err + res.out).joinToString(" ").trim()
                throw IOException(err.ifEmpty { "exit ${res.code}" })
            }
            return tmp.readBytes()
        } finally {
            tmp.delete()
        }
    }

    internal fun validateSubDir(subDir: String) {
        require(subDir.isNotBlank() && !subDir.startsWith("/") && !subDir.contains("..")) {
            "Invalid subDir: $subDir"
        }
    }

    internal fun validateFileName(fileName: String) {
        require(fileName.isNotBlank() && !fileName.contains("/") && !fileName.contains("..")) {
            "Invalid fileName: $fileName"
        }
    }

    internal fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}

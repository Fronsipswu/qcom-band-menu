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

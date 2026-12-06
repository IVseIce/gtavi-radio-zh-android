package com.gtaviradio.subtitles.data

import android.content.Context
import android.net.Uri
import android.os.StatFs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

data class ImportProgress(
    val bytesWritten: Long,
    val totalBytes: Long,
    val currentFile: String
)

class PolicePackImporter(private val context: Context) {
    private val packsRoot = File(context.filesDir, "packs")
    private val targetDir = File(packsRoot, "police")
    private val stagingDir = File(packsRoot, "police.tmp")

    companion object {
        private const val MIN_FREE_BYTES = 2_400_000_000L // ~2.24 GiB safety margin
        private val REQUIRED_FILES = setOf(
            "manifest.json",
            "fp_index.bin",
            "subtitles.sqlite",
            "dct.entries.bin",
            "dct.packets.bin"
        )
        private val ALLOWED_FILES = REQUIRED_FILES + setOf(
            "spectral.entries.bin",
            "spectral.packets.bin"
        )
    }

    fun isInstalled(): Boolean {
        return REQUIRED_FILES.all { File(targetDir, it).exists() }
    }

    suspend fun importFromZip(
        uri: Uri,
        onProgress: (ImportProgress) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val stat = StatFs(context.filesDir.absolutePath)
            if (stat.availableBytes < MIN_FREE_BYTES) {
                val availGb = stat.availableBytes / (1024.0 * 1024.0 * 1024.0)
                throw IllegalStateException("手机剩余空间不足（当前可用 %.2f GB，需要至少 2.3 GB）".format(availGb))
            }

            if (stagingDir.exists()) stagingDir.deleteRecursively()
            stagingDir.mkdirs()

            val expectedTotalBytes = 2_103_000_000L
            var totalWritten = 0L
            var lastReportBytes = -1L
            val buf = ByteArray(1024 * 1024)

            val rawStream = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("无法打开所选 ZIP 文件")

            rawStream.use { raw ->
                ZipInputStream(BufferedInputStream(raw, 1024 * 1024)).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (entry.isDirectory) {
                            zis.closeEntry()
                            continue
                        }
                        val name = entry.name.substringAfterLast('/')
                        if (name.contains("..") || name !in ALLOWED_FILES) {
                            zis.closeEntry()
                            continue
                        }
                        val outFile = File(stagingDir, name)
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n <= 0) break
                                fos.write(buf, 0, n)
                                totalWritten += n
                                if (totalWritten - lastReportBytes >= 4 * 1024 * 1024) {
                                    lastReportBytes = totalWritten
                                    onProgress(ImportProgress(totalWritten, expectedTotalBytes, name))
                                }
                            }
                        }
                        zis.closeEntry()
                    }
                }
            }

            for (req in REQUIRED_FILES) {
                if (!File(stagingDir, req).exists()) {
                    throw IllegalStateException("压缩包缺少必要文件: $req")
                }
            }
            val manifest = JSONObject(File(stagingDir, "manifest.json").readText())
            if (manifest.optString("id") != "police") {
                throw IllegalStateException("无效的警用电台扩展包 (id=${manifest.optString("id")})")
            }

            onProgress(ImportProgress(totalWritten, totalWritten, "正在完成安装..."))
            if (targetDir.exists()) targetDir.deleteRecursively()
            if (!stagingDir.renameTo(targetDir)) {
                throw IllegalStateException("移动扩展包目录失败")
            }
        }.onFailure {
            if (stagingDir.exists()) stagingDir.deleteRecursively()
        }
    }

    suspend fun remove(): Boolean = withContext(Dispatchers.IO) {
        if (stagingDir.exists()) stagingDir.deleteRecursively()
        if (targetDir.exists()) targetDir.deleteRecursively() else true
    }
}

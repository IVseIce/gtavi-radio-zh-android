package com.gtaviradio.subtitles.data

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

data class ResourcePackInfo(
    val id: String,
    val name: String,
    val edition: String,
    val tracks: Int,
    val fpIndexFile: File,
    val subtitlesDbFile: File
)

class ResourcePackManager(private val context: Context) {
    private val packsRoot = File(context.filesDir, "packs")

    companion object {
        const val DEFAULT_PACK_ID = "gtavi-radio-chs"
    }

    fun ensureDefaultPackExtracted(onProgress: ((String) -> Unit)? = null): ResourcePackInfo {
        val targetDir = File(packsRoot, DEFAULT_PACK_ID)
        val fpTarget = File(targetDir, "fp_index.bin")
        val subTarget = File(targetDir, "subtitles.sqlite")
        val manifestTarget = File(targetDir, "manifest.json")

        val assetPrefix = "packs/$DEFAULT_PACK_ID"
        val assetManifestText = context.assets.open("$assetPrefix/manifest.json").bufferedReader().use { it.readText() }
        val assetEdition = JSONObject(assetManifestText).optString("edition", "")

        val needsCopy = !fpTarget.exists() || !subTarget.exists() || !manifestTarget.exists() ||
            runCatching {
                JSONObject(manifestTarget.readText()).optString("edition", "") != assetEdition
            }.getOrDefault(true)

        if (needsCopy) {
            targetDir.mkdirs()
            onProgress?.invoke("正在释放指纹索引资源包...")
            copyAsset("$assetPrefix/fp_index.bin", fpTarget)
            onProgress?.invoke("正在释放双语字幕库...")
            copyAsset("$assetPrefix/subtitles.sqlite", subTarget)
            manifestTarget.writeText(assetManifestText)
        }

        return loadPack(targetDir) ?: error("Failed to load default resource pack")
    }

    fun listInstalledPacks(): List<ResourcePackInfo> {
        val dirs = packsRoot.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { loadPack(it) }.sortedBy { it.id }
    }

    fun getPack(packId: String): ResourcePackInfo? {
        return loadPack(File(packsRoot, packId))
    }

    private fun loadPack(dir: File): ResourcePackInfo? {
        val fp = File(dir, "fp_index.bin")
        val sub = File(dir, "subtitles.sqlite")
        if (!fp.exists() || !sub.exists()) return null
        val manifestFile = File(dir, "manifest.json")
        var edition = ""
        var tracks = 0
        if (manifestFile.exists()) {
            runCatching {
                val json = JSONObject(manifestFile.readText())
                edition = json.optString("edition", "")
                tracks = json.optInt("tracks", 0)
            }
        }
        val displayName = when (dir.name) {
            "gtavi-radio-chs" -> "GTA VI 电台/播客 (简体中文)"
            "gtavi-radio-cht" -> "GTA VI 電台/播客 (繁體中文)"
            else -> dir.name
        }
        return ResourcePackInfo(
            id = dir.name,
            name = displayName,
            edition = edition,
            tracks = tracks,
            fpIndexFile = fp,
            subtitlesDbFile = sub
        )
    }

    private fun copyAsset(assetPath: String, destFile: File) {
        val tmp = File(destFile.parentFile, destFile.name + ".tmp")
        context.assets.open(assetPath).use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    output.write(buf, 0, n)
                }
            }
        }
        if (destFile.exists()) destFile.delete()
        if (!tmp.renameTo(destFile)) {
            error("Failed to rename ${tmp.absolutePath} to ${destFile.absolutePath}")
        }
    }
}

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
    val cues: Int,
    val fpIndexFile: File,
    val subtitlesDbFile: File,
    val conversationsFile: File? = null,
    val isExternal: Boolean = false
) {
    val packDir: File get() = fpIndexFile.parentFile!!
}

class ResourcePackManager(private val context: Context) {
    private val packsRoot = File(context.filesDir, "packs")

    companion object {
        val BUNDLED_PACK_IDS = listOf("radio", "music", "npc")
    }

    fun ensureAllDefaultPacksExtracted(onProgress: ((String) -> Unit)? = null): List<ResourcePackInfo> {
        val legacyDir = File(packsRoot, "gtavi-radio-chs")
        if (legacyDir.exists()) {
            legacyDir.deleteRecursively()
        }
        val result = mutableListOf<ResourcePackInfo>()
        for (packId in BUNDLED_PACK_IDS) {
            val targetDir = File(packsRoot, packId)
            val fpTarget = File(targetDir, "fp_index.bin")
            val subTarget = File(targetDir, "subtitles.sqlite")
            val manifestTarget = File(targetDir, "manifest.json")

            val assetPrefix = "packs/$packId"
            val assetManifestText = context.assets.open("$assetPrefix/manifest.json").bufferedReader().use { it.readText() }
            val assetEdition = JSONObject(assetManifestText).optString("edition", "")
            val convTarget = File(targetDir, "conversations.bin")
            val hasAssetConv = assetExists("$assetPrefix/conversations.bin")

            val needsCopy = !fpTarget.exists() || !subTarget.exists() || !manifestTarget.exists() ||
                runCatching {
                    JSONObject(manifestTarget.readText()).optString("edition", "") != assetEdition
                }.getOrDefault(true)

            if (needsCopy) {
                targetDir.mkdirs()
                onProgress?.invoke("正在释放 $packId 资源包...")
                copyAsset("$assetPrefix/fp_index.bin", fpTarget)
                copyAsset("$assetPrefix/subtitles.sqlite", subTarget)
                if (hasAssetConv) {
                    copyAsset("$assetPrefix/conversations.bin", convTarget)
                }
                manifestTarget.writeText(assetManifestText)
            } else if (hasAssetConv && (!convTarget.exists() || convTarget.length() == 0L)) {
                // Seamless upgrade path: extract newly bundled conversations.bin without touching large fp_index.bin
                onProgress?.invoke("正在补充 $packId 上下文数据库...")
                copyAsset("$assetPrefix/conversations.bin", convTarget)
            }
            loadPack(targetDir)?.let { result.add(it) }
        }
        return result
    }

    fun listInstalledPacks(): List<ResourcePackInfo> {
        val dirs = packsRoot.listFiles { f -> f.isDirectory && !f.name.endsWith(".tmp") } ?: return emptyList()
        val order = mapOf("radio" to 0, "music" to 1, "npc" to 2, "police" to 3)
        return dirs.filter { it.name in order }.mapNotNull { loadPack(it) }.sortedBy { order[it.id] ?: 99 }
    }

    private fun loadPack(dir: File): ResourcePackInfo? {
        val fp = File(dir, "fp_index.bin")
        val sub = File(dir, "subtitles.sqlite")
        if (!fp.exists() || !sub.exists()) return null
        if (dir.name == "police") {
            val dctEntries = File(dir, "dct.entries.bin")
            val dctPackets = File(dir, "dct.packets.bin")
            if (!dctEntries.exists() || !dctPackets.exists()) return null
        }
        val manifestFile = File(dir, "manifest.json")
        var edition = ""
        var tracks = 0
        var cues = 0
        if (manifestFile.exists()) {
            runCatching {
                val json = JSONObject(manifestFile.readText())
                edition = json.optString("edition", "")
                tracks = json.optInt("tracks", 0)
                cues = json.optInt("cues", 0)
            }
        }
        val displayName = when (dir.name) {
            "radio" -> "电台节目与播客"
            "music" -> "电台音乐歌词"
            "npc" -> "路人 NPC 对话"
            "police" -> "警用电台 (Police)"
            else -> dir.name
        }
        val convFile = File(dir, "conversations.bin").takeIf { it.exists() && it.length() > 128L }
        return ResourcePackInfo(
            id = dir.name,
            name = displayName,
            edition = edition,
            tracks = tracks,
            cues = cues,
            fpIndexFile = fp,
            subtitlesDbFile = sub,
            conversationsFile = convFile,
            isExternal = dir.name == "police"
        )
    }

    private fun assetExists(assetPath: String): Boolean {
        return runCatching {
            context.assets.open(assetPath).use { true }
        }.getOrDefault(false)
    }

    private fun copyAsset(assetPath: String, destFile: File) {
        val tmp = File(destFile.parentFile, destFile.name + ".tmp")
        context.assets.open(assetPath).use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(512 * 1024)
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

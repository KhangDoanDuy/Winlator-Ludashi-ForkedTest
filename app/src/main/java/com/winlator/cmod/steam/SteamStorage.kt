package com.winlator.cmod.steam

import android.content.Context
import org.json.JSONObject
import java.io.File

/** Installation records stay private; content may live on any directly writable filesystem. */
object SteamStorage {
    data class ExistingInstallScan(val imported: Int, val skipped: Int, val errors: List<String>) {
        fun summary(): String = when {
            imported > 0 -> ("Imported $imported Steam game${if (imported == 1) "" else "s"}" +
                if (skipped > 0) " ($skipped skipped)" else "") +
                if (errors.isNotEmpty()) "; ${errors.first()}" else ""
            errors.isNotEmpty() -> errors.first()
            else -> "No installed Steam games found"
        }
    }

    fun root(context: Context): File = context.getSharedPreferences("steam-settings", 0).getString("download-root", null)
        ?.let(::File) ?: File(context.filesDir, "steam-library/common")
    fun setRoot(context: Context, directory: File?) {
        check(!SteamSession.downloading && !SteamSession.gameActive) { "Pause downloads and close games first" }
        if (directory == null) { context.getSharedPreferences("steam-settings", 0).edit().remove("download-root").apply(); return }
        require(directory.isAbsolute) { "Choose an absolute filesystem path" }
        val root = directory.canonicalFile.apply { check(mkdirs() || isDirectory) { "Cannot create Steam library" } }
        val probe = File.createTempFile(".ludashi-write-", ".tmp", root)
        try { probe.writeText("Steam library") } finally { probe.delete() }
        context.getSharedPreferences("steam-settings", 0).edit().putString("download-root", root.path).apply()
    }
    fun scanExistingInstalls(
        context: Context,
        selectedDirectory: File,
        appInfo: (Int) -> JSONObject,
    ): ExistingInstallScan {
        val selected = selectedDirectory.canonicalFile
        require(selected.isDirectory && selected.canRead()) { "Selected folder is not readable" }
        val steamApps = when {
            selected.name.equals("steamapps", true) -> selected
            selected.name.equals("common", true) && selected.parentFile?.name.equals("steamapps", true) -> selected.parentFile
            File(selected, "steamapps").isDirectory -> File(selected, "steamapps").canonicalFile
            else -> null
        } ?: return ExistingInstallScan(0, 0, listOf("Select a Steam library folder containing steamapps"))
        val common = File(steamApps, "common").canonicalFile
        require(common.isDirectory && common.parentFile == steamApps.canonicalFile) {
            "Selected Steam library has no steamapps/common folder"
        }
        val manifests = (steamApps.listFiles() ?: error("Cannot read Steam app manifests")).filter {
            it.isFile && it.name.matches(Regex("appmanifest_[0-9]+\\.acf"))
        }
        if (manifests.isEmpty()) return ExistingInstallScan(0, 0, emptyList())

        var imported = 0
        var skipped = 0
        val errors = mutableListOf<String>()
        val scannedApps = mutableMapOf<Int, JSONObject>()
        for (manifest in manifests) {
            try {
                val filenameId = manifest.name.removePrefix("appmanifest_").removeSuffix(".acf").toIntOrNull()
                    ?: error("Invalid app manifest filename")
                val content = manifest.readText()
                val id = vdfField(content, "appid")?.toIntOrNull()
                    ?: error("Steam app manifest has no valid app ID")
                require(id == filenameId && id > 0) { "Steam app manifest ID does not match its filename" }
                val installName = vdfField(content, "installdir")
                    ?: error("Steam app manifest has no install directory")
                SteamCatalog.installName(JSONObject().put("config", JSONObject().put("installdir", installName)))
                val gameDirectory = File(common, installName).canonicalFile
                require(gameDirectory.parentFile == common && gameDirectory.isDirectory && gameDirectory.canRead()) {
                    "Installed game folder is missing or outside steamapps/common"
                }
                val recordFile = File(context.filesDir, "steam-library/$id.json")
                if (recordFile.isFile) {
                    skipped++
                    scannedApps[id] = JSONObject(recordFile.readText())
                } else {
                    val info = appInfo(id)
                    val config = info.optJSONObject("config") ?: error("Steam app metadata has no launch configuration")
                    config.put("installdir", installName)
                    require(info.optJSONObject("common")?.optString("name").orEmpty().isNotBlank()) {
                        "Steam app metadata has no game name"
                    }
                    SteamInstallRecord.write(context.filesDir, id, record(info, gameDirectory))
                    imported++
                    scannedApps[id] = info
                }
            } catch (error: Exception) {
                skipped++
                errors.add("${manifest.name}: ${error.message ?: "could not import"}")
            }
        }

        for ((id, info) in scannedApps) {
            val commonInfo = info.optJSONObject("common") ?: continue
            if (!commonInfo.optString("type").equals("dlc", ignoreCase = true)) continue
            val parentId = commonInfo.optInt("parent").takeIf { it > 0 }
                ?: info.optJSONObject("extended")?.optInt("fullgame")?.takeIf { it > 0 }
                ?: continue
            if (parentId == id) continue

            val parentRecordFile = File(context.filesDir, "steam-library/$parentId.json")
            if (!parentRecordFile.isFile) continue
            try {
                val parentInfo = scannedApps[parentId] ?: JSONObject(parentRecordFile.readText())
                val dlcDepotIds = SteamCatalog.dlcDepotApps(parentInfo)
                    .filterValues { it == id }
                    .keys
                if (dlcDepotIds.isEmpty()) continue

                val parentRecord = JSONObject(parentRecordFile.readText())
                val installedDepots = parentRecord.optString("ludashiInstalledDepots")
                    .split(',')
                    .filter { it.isNotBlank() }
                    .toCollection(linkedSetOf())
                val previousDepots = installedDepots.toSet()
                dlcDepotIds.sorted().forEach { installedDepots.add("$it:0:0") }
                if (installedDepots != previousDepots) {
                    parentRecord.put("ludashiInstalledDepots", installedDepots.joinToString(","))
                    SteamInstallRecord.write(context.filesDir, parentId, parentRecord)
                }
            } catch (error: Exception) {
                errors.add("DLC $id: ${error.message ?: "could not link to its parent game"}")
            }
        }
        return ExistingInstallScan(imported, skipped, errors)
    }

    private fun vdfField(content: String, name: String): String? {
        val fieldPattern = Regex("""^\s*"${Regex.escape(name)}"\s+"((?:\\.|[^"\\])*)"\s*$""")
        var depth = 0
        var field: String? = null
        for (line in content.lineSequence()) {
            if (depth == 1) {
                field = fieldPattern.matchEntire(line)?.groupValues?.get(1)
                if (field != null) break
            }
            var quoted = false
            var escaped = false
            for (char in line) {
                if (quoted) {
                    if (escaped) escaped = false
                    else if (char == '\\') escaped = true
                    else if (char == '"') quoted = false
                } else when (char) {
                    '"' -> quoted = true
                    '{' -> depth++
                    '}' -> depth--
                }
            }
        }
        field ?: return null
        val decoded = StringBuilder(field.length)
        var index = 0
        while (index < field.length) {
            if (field[index] == '\\' && index + 1 < field.length) index++
            decoded.append(field[index++])
        }
        return decoded.toString()
    }

    fun download(context: Context, id: Int, name: String): File {
        val prefs = context.getSharedPreferences("steam-settings", 0)
        val installed = File(context.filesDir, "steam-library/$id.json")
        if (installed.isFile) return directory(context, JSONObject(installed.readText()))
        val legacy = File(context.filesDir, "steam-library/common/$name")
        val root = prefs.getString("pending-root-$id", null)?.let(::File) ?: (if (legacy.isDirectory) legacy.parentFile else root(context)).canonicalFile.also {
            prefs.edit().putString("pending-root-$id", it.path).commit()
        }
        prefs.edit().putString("pending-name-$id", name).apply()
        return File(root, name).canonicalFile.also { require(it.parentFile == root.canonicalFile); check(it.mkdirs() || it.isDirectory) }
    }
    fun record(info: JSONObject, dir: File, branch: String = "public", language: String = "english"): JSONObject =
        JSONObject(info.toString()).put("ludashiInstallPath", dir.canonicalPath)
            .put("ludashiInstallRoot", dir.canonicalFile.parent)
            .put("ludashiInstallBranch", branch).put("ludashiInstallLanguage", language)
    fun directory(context: Context, info: JSONObject): File = info.optString("ludashiInstallPath").takeIf { it.isNotBlank() }?.let(::File)?.canonicalFile
        ?: File(context.filesDir, "steam-library/common/${SteamCatalog.installName(info)}").canonicalFile
    fun installationRoot(context: Context, info: JSONObject): File = info.optString("ludashiInstallRoot").takeIf { it.isNotBlank() }?.let(::File)?.canonicalFile
        ?: File(context.filesDir, "steam-library/common").canonicalFile
    fun removePending(context: Context, id: Int, name: String) {
        check(id > 0 && name.isNotBlank()) { "Invalid paused Steam download" }
        val record = File(context.filesDir, "steam-library/$id.json")
        check(!record.isFile) { "Installed games cannot be deleted as a paused download" }
        val prefs = context.getSharedPreferences("steam-settings", 0)
        val stored = prefs.getString("pending-root-$id", null) ?: error("No paused download directory recorded")
        val root = File(stored).canonicalFile
        val targetDir = File(root, name).canonicalFile
        check(targetDir.parentFile == root && targetDir != root) { "Unsafe Steam download directory" }
        check(!java.nio.file.Files.isSymbolicLink(File(root, name).toPath())) { "Unsafe download symlink" }
        val installedRecords = File(context.filesDir, "steam-library").listFiles().orEmpty().filter {
            it.isFile && it.extension == "json" && it.nameWithoutExtension.toIntOrNull() != null
        }
        check(installedRecords.none { file ->
            runCatching { directory(context, JSONObject(file.readText())) == targetDir }.getOrDefault(false)
        }) { "Another installed Steam game uses this directory" }
        if (targetDir.exists()) {
            java.nio.file.Files.walk(targetDir.toPath()).use { stream ->
                stream.sorted(java.util.Comparator.reverseOrder()).forEach { java.nio.file.Files.delete(it) }
            }
        }
        prefs.edit().remove("pending-root-$id").remove("pending-name-$id").apply()
    }

}

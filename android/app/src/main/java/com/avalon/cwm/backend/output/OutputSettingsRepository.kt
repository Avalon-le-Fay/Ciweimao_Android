package com.avalon.cwm.backend.output

import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class OutputSettingsRepository(private val paths: RuntimePaths) {
    private val exportDirectoryFile = paths.stateFile(".export_dir")
    private val autoCleanupFile = paths.stateFile(".export_auto_cleanup")
    private val favouriteDirectoriesFile = paths.stateFile(".export_favdirs")
    private val hiddenDefaultsFile = paths.stateFile(".export_favdirs_hidden")
    private val defaultDirectories = listOf(
        "/storage/emulated/0/Download",
        "/storage/emulated/0/Documents",
        "/storage/emulated/0/Books",
    )

    fun exportDirectory(): String = exportDirectoryFile
        .takeIf(File::isFile)
        ?.readText(Charsets.UTF_8)
        ?.trim()
        .orEmpty()

    @Synchronized
    fun saveExportDirectory(rawPath: String): String {
        val value = normalise(rawPath)
        require(value.isNotEmpty()) { "目录不能为空" }
        val directory = File(value)
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IllegalArgumentException("目录无法创建: $value")
        }
        try {
            val probe = File.createTempFile(".cwm-write-", ".tmp", directory)
            try {
                probe.writeText("ok", Charsets.UTF_8)
            } finally {
                probe.delete()
            }
        } catch (error: Exception) {
            throw IllegalArgumentException("目录不可写: ${error.message}", error)
        }
        val favourites = favouriteDirectories(strict = true)
        val hidden = hiddenDefaults(strict = true)
        JsonFiles.writeTextAtomic(exportDirectoryFile, value)
        if (value in hidden) {
            hidden.removeAll { it == value }
            JsonFiles.writeStringList(hiddenDefaultsFile, hidden)
        }
        if (value !in favourites) {
            JsonFiles.writeStringList(favouriteDirectoriesFile, favourites + value)
        }
        return value
    }

    fun autoCleanup(): Boolean = try {
        autoCleanupFile.isFile && autoCleanupFile.readText(Charsets.UTF_8).trim() == "true"
    } catch (_: Exception) {
        false
    }

    @Synchronized
    fun saveAutoCleanup(enabled: Boolean) {
        JsonFiles.writeTextAtomic(autoCleanupFile, if (enabled) "true" else "false")
    }

    private fun favouriteDirectories(strict: Boolean = false): MutableList<String> =
        JsonFiles.stringList(favouriteDirectoriesFile, strict)

    @Synchronized
    fun addFavouriteDirectory(rawPath: String): List<String> {
        val path = normalise(rawPath)
        require(path.isNotEmpty()) { "目录不能为空" }
        val hidden = hiddenDefaults(strict = true)
        if (path in hidden) {
            hidden.removeAll { it == path }
            JsonFiles.writeStringList(hiddenDefaultsFile, hidden)
        }
        val values = favouriteDirectories(strict = true)
        if (path !in values) values += path
        JsonFiles.writeStringList(favouriteDirectoriesFile, values)
        return suggestions()
    }

    @Synchronized
    fun removeFavouriteDirectory(rawPath: String): List<String> {
        val path = normalise(rawPath)
        if (path in defaultDirectories) {
            val hidden = hiddenDefaults(strict = true)
            if (path !in hidden) hidden += path
            JsonFiles.writeStringList(hiddenDefaultsFile, hidden)
        }
        JsonFiles.writeStringList(
            favouriteDirectoriesFile,
            favouriteDirectories(strict = true).filterNot { it == path },
        )
        return suggestions()
    }

    @Synchronized
    fun suggestions(): List<String> {
        val user = favouriteDirectories()
        val hidden = hiddenDefaults()
        return buildList {
            user.forEach { if (it !in this) add(it) }
            defaultDirectories.forEach { if (it !in hidden && it !in this) add(it) }
        }
    }

    private fun hiddenDefaults(strict: Boolean = false): MutableList<String> = JsonFiles.stringList(hiddenDefaultsFile, strict)

    @Synchronized
    fun settingsJson(): JSONObject = JSONObject()
        .put("dir", exportDirectory())
        .put("suggestions", JSONArray(suggestions()))
        .put("auto_cleanup", autoCleanup())

    private fun normalise(rawPath: String): String {
        val value = rawPath.trim()
        return if (value == File.separator) value else value.trimEnd('/', '\\')
    }
}

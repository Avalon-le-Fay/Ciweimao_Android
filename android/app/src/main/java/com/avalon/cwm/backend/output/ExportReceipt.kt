package com.avalon.cwm.backend.output

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.export.EpubChapters
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * A TXT (or a single illustration) has no embedded book ID. Keep the identity
 * and digests in private storage, independent of outputs removed after export.
 * A missing, stale or unreadable receipt permits only byte-identical retries.
 */
internal class ExportReceipt(paths: RuntimePaths, private val destination: File, stem: String) {
    private val index = EpubChapters.local(paths.output, stem)?.takeIf { it.hasCompleteIds }
    private val receipt = File(File(paths.root, ".exports"),
        FileTools.sha256(destination.canonicalPath + "/" + stem) + ".json")
    // Each group shares one chapter list. Keeping it once per exported generation
    // avoids storing thousands of identical ID lists for individual chapter files.
    private data class Group(val ids: Set<String>, val files: Map<String, String>)

    private val pending = File(receipt.parentFile, receipt.name + ".pending")
    private val planned = mutableMapOf<String, String>()
    private val groups = recoverPending(readPrevious())
    private val previous = buildMap<String, String> {
        for (group in groups) if (index?.ids?.containsAll(group.ids) == true) putAll(group.files)
    }
    private val written = ConcurrentHashMap<String, String>()

    // Journal intended bytes before rename. On restart only a verified target
    // can acquire its new receipt. Unmatched paths keep the previous record.
    private fun recoverPending(saved: List<Group>): List<Group> {
        if (!pending.exists()) return saved
        val restored = readPrevious(pending).mapNotNull { group ->
            val files = group.files.filter { (relative, hash) ->
                val target = File(destination, relative)
                target.isFile && FileTools.isWithin(target, destination) &&
                    !FileTools.isSymbolicLink(target) && digest(target) == hash
            }
            if (files.isEmpty()) null else Group(group.ids, files)
        }
        if (restored.isEmpty()) return saved
        val replaced = restored.flatMapTo(mutableSetOf()) { it.files.keys }
        val merged = saved.map { Group(it.ids, it.files - replaced) }.filter { it.files.isNotEmpty() } + restored
        persist(merged)
        check(pending.delete()) { "无法清除导出恢复记录" }
        return merged
    }

    private fun readPrevious(recordFile: File = receipt): List<Group> {
        val data = JsonFiles.readObject(recordFile) ?: return emptyList()
        // Previous versions stored a single group at the top level.
        val records = data.optJSONArray("groups") ?: JSONArray().put(data)
        val seen = mutableSetOf<String>()
        val result = mutableListOf<Group>()
        for (i in 0 until records.length()) {
            val record = records.optJSONObject(i) ?: return emptyList()
            val ids = record.optJSONArray("ids") ?: return emptyList()
            val covered = mutableSetOf<String>()
            for (j in 0 until ids.length()) {
                val id = ids.opt(j) as? String ?: return emptyList()
                if (id.isBlank() || !covered.add(id)) return emptyList()
            }
            if (covered.isEmpty()) return emptyList()
            val files = record.optJSONObject("files") ?: return emptyList()
            val saved = mutableMapOf<String, String>()
            for (key in files.keys()) {
                if (!seen.add(key)) return emptyList()
                saved[key] = files.opt(key) as? String ?: return emptyList()
            }
            result += Group(covered, saved)
        }
        if (data.opt("book_id") != index?.bookId) {
            check(seen.none { key ->
                val file = File(destination, key)
                FileTools.isWithin(file, destination) && file.exists()
            }) { "已有同名导出属于另一本书或无法确认书号，请更换导出目录" }
            return emptyList()
        }
        return result
    }

    private fun digest(file: File): String =
        FileTools.digest(file).joinToString("") { "%02x".format(it) }

    /** A renamed chapter can leave an extra file in a merged directory.
     * Ignore that surplus only when the old chapter IDs and files are accounted for. */
    fun coversChapter(file: File): Boolean {
        val expected = previous[file.relativeTo(destination).invariantSeparatorsPath] ?: return false
        return !FileTools.isSymbolicLink(file) && FileTools.isWithin(file, destination) && digest(file) == expected
    }

    /** Preflight both formats before the first copy, then recheck at rename time. */
    fun checkTarget(source: File, target: File) {
        if (!target.exists()) return
        val relative = target.relativeTo(destination).invariantSeparatorsPath
        check(target.isFile && FileTools.isWithin(target, destination) && !FileTools.isSymbolicLink(target)) {
            "无法核对原有文件，请更换导出目录：$relative"
        }
        val current = digest(target)
        check(current == previous[relative] || current == digest(source)) {
            "同名文件已更改或无法确认包含原有章节，已保留原文件，请更换导出目录：$relative"
        }
    }

    @Synchronized
    private fun plan(entries: Map<String, String>) {
        if (index == null || entries.isEmpty()) return
        val updated = planned + entries
        JsonFiles.write(pending, JSONObject().put("book_id", index.bookId)
            .put("ids", JSONArray(index.ids)).put("files", JSONObject(updated)))
        planned.putAll(entries)
    }

    fun planAttachments(entries: List<OptionalOutputEntry>) {
        plan(entries.associate { it.archivePath to digest(it.source) })
    }

    fun copy(source: File, target: File) {
        require(source.isFile && !FileTools.isSymbolicLink(source) && source.canonicalFile != target.canonicalFile)
        val relative = target.relativeTo(destination).invariantSeparatorsPath
        val parent = requireNotNull(target.parentFile)
        FileTools.ensureDirectory(parent)
        val expected = digest(source)
        if (target.isFile && !FileTools.isSymbolicLink(target) && digest(target) == expected) {
            written[relative] = expected
            return
        }
        val temporary = File.createTempFile(".copy-", ".part", parent)
        try {
            source.inputStream().use { input ->
                temporary.outputStream().use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
            }
            check(temporary.length() == source.length() && digest(temporary) == expected) { "复制结果校验失败" }
            checkTarget(temporary, target)
            if (index != null && planned[relative] != expected) {
                check('/' !in relative || relative !in planned) { "导出期间附件已变化" }
                plan(mapOf(relative to expected))
            }
            FileTools.replaceFile(temporary, target)
            written[relative] = expected
        } finally {
            temporary.delete()
        }
    }

    fun save() {
        if (written.isEmpty() || index == null) return
        val byIds = linkedMapOf<Set<String>, MutableMap<String, String>>()
        for (group in groups) {
            for ((file, digest) in group.files) if (file !in written.keys) {
                byIds.getOrPut(group.ids) { mutableMapOf() }[file] = digest
            }
        }
        byIds.getOrPut(index.ids) { mutableMapOf() }.putAll(written)
        persist(byIds.map { Group(it.key, it.value) })
        pending.delete()
    }

    private fun persist(recordsToSave: List<Group>) {
        val records = JSONArray()
        for ((ids, files) in recordsToSave) {
            val digests = JSONObject()
            files.forEach { (name, hash) -> digests.put(name, hash) }
            records.put(JSONObject().put("ids", JSONArray(ids)).put("files", digests))
        }
        JsonFiles.write(receipt, JSONObject()
            .put("book_id", requireNotNull(index).bookId)
            .put("groups", records))
    }

    fun attachmentsIntact(): Boolean = written.all { (path, expected) ->
        if ('/' !in path) return@all true
        val file = File(destination, path)
        file.isFile && !FileTools.isSymbolicLink(file) && FileTools.isWithin(file, destination) && digest(file) == expected
    }
}

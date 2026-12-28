package com.avalon.cwm.backend.output

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.export.EpubChapters
import com.avalon.cwm.backend.export.parseChapterBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * A TXT (or a single illustration) has no embedded book ID. Keep the identity
 * and digests in private storage, independent of outputs removed after export.
 * A missing, stale or unreadable receipt permits only byte-identical retries.
 */
internal class ExportReceipt(paths: RuntimePaths, private val destination: File, private val stem: String) {
    companion object {
        private fun receiptFile(paths: RuntimePaths, destination: File, stem: String) = File(
            File(paths.root, ".exports"), FileTools.sha256(destination.canonicalPath + "/" + stem) + ".json",
        )

        private fun pendingFile(receipt: File) = File(receipt.parentFile, receipt.name + ".pending")

        // A stale or unreadable receipt is still reason to avoid deleting a possible export.
        fun exists(paths: RuntimePaths, destination: File, stem: String): Boolean {
            val receipt = receiptFile(paths, destination, stem)
            return receipt.exists() || pendingFile(receipt).exists()
        }
    }

    private val index = EpubChapters.local(paths.output, stem)?.takeIf { it.hasCompleteIds }
    private val parts = File(paths.chapterOutput, stem)
    private val receipt = receiptFile(paths, destination, stem)
    // Each group shares one chapter list. Keeping it once per exported generation
    // avoids storing thousands of identical ID lists for individual chapter files.
    private data class Coverage(val ids: Set<String>, val imageCounts: Map<String, Int>?) {
        fun toJson(files: Map<String, String>): JSONObject = JSONObject()
            .put("ids", JSONArray(ids))
            .put("image_counts", imageCounts?.let { JSONObject(it) })
            .put("files", JSONObject(files))
    }
    private data class Group(val coverage: Coverage, val files: Map<String, String>)
    private enum class Pages { COMPLETE, MISSING, UNKNOWN }

    private val pending = pendingFile(receipt)
    private val planned = mutableMapOf<String, String>()
    private val current = index?.let { Coverage(it.ids, it.pageCounts) }
    private val groups = recoverPending()
    private val missingPages = mutableSetOf<String>()
    private val previous = buildMap<String, String> {
        if (current != null) for ((coverage, files) in groups) {
            val pages = when {
                coverage.imageCounts == null -> compareLegacyParts(files, coverage.ids.size)
                coverage.imageCounts.any { (id, count) -> (index?.pageCounts?.get(id) ?: 0) < count } -> Pages.MISSING
                else -> Pages.COMPLETE
            }
            if (pages == Pages.MISSING) {
                missingPages.addAll(files.keys)
            } else if (pages == Pages.COMPLETE && current.ids.containsAll(coverage.ids)) {
                putAll(files)
            }
        }
    }
    private val written = ConcurrentHashMap<String, String>()

    // A pre-upgrade receipt may still describe an intact EPUB in this group,
    // even when the user is updating just TXT or the shared attachments.
    private fun legacyPages(ids: Set<String>, files: Map<String, String>): Map<String, Int>? {
        val epub = File(destination, "$stem.epub")
        val expected = files[epub.name] ?: return null
        if (!epub.isFile || FileTools.isSymbolicLink(epub) || !FileTools.isWithin(epub, destination) ||
            digest(epub) != expected) return null
        val old = EpubChapters.read(epub) ?: return null
        return old.pageCounts.takeIf { old.hasCompleteIds && old.bookId == index?.bookId && old.ids == ids }
    }

    // If the EPUB was moved, matching individual TXT files can still prove
    // that an illustration is missing. Do not infer chapter IDs from filenames.
    private fun compareLegacyParts(files: Map<String, String>, chapters: Int): Pages {
        fun pages(body: String) = if (body.contains("<img", ignoreCase = true))
            parseChapterBody(body).select("img").size else 0
        var verified = 0
        var images = 0
        for ((relative, expected) in files) {
            if (!relative.startsWith("逐章目录/$stem/")) continue
            val old = File(destination, relative)
            if (!FileTools.isWithin(old, destination)) continue
            val original = FileTools.readCachedText(old) ?: continue
            if (FileTools.sha256(original) != expected) continue
            val count = pages(original)
            val replacement = FileTools.readCachedText(File(parts, old.name))
            if (count > 0 && (replacement == null || pages(replacement) < count)) return Pages.MISSING
            if (replacement != null) verified++
            images += count
        }
        val pictures = files.keys.count { it.startsWith("图片/") }
        if (verified == chapters && images >= pictures) return Pages.COMPLETE
        // No way to assign the old pages to chapters. Require an identical
        // retry for the whole illustrated group, including its companion TXT.
        if (pictures > 0 || images > 0) return Pages.UNKNOWN
        val text = File(destination, "$stem.txt")
        if (text.name in files && text.isFile && !FileTools.isSymbolicLink(text) &&
            text.useLines { lines -> lines.any { it.contains("<img", ignoreCase = true) } }) {
            return Pages.UNKNOWN
        }
        return Pages.COMPLETE
    }

    // Journal intended bytes before rename. On restart only a verified target
    // can acquire its new receipt. Unmatched paths keep the previous record.
    private fun recoverPending(): List<Group> {
        if (!pending.exists()) return readPrevious()
        val restored = readPrevious(pending).mapNotNull { group ->
            val files = group.files.filter { (relative, hash) ->
                val target = File(destination, relative)
                target.isFile && FileTools.isWithin(target, destination) &&
                    !FileTools.isSymbolicLink(target) && digest(target) == hash
            }
            if (files.isEmpty()) null else group.copy(files = files)
        }
        if (restored.isEmpty()) return readPrevious()
        // A moved book may have left its receipt behind. Only the verified files
        // already written for this book supersede that earlier claim.
        val replaced = restored.flatMapTo(mutableSetOf()) { it.files.keys }
        val saved = readPrevious(replaced = replaced)
        val merged = saved.map { it.copy(files = it.files - replaced) }.filter { it.files.isNotEmpty() } + restored
        persist(merged)
        check(pending.delete()) { "无法清除导出恢复记录" }
        return merged
    }

    private fun readPrevious(recordFile: File = receipt, replaced: Set<String> = emptySet()): List<Group> {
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
            val imageCounts = mutableMapOf<String, Int>()
            if (record.has("image_counts")) {
                val counts = record.optJSONObject("image_counts") ?: return emptyList()
                for (id in counts.keys()) {
                    val count = counts.opt(id) as? Int ?: return emptyList()
                    if (id !in covered || count < 0) return emptyList()
                    imageCounts[id] = count
                }
            }
            val files = record.optJSONObject("files") ?: return emptyList()
            val saved = mutableMapOf<String, String>()
            for (key in files.keys()) {
                if (!seen.add(key)) return emptyList()
                saved[key] = files.opt(key) as? String ?: return emptyList()
            }
            val pages = if (record.has("image_counts")) imageCounts else legacyPages(covered, saved)
            result += Group(Coverage(covered, pages), saved)
        }
        if (data.opt("book_id") != index?.bookId) {
            check(seen.none { key ->
                val file = File(destination, key)
                key !in replaced && FileTools.isWithin(file, destination) && file.exists()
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

    private fun checkPageCoverage(relative: String) {
        check(relative !in missingPages) { "新目录缺少原有章节插图，已保留原文件：$relative" }
    }

    /** Formats have separate receipts, but both can update the same attachment directories. */
    fun checkAttachmentPages(options: OutputOptions) {
        for (relative in missingPages) {
            val selected = (options.images && relative.startsWith("图片/")) ||
                (options.chapters && relative.startsWith("逐章目录/"))
            if (selected && File(destination, relative).exists()) checkPageCoverage(relative)
        }
    }

    /** Preflight both formats before the first copy, then recheck at rename time. */
    fun checkTarget(source: File, target: File) {
        if (!target.exists()) return
        val relative = target.relativeTo(destination).invariantSeparatorsPath
        check(target.isFile && FileTools.isWithin(target, destination) && !FileTools.isSymbolicLink(target)) {
            "无法核对原有文件，请更换导出目录：$relative"
        }
        checkPageCoverage(relative)
        val current = digest(target)
        check(current == previous[relative] || current == digest(source)) {
            "同名文件已更改或无法确认包含原有章节，已保留原文件，请更换导出目录：$relative"
        }
    }

    @Synchronized
    private fun plan(entries: Map<String, String>) {
        if (index == null || current == null || entries.isEmpty()) return
        val updated = planned + entries
        JsonFiles.write(pending, current.toJson(updated).put("book_id", index.bookId))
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
            checkPageCoverage(relative)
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
        if (written.isEmpty() || current == null) return
        val byCoverage = linkedMapOf<Coverage, MutableMap<String, String>>()
        for (group in groups) {
            val previous = group.files - written.keys
            if (previous.isNotEmpty()) byCoverage.getOrPut(group.coverage) { mutableMapOf() }.putAll(previous)
        }
        byCoverage.getOrPut(current) { mutableMapOf() }.putAll(written)
        persist(byCoverage.map { Group(it.key, it.value) })
        pending.delete()
    }

    private fun persist(recordsToSave: List<Group>) {
        val records = JSONArray()
        for ((coverage, files) in recordsToSave) records.put(coverage.toJson(files))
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

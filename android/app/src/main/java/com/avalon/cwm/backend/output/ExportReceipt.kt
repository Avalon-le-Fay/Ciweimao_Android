package com.avalon.cwm.backend.output

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.export.ChapterPages
import com.avalon.cwm.backend.export.EpubChapters
import com.avalon.cwm.backend.export.recoverPartPages
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile

/**
 * A TXT (or a single illustration) has no embedded book ID. Keep the identity
 * and digests in private storage, independent of outputs removed after export.
 * A missing, stale or unreadable receipt permits only byte-identical retries.
 */
internal class ExportReceipt(private val paths: RuntimePaths, private val destination: File, private val stem: String) {
    companion object {
        private fun receiptFile(paths: RuntimePaths, destination: File, stem: String) = File(
            File(paths.root, ".exports"), FileTools.sha256(destination.canonicalPath + "/" + stem) + ".json",
        )

        private fun pendingFile(receipt: File) = File(receipt.parentFile, receipt.name + ".pending")
        private fun textMarker(receipt: File) = File(receipt.parentFile, receipt.name + ".txt")

        private fun digest(file: File, limit: Long = Long.MAX_VALUE): String =
            FileTools.hexDigest(FileTools.digest(file, limit))

        // Numeric titles can collide with chapter cache names. Retain old versions
        // even when the same path is reused. This history never authorizes a write.
        private val cacheTitle = Regex("[1-9][0-9]*(?:_[0-9]+)?")
        private fun history(folder: File, stem: String) = File(folder, "$stem.history")

        @Synchronized
        private fun rememberText(receipt: File, stem: String, hashes: Set<String>) {
            if (!cacheTitle.matches(stem)) return
            val file = history(requireNotNull(receipt.parentFile), stem)
            val versions = if (file.exists()) file.readLines().toMutableSet() else mutableSetOf()
            if (versions.addAll(hashes)) JsonFiles.writeTextAtomic(file, versions.joinToString("\n"))
        }

        // The path can change when a backup is moved. Match saved bytes only
        // to veto deletion, never to authorize ownership of a new destination.
        fun exportedTextHashes(paths: RuntimePaths, checkActive: () -> Unit): Set<String> = buildSet {
            val folder = paths.stateFile(".exports")
            if (!folder.exists()) return@buildSet
            for (file in checkNotNull(folder.listFiles()) { "无法核对导出记录" }) {
                checkActive()
                if (file.name.endsWith(".history")) {
                    file.forEachLine { add(it) }
                } else if (file.name.endsWith(".json.txt")) {
                    FileTools.readCachedText(file)?.let { add(it) }
                } else if (file.name.endsWith(".json") || file.name.endsWith(".json.pending")) {
                    val data = JsonFiles.readObject(file) ?: continue
                    val groups = data.optJSONArray("groups") ?: JSONArray().put(data)
                    for (i in 0 until groups.length()) {
                        val files = groups.optJSONObject(i)?.optJSONObject("files") ?: continue
                        for (name in files.keys()) {
                            if ('/' !in name && name.endsWith(".txt")) add(files.optString(name))
                        }
                    }
                }
            }
        }

        fun matchesText(file: File, hashes: Set<String>): Boolean =
            hashes.isNotEmpty() && file.isFile && digest(file) in hashes

        // A moved and annotated export has a different digest. Recognize old
        // writer layout too, including files exported before history existed.
        @JvmOverloads
        fun possibleEditedText(paths: RuntimePaths, file: File, trustName: Boolean = true): Boolean {
            if (!file.isFile) return false
            val known = trustName && history(paths.stateFile(".exports"), file.nameWithoutExtension).exists()
            // Encrypted chapters can be one very long line. Bound the sample
            // and stop as soon as the text is recognizably a book or binary.
            return file.inputStream().buffered().use { input ->
                input.mark(2)
                val prefix = (input.read() shl 8) or input.read()
                input.reset()
                // Text editors can save annotated copies with either UTF-16 BOM.
                val reader = input.reader(if (prefix == 0xfeff || prefix == 0xfffe) Charsets.UTF_16 else Charsets.UTF_8)
                val buffer = CharArray(4096)
                var newlines = 0
                var indented = false
                while (true) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    for (i in 0 until count) {
                        when (buffer[i]) {
                            '\uFFFD', '\u0000' -> return@use false
                            '\r' -> continue
                            '\n' -> newlines++
                            '　' -> {
                                if (indented) return@use true
                                indented = newlines >= 2
                                newlines = 0
                                continue
                            }
                            else -> newlines = 0
                        }
                        indented = false
                    }
                    if (known) return@use true
                }
                false
            }
        }

        // A stale or unreadable receipt is still reason to avoid deleting a possible export.
        fun exists(paths: RuntimePaths, destination: File, stem: String): Boolean {
            val receipt = receiptFile(paths, destination, stem)
            return receipt.exists() || pendingFile(receipt).exists() || textMarker(receipt).exists()
        }
    }

    private val index = EpubChapters.local(paths.output, stem)?.takeIf { it.hasCompleteIds }
    private val receipt = receiptFile(paths, destination, stem)
    // Each group shares one chapter list. Keeping it once per exported generation
    // avoids storing thousands of identical ID lists for individual chapter files.
    private data class Coverage(val ids: Set<String>, val pages: ChapterPages?) {
        fun toJson(files: Map<String, String>): JSONObject = JSONObject()
            .put("ids", JSONArray(ids))
            .also { pages?.writeTo(it) }
            .put("files", JSONObject(files))
    }
    private data class Group(
        val coverage: Coverage, val files: Map<String, String>,
        // An unverified association is never written back as an inventory.
        val companionPages: ChapterPages? = null,
    )
    private enum class Pages { COMPLETE, MISSING, UNKNOWN }

    private val pending = pendingFile(receipt)
    private val planned = mutableMapOf<String, String>()
    private val current = index?.let { Coverage(it.ids, it.pages) }
    private val groups = recoverPending()
    private val missingPages = mutableSetOf<String>()
    // A retry with the same bytes but less evidence must preserve the old
    // record, both in the pending journal and after a successful export.
    private val retainOnRetry = mutableMapOf<String, String>()
    private var appendOnlyText: String? = null
    private var appendOnlyEpub: Pair<String, Set<String>>? = null
    private val previous = buildMap<String, String> {
        if (current != null) for ((coverage, files, companion) in groups) {
            val pages = when {
                coverage.pages == null -> compareLegacyParts(files, coverage.ids, companion = companion)
                current.pages == null -> Pages.UNKNOWN
                coverage.pages.missingFrom(current.pages) != null -> Pages.MISSING
                // Some intermediate versions copied the companion EPUB's counts
                // into a joint receipt. Verify the text and its parts independently.
                coverage.pages.needsPartCheck(current.pages) ||
                    (coverage.pages.body == null && files.keys.any { it != "$stem.epub" }) ->
                    compareLegacyParts(files, coverage.ids, coverage.pages.total.values.sum(), companion)
                else -> Pages.COMPLETE
            }
            if (pages != Pages.COMPLETE || current.pages?.body == null || !current.ids.containsAll(coverage.ids))
                retainOnRetry.putAll(files)
            if (pages == Pages.MISSING) {
                missingPages.addAll(files.keys)
            } else if (pages == Pages.COMPLETE && current.ids.containsAll(coverage.ids)) {
                putAll(files)
            } else if (pages == Pages.UNKNOWN &&
                current.ids.size > coverage.ids.size && current.ids.take(coverage.ids.size) == coverage.ids.toList() &&
                current.pages?.body != null && "illustrations" !in index?.missingImages.orEmpty()) {
                // A strict extension of either format grants no rights over
                // the other format or any attachments in the same receipt.
                val epub = "$stem.epub"
                if (epub in files) appendOnlyEpub = files.getValue(epub) to coverage.ids
                files["$stem.txt"]?.let { appendOnlyText = it }
            }
        }
    }
    private val written = ConcurrentHashMap<String, String>()

    // Older releases grouped all exports with the same set of chapter IDs,
    // even if the EPUB and TXT came from different editions.
    private fun legacyPages(ids: Set<String>, files: Map<String, String>): ChapterPages? {
        val epub = File(destination, "$stem.epub")
        val expected = files[epub.name] ?: return null
        if (!epub.isFile || FileTools.isSymbolicLink(epub) || !FileTools.isWithin(epub, destination) ||
            digest(epub) != expected) return null
        val old = EpubChapters.read(epub) ?: return null
        return old.pages.takeIf { old.hasCompleteIds && old.bookId == index?.bookId && old.ids == ids }
    }

    // A legacy TXT without its parts can still prove a same-position URL
    // correction. Require identical surrounding text and every image position.
    private fun sameImagePositions(text: File, ids: Set<String>, pages: ChapterPages): Boolean {
        val next = index?.pages ?: return false
        val source = File(paths.output, text.name)
        if (!source.isFile || ids.toList() != index.ids.toList() || pages != next || pages.body == null) return false
        val img = Regex("""<img\s+src=(?:"[^"<>]+"|'[^'<>]+')\s*/?>""", RegexOption.IGNORE_CASE)
        var count = 0
        text.bufferedReader().use { old ->
            source.bufferedReader().use { updated ->
                while (true) {
                    val line = old.readLine() ?: break
                    val changed = updated.readLine() ?: return false
                    if ('\u0000' in line || '\u0000' in changed ||
                        img.replace(line) { count++; "\u0000" } != img.replace(changed, "\u0000")) return false
                }
                return updated.readLine() == null && count > 0 && count == pages.total.values.sum()
            }
        }
    }

    // TXT decodes escaped markup. Discount a surplus tag only when the
    // corresponding EPUB chapter visibly prints it and every asset survives.
    private fun printedExamples(
        original: ChapterPages, rendered: ChapterPages, updated: ChapterPages, urls: Set<String>,
    ): Boolean {
        if (rendered.body == null || rendered.missingFrom(updated) != null) return false
        val surplus = original.total.mapValues { (id, n) -> n - (rendered.total[id] ?: 0) }
            .filterValues { it > 0 }.toMutableMap()
        if (surplus.isEmpty()) return false
        ZipFile(File(destination, "$stem.epub")).use { zip ->
            for (entry in zip.entries()) {
                val id = entry.name.substringAfterLast("_c", "").removeSuffix(".xhtml")
                val count = surplus[id] ?: continue
                val html = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                val body = Jsoup.parse(html).body()
                body.selectFirst("h1")?.remove()
                val examples = Jsoup.parseBodyFragment(body.text()).select("img")
                if (examples.count { it.attr("src").trim() in urls } != count) return false
                surplus.remove(id)
            }
        }
        return surplus.isEmpty()
    }

    private fun compareLegacyParts(
        files: Map<String, String>, ids: Set<String>, minimum: Int = 0, companion: ChapterPages? = null,
    ): Pages {
        val text = File(destination, "$stem.txt")
        val parts = files.filterKeys { it.startsWith("逐章目录/$stem/") }.mapKeys { File(destination, it.key) }
        val pictures = files.filterKeys { it.startsWith("图片/$stem/") }.mapKeys { it.key.substringAfterLast('/') }
        val knownText = text.name in files && text.isFile && !FileTools.isSymbolicLink(text) &&
            FileTools.isWithin(text, destination) && digest(text) == files[text.name]
        if (knownText && parts.size == ids.size && parts.keys.all { FileTools.isWithin(it, destination) }) {
            val old = recoverPartPages(text, ids, parts, minimumAssets = pictures.size)
            if (old != null && old.total.values.sum() >= minimum) {
                if (old.total.isEmpty()) return Pages.COMPLETE
                val updated = index?.pages ?: return Pages.UNKNOWN
                if (old.missingFrom(updated) != null) {
                    // Only re-evaluate surplus tags when every original image is
                    // unchanged. Equal bytes do not imply the same source URL.
                    if (index.ids.take(ids.size) != ids.toList()) return Pages.MISSING
                    val urls = index.cachedImages?.retainedUrls(pictures)
                    if (urls == null && pictures.isNotEmpty()) return Pages.MISSING
                    // With a TXT and its parts alone, a byte-identical part
                    // preserves all references. An EPUB requires separate proof.
                    if (urls == null && "$stem.epub" in files) return Pages.UNKNOWN
                    val verified = recoverPartPages(text, ids, parts, urls,
                        File(paths.chapterOutput, stem), pictures.size) ?: return Pages.MISSING
                    if (verified.total.values.sum() < minimum) return Pages.MISSING
                    if (verified.missingFrom(updated) != null && (urls == null || companion == null ||
                            !printedExamples(verified, companion, updated, urls))) return Pages.MISSING
                }
                if ("illustrations" !in index.missingImages) return Pages.COMPLETE
            }
        }
        if (knownText && parts.isEmpty() && companion != null &&
            (pictures.isEmpty() || index?.cachedImages?.retainedUrls(pictures) != null) &&
            sameImagePositions(text, ids, companion))
            return Pages.COMPLETE
        if (pictures.isNotEmpty() || minimum > 0 || parts.isNotEmpty() ||
            (knownText && text.useLines { lines -> lines.any { it.contains("<img", ignoreCase = true) } })) {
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
            val files = record.optJSONObject("files") ?: return emptyList()
            val saved = mutableMapOf<String, String>()
            for (key in files.keys()) {
                if (!seen.add(key)) return emptyList()
                saved[key] = files.opt(key) as? String ?: return emptyList()
            }
            val stored = try {
                ChapterPages.read(record, covered)
            } catch (_: org.json.JSONException) {
                return emptyList()
            } catch (_: IllegalStateException) {
                return emptyList()
            }
            // An intact EPUB proves its own counts only. Keep that evidence
            // separate even if a later save or recovery rewrites this receipt.
            val companion = if (stored?.body == null) legacyPages(covered, saved) else null
            if (companion != null) {
                val name = "$stem.epub"
                result += Group(Coverage(covered, companion), mapOf(name to saved.getValue(name)))
                saved.remove(name)
            }
            // Old releases could serialize an unknown image inventory as {}.
            if (saved.isNotEmpty()) {
                val pages = stored?.takeIf { it.body != null || it.total.isNotEmpty() }
                result += Group(Coverage(covered, pages), saved, companion)
            }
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
        if (current == previous[relative] || current == digest(source)) return
        // Recheck the exact source being installed, including the temporary
        // file at rename. A TXT-only rescue must not read a broken local EPUB.
        val append = when (relative) {
            "$stem.txt" -> current == appendOnlyText && source.length() > target.length() &&
                digest(source, target.length()) == current
            "$stem.epub" -> appendOnlyEpub?.let { (expected, ids) ->
                current == expected && EpubChapters.retainsChapters(target, source, ids)
            } == true
            else -> false
        }
        check(append) {
            "同名文件已更改或无法确认包含原有章节，已保留原文件，请更换导出目录：$relative"
        }
    }

    @Synchronized
    private fun plan(entries: Map<String, String>) {
        if (index == null || current == null || entries.isEmpty()) return
        val updated = (planned + entries).filter { (name, hash) -> retainOnRetry[name] != hash }
        if (updated.isNotEmpty()) JsonFiles.write(pending, current.toJson(updated).put("book_id", index.bookId))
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
        if (relative == "$stem.txt" && cacheTitle.matches(stem)) {
            val versions = groups.mapNotNullTo(mutableSetOf()) { it.files[relative] }
            FileTools.readCachedText(textMarker(receipt))?.let { versions.add(it) }
            versions.add(expected)
            rememberText(receipt, stem, versions)
        }
        // Legacy books without chapter IDs cannot authorize any overwrite.
        // Record their TXT before installation solely to prevent cache deletion.
        if (index == null && relative == "$stem.txt") JsonFiles.writeTextAtomic(textMarker(receipt), expected)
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
        val updated = written.filter { (name, hash) -> retainOnRetry[name] != hash }
        for (group in groups) {
            val previous = group.files - updated.keys
            if (previous.isNotEmpty()) byCoverage.getOrPut(group.coverage) { mutableMapOf() }.putAll(previous)
        }
        if (updated.isNotEmpty()) byCoverage.getOrPut(current) { mutableMapOf() }.putAll(updated)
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

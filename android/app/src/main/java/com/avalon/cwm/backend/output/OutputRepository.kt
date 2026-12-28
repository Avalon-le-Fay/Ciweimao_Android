package com.avalon.cwm.backend.output

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.core.RuntimePublication
import com.avalon.cwm.backend.core.TEMPORARY_OUTPUT_DOWNLOAD
import com.avalon.cwm.backend.local.CiweimaoDatabase
import com.avalon.cwm.backend.export.EpubChapters
import com.avalon.cwm.backend.export.ChapterRevisions
import com.avalon.cwm.backend.export.BookPublication
import com.avalon.cwm.backend.export.chapterBodyContent
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.Locale
import java.util.concurrent.Callable
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class OutputRepository(
    private val paths: RuntimePaths,
    private val settings: OutputSettingsRepository,
    private val outputGenerationRunning: () -> Boolean,
    private val onChanged: () -> Unit,
) {
    private val prepared = ConcurrentHashMap<String, PreparedDownload>()
    private val expiryWorker = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "cwm-download-expiry")
    }

    init {
        cleanupOrphanedDownloads()
        synchronized(RuntimePublication) {
            val pending = JsonFiles.readObject(cleanupFile)
            val stem = pending?.opt("stem") as? String
            if (stem != null && FileTools.directOutputFile(paths.output, "$stem.txt") != null &&
                stem.isNotBlank() && stem != "." && stem != ".." && File(stem).name == stem) {
                val current = JsonFiles.readObject(FileTools.publicationInfo(paths.output, stem))
                if (current?.opt("generation") == pending.opt("generation") && current != null) {
                    purgeResidue(stem, pending.opt("cache_id") as? String)
                }
                cleanupFile.delete()
            }
        }
    }

    @Synchronized
    fun close() {
        expiryWorker.shutdownNow()
        prepared.keys.forEach(::expirePreparedDownload)
    }

    fun select(rawNames: Iterable<Any?>): Pair<List<SelectedOutput>, List<String>> {
        val files = mutableListOf<SelectedOutput>()
        val missing = mutableListOf<String>()
        val seen = mutableSetOf<String>()
        rawNames.forEach { raw ->
            val name = raw as? String
            if (name.isNullOrEmpty()) {
                missing += raw?.toString().orEmpty()
                return@forEach
            }
            if (!seen.add(name)) return@forEach
            val file = FileTools.directOutputFile(paths.output, name)
            if (file == null || !file.isFile) {
                missing += name
            } else {
                files += SelectedOutput(file.name, file)
            }
        }
        return files to missing
    }

    /** The server holds its file-operation lock through opening the response or creating the archive. */
    internal fun selectDownload(
        names: List<Any?>,
        expectedVersions: JSONObject,
    ): Pair<List<SelectedOutput>, List<String>> {
        RuntimePublication.requireRecovered(paths.root)
        val selected = select(names)
        if (selected.second.isEmpty()) versions(selected.first.map { it.name }, expectedVersions)
        return selected
    }

    fun optionalPlan(
        files: List<SelectedOutput>,
        options: OutputOptions,
    ): OptionalOutputPlan {
        val directories = mutableListOf<String>()
        val entries = mutableListOf<OptionalOutputEntry>()
        val missing = mutableListOf<String>()
        val stems = files.map(SelectedOutput::stem).distinct()
        val kinds = buildList {
            if (options.chapters) add("chapters" to "逐章目录")
            if (options.images) add("images" to "图片")
        }
        val indexes = if (kinds.isEmpty()) emptyMap() else stems.associateWith { EpubChapters.local(paths.output, it) }
        kinds.forEach { (kind, displayDirectory) ->
            stems.forEach { stem ->
                val targetDirectory = "$displayDirectory/$stem"
                directories += targetDirectory
                val sourceRoot = optionalSourceDirectory(stem, kind)
                if (sourceRoot == null) {
                    missing += targetDirectory
                } else {
                    val index = indexes[stem]
                    val available = FileTools.walkRegularFiles(sourceRoot)
                    val usable = if (kind == "chapters") {
                        // Real chapters have a separate TXT. Pending notices appear
                        // only in the combined editions and are excluded by the index.
                        val expected = BookPublication.expectedParts(paths.output, stem)
                        available.filter { (relative, file) ->
                            file.extension.equals("txt", ignoreCase = true) &&
                                FileTools.readCachedText(file)?.let { raw ->
                                    if (expected != null) expected.opt(relative) == FileTools.sha256(raw)
                                    else {
                                        val body = chapterBodyContent(raw)
                                        body.text.isNotEmpty() || body.imageUrls.isNotEmpty()
                                    }
                                } == true
                        }.also { parts ->
                            if (parts.size < (index?.count ?: 1) || parts.size != available.size ||
                                (expected != null && parts.size != expected.length())) {
                                missing += targetDirectory
                            }
                        }
                    } else {
                        val expected = index?.illustrations.orEmpty()
                        val verified = if (index?.illustrationsKnown == true && expected.isEmpty()) {
                            emptyList()
                        } else verifiedImages(available, expected)
                        if ("illustrations" in index?.missingImages.orEmpty() ||
                            verified.size < expected.size || verified.size != available.size) {
                            missing += targetDirectory
                        }
                        verified
                    }
                    usable.forEach { (relative, source) ->
                        entries += OptionalOutputEntry(
                            archivePath = "$targetDirectory/$relative",
                            source = source,
                        )
                    }
                }
            }
        }
        return OptionalOutputPlan(directories, entries, missing)
    }

    private fun verifiedImages(
        available: List<Pair<String, File>>,
        expected: List<String>,
    ): List<Pair<String, File>> {
        // Older standalone TXT files may lack an inventory. An empty image
        // directory is also valid for a text-only book.
        if (expected.isEmpty()) return available.filter { it.second.length() > 0L }

        // EpubWriter emits img_N in source order. A missing first file must
        // never shift a later image onto the wrong external filename.
        val numbered = Regex("""img_([0-9]+)\.[^.]+""")
        val byPosition = available.any { numbered.matches(it.first) }
        val positions = mutableSetOf<Int>()
        val remaining = expected.groupingBy { it }.eachCount().toMutableMap()
        return available.filter { (relative, file) ->
            val length = file.length()
            if (length == 0L) return@filter false
            val key = try {
                "$length:${computeCrc32(file)}"
            } catch (_: java.io.IOException) {
                return@filter false
            }
            if (byPosition) {
                val position = numbered.matchEntire(relative)?.groupValues?.get(1)?.toIntOrNull()
                    ?: return@filter false
                expected.getOrNull(position) == key && positions.add(position)
            } else {
                // Legacy exports use arbitrary names. Consume one occurrence
                // per file, including duplicate images from different URLs.
                val count = remaining[key] ?: return@filter false
                if (count == 1) remaining.remove(key) else remaining[key] = count - 1
                true
            }
        }
    }

    private fun optionalSourceDirectory(stem: String, kind: String): File? {
        val candidates = when (kind) {
            "chapters" -> listOfNotNull(directChild(paths.chapterOutput, stem))
            "images" -> buildList {
                directChild(paths.imageCache, stem)?.let { add(it) }
                bookIdForSafeName(stem)?.let { bookId ->
                    add(File(File(File(paths.data, "decrypted"), bookId), "images"))
                }
            }
            else -> emptyList()
        }
        return candidates.firstOrNull { candidate ->
            candidate.isDirectory &&
                !FileTools.isSymbolicLink(candidate) &&
                FileTools.isWithin(candidate, paths.root)
        }
    }

    private fun directChild(root: File, leaf: String): File? {
        if (leaf.isBlank() || leaf == "." || leaf == ".." || leaf.contains('/') || leaf.contains(92.toChar())) return null
        val candidate = File(root, leaf)
        return candidate.takeIf {
            runCatching { it.canonicalFile.parentFile == root.canonicalFile }.getOrDefault(false)
        }
    }

    private fun bookIdForSafeName(safeName: String): String? {
        val info = JsonFiles.readObject(FileTools.publicationInfo(paths.output, safeName))
        val id = info?.optString("book_id")?.takeIf { it.toLongOrNull() != null }
        if (id != null && info.optString("selection").isNotEmpty()) {
            // A partial output is stored under a different name from the whole book.
            val meta = JsonFiles.readObject(File(paths.outputCache, "$id/.meta.json"))
            if (meta?.optString("book_id") == id) return id
        }
        val candidate = lookupCachedBook(safeName) ?: return null
        // An online attempt can leave the only matching cache even if its
        // publication failed because a different local book owns this title.
        val owner = try { EpubChapters.local(paths.output, safeName)?.bookId } catch (_: Exception) { return null }
        return candidate.takeIf { owner == null || owner == it }
    }

    private fun lookupCachedBook(safeName: String): String? {
        val withoutMetadata = mutableListOf<File>()
        val matches = mutableListOf<String>()
        paths.outputCache.listFiles()?.filter(File::isDirectory)?.forEach { directory ->
            if (directory.name.toLongOrNull() == null || FileTools.isSymbolicLink(directory)) return@forEach
            val metadata = JsonFiles.readObject(File(directory, ".meta.json"))
            if (metadata != null) {
                if (metadata.optString("safe") == safeName) matches += directory.name
            } else {
                withoutMetadata += directory
            }
        }
        if (withoutMetadata.isEmpty() || matches.size > 1) return matches.singleOrNull()
        val database = runCatching { CiweimaoDatabase.openReadOnly(paths.database) }.getOrNull()
            ?: return null
        database.use { db ->
            for (directory in withoutMetadata) {
                if (FileTools.sanitizeName(db.getBookInfo(directory.name.toLong()).optString("book_name")) == safeName) {
                    matches += directory.name
                }
            }
        }
        return matches.singleOrNull()
    }

    fun buildArchive(
        files: List<SelectedOutput>,
        options: OutputOptions,
    ): Pair<File, List<String>> {
        require(files.isNotEmpty()) { "未选择要下载的文件" }
        RuntimePublication.requireRecovered(paths.root)
        files.forEach { BookPublication.requireIntact(it.file) }
        val plan = optionalPlan(files, options)
        val targets = ExportTargets(null)
        files.forEach { targets.reserve(it.name) }
        plan.directories.forEach { targets.reserve(it) }
        plan.entries.forEach { targets.reserve(it.archivePath) }
        val archive = File.createTempFile("cwm-outputs-", ".zip", paths.root)
        try {
            ZipOutputStream(archive.outputStream().buffered(IO_BUFFER_SIZE)).use { zip ->
                zip.setLevel(Deflater.BEST_SPEED)
                files.forEach { selected ->
                    addZipFile(zip, selected.name, selected.file)
                }
                val seenDirectories = mutableSetOf<String>()
                plan.directories.forEach { directory ->
                    val parent = directory.substringBefore('/') + "/"
                    val child = directory.trimEnd('/') + "/"
                    if (seenDirectories.add(parent)) addEmptyZipDirectory(zip, parent)
                    if (seenDirectories.add(child)) addEmptyZipDirectory(zip, child)
                }
                plan.entries.forEach { entry ->
                    addZipFile(zip, entry.archivePath, entry.source)
                }
            }
            return archive to plan.missing
        } catch (error: Throwable) {
            archive.delete()
            throw error
        }
    }

    fun prepareDownload(
        files: List<SelectedOutput>,
        options: OutputOptions,
    ): Pair<PreparedDownload, List<String>> {
        RuntimePublication.requireRecovered(paths.root)
        val single = files.singleOrNull()?.takeUnless { options.hasOptionalContent }
        val (download, missing) = if (single == null) {
            buildArchive(files, options)
        } else {
            // A later delete, replacement or expiry must affect only one of
            // the two copies. The token always owns a private snapshot.
            BookPublication.requireIntact(single.file)
            val copy = File.createTempFile("cwm-outputs-", ".tmp", paths.root)
            try {
                FileTools.copyVerified(single.file, copy)
                copy to emptyList<String>()
            } catch (error: Throwable) {
                copy.delete()
                throw error
            }
        }
        val token = UUID.randomUUID().toString().replace("-", "")
        val item = PreparedDownload(
            token = token,
            file = download,
            filename = single?.name ?: "cwm-outputs.zip",
            mimeType = when (single?.file?.extension?.lowercase(Locale.ROOT)) {
                "txt" -> "text/plain; charset=utf-8"
                "epub" -> "application/epub+zip"
                else -> "application/zip"
            },
            expiresAtMillis = System.currentTimeMillis() + PREPARED_TTL_MILLIS,
        )
        synchronized(this) {
            if (expiryWorker.isShutdown) {
                download.delete()
                error("服务已停止，无法准备下载")
            }
            prepared[token] = item
            expiryWorker.schedule(
                { expirePreparedDownload(token) },
                PREPARED_TTL_MILLIS,
                TimeUnit.MILLISECONDS,
            )
        }
        return item to missing
    }

    fun preparedDownload(token: String): PreparedDownload? {
        val item = prepared[token] ?: return null
        if (item.expired || !item.file.isFile) {
            expirePreparedDownload(token)
            return null
        }
        return item
    }

    @Synchronized
    fun preparedTransferClosed(token: String) {
        if (!prepared.containsKey(token)) return
        expiryWorker.schedule(
            { expirePreparedDownload(token) },
            TRANSFER_CLOSE_GRACE_MILLIS,
            TimeUnit.MILLISECONDS,
        )
    }

    fun completePreparedDownload(token: String) {
        expirePreparedDownload(token)
    }

    private fun cleanupOrphanedDownloads() {
        paths.root.listFiles()?.forEach { file ->
            if (file.isFile && TEMPORARY_OUTPUT_DOWNLOAD.matches(file.name)) {
                file.delete()
            }
        }
    }

    private fun expirePreparedDownload(token: String) {
        prepared.remove(token)?.file?.delete()
    }

    private fun addEmptyZipDirectory(zip: ZipOutputStream, rawName: String) {
        val name = rawName.trimStart('/').replace('\\', '/').trimEnd('/') + "/"
        require(name.isNotBlank() && !name.startsWith("../") && "/../" !in name) { "归档目录无效" }
        zip.putNextEntry(ZipEntry(name))
        zip.closeEntry()
    }

    private fun addZipFile(zip: ZipOutputStream, rawName: String, source: File) {
        require(source.isFile && !FileTools.isSymbolicLink(source)) { "归档源文件无效" }
        val name = rawName.trimStart('/').replace('\\', '/')
        require(name.isNotBlank() && !name.startsWith("../") && "/../" !in name) {
            "归档路径无效"
        }
        val ext = source.extension.lowercase(Locale.ROOT)
        if (ext in PRECOMPRESSED_EXTENSIONS) {
            val size = source.length()
            val crc = computeCrc32(source)
            val entry = ZipEntry(name).apply {
                method = ZipEntry.STORED
                this.size = size
                compressedSize = size
                this.crc = crc
            }
            zip.putNextEntry(entry)
            source.inputStream().buffered(IO_BUFFER_SIZE).use { input ->
                input.copyTo(zip, bufferSize = IO_BUFFER_SIZE)
            }
            zip.closeEntry()
        } else {
            zip.putNextEntry(ZipEntry(name))
            source.inputStream().buffered(IO_BUFFER_SIZE).use { input ->
                input.copyTo(zip, bufferSize = IO_BUFFER_SIZE)
            }
            zip.closeEntry()
        }
    }

    private fun computeCrc32(source: File): Long {
        val crc = CRC32()
        val buffer = ByteArray(IO_BUFFER_SIZE)
        source.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                crc.update(buffer, 0, read)
            }
        }
        return crc.value
    }

    private val cleanupFile get() = paths.stateFile(".pending-output-cleanup")

    private fun removeProduct(file: File, cacheId: String?): Boolean = try {
        val stem = file.nameWithoutExtension
        val marker = JsonFiles.readObject(FileTools.publicationInfo(paths.output, stem))
        val sibling = File(paths.output, "$stem." + if (file.extension.equals("txt", true)) "epub" else "txt")
        if (!sibling.exists() && marker?.opt("generation") is String) {
            (marker.opt("book_id") as? String)?.let { ChapterRevisions.preserveBeforeRemoval(paths, it) }
            JsonFiles.write(cleanupFile, JSONObject().put("stem", stem).put("cache_id", cacheId)
                .put("generation", marker.getString("generation")))
        }
        if (file.extension.equals("epub", ignoreCase = true)) EpubChapters.keepTextIndex(file)
        file.delete()
    } catch (_: Exception) {
        false
    }

    private fun versions(names: List<String>, expected: JSONObject?): Map<String, String> {
        val message = "成品已变化，请刷新列表并重新确认"
        if (expected != null) check(names.isNotEmpty() && names.size == expected.length()) { message }
        return names.associateWith { name ->
            val file = FileTools.directOutputFile(paths.output, name)
            val actual = file?.takeIf { it.isFile }?.let(FileTools::outputVersion)
            check(expected == null || (actual != null && expected.opt(name) == actual)) { message }
            actual.orEmpty()
        }
    }

    fun deleteOutputs(rawNames: Iterable<Any?>, expectedVersions: JSONObject? = null): JSONObject {
        check(!outputGenerationRunning()) { "请等待下载或解密任务完成后再删除成品" }
        return synchronized(RuntimePublication) {
            RuntimePublication.requireRecovered(paths.root)
            val names = rawNames.map { it as? String ?: "" }.distinct()
            versions(names, expectedVersions)
            deleteConfirmed(names)
        }
    }

    private fun deleteConfirmed(names: List<String>): JSONObject {
        val deleted = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val purged = mutableListOf<String>()
        names.forEach { name ->
            val file = FileTools.directOutputFile(paths.output, name)
            val cacheId = file?.takeIf { it.isFile }?.let { bookIdForSafeName(it.nameWithoutExtension) }
            if (file == null || !file.isFile || !removeProduct(file, cacheId)) {
                failed += name
            } else {
                deleted += file.name
                purged += purgeResidue(file.nameWithoutExtension, cacheId)
            }
        }
        if (deleted.isNotEmpty() || purged.isNotEmpty()) onChanged()
        return JSONObject()
            .put("ok", true)
            .put("deleted", org.json.JSONArray(deleted))
            .put("failed", org.json.JSONArray(failed))
            .put("purged", org.json.JSONArray(purged))
    }

    private fun purgeResidue(stem: String, cacheId: String?): List<String> {
        // 删除或自动清理单一格式时，另一格式仍可连同逐章目录和图片一起导出。
        val siblings = paths.output.listFiles() ?: return emptyList()
        if (siblings.any { it.isFile && it.nameWithoutExtension == stem &&
                it.extension.lowercase(Locale.ROOT) in setOf("txt", "epub") }) return emptyList()
        val purged = mutableListOf<String>()
        removeGeneratedDirectory(paths.chapterOutput, stem, "txt/$stem", purged)
        val index = runCatching { EpubChapters.local(paths.output, stem, includeRemoved = true) }.getOrNull()
        val owner = index?.bookId
        if (owner != null && index.cacheKind == "local") {
            val directory = File(paths.textCache, stem)
            purgePublishedChapters(File(directory, owner), index, online = false)
            if (directory.delete()) purged += "cache/texts/$stem"
        }
        removeGeneratedDirectory(paths.imageCache, stem, "cache/images/$stem", purged)
        File(paths.imageCache, ".$stem.urlmap.json").delete()
        EpubChapters.index(paths.output, stem).delete()
        BookPublication.partsIndex(paths.output, stem).delete()
        FileTools.publicationInfo(paths.output, stem).delete()
        // Excerpts and the full book can share one online chapter cache.
        val shared = cacheId != null && siblings.asSequence()
            .filter { it.isFile && it.extension.lowercase(Locale.ROOT) in setOf("txt", "epub") }
            .map { it.nameWithoutExtension }.distinct().any { other ->
                val marker = FileTools.publicationInfo(paths.output, other)
                val otherId = JsonFiles.readObject(marker)?.optString("book_id")?.takeIf { it.toLongOrNull() != null }
                otherId == cacheId || (otherId == null && (other.startsWith("${stem}_节选") ||
                    runCatching { EpubChapters.local(paths.output, other)?.bookId == cacheId }.getOrDefault(true)))
            }
        cacheId?.takeUnless { shared }?.let { bookId ->
            val directory = File(paths.outputCache, bookId)
            if (index?.bookId == bookId && index.cacheKind == "online") {
                purgePublishedChapters(directory, index, online = true)
            }
            if (!FileTools.isSymbolicLink(directory) && directory.list()?.all { it == ".meta.json" } == true) {
                removeGeneratedDirectory(paths.outputCache, bookId, "cache/$bookId", purged)
            }
        }
        cleanupFile.delete()
        return purged
    }

    // A failed refresh may already have stored new chapters under the same
    // title. Remove only byte-identical cache entries from this publication.
    private fun purgePublishedChapters(directory: File, index: EpubChapters, online: Boolean) {
        val hashes = index.cacheDigests ?: return
        if (!directory.isDirectory || FileTools.isSymbolicLink(directory) ||
            !FileTools.isWithin(directory, if (online) paths.outputCache else paths.textCache)) return
        for (id in index.ids) {
            val body = File(directory, "$id.txt")
            val title = File(directory, "$id.title")
            val stamp = File(directory, if (online) ".$id.sha256" else ".$id.txt.sha256")
            if (online && File(directory, ".$id.previous.json").exists()) continue
            val raw = FileTools.readCachedText(body) ?: continue
            val heading = if (online) FileTools.readCachedText(title) ?: continue else ""
            val hash = FileTools.chapterDigest(directory.name, id, heading, raw)
            if (hash != hashes.opt(id) || hash != FileTools.readCachedText(stamp)) continue
            if (body.delete()) {
                stamp.delete()
                if (online) title.delete()
            }
        }
        if (!online) directory.delete()
    }

    private fun removeGeneratedDirectory(
        root: File,
        leaf: String,
        label: String,
        purged: MutableList<String>,
    ) {
        val directory = File(root, leaf)
        if (!directory.isDirectory ||
            FileTools.isSymbolicLink(directory) ||
            !FileTools.isWithin(directory, root) ||
            directory.canonicalFile == root.canonicalFile
        ) {
            return
        }
        if (FileTools.deleteTree(directory)) purged += label
    }

    // Check existing names as well as this batch, including each parent directory.
    // A retry of a failed "a.txt" must not replace a previously exported "A.txt".
    // A ZIP has no existing destination but needs the same checks at every level.
    private class ExportTargets(private val destination: File?) {
        private val directories = mutableMapOf<File, MutableMap<String, String>>()

        fun reserve(relative: String): File {
            require('\\' !in relative) { "导出路径无效" }
            var parent = destination ?: File("")
            for (part in relative.split('/')) {
                require(part.isNotEmpty() && part != "." && part != "..") { "导出路径无效" }
                val names = directories.getOrPut(parent) {
                    val index = mutableMapOf<String, String>()
                    if (destination != null && parent.exists()) {
                        val children = parent.list() ?: error("无法读取导出目录：${parent.name}")
                        for (name in children) {
                            val key = name.lowercase(Locale.ROOT)
                            // Existing case variants are ambiguous. Neither may be replaced.
                            index[key] = if (key in index) "" else name
                        }
                    }
                    index
                }
                require(names.getOrPut(part.lowercase(Locale.ROOT)) { part } == part) {
                    "导出文件名存在大小写冲突：$part"
                }
                parent = File(parent, part)
                require(destination == null || FileTools.isWithin(parent, destination)) { "导出路径无效" }
            }
            return parent
        }
    }

    fun exportToBackend(
        files: List<SelectedOutput>,
        failedSelections: List<String>,
        destinationPath: String,
        options: OutputOptions,
        expectedAutoCleanup: Boolean? = null,
        expectedExportDir: String? = null,
        expectedVersions: JSONObject? = null,
    ): OutputExportResult {
        val destination = File(destinationPath.trim().trimEnd('/', '\\'))
        require(destination.path.isNotBlank()) { "未指定目录" }
        val autoCleanup = settings.autoCleanup()
        check(expectedAutoCleanup == null || expectedAutoCleanup == autoCleanup) {
            "自动清理设置已变化，请刷新后重新确认导出"
        }
        if (expectedExportDir != null) {
            val saved = settings.exportDirectory()
            val expected = File(expectedExportDir.trim())
            check(saved.isNotBlank() && expected.path.isNotBlank() &&
                expected.canonicalFile == destination.canonicalFile &&
                expected.canonicalFile == File(saved).canonicalFile) {
                "导出目录已变化，请刷新后重新确认导出"
            }
        }
        if (autoCleanup && FileTools.isWithin(destination, paths.root)) {
            throw IllegalArgumentException("自动清理已开启，导出目录不能位于应用运行目录内")
        }
        if (autoCleanup && outputGenerationRunning()) {
            throw IllegalStateException("当前仍有下载或解密任务写入 output/，请等待任务完成后再导出清理")
        }
        val before = synchronized(RuntimePublication) {
            RuntimePublication.requireRecovered(paths.root)
            versions(files.map { it.name } + failedSelections, expectedVersions)
        }
        FileTools.ensureDirectory(destination)

        val copied = mutableListOf<String>()
        val failed = failedSelections.toMutableList()
        val failedDetails = failedSelections.mapTo(mutableListOf()) {
            OutputFailure(it, "选中的文件不存在")
        }
        val copiedFiles = mutableListOf<SelectedOutput>()
        val targets = ExportTargets(destination)
        // Decide once per book, before copying either format or deleting originals.
        val conflicts = mutableMapOf<String, Exception>()
        val receipts = mutableMapOf<String, ExportReceipt>()
        for ((stem, group) in files.groupBy { it.stem }) {
            try {
                group.forEach { BookPublication.requireIntact(it.file) }
                val receipt = ExportReceipt(paths, destination, stem)
                BookPublication.checkExport(paths, destination, stem,
                    exportEpub = group.any { it.file.extension.equals("epub", ignoreCase = true) },
                    exportImages = options.images,
                    exportChapters = options.chapters,
                    pictureSource = if (options.images) optionalSourceDirectory(stem, "images") else null,
                    coversChapter = receipt::coversChapter)
                receipt.checkAttachmentPages(options)
                group.forEach { receipt.checkTarget(it.file, File(destination, it.name)) }
                receipts[stem] = receipt
            } catch (error: Exception) {
                conflicts[stem] = error
            }
        }
        files.forEach { selected ->
            try {
                conflicts[selected.stem]?.let { throw it }
                receipts.getValue(selected.stem).copy(selected.file, targets.reserve(selected.name))
                copied += selected.name
                copiedFiles += selected
            } catch (error: Exception) {
                failed += selected.name
                failedDetails += OutputFailure(
                    selected.name,
                    error.message?.take(500) ?: error.javaClass.simpleName,
                )
            }
        }

        val plan = optionalPlan(copiedFiles, options)
        val optionalCopied = mutableListOf<String>()
        val optionalFailed = mutableListOf<String>()
        val blocked = mutableSetOf<String>()
        plan.directories.forEach { relative ->
            try {
                FileTools.ensureDirectory(targets.reserve(relative))
            } catch (_: Exception) {
                blocked += relative
                optionalFailed += relative
            }
        }
        // Reserve paths serially before starting parallel writes.
        val entries = plan.entries.filter { entry ->
            val path = entry.archivePath
            if (blocked.isNotEmpty()) {
                val (kind, stem) = path.split('/', limit = 3)
                if ("$kind/$stem" in blocked) return@filter false
            }
            try {
                targets.reserve(path)
                require(!FileTools.isWithin(entry.source, destination))
                true
            } catch (_: Exception) {
                optionalFailed += path
                false
            }
        }
        val planFailed = mutableSetOf<String>()
        for ((stem, attachments) in entries.groupBy { it.archivePath.substringAfter('/').substringBefore('/') }) {
            try {
                receipts.getValue(stem).planAttachments(attachments)
            } catch (_: Exception) {
                planFailed += stem
            }
        }
        fun copyEntry(entry: OptionalOutputEntry): Boolean = try {
            val stem = entry.archivePath.substringAfter('/').substringBefore('/')
            check(stem !in planFailed)
            receipts.getValue(stem).copy(entry.source, File(destination, entry.archivePath))
            true
        } catch (_: Exception) {
            false
        }
        val results = if (entries.size <= 1) {
            entries.map(::copyEntry)
        } else {
            val pool = Executors.newFixedThreadPool(minOf(EXPORT_COPY_THREADS, entries.size))
            try {
                pool.invokeAll(entries.map { entry -> Callable { copyEntry(entry) } })
                    .map { future -> runCatching { future.get() }.getOrDefault(false) }
            } finally {
                pool.shutdownNow()
            }
        }
        entries.forEachIndexed { index, entry ->
            if (results[index]) optionalCopied += entry.archivePath else optionalFailed += entry.archivePath
        }

        for ((stem, receipt) in receipts) {
            try {
                receipt.save()
            } catch (_: Exception) {
                // The files may already be visible. Keep this book locally so the
                // user can retry an identical export once storage is available.
                optionalFailed += "导出记录/$stem"
            }
        }
        val cleaned = mutableListOf<String>()
        val cleanupFailed = mutableListOf<String>()
        val purged = mutableListOf<String>()
        if (autoCleanup) {
            if (outputGenerationRunning() || expiryWorker.isShutdown) {
                cleanupFailed += copied
            } else {
                val incomplete = (optionalFailed + plan.missing).mapTo(mutableSetOf()) {
                    it.substringAfter('/').substringBefore('/')
                }
                for ((stem, receipt) in receipts) {
                    if (!runCatching { receipt.attachmentsIntact() }.getOrDefault(false)) {
                        incomplete += stem
                        optionalFailed += "附件校验/$stem"
                    }
                }
                synchronized(RuntimePublication) {
                    if (runCatching { RuntimePublication.requireRecovered(paths.root) }.isFailure) {
                        cleanupFailed += copied
                        return@synchronized
                    }
                    for (name in copied) {
                        if (name.substringBeforeLast('.') in incomplete) {
                            cleanupFailed += name
                            continue
                        }
                        val source = FileTools.directOutputFile(paths.output, name)
                        val target = File(destination, name)
                        val verified = runCatching {
                            source != null && source.isFile && target.isFile &&
                                FileTools.outputVersion(source) == before[name] &&
                                source.length() == target.length() &&
                                FileTools.digest(source).contentEquals(FileTools.digest(target))
                        }.getOrDefault(false)
                        if (!verified || source == null || expiryWorker.isShutdown) {
                            cleanupFailed += name
                            continue
                        }
                        val cacheId = bookIdForSafeName(source.nameWithoutExtension)
                        if (removeProduct(source, cacheId)) {
                            cleaned += name
                            purged += purgeResidue(source.nameWithoutExtension, cacheId)
                        } else {
                            cleanupFailed += name
                        }
                    }
                }
            }
        }
        if (copied.isNotEmpty() || optionalCopied.isNotEmpty() || cleaned.isNotEmpty() || purged.isNotEmpty()) {
            onChanged()
        }
        return OutputExportResult(
            copied = copied,
            failed = failed,
            failedDetails = failedDetails,
            destination = destination.path,
            options = options,
            optionalCopied = optionalCopied,
            optionalFailed = optionalFailed,
            optionalMissing = plan.missing,
            autoCleanup = autoCleanup,
            cleaned = cleaned,
            cleanupFailed = cleanupFailed,
            purged = purged,
        )
    }

    companion object {
        private const val PREPARED_TTL_MILLIS = 10L * 60L * 1000L
        private const val TRANSFER_CLOSE_GRACE_MILLIS = 60L * 1000L
        private const val IO_BUFFER_SIZE = 64 * 1024
        private const val EXPORT_COPY_THREADS = 4
        private val PRECOMPRESSED_EXTENSIONS = setOf(
            "epub", "jpg", "jpeg", "png", "webp", "gif", "zip", "heic", "heif",
        )
    }
}

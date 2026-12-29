package com.avalon.cwm.backend.local

import android.database.sqlite.SQLiteDatabase
import android.system.Os
import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.LibraryBookSummary
import com.avalon.cwm.backend.core.LocalBookSummary
import com.avalon.cwm.backend.core.OutputSummary
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.core.RuntimePublication
import com.avalon.cwm.backend.output.ExportReceipt
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class CacheSource(
    val mode: String,
    val databaseInput: String,
    val booksInput: String,
    val keysInput: String,
    val database: File?,
    val books: File?,
    val keys: File?,
    val missing: List<String>,
    val bookIds: List<String>,
    val keyCount: Int,
) {
    val ok: Boolean get() = missing.isEmpty()

    internal fun resolved(): JSONObject = JSONObject()
        .put("database", database?.canonicalPath ?: JSONObject.NULL)
        .put("books", books?.canonicalPath ?: JSONObject.NULL)
        .put("keys", keys?.canonicalPath ?: JSONObject.NULL)

    fun toJson(): JSONObject = JSONObject()
        .put("mode", mode)
        .put("ok", ok)
        .put("path", if (mode == "combined") databaseInput else "")
        .put("exists", listOf(databaseInput, booksInput, keysInput).all { it.isNotEmpty() && File(it).exists() })
        .put("missing", JSONArray(missing))
        .put("keys", keyCount)
        .put("books", JSONArray(bookIds))
        .put("db", database?.absolutePath ?: JSONObject.NULL)
        .put("key_dir", keys?.absolutePath ?: JSONObject.NULL)
        .put("books_dir", books?.absolutePath ?: JSONObject.NULL)
        .put(
            "paths",
            JSONObject()
                .put("db_path", databaseInput)
                .put("books_path", booksInput)
                .put("keys_path", keysInput),
        )
        .put("resolved", resolved())
}

class CacheRepository(private val paths: RuntimePaths) {
    companion object {
        private val importLock = ReentrantLock()
        // Shared across HTTP server restarts. A new process invalidates all old confirmations.
        private var generation = UUID.randomUUID().toString()
    }

    @Volatile private var stopped = false

    internal fun stop() { stopped = true }

    private fun checkActive() = check(!stopped) { "本地缓存任务已停止" }

    private val combinedSourceFile = paths.stateFile(".cache_config")
    private val splitSourceFile = paths.stateFile(".cache_split_config")
    private val sourceModeFile = paths.stateFile(".cache_source_mode")
    private val boundSourceFile = paths.stateFile(".cache_source_paths")
    private val favouriteSourcesFile = paths.stateFile(".import_favsrc")

    fun normalise(raw: Any?): String {
        val value = raw?.toString()?.trim().orEmpty()
        if (value == File.separator) return value
        return value.trimEnd('/', '\\')
    }

    fun probeCombined(rawPath: String): CacheSource {
        val path = normalise(rawPath)
        return probe(path, path, path, "combined")
    }

    fun probeSplit(databasePath: String, booksPath: String, keysPath: String): CacheSource =
        probe(normalise(databasePath), normalise(booksPath), normalise(keysPath), "split")

    @JvmOverloads
    fun importCombined(rawPath: String, expectedResolved: JSONObject? = null): JSONObject {
        val source = probeCombined(rawPath)
        return importResolved(source, combinedSourceFile, normalise(rawPath), "combined", expectedResolved = expectedResolved)
    }

    @JvmOverloads
    fun importSplit(
        databasePath: String,
        booksPath: String,
        keysPath: String,
        savedPaths: JSONObject? = null,
        sourceMode: String = "split",
        expectedResolved: JSONObject? = null,
        rootResolved: JSONObject? = null,
        refreshing: Boolean = false,
    ): JSONObject {
        require(sourceMode == "split" || sourceMode == "root_split") {
            "无效的分散导入模式: $sourceMode"
        }
        require((sourceMode == "root_split") == (rootResolved != null)) { "Root 导入缺少实际读取路径" }
        val source = probeSplit(databasePath, booksPath, keysPath)
        return importResolved(
            source,
            splitSourceFile,
            JSONObject()
                .put("db_path", normalise(savedPaths?.optString("db_path") ?: databasePath))
                .put("books_path", normalise(savedPaths?.optString("books_path") ?: booksPath))
                .put("keys_path", normalise(savedPaths?.optString("keys_path") ?: keysPath)).toString(),
            sourceMode,
            expectedResolved = expectedResolved,
            rootResolved = rootResolved,
            refreshing = refreshing,
        )
    }

    internal fun refreshSaved(rootImport: (String, String, String) -> JSONObject): JSONObject? {
        checkActive()
        return when (val mode = sourceMode()) {
            "combined" -> {
                val path = savedCombined()
                require(path.isNotBlank()) { "没有保存的单目录导入来源" }
                importResolved(probeCombined(path), combinedSourceFile, path, mode, refreshing = true)
            }
            "split", "root_split" -> {
                val saved = savedSplit()
                val (db, books, keys) = listOf("db_path", "books_path", "keys_path").map { saved.optString(it).trim() }
                require(db.isNotBlank() && books.isNotBlank() && keys.isNotBlank()) { "没有完整保存的分散导入路径" }
                if (mode == "root_split") {
                    require(JsonFiles.readObject(boundSourceFile)?.optJSONObject("read_paths") != null) {
                        "上次 Root 导入未记录实际路径，请重新导入"
                    }
                    rootImport(db, books, keys)
                } else importResolved(probeSplit(db, books, keys), splitSourceFile, saved.toString(), mode, refreshing = true)
            }
            else -> null
        }
    }

    fun sourceMode(): String = importLock.withLock {
        val explicit = sourceModeFile.takeIf { it.isFile }?.readText()?.trim().orEmpty()
        if (explicit == "combined" || explicit == "split" || explicit == "root_split") return explicit
        if (explicit == "legacy_combined" || explicit == "legacy_split") return explicit.removePrefix("legacy_")
        val candidates = mutableListOf<Pair<Long, String>>()
        if (savedCombined().isNotEmpty()) candidates += combinedSourceFile.lastModified() to "combined"
        val split = savedSplit()
        if (listOf("db_path", "books_path", "keys_path").all { split.optString(it).isNotEmpty() }) {
            candidates += splitSourceFile.lastModified() to "split"
        }
        return candidates.maxByOrNull { it.first }?.second.orEmpty()
    }

    fun savedCombined(): String = importLock.withLock {
        combinedSourceFile.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.trim().orEmpty()
    }

    fun savedSplit(): JSONObject = importLock.withLock {
        JsonFiles.readObject(splitSourceFile) ?: JSONObject()
    }

    internal data class SourceSettings(
        val mode: String, val combined: String, val split: JSONObject, val favourites: List<String>,
    )

    // Read history and active mode from a single import, even when another
    // window switches the source while this page is open.
    internal fun sourceSettings(): SourceSettings = importLock.withLock {
        SourceSettings(sourceMode(), savedCombined(), savedSplit(), favouriteSources())
    }

    fun favouriteSources(): MutableList<String> = JsonFiles.stringList(favouriteSourcesFile)

    fun updateFavouriteSource(path: String, add: Boolean): List<String> = importLock.withLock {
        checkActive()
        val value = path.trim().trimEnd('/', '\\')
        require(value.isNotEmpty()) { "路径不能为空" }
        val values = JsonFiles.stringList(favouriteSourcesFile, strict = true)
        if (add) values.add(value) else values.remove(value)
        JsonFiles.writeStringList(favouriteSourcesFile, values)
    }

    fun scanLocalBooks(): List<LocalBookSummary> = importLock.withLock {
        if (!paths.data.isDirectory) return emptyList()
        val database = runCatching { CiweimaoDatabase.openReadOnly(paths.database) }.getOrNull()
        return try {
            val directories = paths.data.listFiles()?.filter {
                it.isDirectory && !FileTools.isSymbolicLink(it) &&
                    it.name.toLongOrNull()?.let { id -> id > 0 && id.toString() == it.name } == true
            }.orEmpty()
            val chapters = directories.associateWith { directory ->
                directory.listFiles().orEmpty().asSequence()
                    .filter { it.hasCacheContent() && !FileTools.isSymbolicLink(it) }
                    .mapNotNull { chapterFileId(it.name) }.toSet()
            }
            val known = chapters.values.flatMapTo(mutableSetOf()) { it }
            val paired = paths.keys.listFiles().orEmpty().asSequence()
                .filter { it.hasCacheContent() && !FileTools.isSymbolicLink(it) }
                .mapNotNull { keyChapterId(it.name, known) }.toSet()
            val resumes by lazy { localResumeDirectories(paths, directories.mapTo(mutableSetOf()) { it.name }) }
            directories.sortedBy { it.name.toLong() }.mapNotNull { directory ->
                val id = directory.name
                val info = runCatching { database?.getBookInfo(id.toLong()) }.getOrNull()
                val name = info?.optString("book_name") ?: "未知书籍($id)"
                val ids = chapters.getValue(directory)
                if (database != null && info != null && name == "未知书籍($id)" && directory.list()?.isEmpty() == true &&
                    runCatching { database.hasBookRecords(id) }.getOrDefault(true).not() &&
                    resumes[id].orEmpty().none { it.checkedChildren().any(File::isVerifiedResume) }) {
                    return@mapNotNull null
                }
                LocalBookSummary(
                    id = id,
                    name = name,
                    author = info?.optString("author_name", "未知") ?: "未知",
                    cover = info?.optString("cover", "").orEmpty(),
                    chaptersCached = ids.size,
                    chaptersPaired = ids.count { it in paired },
                    unknown = name.contains("未知书籍"),
                )
            }
        } finally {
            database?.close()
        }
    }

    fun scanLibrary() = importLock.withLock {
        runCatching {
            CiweimaoDatabase.openReadOnly(paths.database).use { it.scanLibrary() }
        }.getOrDefault(emptyList())
    }

    fun listOutputs(): List<OutputSummary> = synchronized(RuntimePublication) { listPublishedOutputs() }

    private fun listPublishedOutputs(): List<OutputSummary> = paths.output.listFiles()
        ?.filter { file ->
            file.isFile && file.extension.lowercase() in setOf("txt", "epub") &&
                !FileTools.isSymbolicLink(file)
        }
        // Newest generated file first. The export list is a download history:
        // users look for the book they just wrote, not for alphabetical order.
        ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenBy { it.name })
        ?.map { file ->
            OutputSummary(file.name, file.length(), file.extension.lowercase(), file.lastModified(), FileTools.outputVersion(file))
        }
        .orEmpty()

    private data class DeleteStats(
        val encryptedChapters: Int,
        val keys: Int,
        val databaseRows: Int,
        val databaseChapters: Int,
        val rowsByTable: Map<String, Int>,
        val stagedCleanupOk: Boolean,
    )

    internal data class Snapshot(
        val revision: String,
        val mode: String,
        val source: WritableCacheSource?,
        val sourceIds: List<String>,
        val readPaths: JSONObject?,
        val local: List<LocalBookSummary>,
        val library: List<LibraryBookSummary>,
    ) {
        val deleteSource: Boolean get() = source != null
    }

    // Reading a backup may use the usual compatibility fallbacks. A write must
    // have exactly one candidate per input and match the last explicit import.
    private fun unambiguousSource(dbPath: String, booksPath: String, keysPath: String): WritableCacheSource? {
        val database = resolveDatabase(dbPath) ?: return null
        val books = resolveNamedDirectory(booksPath, listOf("booksnew")) ?: return null
        val keys = resolveNamedDirectory(keysPath, keyNames) ?: return null
        if (File(dbPath).isDirectory && databaseNames.count { File(dbPath, it).isFile } != 1) return null
        if (File(keysPath).name !in keyNames && keyNames.count { File(keysPath, it).isDirectory } != 1) return null
        if (listOf(database, books, keys).any {
                FileTools.isSymbolicLink(it) || FileTools.isWithin(it, paths.root)
            }) return null
        if (FileTools.isWithin(database, books) || FileTools.isWithin(database, keys) ||
            FileTools.isWithin(books, keys) || FileTools.isWithin(keys, books)) return null
        return WritableCacheSource(database.canonicalFile, books.canonicalFile, keys.canonicalFile)
    }

    private fun deleteSource(): WritableCacheSource? {
        val mode = sourceModeFile.takeIf { it.isFile }?.readText()?.trim() ?: return null
        val source = when (mode) {
            "combined" -> savedCombined().let { unambiguousSource(it, it, it) }
            "split" -> savedSplit().let {
                unambiguousSource(it.optString("db_path"), it.optString("books_path"), it.optString("keys_path"))
            }
            else -> null
        } ?: return null
        // A book-level DELETE removes all its rows, not just the files in
        // another backup's selected booksnew. Split reads remain supported.
        if (source.database.parentFile != source.books.parentFile) return null
        if (!source.matchesBinding(JsonFiles.readObject(boundSourceFile), mode)) return null
        return source.takeIf { it.database.canWrite() && it.books.canWrite() && it.keys.canWrite() }
    }

    internal fun requireSeparateExportDirectory(destination: File) = importLock.withLock {
        val roots = mutableSetOf<File>()
        fun addCandidates(path: String, names: List<String>) {
            if (path.isBlank()) return
            val input = File(path)
            if (input.name in names) roots += input
            else names.forEach { roots += File(input, it) }
        }
        for (path in favouriteSources() + savedCombined()) {
            addCandidates(path, listOf("booksnew"))
            addCandidates(path, keyNames)
        }
        val split = savedSplit()
        addCandidates(split.optString("books_path"), listOf("booksnew"))
        addCandidates(split.optString("keys_path"), keyNames)
        val bound = JsonFiles.readObject(boundSourceFile)
        for (name in listOf("books", "keys")) {
            val path = bound?.opt(name) ?: bound?.optJSONObject("read_paths")?.opt(name)
            (path as? String)?.takeIf(String::isNotBlank)?.let { roots += File(it) }
        }
        val target = destination.canonicalFile
        val attachments = listOf("逐章目录", "图片").map { File(target, it).canonicalFile }
        for (directory in roots) {
            val protected = directory.canonicalFile
            require(!target.startsWith(protected) && attachments.none {
                it.startsWith(protected) || protected.startsWith(it)
            }) { "导出目录与缓存来源重叠，请另选目录" }
        }
    }

    private fun sourceListing(): SourceListing? = try {
        deleteSource()?.listing(::checkActive)
    } catch (_: Exception) {
        // A missing permission or unreadable entry can only narrow the deletion scope.
        checkActive()
        null
    }

    internal fun refreshRevision(): String = importLock.withLock {
        FileTools.sha256(JSONArray().put(generation).put(paths.root.absolutePath).put(sourceMode())
            .put(savedCombined()).put(savedSplit().toString()).toString())
    }

    private fun revision(source: SourceListing?): String = refreshRevision() + "." + FileTools.sha256(
        JSONArray().put(generation).put(paths.root.absolutePath).put(sourceMode())
            .put(source?.identity).toString(),
    )

    internal fun snapshot(): Snapshot = importLock.withLock {
        val source = sourceListing()
        val readPaths = if (source == null) JsonFiles.readObject(boundSourceFile)?.optJSONObject("read_paths") else null
        Snapshot(revision(source), sourceMode(), source?.source, source?.bookIds.orEmpty(),
            readPaths, scanLocalBooks(), scanLibrary())
    }

    internal fun <T> withRevision(expectedRevision: String, action: () -> T): T = importLock.withLock {
        checkActive()
        require(expectedRevision.isNotBlank() && expectedRevision == revision(sourceListing())) {
            "缓存批次或原来源已变化，请刷新后重新选择"
        }
        action()
    }

    private fun deleteIds(rawIds: Iterable<Any?>): List<String> {
        val ids = rawIds.mapNotNull { it?.toString()?.trim() }
            .filter(String::isNotEmpty)
            .distinct()
        require(ids.isNotEmpty()) { "未提供书籍 ID" }
        ids.forEach { id ->
            require(id.toLongOrNull()?.let { it > 0 && it.toString() == id } == true) { "无效的书籍 ID: $id" }
        }

        return ids
    }

    internal fun planDelete(rawIds: Iterable<Any?>, expectedRevision: String): CacheSourceVersion = importLock.withLock {
        checkActive()
        val ids = deleteIds(rawIds)
        val listing = sourceListing()
        require(listing != null && expectedRevision == revision(listing) && listing.bookIds.containsAll(ids)) {
            "原来源不可用或批次已变化，请刷新后重新确认"
        }
        require(ids.all { File(paths.data, it).isDirectory }) { "所选缓存已变化，请刷新后重试" }
        sourceVersionForDeletion(listing.source, ids)
    }

    // Even a read-only SQLite connection can create WAL/SHM files. Never open the
    // original during preflight or let a probe invalidate its own confirmation.
    internal fun <T> readSourceSnapshot(database: File, read: (File, ByteArray) -> T): T =
        RuntimePublication.withTemporaryDirectory(paths.root) { directory ->
            checkActive()
            val copy = File(directory, "novelCiwei.db")
            copyDatabaseFiles(database, copy)
            val verified = verifyCopiedDatabase(database, copy, ::checkActive)
            read(copy, verified)
        }

    private fun sourceVersionForDeletion(source: WritableCacheSource, ids: List<String>): CacheSourceVersion {
        return readSourceSnapshot(source.database) { copy, databaseVersion ->
            val plan = keysForBooks(copy, source.books, source.keys, ids, external = true)
            val exported = ExportReceipt.exportedTextHashes(paths, ::checkActive)
            for ((book, names) in plan.checkedFiles) {
                requireNoExportedBooks(paths, File(source.books, book), names, ::checkActive, exported)
            }
            // A split import may use an entirely different backup for keys.
            // Paths alone cannot establish ownership across unrelated roots.
            val sameRoot = source.books.parentFile == source.keys.parentFile &&
                source.database.parentFile == source.books.parentFile
            val keys = if (sameRoot) plan.files else emptyMap()
            val version = source.version(ids, keys.keys.toList(), databaseVersion, keys.values.toSet(),
                plan.checkedFiles, ::checkActive)
            val imported = JsonFiles.readObject(boundSourceFile)?.optJSONObject("imports")
            version.verifyImported(imported, plan.checkedFiles, plan.records, ::checkActive)
            version
        }
    }

    fun deleteLocalBooks(
        rawIds: Iterable<Any?>, expectedRevision: String, localOnly: Boolean = false,
        expectedSourceVersion: String? = null,
    ): JSONObject {
        val ids = deleteIds(rawIds)
        return importLock.withLock {
            checkActive()
            val listing = sourceListing()
            require(expectedRevision == revision(listing)) { "缓存批次或原来源已变化，请刷新后重新确认删除" }
            val source = if (localOnly) null else requireNotNull(listing?.source) {
                "当前原来源无法核对，请重新导入或仅删除内部副本"
            }
            // Check the entire selection before touching a second location. An earlier
            // merge may have retained books that the current source never contained.
            for (id in ids) {
                val local = File(paths.data, id)
                require(local.isDirectory && !FileTools.isSymbolicLink(local)) { "本地缓存不存在: $id" }
                if (source != null) {
                    val original = File(source.books, id)
                    require(original.isDirectory && !FileTools.isSymbolicLink(original)) {
                        "当前原来源缺少这本书，未执行删除: $id"
                    }
                }
            }
            // The original tree remains recoverable until both locations commit.
            var committedSource: DeleteStats? = null
            var damagedDatabase = false
            var resumeBackup: LocalResumeBackup? = null
            lateinit var internalStats: DeleteStats
            try {
                lateinit var confirmed: CacheSourceVersion
                val targets = mutableListOf(paths.data)
                RuntimePublication.publish(paths.root, targets, checkReady = ::checkActive, beforeCommit = {
                    checkActive()
                    if (source != null) {
                        require(deleteSource() == source) { "原来源已变化，请刷新后重新确认删除" }
                        committedSource = deleteFromLocation(
                            source.database, source.books, source.keys, ids, "source", confirmed,
                        )
                    }
                }) { stage ->
                    val next = RuntimePaths(stage)
                    // Only an explicit internal cleanup may proceed without a
                    // catalogue. Keep any empty main file and orphan journals.
                    val missingDatabase = source == null && (!paths.database.exists() ||
                        (paths.database.isFile && paths.database.length() == 0L))
                    damagedDatabase = missingDatabase
                    if (!missingDatabase) {
                        copyDatabaseFiles(paths.database, next.database)
                        try {
                            validateDatabaseSnapshot(paths.database, next.database)
                        } catch (error: Exception) {
                            if (source != null || !error.isCorruptCacheDatabase()) throw error
                            damagedDatabase = true
                        }
                    }
                    internalStats = if (damagedDatabase) {
                        // Never guess which keys belong to a book when its
                        // catalogue is unreadable. Preserve all original DB bytes.
                        if (!missingDatabase) {
                            for (suffix in DATABASE_SIDECARS) {
                                val file = File(next.database.path + suffix)
                                check(!file.exists() || file.delete()) { "无法重建数据库暂存副本" }
                            }
                            copyDatabaseFiles(paths.database, next.database)
                            verifyCopiedDatabase(paths.database, next.database, ::checkActive)
                        }
                        retainPreviousCache(paths.data, next.data, emptySet(), ::checkActive, ids.toSet(),
                            skipDatabase = !missingDatabase)
                        DeleteStats(ids.sumOf { indexChapterFiles(File(paths.data, it)).size },
                            0, 0, 0, emptyMap(), true)
                    } else {
                        retainPreviousCache(paths.data, next.data, ::checkActive)
                        deleteFromLocation(next.database, next.data, next.keys, ids, "internal")
                    }
                    resumeBackup = archiveLocalResumes(paths, stage, ids.toSet(), targets, ::checkActive)
                    check(internalStats.stagedCleanupOk) { "无法清理暂存缓存，未执行删除" }
                    checkActive()
                    if (source != null) {
                        require(expectedRevision == revision(sourceListing())) {
                            "准备删除时缓存批次或原来源已变化，请刷新后重新确认"
                        }
                        require(!expectedSourceVersion.isNullOrBlank()) { "缺少原来源版本，请刷新后重新确认删除" }
                        confirmed = sourceVersionForDeletion(source, ids)
                        require(confirmed.identity == expectedSourceVersion) { "原来源内容已变化，请刷新后重新确认删除" }
                    }
                }
            } catch (error: Throwable) {
                if (committedSource != null) {
                    throw IllegalStateException("原来源已删除，内部副本未确认删除，请刷新后核对。${error.message.orEmpty()}", error)
                }
                throw error
            } finally {
                generation = UUID.randomUUID().toString()
            }
            val sourceStats = committedSource
            val tables = JSONObject()
            internalStats.rowsByTable.forEach { (table, count) -> tables.put(table, count) }
            JSONObject()
                .put("deleted", JSONArray(ids))
                .put("database_unavailable", damagedDatabase)
                .put("removed_resume_chapters", resumeBackup?.count ?: 0)
                .put("resume_backup", resumeBackup?.directory?.path)
                .put("encrypted_chapters", internalStats.encryptedChapters)
                .put("keys", internalStats.keys)
                .put("database_chapters", internalStats.databaseChapters)
                .put("database_rows", internalStats.databaseRows)
                .put("database_tables", tables)
                .put("source_deleted", sourceStats != null)
                .put("source_mode", sourceMode().ifBlank { "none" })
                .put("source_encrypted_chapters", sourceStats?.encryptedChapters ?: 0)
                .put("source_keys", sourceStats?.keys ?: 0)
                .put(
                    "staged_cleanup_ok",
                    sourceStats?.let { it.stagedCleanupOk && internalStats.stagedCleanupOk }
                        ?: internalStats.stagedCleanupOk,
                )
                .put("preserved_user_state", true)
        }
    }

    private data class KeyPlan(
        val files: Map<File, String>, val checkedFiles: Map<String, Set<String>>, val records: Map<String, String>,
    )

    private fun keysForBooks(
        databaseFile: File, canonicalBooks: File, canonicalKeys: File, ids: List<String>, external: Boolean,
    ): KeyPlan {
        val (references, records) = CiweimaoDatabase.openReadOnly(databaseFile).use { database ->
            database.chapterReferences(ids.toSet(), external, ::checkActive) to
                if (external) database.catalogueVersions(ids.toSet(), ::checkActive) else emptyMap()
        }
        references.inspectBooks(canonicalBooks, external, ::checkActive)
        val chapterIds = references.deletable(external)
        val files = buildMap {
            for (file in canonicalKeys.checkedChildren()) {
                checkActive()
                if (!file.hasCacheContent() || FileTools.isSymbolicLink(file)) continue
                val chapter = keyChapterId(file.name) ?: continue
                if (chapter in chapterIds) put(file, chapter)
            }
        }
        return KeyPlan(files, references.checkedFiles, records)
    }

    private fun deleteFromLocation(
        databaseFile: File,
        booksRoot: File,
        keysRoot: File,
        ids: List<String>,
        label: String,
        sourceVersion: CacheSourceVersion? = null,
    ): DeleteStats {
        require(databaseFile.isFile && databaseFile.canWrite()) { "数据库不可写: ${databaseFile.absolutePath}" }
        val canonicalBooks = booksRoot.canonicalFile
        val canonicalKeys = keysRoot.canonicalFile
        val bookDirectories = ids.associateWith { id ->
            File(canonicalBooks, id).also { directory ->
                require(directory.canonicalFile == directory && directory.isDirectory && !FileTools.isSymbolicLink(directory)) {
                    "本地缓存不存在: $id"
                }
            }
        }
        // Stage exactly the external files covered by the confirmation. The internal
        // copy has its own catalogue, which may include books retained during a merge.
        val keyFiles = sourceVersion?.keyFiles ?: keysForBooks(
            databaseFile, canonicalBooks, canonicalKeys, ids, external = false,
        ).files.keys
        val encryptedChapterCount = bookDirectories.values.sumOf { directory -> indexChapterFiles(directory).size }

        val nonce = UUID.randomUUID()
        val stagedBooks = File(canonicalBooks, ".cwm-delete-$label-$nonce")
        val stagedKeys = File(canonicalKeys, ".cwm-delete-$label-$nonce")
        FileTools.ensureDirectory(stagedBooks)
        FileTools.ensureDirectory(stagedKeys)
        val moved = mutableListOf<Pair<File, File>>()
        fun stage(original: File, destination: File) {
            checkActive()
            destination.parentFile?.let(FileTools::ensureDirectory)
            Os.rename(original.absolutePath, destination.absolutePath)
            moved += original to destination
        }

        // The two directories may reside on different storage devices. Keep a
        // record beside the source until every staged entry was removed or restored.
        val record = File(stagedBooks, "restore.json")
        var databaseCommitted = false
        try {
            JsonFiles.write(record, JSONObject()
                .put("database", databaseFile.path)
                .put("books", canonicalBooks.path)
                .put("keys", canonicalKeys.path)
                .put("keys_stage", stagedKeys.path)
                .put("ids", JSONArray(ids))
                .put("files", JSONArray(keyFiles.map { it.name })))
            bookDirectories.forEach { (id, directory) -> stage(directory, File(stagedBooks, id)) }
            keyFiles.forEach { key -> stage(key, File(stagedKeys, key.name)) }
            sourceVersion?.verifyStaged(moved, ::checkActive)
            checkActive()
            val databaseResult = CiweimaoDatabase.openReadWrite(databaseFile).use { database ->
                database.deleteCacheForBooks(ids.toSet(), external = sourceVersion != null)
            }
            databaseCommitted = true
            val cleanupOk = runCatching {
                FileTools.deleteTree(stagedKeys) && FileTools.deleteTree(stagedBooks)
            }.getOrDefault(false)
            return DeleteStats(
                encryptedChapters = encryptedChapterCount,
                keys = keyFiles.size,
                databaseRows = databaseResult.rowsDeleted,
                databaseChapters = databaseResult.chapterIds.size,
                rowsByTable = databaseResult.rowsByTable,
                stagedCleanupOk = cleanupOk,
            )
        } catch (error: Throwable) {
            if (!databaseCommitted) {
                moved.asReversed().forEach { (original, staged) ->
                    if (staged.exists() && !original.exists()) {
                        runCatching {
                            original.parentFile?.let(FileTools::ensureDirectory)
                            Os.rename(staged.absolutePath, original.absolutePath)
                        }.exceptionOrNull()?.let(error::addSuppressed)
                    }
                }
                if (moved.any { (original, staged) -> staged.exists() || !original.exists() }) {
                    throw IllegalStateException("恢复未完成，已保留暂存和恢复记录：${record.path}", error)
                }
                record.delete()
                stagedBooks.delete()
                stagedKeys.delete()
            }
            throw error
        }
    }

    private fun probe(
        databasePath: String,
        booksPath: String,
        keysPath: String,
        mode: String,
    ): CacheSource {
        val database = resolveDatabase(databasePath)
        val books = resolveNamedDirectory(booksPath, listOf("booksnew"))
        val keys = resolveNamedDirectory(keysPath, keyNames)
        val missing = mutableListOf<String>()
        if (database == null) missing += pathProblem(databasePath, "数据库路径", "novelCiwei 或 novelCiwei.db")
        if (books == null) missing += pathProblem(booksPath, "章节路径", "booksnew 目录")
        if (keys == null) missing += pathProblem(keysPath, "密钥路径", "Y2hlcy8 或 Y2hlcy 目录")
        val bookIds = books?.listFiles()?.filter { it.isDirectory && it.name.all(Char::isDigit) }
            ?.map { it.name }?.sorted().orEmpty()
        val keyCount = keys?.listFiles()?.count { it.isFile } ?: 0
        return CacheSource(
            mode,
            databasePath,
            booksPath,
            keysPath,
            database,
            books,
            keys,
            missing,
            bookIds,
            keyCount,
        )
    }

    private val databaseNames = listOf("novelCiwei", "novelCiwei.db")
    private val keyNames = listOf("Y2hlcy8", "Y2hlcy")

    private fun resolveDatabase(raw: String): File? {
        if (raw.isEmpty()) return null
        val path = File(raw)
        if (path.isFile && path.canRead()) return path
        if (!path.isDirectory) return null
        return databaseNames
            .map { File(path, it) }.firstOrNull { it.isFile && it.canRead() }
    }

    private fun resolveNamedDirectory(raw: String, names: List<String>): File? {
        if (raw.isEmpty()) return null
        val path = File(raw)
        if (path.isDirectory && path.name in names && path.canRead()) return path
        if (!path.isDirectory) return null
        return names.map { File(path, it) }.firstOrNull { it.isDirectory && it.canRead() }
    }

    private fun pathProblem(raw: String, label: String, expected: String): String {
        if (raw.isEmpty()) return "未填写$label"
        val path = File(raw)
        return when {
            !path.exists() -> "${label}不存在: $raw"
            !path.canRead() -> "${label}无权读取: $raw"
            path.isDirectory -> "${label}中未找到${expected}: $raw"
            else -> "${label}类型不正确: $raw（需要${expected}）"
        }
    }

    private fun importResolved(
        source: CacheSource,
        config: File,
        configValue: String,
        mode: String,
        refreshing: Boolean = false,
        expectedResolved: JSONObject? = null,
        rootResolved: JSONObject? = null,
    ): JSONObject = importLock.withLock {
        checkActive()
        require(source.ok) { "缓存来源不完整: ${source.missing.joinToString("、")}" }
        val database = requireNotNull(source.database)
        val books = requireNotNull(source.books)
        val keys = requireNotNull(source.keys)
        val copiedPaths = source.resolved()
        val resolved = rootResolved ?: copiedPaths
        fun verifyResolution(expected: JSONObject, current: JSONObject) {
            require(listOf("database", "books", "keys").all { expected.opt(it) == current.opt(it) }) {
                "来源路径与检测结果不一致，请重新检测后再导入"
            }
        }
        if (expectedResolved != null) verifyResolution(expectedResolved, resolved)
        var keyCount = 0
        var bookCount = 0
        var chapterCount = 0
        // Only a successful explicit ordinary import confers write permission.
        // Refresh can retain an existing binding, but cannot create or redirect it.
        val savedBinding = if (refreshing) JsonFiles.readObject(boundSourceFile) else null
        if (refreshing) {
            // Read-only imports (including ambiguous parents) never confer deletion rights.
            val readPaths = savedBinding?.optJSONObject("read_paths")
                ?: savedBinding?.takeIf { it.opt("mode") == mode }
            requireNotNull(readPaths) { "上次导入未记录实际路径，请重新检测并导入" }
            verifyResolution(readPaths, resolved)
        }
        val storedMode = if (refreshing) {
            refreshedSourceMode(mode, sourceModeFile.takeIf { it.isFile }?.readText())
        } else mode
        fun resolveBinding(): WritableCacheSource? {
            if (storedMode !in listOf("combined", "split")) return null
            if (refreshing && savedBinding?.opt("mode") != mode) return null
            val candidate = unambiguousSource(source.databaseInput, source.booksInput, source.keysInput)
            if (refreshing) {
                require(candidate?.matchesBinding(savedBinding, mode) == true) {
                    "原来源路径已变化或出现多个候选，请核对路径后重新导入"
                }
            }
            return candidate
        }
        val binding = resolveBinding()
        val previouslyBound = savedBinding?.optJSONObject("imports") != null
        require(binding == null || binding == WritableCacheSource(database.canonicalFile, books.canonicalFile, keys.canonicalFile)) {
            "来源已变化，请核对后重新导入"
        }
        var databaseBackup: File? = null
        val targets = mutableListOf(paths.data, config, sourceModeFile, boundSourceFile)
        RuntimePublication.publish(paths.root, targets, checkReady = {
            checkActive()
            val current = probe(source.databaseInput, source.booksInput, source.keysInput, source.mode)
            verifyResolution(copiedPaths, current.resolved())
            check(binding == resolveBinding()) { "导入期间来源已变化，请核对后重试" }
        }) { stage ->
            val incoming = RuntimePaths(stage)
            copyDatabaseFiles(database, incoming.database)
            val imported = mutableMapOf<String, Set<String>>()
            val writable = binding?.takeIf { !refreshing || previouslyBound }
            val exported = ExportReceipt.exportedTextHashes(paths, ::checkActive)
            for (file in keys.checkedChildren()) {
                checkActive()
                if (!file.hasCacheContent()) continue
                FileTools.copyVerified(file, File(incoming.keys, file.name))
                keyCount++
            }
            for (directory in books.checkedChildren()) {
                checkActive()
                if (!directory.isDirectory || !directory.name.all(Char::isDigit)) continue
                require(directory.name.toLongOrNull()?.let { it > 0 && it.toString() == directory.name } == true && !FileTools.isSymbolicLink(directory)) {
                    "书籍目录无效：${directory.name}"
                }
                val destination = File(incoming.data, directory.name)
                FileTools.ensureDirectory(destination)
                for (chapter in directory.checkedChildren()) {
                    checkActive()
                    if (!chapter.hasCacheContent()) continue
                    val staged = File(destination, chapter.name)
                    FileTools.copyVerified(chapter, staged)
                    // Ordinary writable imports check the same staged bytes when
                    // constructing the inventory. Read-only sources have no inventory.
                    if (writable == null && chapterFileId(staged.name) != null) {
                        requireImportChapter(paths, staged, exported)
                    }
                }
                imported[directory.name] = destination.checkedChildren().mapTo(mutableSetOf()) { it.name }
                bookCount++
            }
            checkActive()
            validateDatabaseSnapshot(database, incoming.database, replacingLibrary = true,
                backupDamaged = if (refreshing) null else {
                    {
                        val backup = paths.stateFile(".database-backup-${UUID.randomUUID()}")
                        val preserved = File(stage, "${backup.name}/${paths.database.name}")
                        copyDatabaseFiles(paths.database, preserved)
                        verifyCopiedDatabase(paths.database, preserved, ::checkActive)
                        targets += backup
                        databaseBackup = backup
                    }
                })
            val known = cachedChapterIds(paths.data, ::checkActive).toMutableSet()
            for (names in imported.values) names.mapNotNullTo(known, ::chapterFileId)
            val incomingKeys = indexCacheKeys(incoming.keys, checkActive = ::checkActive, knownChapters = known)
            chapterCount = checkCacheMerge(paths.data, incoming.data, incomingKeys, ::checkActive, known)
            val bound = writable?.resolved()?.put("mode", mode) ?: JSONObject()
            bound.put("read_paths", resolved)
            if (writable != null) {
                val records = CiweimaoDatabase.openReadOnly(incoming.database).use {
                    it.catalogueVersions(imported.keys, ::checkActive)
                }
                bound.put("imports", importedBookVersions(incoming.data, incoming.keys, imported, records,
                    ::checkActive, original = writable) { chapter, digest ->
                    requireImportChapter(paths, chapter, exported, digest)
                })
            }
            retainPreviousCache(paths.data, incoming.data, incomingKeys.keys, ::checkActive, knownChapters = known)
            File(stage, config.name).writeText(configValue)
            File(stage, sourceModeFile.name).writeText(storedMode)
            JsonFiles.write(File(stage, boundSourceFile.name), bound)
        }
        generation = UUID.randomUUID().toString()
        JSONObject()
            .put("keys", keyCount)
            .put("books", bookCount)
            .put("chapters", chapterCount)
            .put("mode", mode)
            .put("database_backup", databaseBackup?.path)
            .put("resolved", resolved)
    }

    private fun copyDatabaseFiles(source: File, destination: File) {
        require(source.length() > 0) { "导入的数据库为空" }
        FileTools.copyVerified(source, destination)
        for (suffix in SNAPSHOT_SIDECARS) {
            checkActive()
            val sidecar = File(source.absolutePath + suffix)
            if (sidecar.isFile) FileTools.copyVerified(sidecar, File(destination.absolutePath + suffix))
        }
    }

    // Recheck the source after copying the last chapter, before SQLite is
    // allowed to merge the copied journal into the private database.
    private fun validateDatabaseSnapshot(
        source: File, destination: File, replacingLibrary: Boolean = false, backupDamaged: (() -> Unit)? = null,
    ) {
        verifyCopiedDatabase(source, destination, ::checkActive)
        val opened = openCacheDatabase(destination, SQLiteDatabase.OPEN_READWRITE)
        try {
            opened.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { cursor ->
                check(cursor.moveToNext() && cursor.getInt(0) == 0 && cursor.getLong(1) == cursor.getLong(2)) {
                    "无法合并数据库日志，请稍后重试"
                }
            }
            opened.checkCacheIntegrity()
            require(isCacheDatabase(opened::tableColumns)) { "数据库中没有可识别的书籍或章节表，请检查导入来源" }
            if (replacingLibrary) {
                val incoming = requireNotNull(destination.parentFile)
                // Opening SQLite can replay a journal. Inspect a disposable copy
                // and keep the original and its sidecars intact for recovery.
                if (paths.database.hasCacheContent()) {
                    readSourceSnapshot(paths.database) { copy, _ ->
                        opened.checkReplacement(paths, incoming, copy, ::checkActive, backupDamaged)
                    }
                } else opened.checkReplacement(paths, incoming, null, ::checkActive, backupDamaged)
            }
        } finally {
            opened.close()
        }
        for (suffix in DATABASE_SIDECARS) {
            val file = File(destination.absolutePath + suffix)
            check(!file.exists() || file.delete()) { "无法清理暂存数据库日志" }
        }
    }
}

internal fun refreshedSourceMode(mode: String, explicit: String?): String =
    if (explicit?.trim() == mode) mode else "legacy_$mode"

// A numeric filename may have been reused for a real cache after an export.
// Only inspect incoming chapter bytes. Neither a name nor an old cached TXT
// should prevent a later import from repairing this chapter.
internal fun requireImportChapter(
    paths: RuntimePaths, chapter: File, exported: Set<String>, digest: ByteArray? = null,
) {
    val matches = exported.isNotEmpty() && FileTools.hexDigest(digest ?: FileTools.digest(chapter)) in exported
    require(!matches && !ExportReceipt.possibleEditedText(paths, chapter, trustName = false)) {
        "书籍 ${chapter.parentFile?.name} 的 ${chapter.name} 疑似已导出的 TXT，已停止导入并保留原缓存，请核对来源"
    }
}

// Older app versions could write a numeric book name inside another backup.
// Even a pending receipt rules out deleting the TXT as an encrypted chapter.
internal fun requireNoExportedBooks(
    paths: RuntimePaths, directory: File, names: Set<String>, checkActive: () -> Unit = {},
    exported: Set<String> = ExportReceipt.exportedTextHashes(paths, checkActive),
) {
    for (name in names) {
        checkActive()
        // A backup may use any of the chapter aliases accepted by inspectBooks,
        // including a bare ID or an ID with a numeric suffix.
        val candidate = File(directory, name)
        val samePath = name.endsWith(".txt") && ExportReceipt.exists(paths, directory, name.removeSuffix(".txt"))
        require(!samePath &&
            !ExportReceipt.matchesText(candidate, exported) && !ExportReceipt.possibleEditedText(paths, candidate)) {
            "原来源中包含已导出的 TXT，请保留原来源，仅删除内部副本"
        }
    }
}

private val DATABASE_SIDECARS = SNAPSHOT_SIDECARS + "-shm"

// The SQLite shared-memory index is transient and must be rebuilt on the private copy.
internal fun verifyCopiedDatabase(source: File, destination: File, checkActive: () -> Unit = {}): ByteArray =
    databaseSnapshotVersion(source, destination, checkActive)

// A refresh may see a newly created chapter, attachment or companion before its first write.
internal fun File.hasCacheContent(): Boolean = isFile && length() > 0

/** Refresh is a merge. Link unchanged internal files into the staging tree without
 * modifying them or carrying over sidecars from the previous database. */
internal fun retainPreviousCache(
    previous: File, incoming: File, checkActive: () -> Unit = {},
) = retainPreviousCache(previous, incoming, emptySet(), checkActive)

internal fun retainPreviousCache(
    previous: File, incoming: File, replacedKeys: Set<String>, checkActive: () -> Unit,
    removedBooks: Set<String> = emptySet(),
    skipDatabase: Boolean = true,
    knownChapters: Set<String> = replacedKeys,
) {
    fun merge(directory: File, target: File) {
        // Capture the incoming IDs before retaining any earlier files. An old
        // alias must never outrank this batch, even if the old name is shorter.
        val imported = if (directory.parentFile == previous && directory.name.all(Char::isDigit)) {
            indexChapterFiles(target).keys
        } else emptySet()
        for (child in directory.checkedChildren()) {
            checkActive()
            if (directory == previous && child.name in removedBooks) continue
            if (skipDatabase && directory == previous && (child.name == "novelCiwei.db" ||
                    DATABASE_SIDECARS.any { child.name == "novelCiwei.db$it" })) continue
            check(!FileTools.isSymbolicLink(child)) { "缓存包含无效链接：${child.name}" }
            val next = File(target, child.name)
            if (child.isDirectory) {
                FileTools.ensureDirectory(next)
                merge(child, next)
            } else if (child.isFile && !next.exists()) {
                if (imported.isNotEmpty() && chapterFileId(child.name)?.let(imported::contains) == true) continue
                if (directory.parentFile == previous && directory.name == "key" &&
                    replacedKeys.isNotEmpty() && keyChapterId(child.name, knownChapters) in replacedKeys) continue
                try {
                    Os.link(child.absolutePath, next.absolutePath)
                } catch (_: Exception) {
                    FileTools.copyVerified(child, next)
                }
            }
        }
    }
    merge(previous, incoming)
}

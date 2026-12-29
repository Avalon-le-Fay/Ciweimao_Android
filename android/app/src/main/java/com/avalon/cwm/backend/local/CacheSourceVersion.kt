package com.avalon.cwm.backend.local

import com.avalon.cwm.backend.core.FileTools
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

internal val SNAPSHOT_SIDECARS = listOf("-wal", "-journal")

/** The external tree can change independently of the application's import lock. */
internal data class WritableCacheSource(val database: File, val books: File, val keys: File) {
    fun resolved(): JSONObject = JSONObject()
        .put("database", database.path)
        .put("books", books.path)
        .put("keys", keys.path)

    fun matchesBinding(binding: JSONObject?, mode: String): Boolean =
        binding != null && binding.opt("mode") == mode && binding.opt("database") == database.path &&
            binding.opt("books") == books.path && binding.opt("keys") == keys.path

    /** A list refresh never opens the contents of the external books or keys. */
    fun listing(checkActive: () -> Unit): SourceListing {
        val digest = MessageDigest.getInstance("SHA-256")
        fun stamp(entry: File) {
            checkActive()
            digest.update(JSONArray().put(entry.path).put(entry.exists()).put(entry.length())
                .put(entry.lastModified()).toString().toByteArray())
        }
        listOf(database, books, keys).forEach(::stamp)
        SNAPSHOT_SIDECARS.forEach { stamp(File(database.path + it)) }
        val ids = mutableListOf<String>()
        for (book in books.checkedChildren().sortedBy { it.name }) {
            if (!book.isDirectory || !book.name.all(Char::isDigit) || FileTools.isSymbolicLink(book)) continue
            stamp(book)
            ids += book.name
            book.checkedChildren().sortedBy { it.name }.forEach(::stamp)
        }
        return SourceListing(this, digest.digest().contentToString(), ids)
    }

    fun version(
        ids: List<String>, keyFiles: List<File>, inspectedDatabase: ByteArray? = null,
        keyChapters: Set<String> = emptySet(), checkedFiles: Map<String, Set<String>>? = null,
        checkActive: () -> Unit = {},
    ): CacheSourceVersion {
        val entries = linkedMapOf<File, CacheEntryVersion>()
        for (id in ids.sorted()) {
            val book = File(books, id)
            val checked = checkedFiles?.let { requireNotNull(it[id]) { "未核对原来源章节目录" } }
            entries[book] = cacheEntryVersion(book, checkActive, checked)
        }
        for (key in keyFiles.sortedBy { it.name }) {
            require(key.hasCacheContent()) { "原来源密钥已变化，请重新确认" }
            entries[key] = cacheEntryVersion(key, checkActive)
        }
        val databaseVersion = databaseSnapshotVersion(database, null, checkActive)
        require(inspectedDatabase == null || inspectedDatabase.contentEquals(databaseVersion)) {
            "核对密钥期间数据库或日志已变化，请重新确认"
        }
        verifyOtherBooks(ids.toSet(), keyChapters, checkActive)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(JSONArray().put(database.path).put(books.path).put(keys.path).toString().toByteArray())
        digest.update(databaseVersion)
        for ((file, value) in entries) {
            digest.update(file.path.toByteArray())
            digest.update(value.version.toByteArray())
        }
        return CacheSourceVersion(
            this, FileTools.sha256(digest.digest().contentToString()), entries, databaseVersion, keyFiles.toList(), keyChapters,
            checkedFiles.orEmpty().values.sumOf { names -> names.mapNotNull(::chapterFileId).distinct().size },
        )
    }

    // Only filenames matter for a newly shared key. Never read unrelated
    // chapter bodies. After staging, all remaining books count as unselected.
    fun verifyOtherBooks(exclude: Set<String>, keyChapters: Set<String>, checkActive: () -> Unit) {
        if (keyChapters.isEmpty()) return
        for (book in books.checkedChildren()) {
            checkActive()
            if (!book.name.all(Char::isDigit) || book.name in exclude) continue
            require(!FileTools.isSymbolicLink(book)) { "原来源含有链接，不能同步删除" }
            if (!book.isDirectory) continue
            for (file in book.checkedChildren()) {
                checkActive()
                require(retainedChapterId(file.name) !in keyChapters) {
                    "其他书籍正在使用所选密钥，请重新确认"
                }
            }
        }
    }
}

// Bind the exact data used for catalogue lookup to the version verified at
// confirmation and before commit. Reuse hashes already needed to check the copy.
internal fun databaseSnapshotVersion(source: File, copy: File?, checkActive: () -> Unit): ByteArray {
    val digest = MessageDigest.getInstance("SHA-256")
    val message = "复制期间数据库或日志已变化，请关闭来源应用后重试"
    for (suffix in listOf("") + SNAPSHOT_SIDECARS) {
        checkActive()
        val file = File(source.absolutePath + suffix)
        val copied = copy?.let { File(it.absolutePath + suffix) }
        if (suffix.isNotEmpty() && !file.exists() && copied?.exists() != true) continue
        check(file.isFile && !FileTools.isSymbolicLink(file)) { message }
        val length = file.length()
        val modified = file.lastModified()
        val content = FileTools.digest(file)
        check(copied == null || (copied.isFile && length == copied.length() &&
            content.contentEquals(FileTools.digest(copied)))) { message }
        check(length == file.length() && modified == file.lastModified()) { message }
        digest.update(JSONArray().put(suffix).put(length).put(modified).toString().toByteArray())
        digest.update(content)
    }
    return digest.digest()
}

internal data class SourceListing(
    val source: WritableCacheSource,
    val identity: String,
    val bookIds: List<String>,
)

internal class CacheSourceVersion(
    val source: WritableCacheSource,
    val identity: String,
    private val entries: Map<File, CacheEntryVersion>,
    private val databaseVersion: ByteArray,
    val keyFiles: List<File>,
    private val keyChapters: Set<String>,
    val chapterCount: Int,
) {
    fun verifyImported(
        imported: JSONObject?, files: Map<String, Set<String>>, records: Map<String, String>, checkActive: () -> Unit,
    ) {
        val message = "原来源与上次导入的章节、密钥或目录不一致，请重新导入或仅删除内部副本"
        require(imported != null && files.values.all { it.isNotEmpty() }) { message }
        val current = importedBookVersions(source.books, source.keys, files, records, checkActive, entries)
        for (book in files.keys) require(imported.opt(book) == current.getString(book)) { message }
    }

    /** Recheck the actual objects renamed, before committing any SQLite changes. */
    fun verifyStaged(moved: List<Pair<File, File>>, checkActive: () -> Unit = {}) {
        require(moved.map { it.first }.toSet() == entries.keys) { "原来源选择已变化，请重新确认" }
        for ((original, staged) in moved) {
            require(!original.exists() && staged.name == original.name &&
                entries[original] == cacheEntryVersion(staged, checkActive)) {
                "原来源文件已变化，请刷新后重新确认删除"
            }
        }
        require(databaseVersion.contentEquals(databaseSnapshotVersion(source.database, null, checkActive))) {
            "原来源数据库或日志已变化，请刷新后重新确认删除"
        }
        source.verifyOtherBooks(emptySet(), keyChapters, checkActive)
    }
}

// The copied files have their own timestamps. Use the content identity for
// import comparisons and the full identity for preflight and commit.
internal data class CacheEntryVersion(val content: String, val version: String)

private fun cacheEntryVersion(
    root: File, checkActive: () -> Unit, checkedFiles: Set<String>? = null, original: File? = null,
    checkChapter: ((File, ByteArray) -> Unit)? = null,
): CacheEntryVersion {
    val digest = MessageDigest.getInstance("SHA-256")
    val timestamps = MessageDigest.getInstance("SHA-256")
    fun visit(entry: File) {
        checkActive()
        require(!FileTools.isSymbolicLink(entry)) { "原来源含有链接，不能同步删除" }
        val directory = entry.isDirectory
        if (checkedFiles != null) {
            require(if (entry == root) directory else entry.name in checkedFiles && entry.hasCacheContent()) {
                "原来源章节目录已变化，请重新确认"
            }
        }
        val attributes = JSONArray().put(entry.name).put(directory)
        // Moving a directory to a different parent can change its own mtime.
        // Keep timestamps for every child and for individually staged files.
        if (entry != root || !directory) timestamps.update(("${entry.lastModified()};").toByteArray())
        if (directory) {
            val children = entry.checkedChildren().sortedBy { it.name }
            require(checkedFiles == null || children.size == checkedFiles.size) { "原来源章节目录已变化，请重新确认" }
            digest.update(attributes.put(children.size).toString().toByteArray())
            children.forEach(::visit)
        } else {
            require(entry.isFile) { "原来源文件不可用" }
            digest.update(attributes.put(entry.length()).toString().toByteArray())
            val bytes = FileTools.digest(entry)
            if (checkChapter != null && entry != root && chapterFileId(entry.name) != null) {
                checkChapter(entry, bytes)
            }
            if (original != null && (root == entry || chapterFileId(entry.name) != null)) {
                val source = if (root == entry) original else File(original, entry.name)
                require(source.hasCacheContent() && !FileTools.isSymbolicLink(source) &&
                    bytes.contentEquals(FileTools.digest(source))) {
                    "复制期间章节或密钥已变化，请停止写入后重新导入"
                }
            }
            digest.update(bytes)
        }
    }
    visit(root)
    val content = FileTools.sha256(digest.digest().contentToString())
    return CacheEntryVersion(content, FileTools.sha256(content + timestamps.digest().contentToString()))
}

/** Capture a compact inventory before merging previous files into the new
 * private copy. At deletion reuse the exact bytes checked for staging.
 * Include every related key, even if shared and therefore never moved. */
internal fun importedBookVersions(
    books: File, keys: File, files: Map<String, Set<String>>, records: Map<String, String>,
    checkActive: () -> Unit, verified: Map<File, CacheEntryVersion> = emptyMap(),
    original: WritableCacheSource? = null,
    checkChapter: ((File, ByteArray) -> Unit)? = null,
): JSONObject {
    val byChapter = mutableMapOf<String, MutableList<File>>()
    val chapters = files.values.flatMapTo(mutableSetOf()) { it.mapNotNull(::chapterFileId) }
    for (key in keys.checkedChildren()) {
        checkActive()
        if (!key.hasCacheContent()) continue
        val chapter = keyChapterId(key.name, chapters) ?: continue
        byChapter.getOrPut(chapter) { mutableListOf() } += key
    }
    // Compare only names and bytes of imported chapters and their matching
    // keys. No unrelated key contents or other books are read for this check.
    val originalKeys = original?.keys?.checkedChildren()?.filter { it.hasCacheContent() }
        ?.groupBy { keyChapterId(it.name, chapters) }
    val message = "复制期间章节或密钥已变化，请停止写入后重新导入"
    val result = JSONObject()
    fun content(file: File, source: File?): String =
        (verified[file] ?: cacheEntryVersion(file, checkActive, original = source, checkChapter = checkChapter)).content
    for ((id, names) in files) {
        checkActive()
        val book = original?.books?.let { File(it, id) }
        if (book != null) {
            require(!FileTools.isSymbolicLink(book) &&
                book.checkedChildren().filter { it.hasCacheContent() }.map { it.name }.toSet() == names) { message }
        }
        val proof = JSONArray().put(records.getValue(id)).put(content(File(books, id), book))
        for (chapter in names.mapNotNull(::chapterFileId).toSortedSet()) {
            val related = byChapter[chapter].orEmpty().sortedBy { it.name }
            if (originalKeys != null) {
                require(originalKeys[chapter].orEmpty().map { it.name }.sorted() == related.map { it.name }) { message }
            }
            for (key in related) proof.put(content(key, original?.keys?.let { File(it, key.name) }))
        }
        result.put(id, FileTools.sha256(proof.toString()))
    }
    return result
}

internal fun File.checkedChildren(): Array<File> = listFiles() ?: error("无法读取目录：$name")

package com.avalon.cwm.backend.local

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import com.avalon.cwm.backend.core.Book
import com.avalon.cwm.backend.core.Chapter
import com.avalon.cwm.backend.core.Division
import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.LibraryBookSummary
import com.avalon.cwm.backend.core.RuntimePaths
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File

// The platform's default corruption handler may delete a damaged database on
// open. Keep it and its journals available for recovery from a verified backup.
internal fun openCacheDatabase(file: File, mode: Int): SQLiteDatabase =
    SQLiteDatabase.openDatabase(file.absolutePath, null, mode or SQLiteDatabase.NO_LOCALIZED_COLLATORS) { }

internal fun Exception.isCorruptCacheDatabase(): Boolean =
    this is SQLiteDatabaseCorruptException || this is CacheIntegrityFailure ||
        message.orEmpty().contains("file is not a database", ignoreCase = true) ||
        message.orEmpty().contains("database disk image is malformed", ignoreCase = true)

private class CacheIntegrityFailure : IllegalStateException("数据库未通过完整性检查")

internal fun requireIntegrityResult(result: String?) {
    check(!result.isNullOrBlank()) { "未能读取数据库完整性检查结果" }
    if (result != "ok") throw CacheIntegrityFailure()
}

internal fun SQLiteDatabase.checkCacheIntegrity() {
    // A stale index can have the right number of entries but point to
    // different rows. One integrity error is enough to stop replacement.
    rawQuery("PRAGMA integrity_check(1)", null).use { cursor ->
        requireIntegrityResult(if (cursor.moveToNext()) cursor.getString(0) else null)
    }
}

data class DatabaseCacheDeleteResult(
    val chapterIds: Set<String>,
    val rowsDeleted: Int,
    val rowsByTable: Map<String, Int>,
)

class CiweimaoDatabase private constructor(
    private val database: SQLiteDatabase,
) : Closeable {
    companion object {
        fun openReadOnly(file: File): CiweimaoDatabase {
            require(file.isFile) { "数据库不存在：${file.absolutePath}" }
            return CiweimaoDatabase(openCacheDatabase(file, SQLiteDatabase.OPEN_READONLY))
        }

        fun openReadWrite(file: File): CiweimaoDatabase {
            require(file.isFile) { "数据库不存在：${file.absolutePath}" }
            return CiweimaoDatabase(openCacheDatabase(file, SQLiteDatabase.OPEN_READWRITE))
        }
    }

    fun getBookInfo(bookId: Long): JSONObject {
        for (table in listOf("shelf_book_info", "book_info")) {
            val raw = queryFirstString(
                "SELECT book_info FROM $table WHERE book_id = ? LIMIT 1",
                arrayOf(bookId.toString()),
            ) ?: continue
            parseBookInfo(raw)?.let { return it }
        }
        return JSONObject()
            .put("book_name", "未知书籍($bookId)")
            .put("author_name", "未知")
    }

    fun getBook(bookId: Long): Book {
        val info = getBookInfo(bookId)
        val book = Book(
            id = bookId,
            name = info.optString("book_name", "Book_$bookId"),
            author = info.optString("author_name", "未知作者"),
            coverUrl = info.optString("cover", ""),
        )
        book.divisions += database.readCatalogue(bookId.toString())
        return book
    }

    internal fun hasBookRecords(id: String): Boolean =
        listOf("shelf_book_info", "book_info", "catalog1", "division", "chapter_info").any { table ->
            tableHasColumns(table, "book_id") &&
                database.rawQuery("SELECT 1 FROM $table WHERE book_id = ? LIMIT 1", arrayOf(id)).use {
                    it.moveToFirst()
                }
        }

    internal fun catalogueVersions(ids: Set<String>, checkActive: () -> Unit): Map<String, String> =
        database.cacheRecordVersions(ids, checkActive)

    fun scanLibrary(): List<LibraryBookSummary> {
        val output = mutableListOf<LibraryBookSummary>()
        val seen = mutableSetOf<String>()
        for (table in listOf("shelf_book_info", "book_info")) {
            var populated = false
            querySafely("SELECT book_id, book_info FROM $table", emptyArray())?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: continue
                    populated = true
                    if (id in seen) continue
                    val info = parseBookInfo(cursor.getString(1))
                        ?: if (table == "shelf_book_info") parseBookInfo(queryFirstString(
                            "SELECT book_info FROM book_info WHERE book_id = ? LIMIT 1", arrayOf(id),
                        )) else null
                    if (info == null) continue
                    seen.add(id)
                    output += LibraryBookSummary(
                        id = id,
                        name = info.optString("book_name", "书籍($id)"),
                        author = info.optString("author_name", "未知"),
                        cover = info.optString("cover", ""),
                    )
                }
            }
            // A populated shelf defines membership even if every title is damaged.
            if (populated) break
        }
        return output
    }

    /** Include every owner in both tables. A failed query must never turn a
     * shared chapter into an exclusively owned one. */
    internal fun chapterReferences(
        selected: Set<String>, external: Boolean, checkActive: () -> Unit,
    ): CacheChapterReferences {
        require(!external || tableHasColumns("catalog1", "book_id", "chapter_id")) {
            "原来源缺少章节索引，仅可删除内部副本"
        }
        if (external) require(!database.hasCacheTriggers()) {
            "原来源的缓存表含有触发器，无法确认书架与进度不受影响，仅可清理内部文件"
        }
        if (external) require(catalogueSupport(database::tableColumns).export) {
            "原来源缺少可读卷章目录，仅可删除内部副本"
        }
        val readable = if (external) selected.associateWith { database.readCatalogue(it, checkActive).downloadedIds() }
            else null
        val references = CacheChapterReferences(selected, readable)
        for (table in listOf("catalog1", "chapter_info")) {
            val columns = database.tableColumns(table)
            if ("chapter_id" !in columns) continue
            val owner = if ("book_id" in columns) "book_id" else "NULL"
            database.rawQuery("SELECT $owner, chapter_id FROM $table", null).use { cursor ->
                while (cursor.moveToNext()) {
                    checkActive()
                    if (cursor.isNull(1)) continue
                    val book = if (cursor.isNull(0)) null else cursor.getString(0)
                    references.record(book, cursor.getString(1))
                }
            }
        }
        return references
    }

    /** Shelf-only imports support internal file cleanup. Never write to such a source. */
    fun deleteCacheForBooks(bookIds: Set<String>, external: Boolean = true): DatabaseCacheDeleteResult {
        require(bookIds.isNotEmpty()) { "未提供书籍 ID" }
        val cacheTables = cacheTablesForDeletion(
            hasCatalogue = tableHasColumns("catalog1", "book_id", "chapter_id"),
            external = external,
        )
        if (cacheTables.isEmpty()) return DatabaseCacheDeleteResult(emptySet(), 0, emptyMap())
        val chapterIds = linkedSetOf<String>()
        val rowsByTable = linkedMapOf<String, Int>()
        database.beginTransaction()
        try {
            // Opening another copy for preflight does not cover a schema change
            // before BEGIN. Unknown triggers can remove progress or shelf rows.
            if (database.hasCacheTriggers()) {
                require(!external) { "原来源的缓存表含有触发器，已停止清理" }
                return DatabaseCacheDeleteResult(emptySet(), 0, emptyMap())
            }
            cacheTables.forEach { table ->
                val columns = database.tableColumns(table)
                if ("book_id" !in columns) return@forEach
                var deleted = 0
                bookIds.forEach { bookId ->
                    if (table in listOf("catalog1", "chapter_info") && "chapter_id" in columns) {
                        database.rawQuery("SELECT chapter_id FROM $table WHERE book_id = ?", arrayOf(bookId)).use { cursor ->
                            while (cursor.moveToNext()) {
                                if (!cursor.isNull(0)) chapterIds += cursor.getString(0)
                            }
                        }
                    }
                    deleted += database.delete(table, "book_id = ?", arrayOf(bookId))
                }
                if (deleted > 0) rowsByTable[table] = deleted
            }
            database.checkCacheIntegrity()
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
        // The WAL remains part of this database. A later checkpoint error could
        // otherwise be mistaken for a failed transaction after a successful commit.
        return DatabaseCacheDeleteResult(
            chapterIds = chapterIds,
            rowsDeleted = rowsByTable.values.sum(),
            rowsByTable = rowsByTable,
        )
    }

    private fun tableHasColumns(table: String, vararg required: String): Boolean {
        val columns = database.tableColumns(table)
        return required.all(columns::contains)
    }

    private fun queryFirstString(sql: String, arguments: Array<String>): String? =
        querySafely(sql, arguments)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }

    private fun querySafely(sql: String, arguments: Array<String>): Cursor? = try {
        database.rawQuery(sql, arguments)
    } catch (_: Exception) {
        null
    }

    override fun close() {
        database.close()
    }
}

// book_info is the reader's fallback when shelf_book_info is missing, empty
// or malformed. Treat it as metadata even when a dedicated shelf exists.
internal fun cacheTablesForDeletion(hasCatalogue: Boolean, external: Boolean): List<String> {
    require(!external || hasCatalogue) { "原来源缺少章节索引，仅可删除内部副本" }
    return if (hasCatalogue) CACHE_TABLES else emptyList()
}

private val CACHE_TABLES = listOf("cacheBook", "catalog1", "chapter_info", "division")

private fun SQLiteDatabase.hasCacheTriggers(): Boolean =
    rawQuery("SELECT tbl_name FROM sqlite_master WHERE type = 'trigger'", null).use { cursor ->
        while (cursor.moveToNext()) {
            if (CACHE_TABLES.any { it.equals(cursor.getString(0), ignoreCase = true) }) return true
        }
        false
    }

// A change to one book must not invalidate the import of every other book.
// Include all fields of rows we may delete and the shelf metadata identifying
// the displayed title. Never store their contents in the manifest.
private fun SQLiteDatabase.cacheRecordVersions(ids: Set<String>, checkActive: () -> Unit): Map<String, String> {
    if (ids.isEmpty()) return emptyMap()
    val records = ids.associateWith { mutableListOf<String>() }
    for (table in CACHE_TABLES + listOf("shelf_book_info", "book_info")) {
        val columns = tableColumns(table)
        if ("book_id" !in columns) continue
        val fields = columns.joinToString(",") { name ->
            val column = "\"" + name.replace("\"", "\"\"") + "\""
            "typeof($column) || ':' || hex($column)"
        }
        val schema = JSONArray().put(table).put(JSONArray(columns)).toString()
        rawQuery("SELECT book_id,$fields FROM $table", null).use { cursor ->
            while (cursor.moveToNext()) {
                checkActive()
                val rows = records[cursor.getString(0)] ?: continue
                val row = JSONArray().put(schema)
                for (index in 1..columns.size) row.put(cursor.getString(index))
                rows += FileTools.sha256(row.toString())
            }
        }
    }
    return records.mapValues { (_, rows) -> FileTools.sha256(rows.sorted().joinToString("")) }
}

private fun Cursor.index(name: String): Int = getColumnIndex(name).also {
    require(it >= 0) { "数据库缺少字段：$name" }
}

private fun Cursor.string(name: String): String =
    index(name).let { if (isNull(it)) "" else getString(it).orEmpty() }

private fun Cursor.int(name: String): Int =
    index(name).let { if (isNull(it)) 0 else getInt(it) }

internal fun parseBookInfo(raw: String?): JSONObject? {
    if (raw.isNullOrBlank()) return null
    val info = try { JSONObject(raw) } catch (_: org.json.JSONException) { return null }
    return info.takeIf { !(it.opt("book_name") as? String).isNullOrBlank() }
}

internal fun SQLiteDatabase.tableColumns(table: String): Set<String> {
    val columns = mutableSetOf<String>()
    rawQuery("PRAGMA table_info($table)", null).use { cursor ->
        val name = cursor.getColumnIndex("name")
        while (name >= 0 && cursor.moveToNext()) {
            cursor.getString(name)?.lowercase()?.let(columns::add)
        }
    }
    return columns
}

/** Some older backups contain only the shelf or only the chapter catalogue. */
internal fun isCacheDatabase(columns: (String) -> Set<String>): Boolean =
    listOf("shelf_book_info" to "book_info", "book_info" to "book_info",
        "catalog1" to "chapter_id", "division" to "division_id").any { (table, field) ->
        val names = columns(table)
        "book_id" in names && field in names
    }

internal data class CatalogueSupport(
    val shelf: Boolean,
    val delete: Boolean,
    val export: Boolean,
) {
    fun requireReplacement(next: CatalogueSupport) {
        require((!shelf || next.shelf) && (!delete || next.delete) && (!export || next.export)) {
            "导入库缺少原书架或卷章表的必要字段，已保留原缓存"
        }
    }
}

internal fun catalogueSupport(columns: (String) -> Set<String>): CatalogueSupport {
    val chapters = columns("catalog1")
    val canDelete = chapters.containsAll(listOf("book_id", "chapter_id"))
    return CatalogueSupport(
        shelf = listOf("shelf_book_info", "book_info").any {
            columns(it).containsAll(listOf("book_id", "book_info"))
        },
        delete = canDelete,
        export = canDelete &&
            chapters.containsAll(listOf("division_id", "chapter_title", "chapter_index", "auth_access", "is_download")) &&
            columns("division").containsAll(listOf("book_id", "division_id", "division_index", "max_chapter_index", "division_name")),
    )
}

/** Check actual files against the reader's view. Old metadata may itself
 * be broken, so it cannot be a prerequisite for importing a repair. */
internal fun requireRetainedCatalogue(bookId: String, incoming: Set<String>, next: Set<String>, cached: Set<String>) {
    val missing = (incoming + cached) - next
    require(missing.isEmpty()) {
        "书籍 $bookId 的章节 ${missing.take(8).joinToString()} 无法对应卷章目录（共 ${missing.size} 章），已停止处理，请核对数据库与章节文件"
    }
}

internal fun catalogueId(raw: String, division: Boolean = false): Long {
    val id = raw.toLongOrNull()
    require(id != null && raw.all { it in '0'..'9' } && (id > 0 || division && id == 0L)) {
        "数据库中的卷号或章号无效，请核对来源后重试"
    }
    return id
}

private data class IndexedChapter(val volume: Long, val position: Int, val chapter: Chapter)

/** Use the very same numeric identities and duplicate handling when checking a
 * replacement and exporting it. A SQLite text comparison of 0010 and 10 would
 * otherwise hide an entire volume after loading its id into a Long. */
private fun SQLiteDatabase.readCatalogue(bookId: String, checkActive: () -> Unit = {}): List<Division> {
    val volumes = linkedMapOf<Long, Pair<Int, Division>>()
    val chapters = linkedMapOf<Long, IndexedChapter>()
    rawQuery(
        """SELECT division_id, division_index, max_chapter_index, division_name
            FROM division WHERE book_id = ?""", arrayOf(bookId),
    ).use { cursor ->
        while (cursor.moveToNext()) {
            checkActive()
            val id = catalogueId(cursor.string("division_id"), division = true)
            val row = cursor.int("division_index") to Division(
                id, cursor.string("division_name"), cursor.int("max_chapter_index"),
            )
            val previous = volumes.put(id, row)
            require(previous == null || previous == row) { "书籍 $bookId 的卷号 $id 存在冲突记录，请核对来源" }
        }
    }
    rawQuery(
        """SELECT division_id, chapter_id, chapter_title, chapter_index, auth_access, is_download
            FROM catalog1 WHERE book_id = ?""", arrayOf(bookId),
    ).use { cursor ->
        while (cursor.moveToNext()) {
            checkActive()
            val id = catalogueId(cursor.string("chapter_id"))
            val volume = catalogueId(cursor.string("division_id"), division = true)
            val chapter = Chapter(
                id, cursor.string("chapter_title"), cursor.int("auth_access") != 0, cursor.int("is_download") != 0,
            )
            val row = IndexedChapter(volume, cursor.int("chapter_index"), chapter)
            val previous = chapters.put(id, row)
            require(previous == null || previous == row) { "书籍 $bookId 的章号 $id 存在冲突记录，请核对来源" }
        }
    }
    for (row in chapters.values.sortedBy { it.position }) volumes[row.volume]?.second?.chapters?.add(row.chapter)
    return volumes.values.sortedBy { it.first }.map { it.second }
}

internal fun List<Division>.chapterIds(): Set<String> =
    flatMapTo(mutableSetOf()) { division -> division.chapters.map { it.id.toString() } }

// A catalogue entry alone does not establish ownership of a numeric TXT.
internal fun List<Division>.downloadedIds(): Set<String> =
    flatMapTo(mutableSetOf()) { it.chapters.mapNotNull { chapter -> if (chapter.downloaded) chapter.id.toString() else null } }

internal fun SQLiteDatabase.checkReplacement(
    paths: RuntimePaths, incoming: File, previousCopy: File?, checkActive: () -> Unit, backupDamaged: (() -> Unit)?,
) {
    val next = catalogueSupport(::tableColumns)
    if (previousCopy != null) {
        val previous = try {
            openCacheDatabase(previousCopy, SQLiteDatabase.OPEN_READWRITE).use {
                it.checkCacheIntegrity()
                catalogueSupport(it::tableColumns)
            }
        } catch (error: Exception) {
            if (!error.isCorruptCacheDatabase()) throw error
            check(backupDamaged != null && next.shelf && next.export) {
                "内部数据库已损坏，请手动导入包含书架和完整卷章目录的备份，原库将单独保存"
            }
            backupDamaged()
            null
        }
        previous?.requireReplacement(next)
    }
    // Include the first import and books retained through an incremental merge.
    val ids = (paths.data.checkedChildren() + incoming.checkedChildren())
        .filter { it.isDirectory && it.name.all(Char::isDigit) }.map { it.name }.toSet()
    val resumeDirectories = localResumeDirectories(paths, ids, checkActive)
    for (id in ids) {
        checkActive()
        val cached = indexChapterFiles(File(paths.data, id)).keys.toMutableSet()
        val added = indexChapterFiles(File(incoming, id)).keys
        if (cached.isEmpty() && added.isEmpty() && id !in resumeDirectories) continue
        val current = if (next.export) readCatalogue(id, checkActive).chapterIds() else emptySet()
        for (book in resumeDirectories[id].orEmpty()) {
            for (file in book.checkedChildren()) {
                checkActive()
                val chapter = chapterFileId(file.name) ?: continue
                if (chapter !in current && chapter !in cached && file.isVerifiedResume()) cached += chapter
            }
        }
        requireRetainedCatalogue(id, added, current, cached)
    }
}

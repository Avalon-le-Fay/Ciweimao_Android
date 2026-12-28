package com.avalon.cwm.backend.local

import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.server.withCache
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CacheImportTest {
    @get:Rule val temp = TemporaryFolder()

    private fun bind(paths: RuntimePaths, root: File, mode: String) {
        val source = WritableCacheSource(File(root, "novelCiwei").canonicalFile,
            File(root, "booksnew").canonicalFile, File(root, "Y2hlcy8").canonicalFile)
        paths.stateFile(".cache_source_paths").writeText(source.resolved().put("mode", mode).toString())
    }

    @Test fun emptyIncomingDatabaseCannotReplaceEarlierFilesOrConfiguration() {
        val paths = RuntimePaths(temp.newFolder())
        val repo = CacheRepository(paths)
        val original = File(paths.data, "11/22").apply { parentFile!!.mkdir(); writeText("previous") }
        paths.database.writeText("previous-db")
        paths.stateFile(".cache_source_mode").writeText("split")
        paths.stateFile(".cache_split_config").writeText("""{"db_path":"previous"}""")
        val input = temp.newFolder()
        File(input, "novelCiwei").createNewFile()
        File(input, "Y2hlcy8").mkdir()
        File(input, "booksnew/11").mkdirs()
        File(input, "booksnew/11/22").writeText("changed")
        assertThrows(IllegalArgumentException::class.java) { repo.importCombined(input.path) }
        assertEquals("previous", original.readText())
        assertEquals("previous-db", paths.database.readText())
        assertEquals("split", repo.sourceMode())
        assertEquals("previous", repo.savedSplit().getString("db_path"))
        assertEquals("", repo.savedCombined())
    }

    @Test fun failedInternalPreparationDoesNotRemoveBooksFromWritableSource() {
        val paths = RuntimePaths(temp.newFolder())
        val repo = CacheRepository(paths)
        File(paths.data, "11").mkdir()
        paths.database.createNewFile()
        val source = temp.newFolder()
        File(source, "novelCiwei").writeText("source-db")
        File(source, "Y2hlcy8").mkdir()
        File(source, "booksnew/11").mkdirs()
        val chapter = File(source, "booksnew/11/42").apply { writeText("source") }
        paths.stateFile(".cache_source_mode").writeText("combined")
        paths.stateFile(".cache_config").writeText(source.path)
        bind(paths, source, "combined")
        val revision = repo.snapshot().revision
        assertThrows(IllegalArgumentException::class.java) {
            repo.deleteLocalBooks(listOf("11"), revision)
        }
        assertEquals("source", chapter.readText())
        assertEquals("source-db", File(source, "novelCiwei").readText())
        assertNotEquals(revision, repo.snapshot().revision)
    }

    @Test fun stoppingARepositoryRejectsLateCallbacks() {
        val paths = RuntimePaths(temp.newFolder())
        val repo = CacheRepository(paths)
        val old = repo.snapshot().revision
        repo.stop()
        assertThrows(IllegalStateException::class.java) { repo.importCombined(temp.newFolder().path) }
        assertThrows(IllegalStateException::class.java) { repo.deleteLocalBooks(listOf("1"), old) }
        assertThrows(IllegalStateException::class.java) { repo.updateFavouriteSource("old", true) }
        assertTrue(repo.favouriteSources().isEmpty())
    }

    @Test fun ordinaryCopyRequiresMatchingDatabaseAndJournals() {
        val source = temp.newFile("source")
        val stage = temp.newFile("stage")
        source.writeText("one")
        stage.writeText("two")
        assertThrows(IllegalStateException::class.java) { verifyCopiedDatabase(source, stage) }
        stage.writeText("one")
        File(source.path + "-shm").writeText("volatile")
        verifyCopiedDatabase(source, stage)
        for (suffix in listOf("-wal", "-journal")) {
            val a = File(source.path + suffix).apply { writeText("old") }
            assertThrows(IllegalStateException::class.java) { verifyCopiedDatabase(source, stage) }
            val b = File(stage.path + suffix).apply { writeText("old") }
            verifyCopiedDatabase(source, stage)
            a.writeText("new")
            assertThrows(IllegalStateException::class.java) { verifyCopiedDatabase(source, stage) }
            assertTrue(a.delete())
            assertThrows(IllegalStateException::class.java) { verifyCopiedDatabase(source, stage) }
            assertTrue(b.delete())
        }
    }

    @Test fun exactChapterIndexKeepsLongerNumericIdsDistinct() {
        val dir = temp.newFolder()
        val long = File(dir, "1234.txt").apply { writeText("long") }
        assertFalse("123" in indexChapterFiles(dir))
        val short = File(dir, "123").apply { writeText("short") }
        assertEquals(mapOf("123" to short, "1234" to long), indexChapterFiles(dir))
    }

    @Test fun staleDeleteCannotFollowAReimportOfTheSameBookFromAnotherSource() {
        val paths = RuntimePaths(temp.newFolder())
        val repo = CacheRepository(paths)
        val local = File(paths.data, "11").apply { mkdir() }
        val config = paths.stateFile(".cache_config")
        paths.stateFile(".cache_source_mode").writeText("combined")
        fun source(): File {
            val root = temp.newFolder()
            File(root, "novelCiwei").writeText("db")
            File(root, "Y2hlcy8").mkdir()
            File(root, "booksnew/11").mkdirs()
            config.writeText(root.path)
            bind(paths, root, "combined")
            return File(root, "booksnew/11/42").apply { writeText("chapter") }
        }
        val a = source()
        val before = JSONObject().withCache(repo)
        assertTrue(before.getBoolean("cache_source_delete"))
        val b = source()
        val current = JSONObject().withCache(repo)
        assertNotEquals(before.getString("cache_revision"), current.getString("cache_revision"))
        for (revision in listOf("", before.getString("cache_revision"))) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                repo.deleteLocalBooks(listOf("11"), revision)
            }
            assertTrue(error.message.orEmpty().contains("批次"))
        }
        assertTrue(local.isDirectory && a.exists() && b.exists())
        assertEquals(current.getString("cache_revision"), repo.snapshot().revision)
        File(config.readText(), "novelCiwei-wal").writeText("new transactions")
        assertThrows(IllegalArgumentException::class.java) {
            repo.deleteLocalBooks(listOf("11"), current.getString("cache_revision"))
        }
        assertTrue(b.exists())
    }

    @Test fun rootSourceAlwaysStaysReadOnlyAndChangingScopeRequiresConfirmation() {
        val paths = RuntimePaths(temp.newFolder())
        val repo = CacheRepository(paths)
        val mode = paths.stateFile(".cache_source_mode")
        val root = temp.newFolder()
        File(root, "novelCiwei").writeText("db")
        File(root, "Y2hlcy8").mkdir()
        File(root, "booksnew/11").mkdirs()
        paths.stateFile(".cache_split_config").writeText(JSONObject().put("db_path", root.path)
            .put("books_path", root.path).put("keys_path", root.path).toString())
        mode.writeText("root_split")
        val rootOnly = repo.snapshot()
        assertFalse(rootOnly.deleteSource)
        assertTrue(mode.delete())
        assertFalse(repo.snapshot().deleteSource)
        mode.writeText("split")
        assertFalse(repo.snapshot().deleteSource)
        bind(paths, root, "split")
        assertTrue(repo.snapshot().deleteSource)
        assertThrows(IllegalArgumentException::class.java) {
            repo.deleteLocalBooks(listOf("11"), rootOnly.revision)
        }
        assertTrue(File(root, "booksnew/11").isDirectory)
        assertTrue(File(root, "novelCiwei").delete())
        assertFalse(repo.snapshot().deleteSource)
    }

    @Test fun unrelatedSqliteSchemaDoesNotReplaceTheLibrary() {
        fun recognised(table: String, vararg fields: String) = isCacheDatabase {
            if (it == table) fields.toSet() else emptySet()
        }
        assertFalse(recognised("contacts", "book_id", "book_info"))
        assertFalse(recognised("catalog1", "chapter_id"))
        assertFalse(recognised("book_info", "book_id", "name"))
        assertTrue(recognised("book_info", "book_id", "book_info"))
        assertTrue(recognised("shelf_book_info", "book_id", "book_info"))
        assertTrue(recognised("catalog1", "book_id", "chapter_id"))
        assertTrue(recognised("division", "book_id", "division_id"))
    }

    @Test fun malformedShelfRecordsAllowFallbackToAnotherRecord() {
        for (raw in listOf(null, "[]", "{", "{}", """{"book_name":null}""", """{"book_name":"  "}""")) {
            assertNull(parseBookInfo(raw))
        }
        assertEquals("示例", parseBookInfo("""{"book_name":"示例"}""")!!.getString("book_name"))
    }

    @Test fun emptyPlaceholdersCannotSupersedeAStoredChapter() {
        val dir = temp.newFolder()
        for (name in listOf("100", "100.txt", "100.png", "100_legacy", "companion")) {
            val file = File(dir, name).apply { createNewFile() }
            assertFalse(file.hasCacheContent())
            file.writeText("actual")
            assertTrue(file.hasCacheContent())
        }
    }

    @Test fun emptyPrimaryFileCannotHideAValidChapterFromAnEarlierImport() {
        val dir = temp.newFolder()
        File(dir, "100").createNewFile()
        File(dir, "100.txt").writeText("previous")
        assertEquals("previous", indexChapterFiles(dir).getValue("100").readText())
    }

    @Test fun incomingChapterWinsOverItsOldBareFilenameWithoutRemovingAttachments() {
        val old = temp.newFolder()
        val next = temp.newFolder()
        val title = File(old, "13").apply { mkdir() }
        val incoming = File(next, "13").apply { mkdir() }
        File(title, "10").writeText("old")
        File(title, "10.png").writeText("image")
        File(title, "101").writeText("keep")
        File(incoming, "10.txt").writeText("updated")
        retainPreviousCache(old, next)
        val files = indexChapterFiles(incoming)
        assertEquals("updated", files.getValue("10").readText())
        assertEquals("keep", files.getValue("101").readText())
        assertEquals("image", File(incoming, "10.png").readText())
        assertEquals("old", File(title, "10").readText())
    }

    @Test fun oversizedDirectoryNameCannotBreakTheWholeLocalBookList() {
        val paths = RuntimePaths(temp.newFolder())
        File(paths.data, "9".repeat(32)).mkdir()
        File(paths.data, "11").mkdir()
        assertEquals(listOf("11"), CacheRepository(paths).scanLocalBooks().map { it.id })
    }
}

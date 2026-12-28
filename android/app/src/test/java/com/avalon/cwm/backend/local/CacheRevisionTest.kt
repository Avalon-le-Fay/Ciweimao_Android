package com.avalon.cwm.backend.local

import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.export.EpubWriter
import com.avalon.cwm.backend.net.WebContentClient
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CacheRevisionTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.newFolder()) }
    private val repo by lazy { CacheRepository(paths) }
    private val root by lazy { temp.newFolder() }
    private val source by lazy {
        paths.stateFile(".cache_config").writeText(root.path)
        paths.stateFile(".cache_source_mode").writeText("combined")
        File(paths.data, "11").mkdir()
        WritableCacheSource(
            File(root, "novelCiwei").apply { writeText("database") },
            File(root, "booksnew").apply { resolve("11").mkdirs(); resolve("11/42").writeText("chapter") },
            File(root, "Y2hlcy8").apply { mkdir() },
        ).also {
            paths.stateFile(".cache_source_paths").writeText(it.resolved().put("mode", "combined").toString())
        }
    }

    @Test fun addedAndEditedChaptersInvalidateOldSelectionsBeforeQueueOrDeletion() {
        val book = source.books.resolve("11")
        val initial = repo.snapshot()
        assertEquals(listOf("11"), initial.sourceIds)
        book.resolve("42").writeText("changed and much longer")
        val changed = repo.snapshot()
        assertNotEquals(initial.revision, changed.revision)
        book.resolve("43").writeText("new")
        val current = repo.snapshot()
        assertNotEquals(changed.revision, current.revision)
        var calls = 0
        for (revision in listOf("", initial.revision, changed.revision)) {
            assertThrows(IllegalArgumentException::class.java) { repo.withRevision(revision) { calls++ } }
            assertThrows(IllegalArgumentException::class.java) { repo.deleteLocalBooks(listOf("11"), revision) }
        }
        repo.withRevision(current.revision) { calls++ }
        assertEquals(1, calls)
        assertTrue(book.resolve("43").isFile)
    }

    @Test fun sourcePlanSeesSameLengthWritesAndRejectsAChangedStagedBookOrKey() {
        val book = source.books.resolve("11")
        val chapter = book.resolve("42")
        val key = source.keys.resolve("key").apply { writeText("abc") }
        fun version() = source.version(listOf("11"), listOf(key))
        val initial = version()
        val modified = chapter.lastModified()
        chapter.writeText("CHAPTER")
        assertTrue(chapter.setLastModified(modified))
        val updated = version()
        assertNotEquals(initial.identity, updated.identity)
        val stage = temp.newFolder()
        val stagedBook = stage.resolve("11")
        val stagedKey = stage.resolve("key")
        assertTrue(book.renameTo(stagedBook))
        assertTrue(key.renameTo(stagedKey))
        val moved = listOf(book to stagedBook, key to stagedKey)
        // Some Android filesystems update the moved directory's timestamp when
        // its parent changes. Exercise this even on hosts that preserve it.
        assertTrue(stagedBook.setLastModified(1_600_000_000_000L))
        updated.verifyStaged(moved)
        assertThrows(IllegalArgumentException::class.java) { initial.verifyStaged(moved) }
        assertThrows(IllegalArgumentException::class.java) { updated.verifyStaged(moved.take(1)) }
        val keyModified = stagedKey.lastModified()
        stagedKey.writeText("xyz")
        assertTrue(stagedKey.setLastModified(keyModified))
        assertThrows(IllegalArgumentException::class.java) { updated.verifyStaged(moved) }
    }

    @Test fun stagingStillChecksNewChaptersAndDatabaseLogChanges() {
        val book = source.books.resolve("11")
        val log = File(source.database.path + "-wal").apply { writeText("abc") }
        val version = source.version(listOf("11"), emptyList())
        val staged = temp.newFolder().resolve("11")
        assertTrue(book.renameTo(staged))
        val moved = listOf(book to staged)
        version.verifyStaged(moved)
        val chapter = staged.resolve("43").apply { writeText("new") }
        assertThrows(IllegalArgumentException::class.java) { version.verifyStaged(moved) }
        assertTrue(chapter.delete())
        version.verifyStaged(moved)
        val modified = log.lastModified()
        log.writeText("xyz")
        assertTrue(log.setLastModified(modified))
        assertThrows(IllegalArgumentException::class.java) { version.verifyStaged(moved) }
    }

    @Test fun sourceInspectionIsolatesSqliteSideEffectsAndDiscardsTheCopyAfterFailure() {
        val database = source.database
        val revision = repo.snapshot().revision
        val wal = File(database.path + "-wal")
        val shm = File(database.path + "-shm")
        val result = repo.readSourceSnapshot(database) { copy, _ ->
            assertNotEquals(database.canonicalFile, copy.canonicalFile)
            assertEquals("database", copy.readText())
            assertTrue(File(copy.path + "-wal").createNewFile())
            File(copy.path + "-shm").writeText("temporary")
            copy
        }
        assertFalse(result.parentFile!!.exists())
        assertFalse(wal.exists())
        assertFalse(shm.exists())
        assertEquals(revision, repo.snapshot().revision)

        wal.writeText("existing log")
        shm.writeText("existing index")
        lateinit var inspected: File
        assertThrows(IllegalStateException::class.java) {
            repo.readSourceSnapshot(database) { copy, _ ->
                inspected = copy
                val copiedLog = File(copy.path + "-wal")
                assertEquals("existing log", copiedLog.readText())
                assertFalse(File(copy.path + "-shm").exists())
                copiedLog.writeText("temporary")
                error("query failed")
            }
        }
        assertFalse(inspected.parentFile!!.exists())
        assertEquals("existing log", wal.readText())
        assertEquals("existing index", shm.readText())
        assertEquals("database", database.readText())
    }

    @Test fun sourceMissingOneBookAllowsAnExplicitInternalRetry() {
        val book = source.books.resolve("11")
        assertTrue(book.renameTo(source.books.resolve("12")))
        val current = repo.snapshot()
        assertEquals(listOf("12"), current.sourceIds)
        val ids = listOf("11")
        assertThrows(IllegalArgumentException::class.java) { repo.planDelete(ids, current.revision) }
        assertThrows(IllegalArgumentException::class.java) { repo.deleteLocalBooks(ids, current.revision) }
        // Stand in for Android SQLite by stopping at the private database preparation.
        val error = assertThrows(IllegalArgumentException::class.java) {
            repo.deleteLocalBooks(ids, current.revision, localOnly = true)
        }
        assertTrue(error.message.orEmpty().contains("数据库为空"))
        assertEquals("chapter", source.books.resolve("12/42").readText())
    }

    @Test fun ordinaryRefreshNeverRequestsRootAndExplicitRootStillWorks() {
        val mode = paths.stateFile(".cache_source_mode")
        mode.writeText("split")
        paths.stateFile(".cache_split_config").writeText(
            JSONObject().put("db_path", root.path).put("books_path", root.path).put("keys_path", root.path).toString(),
        )
        var calls = 0
        fun refresh() = repo.refreshSaved { _, _, _ -> calls++; JSONObject() }
        assertThrows(IllegalArgumentException::class.java) { refresh() }
        assertEquals(0, calls)
        assertEquals("split", repo.sourceMode())
        mode.writeText("root_split")
        assertThrows(IllegalArgumentException::class.java) { refresh() }
        assertEquals(0, calls)
        val actual = JSONObject().put("database", root.resolve("novelCiwei").path)
            .put("books", root.resolve("booksnew").path).put("keys", root.resolve("Y2hlcy").path)
        paths.stateFile(".cache_source_paths").writeText(JSONObject().put("read_paths", actual).toString())
        refresh()
        assertEquals(1, calls)
        val other = JSONObject(actual.toString()).put("database", root.resolve("novelCiwei.db").path)
        val stage = temp.newFolder()
        stage.resolve("novelCiwei").writeText("staged")
        stage.resolve("booksnew").mkdir()
        stage.resolve("Y2hlcy8").mkdir()
        val failure = assertThrows(IllegalArgumentException::class.java) {
            repo.importSplit(stage.path, stage.path, stage.path, sourceMode = "root_split",
                rootResolved = other, refreshing = true)
        }
        assertTrue(failure.message!!.contains("路径"))
        assertFalse(paths.database.exists())
        assertFalse(repo.snapshot().deleteSource)
    }

    @Test fun refreshingAnInferredSourceDoesNotAuthorizeDeletingFromIt() {
        val original = source.books.resolve("11")
        val mode = paths.stateFile(".cache_source_mode")
        mode.writeText(refreshedSourceMode("combined", null))
        assertEquals("combined", repo.sourceMode())
        assertFalse(repo.snapshot().deleteSource)
        mode.writeText(refreshedSourceMode("combined", mode.readText()))
        assertFalse(repo.snapshot().deleteSource)
        mode.writeText(refreshedSourceMode("combined", "combined"))
        assertTrue(repo.snapshot().deleteSource)
        assertTrue(original.isDirectory)
    }

    @Test fun shortcutRemovalDoesNotClearTheActiveSource() {
        val folder = source.books.parentFile!!
        repo.updateFavouriteSource(folder.path, true)
        assertTrue(repo.updateFavouriteSource(folder.path, false).isEmpty())
        assertEquals(folder.path, repo.savedCombined())
        assertEquals("combined", repo.sourceMode())
        assertTrue(repo.snapshot().deleteSource)
    }

    @Test fun libraryCannotLoseCatalogueOperationsOrTheIndexOfAnExistingChapter() {
        val schema = mapOf(
            "shelf_book_info" to setOf("book_id", "book_info"),
            "division" to setOf("book_id", "division_id", "division_index", "division_name", "max_chapter_index"),
            "catalog1" to setOf("book_id", "division_id", "chapter_id", "chapter_title", "auth_access", "is_download", "chapter_index"),
        )
        val full = catalogueSupport { schema[it].orEmpty() }
        val shelf = catalogueSupport { if (it == "shelf_book_info") schema.getValue(it) else emptySet() }
        val partial = catalogueSupport { schema[it].orEmpty() - "chapter_title" }
        shelf.requireReplacement(full)
        full.requireReplacement(full)
        assertThrows(IllegalArgumentException::class.java) { full.requireReplacement(shelf) }
        assertThrows(IllegalArgumentException::class.java) { full.requireReplacement(partial) }
        val old = setOf("42", "43")
        requireRetainedCatalogue("11", setOf("44"), setOf("42", "44"), setOf("42"))
        requireRetainedCatalogue("11", emptySet(), emptySet(), emptySet())
        val added = assertThrows(IllegalArgumentException::class.java) {
            requireRetainedCatalogue("11", setOf("101"), setOf("102"), emptySet())
        }
        assertTrue(added.message!!.contains("101"))
        assertThrows(IllegalArgumentException::class.java) { requireRetainedCatalogue("11", old, emptySet(), old) }
        assertThrows(IllegalArgumentException::class.java) { requireRetainedCatalogue("11", old, setOf("43"), old) }
    }

    @Test fun cancellationInterruptsMergeBetweenChapterFiles() {
        val old = temp.newFolder()
        val next = temp.newFolder()
        val book = old.resolve("11").apply { mkdir() }
        repeat(4) { book.resolve("$it").writeText("kept") }
        var visited = 0
        assertThrows(IllegalStateException::class.java) {
            retainPreviousCache(old, next) { check(++visited < 3) }
        }
        assertEquals(4, book.list()!!.size)
        assertEquals(1, next.resolve("11").list()!!.size)
    }

    @Test fun localProgressChangesOnSubmissionFailureAndSuccessfulRefresh() {
        val web = WebContentClient()
        val pending = mutableListOf<Runnable>()
        val queue = LocalDecryptService(paths, web, EpubWriter(web), {}) { pending.add(it) }
        val start = queue.taskRevision
        queue.enqueue(listOf("11"))
        val submitted = queue.taskRevision
        assertTrue(submitted > start)
        pending.single().run()
        val failed = queue.taskRevision
        assertTrue(failed > submitted)
        assertEquals(failed, queue.snapshot().getLong("task_revision"))
        assertEquals("error", queue.snapshot().getJSONObject("items").getJSONObject("11").getString("status"))
        assertThrows(IllegalStateException::class.java) { queue.runWhileIdle(emptyList()) { error("not imported") } }
        assertEquals(failed, queue.taskRevision)
        queue.runWhileIdle(emptyList()) {}
        assertTrue(queue.taskRevision > failed)
        assertEquals(0, queue.snapshot().getJSONObject("items").length())
    }

    @Test fun placeholdersCannotEnterTheCacheOrBeReusedFromLegacyFiles() {
        val web = WebContentClient()
        val queue = LocalDecryptService(paths, web, EpubWriter(web), {})
        val file = temp.newFile()
        for (placeholder in listOf("本章节内容未审核通过", "<p><br/></p>", "——作者的话——\n附言", "\n\n\n——作者的话——\n\n附言")) {
            file.writeText("正文")
            var seen = false
            assertEquals("", queue.resolveChapterText(file, placeholder) { seen = true })
            assertTrue(seen)
            assertEquals("正文", file.readText())
            file.writeText(placeholder)
            assertEquals("", queue.resolveChapterText(file, null))
        }
        queue.stop()
    }

    @Test fun catalogueReadCannotAuthorizeAChangedDatabaseOrJournal() {
        val database = source.database
        val verified = repo.readSourceSnapshot(database) { _, version -> version }
        val modified = database.lastModified()
        database.writeText("DATABASE")
        assertTrue(database.setLastModified(modified))
        assertThrows(IllegalArgumentException::class.java) {
            source.version(listOf("11"), emptyList(), verified)
        }
        database.writeText("database")
        assertTrue(database.setLastModified(modified))
        source.version(listOf("11"), emptyList(), verified)
        File(database.path + "-wal").writeText("new")
        assertThrows(IllegalArgumentException::class.java) {
            source.version(listOf("11"), emptyList(), verified)
        }
    }

    @Test fun anotherBooksNewReferenceBlocksPlanningAndCommitEvenAfterStaging() {
        val book = source.books.resolve("11")
        val key = source.keys.resolve("key").apply { writeText("abc") }
        val other = source.books.resolve("12").apply { mkdir() }
        other.resolve("420").writeText("unrelated")
        fun plan() = source.version(listOf("11"), listOf(key), keyChapters = setOf("42"))
        val version = plan()
        val claim = other.resolve("42_1.txt").apply { writeText("shared") }
        assertThrows(IllegalArgumentException::class.java) { plan() }
        assertTrue(claim.delete())
        val stage = temp.newFolder()
        val moved = listOf(book to stage.resolve("11"), key to stage.resolve("key"))
        moved.forEach { (src, dst) -> assertTrue(src.renameTo(dst)) }
        version.verifyStaged(moved)
        claim.writeText("late shared reference")
        assertThrows(IllegalArgumentException::class.java) { version.verifyStaged(moved) }
        assertEquals("abc", stage.resolve("key").readText())
    }

    @Test fun unverifiedReplacementWithSameFileCountCannotEnterPlan() {
        val inspected = CacheChapterReferences(setOf("11"))
        inspected.record("11", "42")
        inspected.inspectBooks(source.books, external = true) {}
        val chapter = source.books.resolve("11/42")
        fun plan() = source.version(listOf("11"), emptyList(), checkedFiles = inspected.checkedFiles)
        plan()
        assertTrue(chapter.renameTo(source.books.resolve("11/notes.txt")))
        assertThrows(IllegalArgumentException::class.java) { plan() }
    }
}

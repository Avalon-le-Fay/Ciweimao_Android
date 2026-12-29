package com.avalon.cwm.backend.local

import com.avalon.cwm.backend.core.Chapter
import com.avalon.cwm.backend.core.Division
import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.core.RuntimePublication
import com.avalon.cwm.backend.export.ChapterRevisions
import com.avalon.cwm.backend.output.ExportReceipt
import java.io.File
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalRecoveryTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.newFolder()) }
    private val cache by lazy { CacheRepository(paths) }

    private fun text(stem: String, book: String, chapter: String, body: String): File {
        val file = paths.textCache.resolve("$stem/$book/$chapter.txt")
        JsonFiles.writeTextAtomic(file, body)
        JsonFiles.writeTextAtomic(File(file.parent, ".${file.name}.sha256"),
            FileTools.chapterDigest(book, chapter, "", body))
        return file
    }

    @Test fun renamedBooksRequireAnUnambiguousVerifiedChapterAndMatchingLastPublication() {
        val old = text("old", "11", "42", "旧稿")
        text("old", "12", "42", "另一书")
        assertEquals("旧稿", LocalResume(paths, "11", "new").read("42"))
        text("other", "11", "42", "修订")
        assertThrows(IllegalStateException::class.java) { LocalResume(paths, "11", "new").read("42") }
        val digest = FileTools.chapterDigest("11", "42", "", "修订")
        val record = paths.stateFile(".chapter-revisions-11.json")
        JsonFiles.write(record, JSONObject().put("42", "local:$digest"))
        assertEquals("修订", LocalResume(paths, "11", "new").read("42"))
        JsonFiles.write(record, JSONObject().put("42", "online:$digest"))
        assertThrows(IllegalStateException::class.java) { LocalResume(paths, "11", "new").read("42") }
        assertEquals("旧稿", old.readText())
        assertEquals("另一书", LocalResume(paths, "12", "old").read("42"))
    }

    @Test fun concurrentOnlinePublicationPreventsEarlierLocalCacheHitFromCommitting() {
        text("old", "11", "42", "旧稿")
        val selected = LocalResume(paths, "11", "old").read("42")!!
        JsonFiles.write(paths.stateFile(".chapter-revisions-11.json"), JSONObject().put("42", "online:updated"))
        val targets = mutableListOf<File>()
        assertThrows(IllegalStateException::class.java) {
            RuntimePublication.publish(paths.root, targets) { stage ->
                ChapterRevisions.load(paths, "11").stage(stage, targets, "local",
                    mapOf("42" to FileTools.chapterDigest("11", "42", "", selected)), setOf("42"))
            }
        }
        assertTrue(targets.isEmpty())
    }

    @Test fun isolatingDeletedBooksIsReversibleAndOnlyRetiresVerifiedPairs() {
        val old = text("old", "11", "42", "旧稿")
        val newer = text("renamed", "11", "43", "新章")
        val keep = text("old", "12", "42", "另一书")
        val broken = text("old", "11", "44", "未校验").apply { writeText("已变化") }
        val notes = old.resolveSibling("notes.txt").apply { writeText("memo") }
        fun archive(fail: Boolean): LocalResumeBackup {
            val targets = mutableListOf<File>()
            lateinit var result: LocalResumeBackup
            RuntimePublication.publish(paths.root, targets, beforeCommit = {
                if (fail) error("cancel")
            }) { stage ->
                result = archiveLocalResumes(paths, stage, setOf("11"), targets) {}!!
            }
            return result
        }
        assertThrows(IllegalStateException::class.java) { archive(true) }
        assertTrue(old.isVerifiedResume() && newer.isVerifiedResume())
        assertTrue(paths.root.list()!!.none { it.startsWith(".resume-backup-") })
        val backup = archive(false)
        assertEquals(2, backup.count)
        assertEquals("旧稿", verifiedLocalText(backup.directory.resolve("old/11/42.txt")))
        assertEquals("新章", verifiedLocalText(backup.directory.resolve("renamed/11/43.txt")))
        assertFalse(old.exists() || newer.exists())
        assertFalse(old.resolveSibling(".42.txt.sha256").exists())
        assertNull(LocalResume(paths, "11", "old").read("42"))
        assertEquals("另一书", verifiedLocalText(keep))
        assertEquals("已变化", broken.readText())
        assertEquals("memo", notes.readText())
    }

    @Test fun mixedDatabaseAndBooksStayReadOnlyEvenWithAPreviouslyRecordedBinding() {
        val root = temp.newFolder().canonicalFile
        val database = root.resolve("novelCiwei.db").apply { writeText("database") }
        val books = temp.newFolder().canonicalFile.resolve("booksnew").apply { resolve("11").mkdirs() }
        val keys = root.resolve("Y2hlcy8").apply { mkdir() }
        paths.data.resolve("11").mkdir()
        paths.stateFile(".cache_source_mode").writeText("split")
        fun bind(bookFolder: File) {
            JsonFiles.write(paths.stateFile(".cache_split_config"), JSONObject()
                .put("db_path", database.path).put("books_path", bookFolder.path).put("keys_path", keys.path))
            JsonFiles.write(paths.stateFile(".cache_source_paths"),
                WritableCacheSource(database, bookFolder, keys).resolved().put("mode", "split"))
        }
        bind(books)
        val snapshot = cache.snapshot()
        assertFalse(snapshot.deleteSource)
        assertThrows(IllegalArgumentException::class.java) { cache.planDelete(listOf("11"), snapshot.revision) }
        assertThrows(IllegalArgumentException::class.java) { cache.deleteLocalBooks(listOf("11"), snapshot.revision) }
        assertEquals("database", database.readText())
        bind(root.resolve("booksnew").apply { resolve("11").mkdirs() })
        assertTrue(cache.snapshot().deleteSource)
    }

    @Test fun inactiveAndFavouriteSourcesStillCannotReceiveAnExport() {
        val combined = temp.newFolder()
        val split = temp.newFolder()
        val favourite = temp.newFolder()
        cache.updateFavouriteSource(favourite.path, true)
        paths.stateFile(".cache_config").writeText(combined.path)
        JsonFiles.write(paths.stateFile(".cache_split_config"), JSONObject()
            .put("books_path", split.resolve("booksnew").path).put("keys_path", split.path))
        for (mode in listOf("split", "combined", "root_split")) {
            paths.stateFile(".cache_source_mode").writeText(mode)
            for (root in listOf(split, combined, favourite)) {
                for (name in listOf("booksnew/11", "Y2hlcy8", "Y2hlcy")) {
                    assertThrows(IllegalArgumentException::class.java) {
                        cache.requireSeparateExportDirectory(root.resolve(name))
                    }
                }
                cache.requireSeparateExportDirectory(root.resolve("booksnew-export"))
            }
        }
    }

    @Test fun aKnownNumericExportIsNotDeletableAsAnEncryptedChapter() {
        val folder = temp.newFolder()
        val file = folder.resolve("42.txt").apply { writeText("exported book") }
        val receipt = paths.stateFile(".exports").resolve(FileTools.sha256(folder.canonicalPath + "/42") + ".json")
        requireNoExportedBooks(paths, folder, setOf(file.name))
        for (record in listOf(receipt, File(receipt.path + ".pending"))) {
            JsonFiles.writeTextAtomic(record, "incomplete record")
            assertThrows(IllegalArgumentException::class.java) { requireNoExportedBooks(paths, folder, setOf(file.name)) }
            requireNoExportedBooks(paths, folder, setOf("43.txt", "42"))
            assertTrue(record.delete())
        }
        assertEquals("exported book", file.readText())
    }

    @Test fun movedBackupUsesContentEvidenceForCompletedPendingAndLegacyExports() {
        val directory = temp.newFolder()
        val candidate = directory.resolve("102.txt").apply { writeText("已导出的正文") }
        val hash = FileTools.sha256(candidate.readText())
        val record = JSONObject().put("files", JSONObject().put(candidate.name, hash))
        val folder = paths.stateFile(".exports")
        for (suffix in listOf(".json", ".json.pending", ".json.txt")) {
            val file = folder.resolve("previous$suffix")
            when (suffix) {
                ".json" -> JsonFiles.write(file, JSONObject().put("groups", org.json.JSONArray().put(record)))
                ".json.pending" -> JsonFiles.write(file, record)
                else -> JsonFiles.writeTextAtomic(file, hash)
            }
            assertThrows(IllegalArgumentException::class.java) {
                requireNoExportedBooks(paths, directory, setOf(candidate.name))
            }
            candidate.writeText("真正的缓存")
            requireNoExportedBooks(paths, directory, setOf(candidate.name))
            candidate.writeText("已导出的正文")
            assertTrue(file.delete())
        }
    }

    @Test fun reusedExportPathAndUserNotesCannotTurnABookIntoADeletableChapter() {
        val directory = temp.newFolder()
        val source = paths.output.resolve("102.txt")
        val target = directory.resolve(source.name)
        fun export(value: String) {
            source.writeText(value)
            ExportReceipt(paths, directory, "102").copy(source, target)
        }
        export("旧书")
        val moved = temp.newFolder()
        val old = moved.resolve(target.name)
        assertTrue(target.renameTo(old))
        export("新版")
        val hashes = ExportReceipt.exportedTextHashes(paths) {}
        assertTrue(FileTools.sha256("旧书") in hashes && FileTools.sha256("新版") in hashes)
        for (notes in listOf("", "\n读者笔记")) {
            old.writeText("旧书$notes")
            assertThrows(IllegalArgumentException::class.java) { requireNoExportedBooks(paths, moved, setOf(old.name)) }
            assertEquals("旧书$notes", old.readText())
        }
        val legacy = moved.resolve("104.txt")
        legacy.writeText("旧书名\n\n　　正文\n\n读者笔记")
        assertThrows(IllegalArgumentException::class.java) { requireNoExportedBooks(paths, moved, setOf(legacy.name)) }
        old.writeBytes(byteArrayOf(-1, 0, 1, 2))
        requireNoExportedBooks(paths, moved, setOf(old.name))
    }

    @Test fun catalogueOnlyEntriesCannotAuthorizeRemovalOfNumericExports() {
        val catalogue = listOf(Division(1, "第一卷", chapters = mutableListOf(
            Chapter(101, "一", downloaded = true), Chapter(102, "二", downloaded = false),
        )))
        assertEquals(setOf("101"), catalogue.downloadedIds())
        val refs = CacheChapterReferences(setOf("1"), mapOf("1" to catalogue.downloadedIds()))
        refs.record("1", "102")
        val source = temp.newFolder()
        val exported = source.resolve("1/102.txt")
        JsonFiles.writeTextAtomic(exported, "独立书")
        assertThrows(IllegalArgumentException::class.java) { refs.inspectBooks(source, true) {} }
        assertEquals("独立书", exported.readText())
    }

    @Test fun integrityErrorRowsTriggerRecoveryButAbsentResultsDoNot() {
        requireIntegrityResult("ok")
        for (result in listOf("Freelist: size is 0 but should be 1", "row 3 missing from index title_lookup", null, "")) {
            val error = assertThrows(IllegalStateException::class.java) { requireIntegrityResult(result) }
            assertEquals(!result.isNullOrBlank(), error.isCorruptCacheDatabase())
        }
    }

    @Test fun damagedDatabaseRecoveryNeverSilentlyTreatsAnIoFailureAsCorruption() {
        assertTrue(IllegalStateException("file is not a database").isCorruptCacheDatabase())
        assertTrue(IllegalStateException("database disk image is malformed").isCorruptCacheDatabase())
        for (message in listOf("database is locked", "disk I/O error", "permission denied", "disk full")) {
            assertFalse(IllegalStateException(message).isCorruptCacheDatabase())
        }
    }

    @Test fun renamedExportsAndUtf16NotesAreProtectedUnderEveryChapterAlias() {
        val moved = temp.newFolder()
        val original = "第一卷\n\n　　这是一本书"
        val hashes = setOf(FileTools.sha256(original))
        for (name in listOf("102", "102_1", "102.txt", "102_1.txt")) {
            val file = moved.resolve(name)
            for (bytes in listOf(original.toByteArray(),
                (original + "\n读者笔记").toByteArray(Charsets.UTF_16),
                ("\uFEFF" + original + "\n笔记").toByteArray(Charsets.UTF_16LE))) {
                file.writeBytes(bytes)
                assertThrows(IllegalArgumentException::class.java) {
                    requireNoExportedBooks(paths, moved, setOf(name), exported = hashes)
                }
                assertArrayEquals(bytes, file.readBytes())
            }
            file.writeBytes(byteArrayOf(0, -1, 0, 50))
            requireNoExportedBooks(paths, moved, setOf(name), exported = hashes)
        }
    }

    @Test fun importsRejectKnownTextByContentEvenAfterRenamingButAllowARealCacheToReplaceIt() {
        val source = paths.output.resolve("102.txt").apply { writeText("旧版导出，没有缩进") }
        val dest = temp.newFolder()
        val file = dest.resolve(source.name)
        ExportReceipt(paths, dest, "102").copy(source, file)
        val exported = ExportReceipt.exportedTextHashes(paths) {}
        val book = temp.newFolder("11")
        for (name in listOf("102.txt", "102", "102_1", "102_1.txt")) {
            val chapter = book.resolve(name)
            source.copyTo(chapter)
            for (digest in listOf(null, FileTools.digest(chapter))) {
                val error = assertThrows(IllegalArgumentException::class.java) {
                    requireImportChapter(paths, chapter, exported, digest)
                }
                assertTrue(error.message.orEmpty().contains("11"))
                assertTrue(error.message.orEmpty().contains(name))
            }
            chapter.writeText("另一部书\n\n　　原文\n\n　　用户批注", Charsets.UTF_16)
            assertThrows(IllegalArgumentException::class.java) {
                requireImportChapter(paths, chapter, exported)
            }
            chapter.writeBytes(byteArrayOf(0, -1, 37, 91))
            requireImportChapter(paths, chapter, exported)
            chapter.writeText("QUJDRA==")
            requireImportChapter(paths, chapter, exported, FileTools.digest(chapter))
        }
        // The same path was previously used as a TXT export. Importing the
        // replacement is safe, but the stricter external deletion rules remain.
        file.writeText("QUJDRA==")
        requireImportChapter(paths, file, exported)
        assertThrows(IllegalArgumentException::class.java) {
            requireNoExportedBooks(paths, dest, setOf(file.name))
        }
    }

    @Test fun inventoryChecksOnlyIncomingChapterFilesAndReusesTheVerifiedDigest() {
        val root = temp.newFolder()
        val book = root.resolve("11").apply { mkdir() }
        val first = book.resolve("42_1").apply { writeText("first") }
        val second = book.resolve("43.txt").apply { writeText("second") }
        book.resolve("42.png").writeText("attachment")
        val names = mapOf("11" to book.list()!!.toSet())
        val rows = mapOf("11" to "rows")
        val expected = importedBookVersions(root, paths.keys, names, rows, {})
        val seen = mutableListOf<File>()
        val actual = importedBookVersions(root, paths.keys, names, rows, {}) { file, digest ->
            seen += file
            assertArrayEquals(FileTools.digest(file), digest)
        }
        assertEquals(listOf(first, second), seen)
        assertEquals(expected.toString(), actual.toString())
    }

    @Test fun onlyInternalCleanupCanProceedWithoutTheDatabaseAndKeepsEverySidecar() {
        for (empty in listOf(false, true)) {
            val paths = RuntimePaths(temp.newFolder())
            val repo = CacheRepository(paths)
            val source = temp.newFolder().canonicalFile
            val db = source.resolve("novelCiwei").apply { writeText("external database") }
            val books = source.resolve("booksnew").apply { resolve("11").mkdirs() }
            val original = books.resolve("11/42.txt").apply { writeText("external chapter") }
            val keys = source.resolve("Y2hlcy").apply { mkdir() }
            paths.stateFile(".cache_source_mode").writeText("combined")
            paths.stateFile(".cache_config").writeText(source.path)
            JsonFiles.write(paths.stateFile(".cache_source_paths"),
                WritableCacheSource(db, books, keys).resolved().put("mode", "combined"))
            val selected = paths.data.resolve("11/42.txt").apply { parentFile!!.mkdir(); writeText("chapter") }
            val other = paths.data.resolve("12/43.txt").apply { parentFile!!.mkdir(); writeText("other") }
            val key = paths.keys.resolve("NDI6a2V5").apply { writeText("preserve") }
            if (empty) paths.database.createNewFile()
            val sidecars = listOf("-wal", "-journal", "-shm").map { suffix ->
                File(paths.database.path + suffix).apply { writeText(suffix) } to suffix
            }
            val snapshot = repo.snapshot()
            assertTrue(snapshot.deleteSource)
            assertThrows(IllegalArgumentException::class.java) {
                repo.deleteLocalBooks(listOf("11"), snapshot.revision, localOnly = false)
            }
            assertTrue(selected.exists())
            val result = repo.deleteLocalBooks(listOf("11"), repo.snapshot().revision, localOnly = true)
            assertTrue(result.getBoolean("database_unavailable"))
            assertFalse(result.getBoolean("source_deleted"))
            assertEquals(1, result.getInt("encrypted_chapters"))
            assertEquals(0, result.getInt("keys"))
            assertFalse(selected.parentFile!!.exists())
            assertEquals("other", other.readText())
            assertEquals("preserve", key.readText())
            assertEquals(empty, paths.database.exists())
            if (empty) assertEquals(0L, paths.database.length())
            for ((file, bytes) in sidecars) assertEquals(bytes, file.readText())
            assertEquals("external chapter", original.readText())
            assertEquals("external database", db.readText())
        }
    }
}

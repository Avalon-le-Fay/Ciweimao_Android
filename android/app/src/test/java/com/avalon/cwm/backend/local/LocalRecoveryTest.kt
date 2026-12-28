package com.avalon.cwm.backend.local

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.core.RuntimePublication
import com.avalon.cwm.backend.export.ChapterRevisions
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

    @Test fun damagedDatabaseRecoveryNeverSilentlyTreatsAnIoFailureAsCorruption() {
        assertTrue(IllegalStateException("file is not a database").isCorruptCacheDatabase())
        assertTrue(IllegalStateException("database disk image is malformed").isCorruptCacheDatabase())
        for (message in listOf("database is locked", "disk I/O error", "permission denied", "disk full")) {
            assertFalse(IllegalStateException(message).isCorruptCacheDatabase())
        }
    }
}

package com.avalon.cwm.backend.local

import com.avalon.cwm.backend.core.RuntimePaths
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CacheInventoryTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.newFolder()) }
    private val repo by lazy { CacheRepository(paths) }
    private val root by lazy { temp.newFolder().canonicalFile }
    private val source by lazy {
        WritableCacheSource(
            root.resolve("novelCiwei.db").apply { writeText("test") },
            root.resolve("booksnew").apply { resolve("11").mkdirs(); resolve("11/42.txt").writeText("first") },
            root.resolve("Y2hlcy8").apply { mkdir() },
        ).also {
            paths.stateFile(".cache_source_mode").writeText("combined")
            paths.stateFile(".cache_config").writeText(root.path)
        }
    }

    @Test fun deletedOrReplacedChaptersAndChangedCatalogueInvalidateTheImportedBook() {
        val books = source.books
        val ids = listOf("11")
        val names = mapOf("11" to setOf("42.txt"))
        val rows = mapOf("11" to "catalogue")
        val imported = importedBookVersions(books, source.keys, names, rows, {})
        fun check(files: Map<String, Set<String>> = names, records: Map<String, String> = rows) {
            val version = source.version(ids, emptyList(), checkedFiles = files)
            version.verifyImported(imported, files, records) {}
        }
        check()
        assertThrows(IllegalArgumentException::class.java) { check(records = mapOf("11" to "new rows")) }
        val chapter = books.resolve("11/42.txt")
        val modified = chapter.lastModified()
        chapter.writeText("other")
        assertTrue(chapter.setLastModified(modified))
        assertThrows(IllegalArgumentException::class.java) { check() }
        chapter.writeText("first")
        check()
        books.resolve("11/43").writeText("second")
        assertThrows(IllegalArgumentException::class.java) { check(mapOf("11" to setOf("42.txt", "43"))) }
    }

    @Test fun changedSourceDuringCopyCannotBindAStaleVersion() {
        val files = mapOf("11" to setOf("42.txt"))
        val records = mapOf("11" to "rows")
        val copy = paths.data.resolve("11/42.txt").apply { parentFile!!.mkdir(); writeText("first") }
        fun verify() = importedBookVersions(paths.data, paths.keys, files, records, {}, original = source)
        verify()
        source.books.resolve("11/42.txt").writeText("other")
        assertThrows(IllegalArgumentException::class.java) { verify() }
        assertEquals("first", copy.readText())
        source.books.resolve("11/42.txt").writeText("first")
        source.books.resolve("11/43").writeText("added")
        assertThrows(IllegalArgumentException::class.java) { verify() }
    }

    @Test fun unboundOrEmptySourceCannotUseOlderChaptersKeptByMerge() {
        val files = mapOf("11" to emptySet<String>())
        val records = mapOf("11" to "rows")
        assertTrue(source.books.resolve("11/42.txt").delete())
        val version = source.version(listOf("11"), emptyList(), checkedFiles = files)
        val proof = importedBookVersions(source.books, source.keys, files, records, {})
        assertThrows(IllegalArgumentException::class.java) { version.verifyImported(null, files, records) {} }
        assertThrows(IllegalArgumentException::class.java) { version.verifyImported(proof, files, records) {} }
    }

    @Test fun externalKeysRequireAChapterFileAndNoOtherOwner() {
        val refs = CacheChapterReferences(setOf("11"))
        refs.record("11", "42")
        refs.record("11", "43")
        refs.inspectBooks(source.books, external = true) {}
        assertEquals(setOf("42"), refs.deletable(external = true))
        refs.record("12", "42")
        assertTrue(refs.deletable(external = true).isEmpty())
    }

    @Test fun identicalChapterAliasesAreCountedOnceAndConflictingCopiesStopTheImportAndRead() {
        val book = source.books.resolve("11")
        val alias = book.resolve("42_1").apply { writeText("first") }
        assertEquals(1, checkCacheMerge(paths.data, source.books, emptyMap()))
        val files = mapOf("11" to setOf("42.txt", "42_1"))
        assertEquals(1, source.version(listOf("11"), emptyList(), checkedFiles = files).chapterCount)
        alias.writeText("other")
        assertThrows(IllegalArgumentException::class.java) { indexVerifiedChapterFiles(book) }
        assertThrows(IllegalArgumentException::class.java) { checkCacheMerge(paths.data, source.books, emptyMap()) }
    }

    @Test fun replacingAKeyWithoutTheCorrespondingChapterPreservesTheOldBody() {
        val old = paths.data.resolve("11/42").apply { parentFile!!.mkdir(); writeText("protected") }
        val incoming = temp.newFolder()
        val keys = mapOf("42" to temp.newFile().apply { writeText("new") })
        assertThrows(IllegalArgumentException::class.java) { checkCacheMerge(paths.data, incoming, keys) }
        incoming.resolve("11").mkdir()
        incoming.resolve("11/42.txt").writeText("new chapter")
        assertEquals(1, checkCacheMerge(paths.data, incoming, keys))
        assertEquals("protected", old.readText())
    }

    @Test fun catalogueIdentifiersAcceptLegacyDigitsWithoutReadingMalformedPrefixes() {
        assertEquals(42L, catalogueId("00042"))
        assertEquals(10L, catalogueId("0010", division = true))
        assertEquals(0L, catalogueId("00", division = true))
        for (value in listOf("", "0", " 42", "42.0", "-42", "+42", "42x", "9".repeat(35))) {
            assertThrows(IllegalArgumentException::class.java) { catalogueId(value) }
        }
    }

    @Test fun changingTheProbedDatabaseOrOmittingAResolvedPathFailsBeforeImport() {
        val path = source.database.parent!!
        val resolved = repo.probeSplit(path, path, path).toJson().getJSONObject("resolved")
        val other = root.resolve("novelCiwei").apply { writeText("other") }
        fun attempt() = repo.importSplit(path, path, path, expectedResolved = resolved)
        assertThrows(IllegalArgumentException::class.java) { attempt() }
        assertTrue(other.delete())
        resolved.remove("keys")
        assertThrows(IllegalArgumentException::class.java) { attempt() }
        assertFalse(paths.database.exists())
    }

    @Test fun sourceRefreshTokenTracksTheSavedSelectionButNotNewChapters() {
        val book = source.books.resolve("11")
        val initial = repo.refreshRevision()
        assertEquals(initial, repo.snapshot().revision.substringBefore('.'))
        book.resolve("43").writeText("new chapter")
        assertEquals(initial, repo.refreshRevision())
        paths.stateFile(".cache_config").writeText(temp.newFolder().path)
        assertNotEquals(initial, repo.refreshRevision())
        paths.stateFile(".cache_config").writeText(root.path)
        paths.stateFile(".cache_source_mode").writeText("root_split")
        assertNotEquals(initial, repo.refreshRevision())
    }

    @Test fun exportCannotEnterManagedDirectoriesEvenWhenWritebackIsUnavailable() {
        for (target in listOf(source.books, source.books.resolve("11"), source.keys,
            source.keys.resolve("../booksnew/11"))) {
            assertThrows(IllegalArgumentException::class.java) { repo.requireSeparateExportDirectory(target) }
        }
        repo.requireSeparateExportDirectory(File(root, "booksnew-export"))
        paths.stateFile(".cache_config").writeText(root.resolve("逐章目录/backup").path)
        assertThrows(IllegalArgumentException::class.java) { repo.requireSeparateExportDirectory(root) }
    }
}

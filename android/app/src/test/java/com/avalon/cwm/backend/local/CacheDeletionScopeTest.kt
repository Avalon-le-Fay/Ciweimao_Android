package com.avalon.cwm.backend.local

import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.server.withCache
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CacheDeletionScopeTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.newFolder()) }
    private val repo by lazy { CacheRepository(paths) }
    private val root by lazy { temp.newFolder().canonicalFile }
    private val source by lazy {
        val source = WritableCacheSource(
            root.resolve("novelCiwei.db").apply { writeText("mock") },
            root.resolve("booksnew").apply { resolve("1").mkdirs(); resolve("1/42.txt").writeText("chapter") },
            root.resolve("Y2hlcy").apply { mkdir() },
        )
        paths.stateFile(".cache_config").writeText(root.path)
        paths.stateFile(".cache_source_mode").writeText("combined")
        paths.stateFile(".cache_source_paths").writeText(source.resolved().put("mode", "combined").toString())
        source
    }

    @Test fun externalChapterMustAlsoBeReadableFromTheMainVolumeIndex() {
        val readable = mapOf("1" to setOf("43"))
        val refs = CacheChapterReferences(setOf("1"), readable)
        refs.record("1", "42")
        assertThrows(IllegalArgumentException::class.java) { refs.inspectBooks(source.books, true) {} }
        assertTrue(source.books.resolve("1/42.txt").isFile)
    }

    @Test fun singleFolderProbeIsBoundToTheThreeDetectedPaths() {
        val resolved = source.resolved()
        root.resolve("novelCiwei").writeText("other")
        val error = assertThrows(IllegalArgumentException::class.java) {
            repo.importCombined(root.path, resolved)
        }
        assertTrue(error.message!!.contains("重新检测"))
        assertFalse(paths.database.exists())
    }

    @Test fun incomingAliasesWinInEitherDirectionWithoutClaimingAnAttachment() {
        val names = listOf("42", "42.txt", "42_1", "42_2.txt")
        for (previous in names) for (incoming in names) {
            val old = temp.newFolder()
            val next = temp.newFolder()
            val book = old.resolve("1").apply { mkdir() }
            val stage = next.resolve("1").apply { mkdir() }
            book.resolve(previous).writeText("old")
            book.resolve("42.png").writeText("image")
            stage.resolve(incoming).writeText("new")
            stage.resolve("101.png").writeText("not a chapter")
            retainPreviousCache(old, next)
            assertEquals(mapOf("42" to stage.resolve(incoming)), indexChapterFiles(stage))
            assertEquals("new", indexChapterFiles(stage).getValue("42").readText())
            assertEquals("image", stage.resolve("42.png").readText())
            assertEquals("old", book.resolve(previous).readText())
        }
    }

    @Test fun onlyKnownNamesCountOnceInTheReaderAndBookList() {
        val book = paths.data.resolve("1").apply { mkdir() }
        for (name in listOf("42", "42.txt", "42_1", "43_3.txt", "42.png", "123_202.png", "123_notes.txt")) {
            book.resolve(name).writeText("file")
        }
        book.resolve("44.txt").createNewFile()
        assertEquals(setOf("42", "43"), indexChapterFiles(book).keys)
        assertEquals(2, repo.scanLocalBooks().single().chaptersCached)
    }

    @Test fun unselectedAndUnattributedReferencesDefeatBothFileAndDatabaseClaims() {
        val refs = CacheChapterReferences(setOf("1"))
        refs.record("1", "42")
        refs.record("1", "43")
        refs.record("2", "43")
        refs.record("1", "44")
        refs.record(null, "44")
        refs.record("1", "45")
        source.books.resolve("1/202.png").writeText("image")
        source.books.resolve("2").mkdir()
        source.books.resolve("2/45_2").writeText("shared")
        refs.inspectBooks(source.books, external = false) {}
        assertEquals(setOf("42"), refs.deletable())
        val both = CacheChapterReferences(setOf("1", "2"))
        both.record("1", "43")
        both.record("2", "43")
        both.inspectBooks(source.books, external = false) {}
        assertEquals(setOf("42", "43", "45"), both.deletable())
    }

    @Test fun legacyNumbersCanProtectButNeverAuthorizeKeyRemoval() {
        val refs = CacheChapterReferences(setOf("1"))
        for (chapter in listOf("42", "43", "44", "45")) refs.record("1", chapter)
        refs.record("2", "00042")
        refs.record(null, "43.0")
        refs.record("1", "0046")
        refs.record("1", " 47 ")
        val other = source.books.resolve("2").apply { mkdir() }
        other.resolve("0044_2").writeText("shared")
        refs.inspectBooks(source.books, external = false) {}
        assertEquals(setOf("45"), refs.deletable())
        assertThrows(IllegalArgumentException::class.java) {
            source.verifyOtherBooks(setOf("1"), setOf("44")) {}
        }
        source.books.resolve("1/46.txt").writeText("noncanonical")
        assertThrows(IllegalArgumentException::class.java) {
            refs.inspectBooks(source.books, external = true) {}
        }
    }

    @Test fun onlyCataloguedNonemptyChaptersAreEligibleForWholeDirectoryRemoval() {
        val book = source.books.resolve("1")
        val refs = CacheChapterReferences(setOf("1"))
        refs.record("1", "42")
        refs.inspectBooks(source.books, external = true) {}
        for (name in listOf("memo", "notes.txt", "123.png", "43.txt", "42_1")) {
            val extra = book.resolve(name)
            when (name) {
                "memo" -> extra.mkdir()
                "42_1" -> extra.createNewFile()
                else -> extra.writeText("not imported as chapter 42")
            }
            assertThrows(IllegalArgumentException::class.java) {
                refs.inspectBooks(source.books, external = true) {}
            }
            assertTrue(extra.delete())
        }
    }

    @Test fun shelfMetadataIsRetainedAndMissingCatalogueOnlyAllowsInternalFileCleanup() {
        for (external in listOf(true, false)) {
            val tables = cacheTablesForDeletion(hasCatalogue = true, external = external)
            assertTrue("catalog1" in tables)
            assertFalse("book_info" in tables || "shelf_book_info" in tables)
        }
        assertTrue(cacheTablesForDeletion(hasCatalogue = false, external = false).isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            cacheTablesForDeletion(hasCatalogue = false, external = true)
        }
        val refs = CacheChapterReferences(setOf("1"))
        refs.inspectBooks(source.books, external = false) {}
        assertEquals(setOf("42"), refs.deletable())
    }

    @Test fun oldUnboundImportsAndDifferentModesAreNeverWritable() {
        val original = source
        val state = JSONObject().withCache(repo)
        assertEquals("combined", state.getString("source_mode"))
        val resolved = state.getJSONObject("cache_source_paths")
        assertEquals(original.database.path, resolved.getString("database"))
        assertEquals(original.books.path, resolved.getString("books"))
        assertEquals(original.keys.path, resolved.getString("keys"))
        val binding = paths.stateFile(".cache_source_paths")
        assertTrue(binding.delete())
        assertFalse(repo.snapshot().deleteSource)
        assertTrue(JSONObject().withCache(repo).isNull("cache_source_paths"))
        binding.writeText(original.resolved().put("mode", "split").toString())
        assertFalse(repo.snapshot().deleteSource)
        binding.writeText("{")
        assertFalse(repo.snapshot().deleteSource)
        assertThrows(IllegalArgumentException::class.java) {
            repo.deleteLocalBooks(listOf("1"), repo.snapshot().revision, localOnly = false)
        }
        assertTrue(original.books.resolve("1").isDirectory)
    }

    @Test fun ambiguousOrChangedCandidatesDisableWritebackAndCannotBecomeBoundOnRefresh() {
        val original = source
        val revision = repo.snapshot().revision
        val competingDb = File(root, "novelCiwei").apply { writeText("different") }
        assertFalse(repo.snapshot().deleteSource)
        assertThrows(IllegalArgumentException::class.java) {
            repo.refreshSaved { _, _, _ -> error("unexpected root import") }
        }
        assertThrows(IllegalArgumentException::class.java) { repo.planDelete(listOf("1"), revision) }
        assertTrue(competingDb.delete())
        val competingKeys = root.resolve("Y2hlcy8").apply { mkdir() }
        assertFalse(repo.snapshot().deleteSource)
        assertTrue(original.keys.delete())
        assertFalse(repo.snapshot().deleteSource)
        assertTrue(competingKeys.renameTo(original.keys))
        assertTrue(repo.snapshot().deleteSource)
        assertTrue(original.database.renameTo(competingDb))
        assertFalse(repo.snapshot().deleteSource)
        assertEquals("chapter", original.books.resolve("1/42.txt").readText())
    }
}

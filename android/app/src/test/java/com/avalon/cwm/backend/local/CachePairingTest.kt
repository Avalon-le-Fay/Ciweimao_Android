package com.avalon.cwm.backend.local

import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.server.localBooksJson
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class CachePairingTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.newFolder()) }
    private val id = "123456789"
    private fun name(value: String) = Base64.getEncoder().encodeToString(value.toByteArray())
    private fun body(root: File, chapter: String = id, data: String = "chapter") =
        root.resolve("11/$chapter.txt").apply { parentFile!!.mkdirs(); writeText(data) }
    private fun companion(root: File, value: String, data: String = "sidecar") =
        root.resolve("key/${name(value)}").apply { parentFile!!.mkdirs(); writeText(data) }

    @Test fun numericSuffixRequiresKnownChapterAndCannotGrantDeletionRights() {
        val long = id + "0123456"
        assertEquals(long, keyChapterId(name(long)))
        assertEquals(id, keyChapterId(name(long), setOf(id)))
        assertEquals(long, keyChapterId(name(long), setOf(id, long)))
        assertEquals(long, keyChapterId(name(long), setOf("12", "12345678")))
        assertEquals(id, keyChapterId(name(id)))
        assertEquals(id, keyChapterId(name(id + "_01")))
        assertNotEquals(id, keyChapterId(name(id + "12"), setOf(id)))
        assertNull(keyChapterId(name(id + ".txt"), setOf(id)))
        assertNull(keyChapterId("bad.file", setOf(id)))
        assertNull(keyChapterId("a", setOf(id)))
    }

    @Test fun existingImportedFilesMatchImmediatelyAndReportPartialCoverage() {
        val root = paths.data
        val repo = CacheRepository(paths)
        val ids = (100000001..100000425).map { it.toString() }.toSet()
        ids.forEach { body(root,it) }
        assertEquals(0, repo.scanLocalBooks().single().chaptersPaired)
        ids.drop(1).forEach { companion(root, it + "0123456") }
        assertEquals(424, repo.scanLocalBooks().single().chaptersPaired)
        companion(root, ids.first() + "0123456")
        val summary = localBooksJson(repo.scanLocalBooks()).getJSONObject(0)
        assertEquals(425,summary.getInt("chapters_cached"))
        assertEquals(425,summary.getInt("chapters_paired"))
        assertEquals(ids,indexCacheKeys(paths.keys,ids).keys)
    }

    @Test fun aLongExactIdElsewhereCannotBeReassignedToTheSelectedBook() {
        val long = id + "1234567"
        body(paths.data)
        paths.data.resolve("22/$long.txt").apply { parentFile!!.mkdirs(); writeText("other") }
        companion(paths.data,long)
        val all = cachedChapterIds(paths.data) {}
        assertTrue(indexCacheKeys(paths.keys,setOf(id),knownChapters = all).isEmpty())
        assertEquals(setOf(long),indexCacheKeys(paths.keys,all).keys)
    }

    @Test fun conflictingAliasesFailAndPartialRefreshCannotMixBatches() {
        val old = paths.data
        val incoming = RuntimePaths(temp.newFolder())
        body(old)
        companion(old,id + "1234567")
        body(incoming.data,data = "changed")
        assertThrows(IllegalArgumentException::class.java) { checkCacheMerge(old,incoming.data,emptyMap()) }
        companion(incoming.data,id + "7654321","replacement")
        val keys = indexCacheKeys(incoming.keys,setOf(id))
        assertEquals(1,checkCacheMerge(old,incoming.data,keys))
        retainPreviousCache(old,incoming.data,keys.keys,{})
        assertEquals(1,incoming.keys.list()!!.size)
        companion(incoming.data,id,"conflict")
        assertThrows(IllegalArgumentException::class.java) { indexCacheKeys(incoming.keys,setOf(id)) }
    }

    @Test fun aChangedCompanionInvalidatesTheImportInventory() {
        val file = body(paths.data)
        val attached = companion(paths.data,id + "1234567")
        fun inventory() = importedBookVersions(paths.data,paths.keys,mapOf("11" to setOf(file.name)),
            mapOf("11" to "catalogue"), {}).getString("11")
        val before = inventory()
        attached.writeText("changed")
        assertNotEquals(before,inventory())
    }
}

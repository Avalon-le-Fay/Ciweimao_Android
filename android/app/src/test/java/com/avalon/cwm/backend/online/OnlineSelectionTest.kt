package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.core.ChapterAccess
import com.avalon.cwm.backend.core.ChapterSelection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OnlineSelectionTest {
    private fun request(selection: ChapterSelection?) = OnlineDownloadRequest(
        bookId = "100", displayName = "fixture", resume = true,
        selection = selection,
    )

    private fun catalogue(vararg ids: String) = ids.mapIndexed { index, id ->
        OrderedOnlineChapter(index + 1, "卷一", id, "第${index + 1}章", ChapterAccess.LOCKED)
    }

    @Test fun malformedOrEmptyCatalogueCannotBecomeAPartialBook() {
        val valid = JSONObject("""{"chapter_list":[{"chapter_id":"10"}]}""")
        val empty = JSONObject("""{"chapter_list":[]}""")
        fun parse(vararg volumes: Any) = parseOnlineToc(
            JSONObject().put("data", JSONObject().put("chapter_list", JSONArray(volumes.toList()))),
            "100",
        )
        for (bad in listOf(JSONObject.NULL, JSONObject(), JSONObject("""{"chapter_list":[null]}"""))) {
            assertThrows(CiweimaoException::class.java) { parse(valid, bad) }
        }
        assertThrows(CiweimaoException::class.java) { parse() }
        assertThrows(CiweimaoException::class.java) { parse(empty) }
        val chapters = parse(empty, valid).getJSONObject(1).getJSONArray("chapters")
        assertEquals("10", chapters.getJSONObject(0).getString("chapter_id"))
    }

    @Test fun conflictingBookIdInAnyVolumeChapterOrPermissionRejectsTheResponse() {
        val row = JSONObject().put("chapter_id", "18")
        val volume = JSONObject().put("chapter_list", JSONArray().put(row))
        val data = JSONObject().put("chapter_list", JSONArray().put(volume))
        val response = JSONObject().put("data", data)
        val permissions = JSONArray().put(JSONObject()).put(row)
        for (item in listOf(data, volume, row)) {
            item.put("book_id", 200)
            assertThrows(CiweimaoException::class.java) { parseOnlineToc(response, "100") }
            item.put("book_id", "100")
            parseOnlineToc(response, "100")
        }
        permissions.requireMatchingBookIds("100")
        row.put("book_id", "200")
        assertThrows(CiweimaoException::class.java) { permissions.requireMatchingBookIds("100") }
    }

    @Test fun repeatedChapterIdsCannotEnterFetchLists() {
        val duplicate = catalogue("18", "19", "18")
        for (selection in listOf(null, ChapterSelection(chapterIds = setOf("18")), ChapterSelection.parse("1,3"))) {
            assertThrows(CiweimaoException::class.java) { request(selection).selectChapters(duplicate) }
        }
    }

    @Test fun chapterIdsMustSurviveConversionToEpubAndCacheNumbers() {
        for (id in listOf("01", "0", "9223372036854775808")) {
            assertThrows(CiweimaoException::class.java) { request(null).selectChapters(catalogue("1", id)) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            OnlineDownloadRequest.parseBookId("9223372036854775808")
        }
    }

    @Test fun unaffectedSelectionsKeepCatalogueOrderAndRejectMissingIds() {
        val chapters = catalogue("18", "19", "18", "20")
        val selected = request(ChapterSelection(chapterIds = setOf("20", "19"))).selectChapters(chapters)
        assertEquals(listOf("19", "20"), selected.map { it.chapterId })
        assertThrows(CiweimaoException::class.java) {
            request(ChapterSelection(chapterIds = setOf("19", "21"))).selectChapters(chapters)
        }
    }
}

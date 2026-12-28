package com.avalon.cwm

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NativeDownloadStateTest {
    private val batch = PendingNativeDownload(
        namesJson = """["C++.txt","A B.epub"]""",
        optionsJson = """{"request_id":"first","images":true}""",
    )

    @Test fun eventsCarryTheOriginalIdWithoutChangingLegacyRequests() {
        for (type in listOf("started", "error", "completed")) {
            val event = batch.event(type)
            assertEquals(type, event.getString("type"))
            assertTrue(event.getBoolean("batch"))
            assertEquals("first", event.getString("request_id"))
            assertFalse(PendingNativeDownload(namesJson = "[]", optionsJson = "{}").event(type).has("request_id"))
            assertFalse(PendingNativeDownload(url = "/cover").event(type).getBoolean("batch"))
        }
        assertTrue(batch.options.getBoolean("images"))
    }

    @Test fun pickerResultSurvivesDetachingUntilTheNewWindowCanConsumeItOnce() {
        val state = NativeDownloadState()
        state.launch(batch) {}
        state.detach()
        assertTrue(state.hasPendingDownload)
        assertNull(state.takeResult())
        assertThrows(IllegalStateException::class.java) { state.launch(null) {} }
        state.onResult(null)
        state.detach()
        assertTrue(state.hasPendingDownload)
        val result = state.takeResult()!!
        assertSame(batch, result.request)
        assertNull(result.uri)
        assertFalse(state.hasPendingDownload)
        assertFalse(state.choosing)
        assertNull(state.takeResult())
    }

    @Test fun workerCompletionInBetweenWindowsIsDeliveredOnce() {
        val state = NativeDownloadState()
        val events = mutableListOf<String>()
        state.listen { events += "old" }
        state.detach()
        state.dispatch(batch.event("started"))
        state.dispatch(batch.event("completed"))
        state.listen { events += it.getString("type"); state.displayed(it) }
        state.detach()
        state.listen { events += "duplicate" }
        assertEquals(listOf("completed"), events)
    }

    @Test fun partialSaveShowsTheActualNameEvenAfterReopeningThePage() {
        val event = batch.event("error")
            .put("saved_names", org.json.JSONArray(listOf("A.txt")))
            .put("files", org.json.JSONArray(listOf("A-1.txt")))
            .put("failed_names", org.json.JSONArray(listOf("B.txt")))
        val message = requireNotNull(previousDownloadMessage(event))
        assertTrue(message.contains("A-1.txt"))
        assertTrue(message.contains("B.txt"))
        assertFalse(message.contains("A.txt"))
    }

    @Test fun postsToAnOldWindowAreRetriedUntilDisplayedAndThenDeduplicated() {
        val state = NativeDownloadState()
        val posted = mutableListOf<JSONObject>()
        state.listen { posted += it }
        val error = batch.event("error").put("error", "目录已满")
            .put("saved_names", org.json.JSONArray(listOf("C++.txt")))
            .put("failed_names", org.json.JSONArray(listOf("A B.epub")))
        state.dispatch(error)
        state.detach() // Activity destroyed before its posted UI task executes.
        assertEquals(listOf(error), posted)
        state.dispatch(batch.event("error"))
        val delivered = mutableListOf<String>()
        state.listen {
            delivered += requireNotNull(previousDownloadMessage(it))
            state.displayed(it)
        }
        state.dispatch(batch.event("completed"))
        state.detach()
        state.listen { fail("duplicate terminal event") }
        assertEquals(1, delivered.size)
        for (message in listOf("已保存 1 个", "未保存 1 个", "C++.txt", "A B.epub", "目录已满")) {
            assertTrue(delivered.single().contains(message))
        }
    }

    @Test fun legacySingleDownloadsWithoutRequestIdsDoNotDeduplicateEachOther() {
        val state = NativeDownloadState()
        val first = PendingNativeDownload(url = "/cover").event("completed")
        val second = PendingNativeDownload(url = "/cover").event("completed")
        state.dispatch(first)
        state.dispatch(second)
        val completed = mutableListOf<JSONObject>()
        state.listen { completed += it; state.displayed(it) }
        assertEquals(listOf(first, second), completed)
        state.detach()
        state.listen { fail("already shown") }
    }

    @Test fun failedLaunchAllowsRetryAndChangingDirectoryNeverReplaysDownloads() {
        val state = NativeDownloadState()
        assertThrows(IllegalStateException::class.java) { state.launch(batch) { error("no picker") } }
        assertFalse(state.choosing)
        assertFalse(state.hasPendingDownload)
        state.launch(null) {}
        assertThrows(IllegalStateException::class.java) { state.launch(batch) {} }
        state.onResult(null)
        assertNull(state.takeResult()!!.request)
        state.launch(batch) {}
        assertTrue(state.hasPendingDownload)
    }

    @Test fun afterDirectorySelectionEachRequestUsesTheOriginalVersion() {
        val name = "C++ %20.txt"
        val version = "f".repeat(64)
        val options = JSONObject().put("expected_versions", JSONObject().put(name, version))
        val selected = PendingNativeDownload(namesJson = "[\"$name\"]", optionsJson = options.toString())
        val state = NativeDownloadState()
        state.launch(selected) {}
        state.onResult(null)
        val pending = requireNotNull(state.takeResult()?.request)
        val versions = pending.options.getJSONObject("expected_versions")
        assertEquals("/download/C%2B%2B%20%2520.txt?version=$version", versionedDownloadPath(name, versions))
        assertEquals(version, archiveRequest(listOf(name), pending.options).getJSONObject("expected_versions").getString(name))
        assertThrows(IllegalArgumentException::class.java) { versionedDownloadPath(name, JSONObject()) }
    }
}

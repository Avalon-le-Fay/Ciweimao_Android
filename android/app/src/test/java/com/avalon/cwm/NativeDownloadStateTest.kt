package com.avalon.cwm

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.io.IOException
import java.security.MessageDigest

class NativeDownloadStateTest {
    private val batch = PendingNativeDownload(
        namesJson = """["C++.txt","A B.epub"]""",
        optionsJson = """{"request_id":"first","images":true}""",
    )

    @Test fun savedDocumentMustMatchAfterCloseIncludingTheLastBuffer() {
        val bytes = ByteArray(128 * 1024 + 7) { it.toByte() }
        val expected = MessageDigest.getInstance("SHA-256").digest(bytes)
        val name = "renamed.txt"
        verifySavedDocument(name, expected) { bytes.inputStream() }
        for (bad in listOf(byteArrayOf(), bytes.copyOf(3), bytes.copyOf().apply { this[lastIndex]++ })) {
            val error = assertThrows(IllegalStateException::class.java) {
                verifySavedDocument(name, expected) { bad.inputStream() }
            }
            assertTrue(error.message.orEmpty().contains(name))
        }
    }

    @Test fun missingOrUnreadableDocumentCannotConfirmSuccessfulSave() {
        for (failure in listOf(null, IOException("offline"), SecurityException("permission"))) {
            val error = assertThrows(IllegalStateException::class.java) {
                verifySavedDocument("actual.epub", byteArrayOf()) {
                    if (failure != null) throw failure
                    null
                }
            }
            assertTrue(error.message.orEmpty().contains("actual.epub"))
            assertTrue(error.message.orEmpty().contains("未确认"))
        }
    }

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
        assertEquals("部分文件未保存", previousDownloadDialogTitle(event))
    }

    @Test fun completedSavesListActualNamesAndEveryMissingDirectoryAfterRecreation() {
        for (request in listOf(batch, PendingNativeDownload(url = "/download/A.txt"))) {
            val event = request.event("completed").put("directory", "Books")
            val filename = if (request === batch) "cwm-outputs-2.zip" else "A-1.txt"
            event.put("files", org.json.JSONArray(listOf(filename)))
            if (request === batch) event.put("optional_missing", org.json.JSONArray(listOf("图片/一", "逐章目录/二")))

            val state = NativeDownloadState()
            state.dispatch(event)
            state.listen {
                val message = requireNotNull(previousDownloadMessage(it))
                assertEquals("文件保存结果", previousDownloadDialogTitle(it))
                assertTrue(message.contains(filename))
                assertTrue(message.contains("Books"))
                if (request === batch) {
                    assertTrue(message.contains("图片/一"))
                    assertTrue(message.contains("逐章目录/二"))
                }
            }
            state.detach()
            var count = 0
            state.listen { count++; state.displayed(it) }
            state.detach()
            state.listen { fail("already acknowledged") }
            assertEquals(1, count)
        }
    }

    @Test fun failedSaveDetailsAreNotLostWhenNoneWereWritten() {
        val event = batch.event("error").put("error", "目录不可写")
            .put("failed_names", org.json.JSONArray(listOf("C++.txt", "A B.epub")))
        assertEquals("文件未保存", previousDownloadDialogTitle(event))
        val message = requireNotNull(previousDownloadMessage(event))
        for (value in listOf("C++.txt", "A B.epub", "目录不可写")) assertTrue(message.contains(value))
        assertNull(previousDownloadMessage(batch.event("started")))
    }

    private class Response(private val status: Int, private val length: String? = "3", private val body: String = "abc") :
        HttpURLConnection(URL("http://127.0.0.1:8080/download/A.txt")) {
        var closed = false
        override fun connect() = error("Offline test")
        override fun disconnect() { closed = true }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getHeaderField(name: String?) = if (name == "Content-Length") length else null
        override fun getInputStream() = body.byteInputStream()
        override fun getErrorStream() = """{"error":"成品已变化"}""".byteInputStream()
    }

    @Test fun missingChangedOrEmptyResponsesNeverStartDocumentCreation() {
        for (status in listOf(404, 409, 302, 500, 200)) {
            val connection = Response(status, "0")
            val failure = assertThrows(IllegalStateException::class.java) {
                withDownloadResponse(connection, "A.txt") { _, _ -> fail("document must not be created") }
            }
            if (status == 409 || status == 404) assertEquals("A.txt：成品已变化", failure.message)
            assertTrue(connection.closed)
        }
        for (length in listOf(null, "3")) {
            val connection = Response(200, length, "")
            assertThrows(IllegalStateException::class.java) {
                withDownloadResponse(connection, "A.txt") { _, _ -> fail("body missing") }
            }
            assertTrue(connection.closed)
        }
    }

    @Test fun successfulResponsePassesLengthAndClosesEvenIfStorageFails() {
        val connection = Response(200)
        val saved = withDownloadResponse(connection, "A.txt") { input, length ->
            assertEquals(3L, length)
            input.readBytes().decodeToString()
        }
        assertEquals("abc", saved)
        assertTrue(connection.closed)
        val unknown = Response(200, null)
        assertThrows(IllegalStateException::class.java) {
            withDownloadResponse(unknown, "A.txt") { _, length ->
                assertNull(length)
                error("无法写入")
            }
        }
        assertTrue(unknown.closed)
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

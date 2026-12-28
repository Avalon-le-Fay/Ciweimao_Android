package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.core.ChapterSelection
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class OnlineTaskQueueTest {
    private val starts = mutableListOf<Runnable>()
    private fun request(book: String) = OnlineDownloadRequest(
        loginRevision = "reader", bookId = book, displayName = book, resume = true, selection = null,
    )

    private fun result(name: String) = OnlineBookResult(name, 1, 0, 0, 0, emptyList(), 0)

    @Test fun clearOnlyRemovesTerminalTasksAlreadyDisplayed() {
        val queue = OnlineTaskQueue({ r, _ ->
            if (r.bookId == "2") error("late failure")
            result(r.displayName)
        }, {}, { starts.add(it) })
        val displayed = queue.enqueue(request("1")).getString("task_id")
        starts.removeAt(0).run()
        val second = queue.enqueue(request("2")).getString("task_id")
        queue.clearFinished(setOf(second))
        assertEquals(2, queue.tasksSnapshot().getJSONArray("tasks").length())
        starts.removeAt(0).run()
        queue.clearFinished(setOf(displayed))
        val tasks = queue.tasksSnapshot().getJSONArray("tasks")
        assertEquals(1, tasks.length())
        val failed = tasks.getJSONObject(0)
        assertEquals(second, failed.getString("task_id"))
        assertEquals("late failure", failed.getString("error"))
        assertTrue(failed.getDouble("finished_at") >= failed.getDouble("ts"))
        assertEquals("late failure", queue.progressSnapshot().getString("error"))
    }

    @Test fun revisionsRevealShortJobsFailuresAndClearsBetweenPolls() {
        val queue = OnlineTaskQueue({ r, _ ->
            if (r.bookId == "2") error("fixture failure")
            result(r.displayName)
        }, {}, { starts.add(it) })
        var version = queue.taskRevision
        for (id in listOf("1", "2")) {
            val request = request(id).copy(requestId = "request-$id")
            queue.enqueue(request)
            val queued = queue.taskRevision
            assertTrue(queued > version)
            starts.removeAt(0).run()
            val snapshot = queue.tasksSnapshot()
            val last = snapshot.getJSONArray("tasks").getJSONObject(id.toInt() - 1)
            assertEquals(if (id == "1") "done" else "error", last.getString("status"))
            assertFalse(snapshot.getBoolean("running"))
            version = snapshot.getLong("task_revision")
            assertTrue(version > queued)
            assertTrue(queue.enqueue(request).getBoolean("duplicate"))
            assertEquals(version, queue.taskRevision)
        }
        queue.clearFinished()
        assertTrue(queue.taskRevision > version)
        assertEquals(0, queue.tasksSnapshot().getJSONArray("tasks").length())
    }

    @Test fun nextRunDoesNotReportPreviousBookOrRejectItsRequeue() {
        val queue = OnlineTaskQueue({ r, _ -> result(r.displayName) }, {}, { starts.add(it) })
        queue.enqueue(request("1"))
        starts.single().run()
        starts.clear()

        queue.enqueue(request("2"))
        val progress = queue.progressSnapshot()
        assertTrue(progress.isNull("book_id"))
        assertEquals(0, progress.getInt("percent"))
        assertTrue(queue.enqueue(request("1")).getBoolean("queued"))
        assertThrows(IllegalArgumentException::class.java) { queue.enqueue(request("1")) }
        starts.single().run()
        assertFalse(queue.isRunning())
        assertEquals(2, queue.progressSnapshot().getInt("queue_index"))
    }

    @Test fun clearingFinishedTasksAlsoClearsProgressButKeepsWaitingWork() {
        val queue = OnlineTaskQueue({ r, _ -> result(r.displayName) }, {}, { starts.add(it) })
        queue.enqueue(request("1"))
        starts.single().run()
        starts.clear()
        queue.enqueue(request("2"))
        queue.clearFinished()
        assertEquals(0, queue.progressSnapshot().getJSONArray("done").length())
        assertEquals(1, queue.tasksSnapshot().getJSONArray("tasks").length())
        starts.single().run()
        assertEquals("2", queue.progressSnapshot().getString("book_id"))
        queue.clearFinished()
        val progress = queue.progressSnapshot()
        assertTrue(progress.isNull("book_id"))
        assertEquals(0, progress.getInt("queue_total"))
        assertEquals(0, progress.getInt("queue_index"))
        assertEquals(0L, progress.getLong("started_at"))
        assertEquals(0, progress.getJSONArray("done").length())
    }

    @Test fun failedWorkerStartDoesNotLeaveAnUndrainableQueue() {
        var fail = true
        val queue = OnlineTaskQueue({ r, _ -> result(r.displayName) }, {}, {
            if (fail) throw java.util.concurrent.RejectedExecutionException()
            starts.add(it)
        })
        assertThrows(RuntimeException::class.java) { queue.enqueue(request("1")) }
        assertFalse(queue.isRunning())
        assertEquals(0, queue.tasksSnapshot().getJSONArray("tasks").length())
        fail = false
        queue.enqueue(request("1"))
        starts.single().run()
        assertEquals("1", queue.progressSnapshot().getString("book_id"))
    }

    @Test fun expiredVerificationClearsTheChallengeAndStopsTheOtherBatches() {
        var registrations = 0
        val gate = DownloadVerificationGate(register = { _, _ ->
            registrations++
            JSONObject().put("success", 1).put("gt", "c".repeat(32))
                .put("challenge", "a".repeat(32)).put("new_captcha", true)
        }, waitMillis = 1L)
        val queue = OnlineTaskQueue({ _, _ ->
            val verify = checkNotNull(DownloadRequestVerification.currentHandler())
            val config = CiweimaoClientConfig(transportBackend = CIWEIMAO_TRANSPORT_OKHTTP)
            try {
                verify("reader", config, "chapter/download_cpt")
            } catch (_: DownloadVerificationFailed) {
                verify("reader", config, "chapter/download_cpt")
            }
            error("expected timeout")
        }, {}, { starts.add(it) }, gate)
        queue.enqueue(request("1"))
        starts.single().run()
        val task = queue.tasksSnapshot().getJSONArray("tasks").getJSONObject(0)
        assertEquals("error", task.getString("status"))
        assertTrue(task.getString("error"), task.getString("error").contains("超时"))
        assertTrue(task.isNull("verification"))
        assertEquals(1, registrations)
    }

    @Test fun queueAndCacheUseTheSameCanonicalBookId() {
        assertEquals("123", OnlineDownloadRequest.parseBookId(" 000123 "))
        for (value in listOf("", "0", "000", "1.0", "-2", "3a")) {
            assertThrows(IllegalArgumentException::class.java) { OnlineDownloadRequest.parseBookId(value) }
        }
    }

    @Test fun requestIdsRejectInvalidValuesWithoutCoercion() {
        assertEquals("", OnlineDownloadRequest.parseRequestId(JSONObject()))
        for (id in listOf("a-_Z0123", "a".repeat(80))) {
            assertEquals(id, OnlineDownloadRequest.parseRequestId(JSONObject().put("request_id", id)))
        }
        for (id in listOf("", "x".repeat(7), "x".repeat(81), "bad id 1", "a".repeat(8) + "/", 12345678, JSONObject.NULL)) {
            assertThrows(IllegalArgumentException::class.java) {
                OnlineDownloadRequest.parseRequestId(JSONObject().put("request_id", id))
            }
        }
    }

    @Test fun duplicateSubmissionKeepsTaskAndBindingEvenAfterClearingHistory() {
        val ran = mutableListOf<String>()
        val queue = OnlineTaskQueue({ r, _ ->
            ran += r.loginRevision
            result(r.displayName)
        }, {}, { starts.add(it) })
        val raw = request("1").copy(loginRevision = "", requestId = "retry-001")
        val accepted = queue.enqueue(raw) { raw.copy(loginRevision = "original") }
        assertEquals(raw.requestId, accepted.getString("request_id"))
        assertFalse(accepted.optBoolean("duplicate"))
        fun replay() {
            val receipt = queue.enqueue(raw) { error("cannot rebind on retry") }
            assertTrue(receipt.getBoolean("duplicate"))
            assertEquals(accepted.getString("task_id"), receipt.getString("task_id"))
        }
        replay()
        val task = queue.tasksSnapshot().getJSONArray("tasks").getJSONObject(0)
        assertEquals(raw.requestId, task.getString("request_id"))
        assertEquals(accepted.getString("task_id"), task.getString("task_id"))
        starts.single().run()
        replay()
        queue.clearFinished()
        replay()
        assertEquals(0, queue.tasksSnapshot().getJSONArray("tasks").length())
        assertEquals(listOf("original"), ran)
        assertEquals(1, starts.size)
    }

    @Test fun identityExcludesDisplayNameAndSurvivesErrors() {
        val queue = OnlineTaskQueue({ _, _ -> error("interrupted") }, {}, { starts.add(it) })
        val original = request("1").copy(
            requestId = "retry-002",
            selection = ChapterSelection(chapterIds = setOf("22", "11")),
        )
        queue.enqueue(original)
        starts.single().run()
        queue.clearFinished()
        assertTrue(queue.enqueue(original.copy(selection = ChapterSelection(
            chapterIds = setOf("11", "22"),
        ))).getBoolean("duplicate"))
        assertTrue(queue.enqueue(original.copy(displayName = "")).getBoolean("duplicate"))
        for (changed in listOf(
            original.copy(loginRevision = "other"), original.copy(bookId = "2"),
            original.copy(resume = false),
            original.copy(selection = null),
            original.copy(selection = ChapterSelection(orderedIndexes = setOf(11, 22))),
        )) assertThrows(IllegalArgumentException::class.java) { queue.enqueue(changed) }
        assertEquals(1, starts.size)
    }

    @Test fun stopBeforeWorkerStartDropsPendingWorkAndRejectsFurtherSubmissions() {
        var executed = false
        val queue = OnlineTaskQueue({ r, _ ->
            executed = true
            result(r.displayName)
        }, {}, { starts.add(it) })
        queue.enqueue(request("1"))
        queue.enqueue(request("2"))
        queue.stop()
        queue.stop()
        assertThrows(IllegalArgumentException::class.java) { queue.enqueue(request("3")) }
        starts.single().run()
        assertFalse(executed)
        assertFalse(queue.isRunning())
        assertEquals(0, queue.progressSnapshot().getJSONArray("queue").length())
        val tasks = queue.tasksSnapshot().getJSONArray("tasks")
        assertEquals("error", tasks.getJSONObject(0).getString("status"))
        assertEquals("error", tasks.getJSONObject(1).getString("status"))
    }

    @Test fun stopBetweenBatchesBlocksTheNextGroupAndWaitingBook() {
        val groups = mutableListOf<String>()
        lateinit var queue: OnlineTaskQueue
        queue = OnlineTaskQueue({ r, _ ->
            r.checkActive()
            groups += r.bookId
            queue.stop()
            r.checkActive()
            groups += r.bookId
            result(r.displayName)
        }, {}, { starts.add(it) })
        queue.enqueue(request("1"))
        queue.enqueue(request("2"))
        starts.single().run()
        assertEquals(listOf("1"), groups)
        val task = queue.tasksSnapshot().getJSONArray("tasks").getJSONObject(0)
        assertEquals("error", task.getString("status"))
        assertTrue(task.getString("error").contains("停止"))
        assertFalse(queue.isRunning())
    }

    @Test fun workerRejectedBeforeAcceptanceDoesNotReserveRequestId() {
        var rejected = true
        val queue = OnlineTaskQueue({ r, _ -> result(r.displayName) }, {}, {
            if (rejected) throw java.util.concurrent.RejectedExecutionException()
            starts += it
        })
        val first = request("1").copy(requestId = "retry-003")
        assertThrows(IllegalArgumentException::class.java) { queue.enqueue(first) }
        rejected = false
        assertFalse(queue.enqueue(first).optBoolean("duplicate"))
        starts.single().run()
    }

    @Test fun stoppingReleasesAnActiveHumanVerification() {
        val gate = DownloadVerificationGate(register = { _, _ ->
            JSONObject().put("success", 1).put("gt", "c".repeat(32))
                .put("challenge", "a".repeat(32)).put("new_captcha", true)
        }, waitMillis = 30_000)
        val queue = OnlineTaskQueue({ r, _ ->
            val verify = checkNotNull(DownloadRequestVerification.currentHandler())
            verify("reader", CiweimaoClientConfig(transportBackend = CIWEIMAO_TRANSPORT_OKHTTP), "chapter/download_cpt")
            result(r.displayName)
        }, {}, { starts += it }, gate)
        queue.enqueue(request("1"))
        val worker = Thread(starts.single())
        worker.start()
        try {
            fun task() = queue.tasksSnapshot().getJSONArray("tasks").getJSONObject(0)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (task().getString("status") != "verification" && System.nanoTime() < deadline) Thread.sleep(5)
            assertEquals("verification", task().getString("status"))
            queue.stop()
            worker.join(3000)
            assertFalse(worker.isAlive)
            assertEquals("error", task().getString("status"))
            assertTrue(task().isNull("verification"))
        } finally {
            worker.interrupt()
        }
    }

    @Test fun fatalBatchErrorReleasesVerificationAndRunsNextBook() {
        val config = CiweimaoClientConfig(transportBackend = CIWEIMAO_TRANSPORT_OKHTTP)
        val gate = DownloadVerificationGate(register = { _, _ ->
            org.json.JSONObject().put("success", 1).put("gt", "c".repeat(32)).put("challenge", "a".repeat(32))
        }, waitMillis = 30_000)
        val chapters = (1..2).map {
            OrderedOnlineChapter(it, "", it.toString(), "Chapter", com.avalon.cwm.backend.core.ChapterAccess.FREE)
        }
        lateinit var queue: OnlineTaskQueue
        fun task(index: Int) = queue.tasksSnapshot().getJSONArray("tasks").getJSONObject(index)
        queue = OnlineTaskQueue({ r, _ ->
            if (r.bookId == "1") {
                ChapterBatchDownloader(batchSize = 1).downloadWithFetcher(
                    chapters, checkActive = r::checkActive, onDone = {},
                ) { batch, _ ->
                    if (batch.first().sequence == 1) {
                        val verify = checkNotNull(DownloadRequestVerification.currentHandler())
                        verify("fixture", config, "chapter/download_cpt")
                        error("proof was never submitted")
                    }
                    val deadline = System.nanoTime() + 4_000_000_000L
                    while (task(0).getString("status") != "verification") {
                        check(System.nanoTime() < deadline) { "no challenge published" }
                        Thread.sleep(5)
                    }
                    throw CiweimaoAuthException("200100", "simulated expiry")
                }
                error("failed book completed")
            }
            result(r.displayName)
        }, {}, { starts.add(it) }, gate)
        queue.enqueue(request("1"))
        queue.enqueue(request("2"))
        val worker = Thread(starts.single()).apply { start() }
        try {
            worker.join(6_000)
            assertFalse(worker.isAlive)
            assertTrue(task(0).getString("error").contains("simulated expiry"))
            assertTrue(task(0).isNull("verification"))
            assertEquals("done", task(1).getString("status"))
        } finally {
            queue.stop()
            worker.join(3_000)
        }
    }

    @Test fun changedLoginStopsBothCurrentAndWaitingBooks() {
        var active = true
        lateinit var queue: OnlineTaskQueue
        val ran = mutableListOf<String>()
        queue = OnlineTaskQueue({ r, _ ->
            ran += r.bookId
            active = false
            queue.loginChanged()
            r.checkActive()
            result(r.displayName)
        }, {}, { starts += it })
        for (book in listOf("1", "2")) queue.enqueue(request(book).copy(loginActive = { active }))
        starts.single().run()
        assertEquals(listOf("1"), ran)
        val tasks = queue.tasksSnapshot().getJSONArray("tasks")
        for (index in 0..1) assertEquals("error", tasks.getJSONObject(index).getString("status"))
    }

    @Test fun terminalTaskSeparatesPartialResultsFromCompletionStatus() {
        val partial = OnlineBookResult("Book", 1, 1, 1, 0, emptyList(), 0, firstFailure = ChapterFailure.RESPONSE)
        val queue = OnlineTaskQueue({ _, _ -> partial }, {}, { starts.add(it) })
        queue.enqueue(request("1"))
        fun task() = queue.tasksSnapshot().getJSONArray("tasks").getJSONObject(0)
        assertFalse(task().has("result"))
        starts.single().run()
        assertEquals("done", task().getString("status"))
        val details = task().getJSONObject("result")
        assertEquals(1, details.getInt("got"))
        assertEquals(1, details.getInt("locked"))
        assertEquals(1, details.getInt("failed"))
        assertEquals(ChapterFailure.RESPONSE.description, details.getString("first_failure"))
        queue.stop()
    }
}

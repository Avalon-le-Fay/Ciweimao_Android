package com.avalon.cwm.backend.local

import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.export.EpubWriter
import com.avalon.cwm.backend.net.WebContentClient
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalQueueTest {
    @get:Rule val temp = TemporaryFolder()
    private fun service(worker: Executor): LocalDecryptService {
        val web = WebContentClient()
        return LocalDecryptService(RuntimePaths(temp.newFolder()), web, EpubWriter(web), {}, worker)
    }

    @Test fun rejectedBatchCanBeRetriedWithoutLeavingTheServiceBusy() {
        val work = mutableListOf<Runnable>()
        var reject = true
        val queue = service {
            if (reject) throw RejectedExecutionException()
            work.add(it)
        }
        val ids = listOf("1", "2")
        assertThrows(RejectedExecutionException::class.java) { queue.enqueue(ids) }
        assertFalse(queue.isRunning())
        assertEquals(0, queue.snapshot().getJSONObject("items").length())
        reject = false
        assertEquals(ids, queue.enqueue(ids))
        assertTrue(queue.enqueue(ids).isEmpty())
        assertEquals(1, work.size)
    }

    @Test fun stoppingBeforeWorkerStartsRevokesAllQueuedJobs() {
        val work = mutableListOf<Runnable>()
        val queue = service { work.add(it) }
        queue.enqueue(listOf("1", "2"))
        queue.stop()
        queue.stop()
        work.single().run()
        assertFalse(queue.isRunning())
        val items = queue.snapshot().getJSONObject("items")
        for (id in listOf("1", "2")) {
            assertEquals("本地解密队列已停止", items.getJSONObject(id).getString("error"))
        }
        assertThrows(IllegalStateException::class.java) { queue.enqueue(listOf("3")) }
    }

    @Test(timeout = 5000) fun stoppingDoesNotWaitForCacheRemoval() {
        val queue = service { error("unexpected worker") }
        val executor = Executors.newSingleThreadExecutor()
        val ids = listOf("1")
        try {
            queue.runWhileIdle(ids) {
                assertThrows(IllegalStateException::class.java) { queue.enqueue(ids) }
                assertThrows(IllegalStateException::class.java) { queue.runWhileIdle(ids) {} }
                executor.submit { queue.stop() }.get(2, TimeUnit.SECONDS)
            }
            assertThrows(IllegalStateException::class.java) { queue.enqueue(ids) }
            assertThrows(IllegalStateException::class.java) { queue.runWhileIdle(ids) {} }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun failedCacheRemovalReleasesTheQueue() {
        val queue = service {}
        val ids = listOf("1")
        assertThrows(IllegalArgumentException::class.java) {
            queue.runWhileIdle(ids) { throw IllegalArgumentException("invalid source") }
        }
        assertEquals(ids, queue.enqueue(ids))
        assertThrows(IllegalStateException::class.java) { queue.runWhileIdle(ids) {} }
    }

    @Test fun unverifiedImageCannotReplaceLocalCache() {
        val queue = service { error("unexpected worker") }
        val file = temp.newFile("chapter.txt").apply { writeText("可读内容") }
        val staged = mutableMapOf<java.io.File, String>()
        for (body in listOf("<img src=''>", "<style>p { color:red }</style>", "该章节审核未通过")) {
            assertEquals("", queue.resolveChapterText(file, body, staged))
            assertEquals("可读内容", file.readText())
            assertTrue(staged.isEmpty())
        }
        val candidate = "<img src='sample.png'>"
        assertEquals(candidate, queue.resolveChapterText(file, candidate, staged))
        assertEquals(candidate, staged[file])
        assertEquals("可读内容", file.readText())
    }

    @Test fun revisedChapterReplacesOldCacheButMissingOrUnchangedTextKeepsIt() {
        val queue = service { error("unexpected worker") }
        val file = temp.newFile("chapter.txt")
        file.writeText("初稿")
        assertEquals("修订稿", queue.resolveChapterText(file, "修订稿"))
        assertEquals("修订稿", file.readText())
        assertTrue(file.setLastModified(1610000000000L))
        val modified = file.lastModified()
        assertEquals("", queue.resolveChapterText(file, "  "))
        assertEquals("修订稿", file.readText())
        for (text in listOf(null, "修订稿")) {
            assertEquals("修订稿", queue.resolveChapterText(file, text))
            assertEquals(modified, file.lastModified())
        }
        queue.stop()
        assertThrows(IllegalStateException::class.java) { queue.resolveChapterText(file, "迟到的修订稿") }
        assertEquals("修订稿", file.readText())
    }

    @Test fun interruptedBooksDoNotShareBodyCacheAndTruncatedTextIsNotReused() {
        val queue = service { error("unexpected worker") }
        val a = queue.chapterCacheDirectory("同名", 10).resolve("12.txt")
        val b = queue.chapterCacheDirectory("同名", 20).resolve("12.txt")
        assertEquals("完整正文", queue.resolveChapterText(a, "完整正文"))
        assertEquals("完整正文", queue.resolveChapterText(a, null))
        assertEquals("", queue.resolveChapterText(b, null))
        a.parentFile!!.copyRecursively(b.parentFile!!)
        assertEquals("", queue.resolveChapterText(b, null))
        a.writeText("完")
        assertEquals("", queue.resolveChapterText(a, null))
        assertEquals("完", queue.resolveChapterText(a, "完"))
        assertEquals("完", queue.resolveChapterText(a, null))
    }

    @Test fun invalidOrAliasedBookIdsAreRejectedBeforeAddingAnyTask() {
        val queue = service { error("unexpected worker") }
        for (book in listOf("01", "0", "9223372036854775808")) {
            assertThrows(IllegalArgumentException::class.java) { queue.enqueue(listOf("1", book)) }
            assertFalse(queue.isRunning())
        }
    }
}

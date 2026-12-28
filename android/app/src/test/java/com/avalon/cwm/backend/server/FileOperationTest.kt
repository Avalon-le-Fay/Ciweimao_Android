package com.avalon.cwm.backend.server

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

class FileOperationTest {
    @Test fun refreshMustMatchTheSavedSourceAndModeEvenIfTheContentsMayChange() {
        val displayed = JSONObject().put("cache_revision", "a.old-list").put("source_mode", "combined")
        displayed.requireRefreshSource("combined", "a")
        assertThrows(IllegalArgumentException::class.java) { displayed.requireRefreshSource("combined", "b") }
        assertThrows(IllegalArgumentException::class.java) { displayed.requireRefreshSource("root_split", "a") }
        displayed.put("source_mode", "root_split")
        displayed.requireRefreshSource("root_split", "a")
        for (invalid in listOf("", "a", "a.", "b.list", JSONObject.NULL)) {
            displayed.put("cache_revision", invalid)
            assertThrows(IllegalArgumentException::class.java) { displayed.requireRefreshSource("root_split", "a") }
        }
    }

    @Test fun delayedMutationIsRejectedBeforeItCanWaitBehindAnImport() {
        val worker = Executors.newSingleThreadExecutor()
        val lock = ReentrantLock()
        var calls = 0
        try {
            lock.lock()
            try {
                val result = worker.submit<Boolean> {
                    assertThrows(IllegalStateException::class.java) { withFileOperation(lock) { calls++ } }
                    true
                }
                assertTrue(result.get(3, TimeUnit.SECONDS))
            } finally {
                lock.unlock()
            }
            worker.submit { withFileOperation(lock) { calls++ } }.get(3, TimeUnit.SECONDS)
            assertEquals(1, calls)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test fun anInterruptedRequestDoesNotDropTheInterruptOrRunLater() {
        val lock = ReentrantLock()
        Thread.currentThread().interrupt()
        try {
            assertThrows(IllegalStateException::class.java) { withFileOperation(lock) { fail() } }
            assertTrue(Thread.currentThread().isInterrupted)
            assertFalse(lock.isLocked)
        } finally {
            Thread.interrupted()
        }
    }
}

package com.avalon.cwm.backend.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ImageConcurrencyTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun simultaneousSameKeyLoadsShareOneOriginAndThenCache() {
        val store = ImageStore(temporary.newFolder())
        val executor = Executors.newFixedThreadPool(12)
        val ready = CountDownLatch(12)
        val start = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val loads = AtomicInteger()
        val expected = ImageData("image/jpeg", byteArrayOf(1, 2, 3))
        val key = ImageRequestPolicy.cacheKey("https://cover.example/a", 180)
        try {
            val futures = (0 until 12).map {
                executor.submit(Callable {
                    ready.countDown()
                    check(start.await(5, TimeUnit.SECONDS))
                    store.getOrLoad(key) {
                        loads.incrementAndGet()
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        expected
                    }
                })
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            release.countDown()
            futures.forEach { assertSame(expected, it.get(5, TimeUnit.SECONDS)) }
            assertSame(expected, store.getOrLoad(key) { error("cache miss") })
            assertEquals(1, loads.get())
        } finally {
            start.countDown()
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun distinctKeysNeverExceedSixActualLoads() {
        val coordinator = ImageLoadCoordinator<Int>()
        val executor = Executors.newFixedThreadPool(12)
        val sixEntered = CountDownLatch(6)
        val seventhEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val entered = AtomicInteger()
        try {
            val futures = (0 until 12).map { index ->
                executor.submit(Callable {
                    coordinator.load("key-$index") {
                        val count = active.incrementAndGet()
                        peak.updateAndGet { maxOf(it, count) }
                        if (entered.incrementAndGet() > 6) seventhEntered.countDown()
                        sixEntered.countDown()
                        try {
                            check(release.await(5, TimeUnit.SECONDS))
                            index
                        } finally {
                            active.decrementAndGet()
                        }
                    }
                })
            }
            assertTrue(sixEntered.await(5, TimeUnit.SECONDS))
            assertFalse(seventhEntered.await(150, TimeUnit.MILLISECONDS))
            assertEquals(6, active.get())
            release.countDown()
            futures.forEachIndexed { index, future -> assertEquals(index, future.get(5, TimeUnit.SECONDS)) }
            assertEquals(12, entered.get())
            assertEquals(6, peak.get())
            assertEquals(0, active.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun failedFlightIsRemovedAndItsPermitCanBeRetried() {
        val coordinator = ImageLoadCoordinator<Int>(1)
        val failure = IOException("offline fixture")
        val attempts = AtomicInteger()
        try {
            coordinator.load("same") {
                attempts.incrementAndGet()
                throw failure
            }
            fail("expected failure")
        } catch (actual: IOException) {
            assertSame(failure, actual)
        }
        assertEquals(42, coordinator.load("same") { attempts.incrementAndGet(); 42 })
        assertEquals(7, coordinator.load("other") { 7 })
        assertEquals(2, attempts.get())
    }

    @Test
    fun storeFailureDoesNotBecomeMemoryOrDiskHit() {
        val directory = temporary.newFolder()
        val store = ImageStore(directory)
        val key = ImageRequestPolicy.cacheKey("https://cover.example/retry", null)
        try {
            store.getOrLoad(key) { throw IOException("retry me") }
            fail("expected failure")
        } catch (_: IOException) {
            // Next call must execute a fresh loader.
        }
        val expected = ImageData("image/png", byteArrayOf(3, 2, 1))
        assertSame(expected, store.getOrLoad(key) { expected })
        val restarted = ImageStore(directory)
        assertEquals(expected.mimeType, restarted.getOrLoad(key) { error("disk miss") }.mimeType)
    }
}

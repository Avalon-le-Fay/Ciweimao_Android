package com.avalon.cwm.backend.server

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ImageCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun key(name: String) = ImageRequestPolicy.cacheKey("https://cover.example/$name", 180)
    private fun image(size: Int, value: Int = 1) = ImageData("image/png", ByteArray(size) { value.toByte() })

    @Test
    fun memoryEvictsLeastRecentlyUsedByBytes() {
        val cache = ImageMemoryCache(8)
        cache.put("a", image(4))
        cache.put("b", image(4))
        assertNotNull(cache.get("a"))
        cache.put("c", image(4))
        assertNull(cache.get("b"))
        assertNotNull(cache.get("a"))
        assertNotNull(cache.get("c"))
        assertEquals(8L, cache.byteSize())
    }

    @Test
    fun memoryReplacementAndOversizeRespectBudget() {
        val cache = ImageMemoryCache(8)
        cache.put("a", image(3))
        cache.put("a", image(7))
        assertEquals(7L, cache.byteSize())
        cache.put("oversize", image(9))
        assertNull(cache.get("oversize"))
        assertNotNull(cache.get("a"))
        cache.put("a", image(9))
        assertNull(cache.get("a"))
        assertEquals(0L, cache.byteSize())
    }

    @Test
    fun diskSurvivesRestartAndPersistsLruOrderAndByteBudget() {
        val directory = temporary.newFolder()
        val first = ImageDiskCache(directory, 100_000)
        first.put(key("a"), image(100, 1))
        val recordSize = directory.listFiles()!!.single().length()
        val cache = ImageDiskCache(directory, recordSize * 2)
        cache.put(key("b"), image(100, 2))
        assertArrayEquals(image(100, 1).bytes, cache.get(key("a"))!!.bytes)
        // Restart before eviction: access time must survive process-local map loss.
        val restarted = ImageDiskCache(directory, recordSize * 2)
        restarted.put(key("c"), image(100, 3))
        assertNull(restarted.get(key("b")))
        assertEquals("image/png", restarted.get(key("a"))!!.mimeType)
        assertArrayEquals(image(100, 3).bytes, restarted.get(key("c"))!!.bytes)
        assertTrue(restarted.byteSize() <= recordSize * 2)
        assertTrue(directory.listFiles()!!.sumOf { it.length() } <= recordSize * 2)
        // A reduced budget is also enforced at startup.
        val smaller = ImageDiskCache(directory, recordSize)
        assertNull(smaller.get(key("a")))
        assertNotNull(smaller.get(key("c")))
    }

    @Test
    fun corruptAndTruncatedRecordsAreMissesAndCanBeReplaced() {
        val directory = temporary.newFolder()
        val cache = ImageDiskCache(directory)
        val name = key("a")
        cache.put(name, image(20))
        val file = File(directory, "$name.img")
        val corrupted = file.readBytes().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        file.writeBytes(corrupted)
        assertNull(cache.get(name))
        assertFalse(file.exists())
        assertEquals(0L, cache.byteSize())
        cache.put(name, image(20, 2))
        file.writeBytes(byteArrayOf(1, 2))
        assertNull(ImageDiskCache(directory).get(name))
        val fresh = ImageDiskCache(directory)
        fresh.put(name, image(20, 3))
        assertArrayEquals(image(20, 3).bytes, fresh.get(name)!!.bytes)
    }

    @Test
    fun anErrorPagePreviouslyCachedAsJpegIsEvicted() {
        val directory = temporary.newFolder()
        val name = key("error")
        ImageDiskCache(directory).put(name, ImageData("image/jpeg", "<html>busy</html>".toByteArray()))
        assertNull(ImageDiskCache(directory).get(name))
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    fun abandonedTemporaryFilesAreRemovedAndNeverServed() {
        val directory = temporary.newFolder()
        val name = key("a")
        val unfinished = File(directory, "$name-abandoned.tmp").apply { writeText("partial") }
        val cache = ImageDiskCache(directory)
        assertFalse(unfinished.exists())
        assertNull(cache.get(name))
        cache.put(name, image(40))
        assertTrue(directory.listFiles()!!.all { it.name.endsWith(".img") })
        assertNotNull(ImageDiskCache(directory).get(name))
    }

    @Test
    fun diskDoesNotRetainEntryLargerThanBudgetOrUnsafeKey() {
        val directory = temporary.newFolder()
        val cache = ImageDiskCache(directory, 10)
        cache.put(key("big"), image(100))
        cache.put("../outside", image(1))
        assertNull(cache.get(key("big")))
        assertEquals(0L, cache.byteSize())
        assertTrue(directory.listFiles()!!.isEmpty())
    }
}

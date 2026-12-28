package com.avalon.cwm

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RootImportGatewayTest {
    @get:Rule val temp = TemporaryFolder()
    private val released = mutableListOf<String>()
    private val reply = RootImportReply { released.add(it) }
    private val session = RootCacheImporter.Session("copy", "db", "books", "keys")

    @Test fun removingStagingDoesNotWalkIntoLinkedDirectories() {
        val stage = temp.newFolder()
        val outside = temp.newFolder()
        val original = File(outside, "novelCiwei").apply { writeText("original") }
        java.nio.file.Files.createSymbolicLink(File(stage, "linked").toPath(), outside.toPath())
        removeImportStage(stage)
        assertFalse(stage.exists())
        assertEquals("original", original.readText())
    }

    @Test fun coldStartupReclaimsOnlyGeneratedStagingDirectories() {
        val root = temp.newFolder()
        val orphan = File(root, java.util.UUID.randomUUID().toString()).apply { mkdir() }
        File(orphan, "database").mkdir()
        File(orphan, "database/novelCiwei").writeText("db")
        val unrelated = File(root, "not-a-session").apply { mkdir() }
        val file = File(root, java.util.UUID.randomUUID().toString()).apply { writeText("keep") }
        cleanupOrphanImports(root)
        assertFalse(orphan.exists())
        assertTrue(unrelated.isDirectory)
        assertEquals("keep", file.readText())
    }

    @Test fun deliveredCopyIsOwnedByHttpHandler() {
        reply.onSuccess(session)
        val response = JSONObject(reply.await(0))
        assertTrue(response.getBoolean("ok"))
        assertEquals("copy", response.getString("token"))
        assertEquals("db", response.getString("db_path"))
        assertTrue(released.isEmpty())
    }

    @Test fun copyReplyCarriesTheOriginalCandidatesIndependentlyOfStagePaths() {
        val paths = temp.newFile().apply { writeText("/a b/novelCiwei.db\n/c/booksnew\n/d/Y2hlcy\n") }
        reply.onSuccess(session.copy(sourcePaths = readRootSourcePaths(paths)))
        val response = JSONObject(reply.await(0))
        assertEquals("db", response.getString("db_path"))
        val actual = response.getJSONObject("read_paths")
        assertEquals("/a b/novelCiwei.db", actual.getString("database"))
        assertEquals("/c/booksnew", actual.getString("books"))
        assertEquals("/d/Y2hlcy", actual.getString("keys"))
        for (bad in listOf("", "/db\n/books", "/db\nrelative\n/keys", "/db\n/books\n/keys\n/unexpected")) {
            paths.writeText(bad)
            assertThrows(IllegalArgumentException::class.java) { readRootSourcePaths(paths) }
        }
    }

    @Test fun lateCopyIsReleasedWhenRequestTimesOut() {
        assertFalse(JSONObject(reply.await(0)).getBoolean("ok"))
        reply.onSuccess(session)
        assertEquals(listOf("copy"), released)
    }

    @Test fun stoppingTheRuntimeReleasesBlockedHttpWaitAndLateCopy() {
        val stopped = java.util.concurrent.atomic.AtomicBoolean(false)
        val entered = java.util.concurrent.CountDownLatch(1)
        val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit<String> {
                reply.await(3900) {
                    val flag = stopped.get()
                    entered.countDown()
                    flag
                }
            }
            assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
            stopped.set(true)
            val response = JSONObject(result.get(2, java.util.concurrent.TimeUnit.SECONDS))
            assertFalse(response.getBoolean("ok"))
            assertTrue(response.getString("error").contains("已停止"))
            reply.onSuccess(session)
            assertEquals(listOf("copy"), released)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test fun stopBetweenSignalAndDeliveryDoesNotLeakTheStage() {
        reply.onSuccess(session)
        assertFalse(JSONObject(reply.await(1) { true }).getBoolean("ok"))
        assertEquals(listOf("copy"), released)
    }

    @Test fun notificationOffersBrowserOnlyForReadyBoundServer() {
        for (state in EmbeddedServer.State.values()) {
            assertNotEquals(ServerNotice.READY, ServerNotice.forState(state, false))
            assertEquals(state == EmbeddedServer.State.RUNNING, ServerNotice.forState(state, true) == ServerNotice.READY)
        }
        assertEquals(ServerNotice.FAILED, ServerNotice.forState(EmbeddedServer.State.FAILED, false))
    }

    @Test fun interruptionReleasesCopyEvenWhenSuccessWasAlreadySignalled() {
        reply.onSuccess(session)
        Thread.currentThread().interrupt()
        try {
            assertFalse(JSONObject(reply.await(1)).getBoolean("ok"))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertEquals(listOf("copy"), released)
    }

    // Run only the read-only comparison on local fixtures. No Android device or su.
    @Test fun checkRejectsChangedDatabaseOrAddedRemovedAndModifiedSidecars() {
        val source = temp.newFile("original db")
        val stage = temp.newFolder("copied db")
        val copied = stage.resolve("database/novelCiwei")
        assertTrue(copied.parentFile!!.mkdir())
        fun verify(status: Int) {
            val command = ProcessBuilder("sh", "-c", ROOT_DATABASE_CHECK).redirectErrorStream(true)
            command.environment()["DB_SOURCE"] = source.absolutePath
            command.environment()["STAGE"] = stage.absolutePath
            val process = command.start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(output, status, process.waitFor())
        }
        source.writeText("one")
        copied.writeText("two")
        verify(24)
        copied.writeText("one")
        File(source.path + "-shm").writeText("volatile")
        verify(0)
        for (suffix in listOf("-wal", "-journal")) {
            val original = File(source.path + suffix)
            val sidecar = File(copied.path + suffix)
            original.writeText("first")
            verify(24)
            sidecar.writeText("first")
            verify(0)
            original.writeText("other")
            verify(24)
            assertTrue(original.delete())
            verify(24)
            assertTrue(sidecar.delete())
        }
    }
}

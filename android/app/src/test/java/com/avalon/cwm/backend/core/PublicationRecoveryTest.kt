package com.avalon.cwm.backend.core

import com.avalon.cwm.backend.output.OutputOptions
import com.avalon.cwm.backend.output.OutputRepository
import com.avalon.cwm.backend.output.OutputSettingsRepository
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublicationRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun warmRestartRollsBackInterruptedCommitAndLeavesActivePreparationsAlone() {
        val root = temp.newFolder()
        val work = File(root.parentFile, "${root.name}.work")
        val preparing = File(work, "${UUID.randomUUID()}/new").apply { mkdirs() }
        val stage = File(work, UUID.randomUUID().toString()).apply { mkdirs() }
        val target = File(root, "settings").apply { writeText("partial") }
        File(stage, "old-0").writeText("prior")
        File(stage, "new").mkdir()
        JsonFiles.write(File(stage, "pending.json"), JSONArray().put(
            JSONObject().put("path", "settings").put("existed", true),
        ))
        RuntimePublication.recover(root, onlyPending = true)
        assertEquals("prior", target.readText())
        assertFalse(stage.exists())
        assertTrue(preparing.isDirectory)
        RuntimePublication.recover(root)
        assertFalse(preparing.exists())
    }

    @Test fun failedRecoveryRejectsPreparationAndExternalEffectsUntilRecovered() {
        val root = temp.newFolder()
        val stage = File(root.parentFile, "${root.name}.work/${UUID.randomUUID()}").apply { mkdirs() }
        val journal = File(stage, "pending.json").apply { writeText("unfinished") }
        assertThrows(IllegalArgumentException::class.java) { RuntimePublication.recover(root) }
        val target = File(root, "settings")
        var preparations = 0
        var commits = 0
        fun publish() = RuntimePublication.publish(root, listOf(target), beforeCommit = { commits++ }) {
            preparations++
            File(it, "settings").writeText("done")
        }
        assertThrows(IllegalStateException::class.java) { publish() }
        assertEquals(0, preparations)
        assertEquals(0, commits)
        journal.writeText("[]")
        RuntimePublication.recover(root, onlyPending = true)
        publish()
        assertEquals(1, preparations)
        assertEquals(1, commits)
        assertEquals("done", target.readText())
    }

    @Test fun failedExternalCommitRestoresLocalState() {
        val root = temp.newFolder()
        val target = File(root, "data").apply { writeText("old") }
        assertThrows(IllegalStateException::class.java) {
            RuntimePublication.publish(root, listOf(target), beforeCommit = {
                assertEquals("new", target.readText())
                error("source changed")
            }) { File(it, "data").writeText("new") }
        }
        assertEquals("old", target.readText())
    }

    @Test fun failedRollbackGuardsDeleteExportAndDownloadUntilRecovery() {
        val paths = RuntimePaths(temp.newFolder())
        val target = File(paths.output, "current.txt").apply { writeText("original") }
        lateinit var staging: File
        assertThrows(IllegalStateException::class.java) {
            RuntimePublication.publish(paths.root, listOf(target), beforeCommit = {
                check(staging.delete())
                error("commit failed")
            }) { stage ->
                staging = File(stage, "output").apply { mkdir() }
                File(staging, target.name).writeText("replacement")
            }
        }
        assertEquals("replacement", target.readText())
        assertTrue(staging.mkdir())
        val names = listOf(target.name)
        val versions = JSONObject().put(target.name, FileTools.outputVersion(target))
        val settings = OutputSettingsRepository(paths).apply { saveAutoCleanup(true) }
        val repo = OutputRepository(paths, settings, { false }, {})
        val selected = repo.select(names).first
        val dest = temp.newFolder()
        assertThrows(IllegalStateException::class.java) { repo.deleteOutputs(names, versions) }
        assertThrows(IllegalStateException::class.java) { repo.selectDownload(names, versions) }
        assertThrows(IllegalStateException::class.java) { repo.prepareDownload(selected, OutputOptions()) }
        assertThrows(IllegalStateException::class.java) { repo.buildArchive(selected, OutputOptions()) }
        assertThrows(IllegalStateException::class.java) {
            repo.exportToBackend(selected, emptyList(), dest.path, OutputOptions())
        }
        assertTrue(dest.list()!!.isEmpty())
        assertEquals("replacement", target.readText())
        RuntimePublication.recover(paths.root, onlyPending = true)
        assertEquals("original", target.readText())
        assertEquals(1, repo.deleteOutputs(names).getJSONArray("deleted").length())
    }

    @Test fun missingReplacementAndRestartDuringRecoveryDoNotPreventRestoringOriginals() {
        val root = temp.newFolder()
        val stage = File(root.parentFile, "${root.name}.work/${UUID.randomUUID()}").apply { mkdirs() }
        val journal = File(stage, "pending.json")
        val files = listOf("a.txt", "b.txt", "c.txt")
        JsonFiles.write(journal, JSONArray().apply {
            for (name in files) put(JSONObject().put("path", name).put("existed", name != "c.txt"))
        })
        val first = File(root, files[0]).apply { writeText("replacement") }
        File(stage, "old-0").writeText("first")
        File(stage, "old-1").writeText("second")
        // No replacement remains for b or c. Their rollback completes before a
        // fails because its staging directory isn't available yet.
        assertThrows(IllegalStateException::class.java) { RuntimePublication.recover(root) }
        assertEquals("second", File(root, files[1]).readText())
        assertTrue(journal.isFile)
        assertTrue(File(stage, "new").mkdir())
        RuntimePublication.recover(root, onlyPending = true)
        RuntimePublication.recover(root)
        assertEquals("first", first.readText())
        assertEquals("second", File(root, files[1]).readText())
        assertFalse(File(root, files[2]).exists())
        assertFalse(stage.exists())
    }
}

package com.avalon.cwm.backend.output

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.core.TEMPORARY_OUTPUT_DOWNLOAD
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class PreparedDownloadsTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.newFolder()) }
    private val settings by lazy { OutputSettingsRepository(paths).apply { saveAutoCleanup(true) } }
    private val repo by lazy { OutputRepository(paths, settings, { false }, {}) }

    private fun selected(vararg names: String) = repo.select(names.toList()).first

    @Test fun preparedSingleDownloadsPreserveNameContentAndOriginalOnCompletion() {
        try {
            for ((name, mime) in listOf("文本.txt" to "text/plain; charset=utf-8", "书籍.epub" to "application/epub+zip")) {
                val source = File(paths.output, name).apply { writeText("旧版本") }
                val expected = JSONObject().put(name, FileTools.outputVersion(source))
                val files = repo.selectDownload(listOf(name), expected).first
                val (item, missing) = repo.prepareDownload(files, OutputOptions())
                assertTrue(missing.isEmpty())
                assertEquals(name, item.filename)
                assertEquals(mime, item.mimeType)
                assertNotEquals(source, item.file)
                assertTrue(TEMPORARY_OUTPUT_DOWNLOAD.matches(item.file.name))
                assertEquals("旧版本", source.readText())
                source.writeText("这时用户已更新书籍")
                assertThrows(IllegalStateException::class.java) { repo.selectDownload(listOf(name), expected) }
                assertEquals("旧版本", repo.preparedDownload(item.token)!!.file.readText())
                repo.completePreparedDownload(item.token)
                assertNull(repo.preparedDownload(item.token))
                assertFalse(item.file.exists())
                assertEquals("这时用户已更新书籍", source.readText())
            }
        } finally {
            repo.close()
        }
    }

    @Test fun requestedAttachmentsAndMultipleFilesStillProduceArchives() {
        val names = listOf("A.txt", "B.txt")
        names.forEach { File(paths.output, it).writeText(it) }
        try {
            val (item, missing) = repo.prepareDownload(selected(names.first()), OutputOptions(chapters = true))
            assertEquals("application/zip", item.mimeType)
            assertEquals(listOf("逐章目录/A"), missing)
            ZipFile(item.file).use { assertNotNull(it.getEntry(names.first())) }
            val (pair, errors) = repo.prepareDownload(repo.select(names).first, OutputOptions())
            assertEquals("cwm-outputs.zip", pair.filename)
            assertTrue(errors.isEmpty())
            ZipFile(pair.file).use { zip -> names.forEach { assertNotNull(zip.getEntry(it)) } }
        } finally {
            repo.close()
        }
        assertFalse(paths.root.list()!!.any(TEMPORARY_OUTPUT_DOWNLOAD::matches))
        names.forEach { assertTrue(File(paths.output, it).isFile) }
    }

    @Test fun startupReclaimsOnlyRecognizedTemporaryDownloads() {
        val abandoned = listOf("cwm-outputs-9.tmp", "cwm-outputs-7.zip")
        val other = listOf("cwm-outputs-9.txt", "cwm-outputs-my.tmp", "manual.tmp")
        (abandoned + other).forEach { File(paths.root, it).writeText("test") }
        repo.close()
        abandoned.forEach { assertFalse(File(paths.root, it).exists()) }
        other.forEach { assertTrue(File(paths.root, it).exists()) }
    }

    @Test fun zipRejectsCaseCollisionsInFilesAndEveryDirectoryBeforeCreatingArchive() {
        fun reject(names: List<String>, options: OutputOptions) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                repo.buildArchive(repo.select(names).first, options)
            }
            assertTrue(error.message.orEmpty().contains("大小写冲突"))
            assertFalse(paths.root.list()!!.any(TEMPORARY_OUTPUT_DOWNLOAD::matches))
        }
        val names = listOf("Case.txt", "case.txt")
        names.forEach { File(paths.output, it).writeText(it) }
        reject(names, OutputOptions())
        val chapters = File(paths.chapterOutput, "Case")
        fun chapter(name: String) = File(chapters, name).apply {
            parentFile!!.mkdirs()
            writeText("正文")
        }
        chapter("Part/Intro.txt")
        val other = chapter("part/Main.txt")
        reject(names.take(1), OutputOptions(chapters = true))
        assertTrue(other.delete())
        chapter("Part/intro.txt")
        reject(names.take(1), OutputOptions(chapters = true))
    }
}

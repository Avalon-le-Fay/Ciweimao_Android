package com.avalon.cwm.backend.export

import com.avalon.cwm.backend.core.Book
import com.avalon.cwm.backend.core.Chapter
import com.avalon.cwm.backend.core.Division
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.core.formatBodyParagraphs
import com.avalon.cwm.backend.output.OutputOptions
import com.avalon.cwm.backend.output.OutputRepository
import com.avalon.cwm.backend.output.OutputSettingsRepository
import com.avalon.cwm.validPng
import com.avalon.cwm.validGif
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class IllustrationPublicationTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.newFolder()) }
    private val settings by lazy { OutputSettingsRepository(paths) }
    private val outputs by lazy { OutputRepository(paths, settings, { false }, {}) }
    private val destination by lazy { temp.newFolder() }
    private val text get() = File(paths.output, "Test.txt")
    private val epub get() = File(paths.output, "Test.epub")
    private val image get() = File(paths.imageCache, "Test/img_0.png")
    private val map get() = File(paths.imageCache, ".Test.urlmap.json")
    private val local get() = File(paths.textCache, "Test/12.txt")
    private val online get() = File(paths.outputCache, "11/12.txt")
    private val title get() = File(paths.outputCache, "11/12.title")
    private val tag = "<img src='offline:cached'>"
    private val missing = "<img src='offline:missing'>"

    private fun seed() {
        image.parentFile!!.mkdirs()
        image.writeBytes(validPng())
        JsonFiles.write(map, JSONObject().put("offline:cached", image.name))
    }

    private fun publish(
        body: String, failed: Int = 0, invalidTarget: File? = null,
        download: (String) -> ByteArray = { error("Offline") },
    ) {
        val book = Book(11, "Test", divisions = mutableListOf(Division(1, "卷", chapters = mutableListOf(
            Chapter(12, "样章", content = formatBodyParagraphs(body)),
            Chapter(13, "第二章", content = "另一章依然正常"),
        ))))
        var result: EpubWriter.Result? = null
        val changes = mutableMapOf<File, String>()
        BookPublication.write(paths, "Test", failures = { failed }, deferredCache = changes,
            epubResult = { result }) { txt, ebook, parts, images ->
            changes[local] = body
            changes[online] = body
            changes[title] = "标题 $body"
            if (invalidTarget != null) changes[invalidTarget] = "unexpected"
            txt.writeText(body)
            File(parts, "样章.txt").writeText(body)
            File(parts, "第二章.txt").writeText("另一章依然正常")
            result = EpubWriter(download).write(book, ebook, images, image.parentFile, previousOutput = paths.output)
        }
    }

    private fun export() = outputs.exportToBackend(
        outputs.select(listOf(text.name)).first, emptyList(), destination.path, OutputOptions(),
    )

    @Test fun aMissingIllustrationOrEmptyMarkupCannotReplaceAnyEarlierBody() {
        publish("已有正文")
        val original = epub.readBytes()
        assertEquals(listOf(text.name), export().copied)
        for (empty in listOf(missing, "<img src=''>", "<style>html { color: red }</style>",
            "<p><br>&nbsp;</p>", "$missing\n\n\n——作者的话——\n\n附言")) {
            assertThrows(IllegalStateException::class.java) { publish(empty) }
            for (file in listOf(text, local, online, File(paths.chapterOutput, "Test/样章.txt"))) {
                assertEquals("已有正文", file.readText())
            }
            assertEquals("标题 已有正文", title.readText())
            assertArrayEquals(original, epub.readBytes())
        }
        assertEquals(listOf(text.name), export().copied)
        assertEquals("已有正文", File(destination, text.name).readText())
    }

    @Test fun rejectedUpdateNeverReachesAnIndependentAutoCleanedExport() {
        settings.saveAutoCleanup(true)
        publish("第一版")
        assertEquals(listOf(text.name), export().cleaned)
        outputs.deleteOutputs(listOf(epub.name))
        assertThrows(IllegalStateException::class.java) { publish(missing) }
        assertFalse(text.exists())
        assertFalse(epub.exists())
        assertEquals("第一版", File(destination, text.name).readText())
    }

    @Test fun usableIllustrationsAndTheirCachesCommitTogether() {
        publish("第一版")
        assertThrows(IllegalStateException::class.java) { publish(tag, failed = 1) { validPng() } }
        assertEquals("第一版", online.readText())
        assertEquals("第一版", local.readText())
        publish(tag) { validPng() }
        assertEquals(tag, local.readText())
        assertEquals(tag, online.readText())
        assertEquals("标题 $tag", title.readText())
        assertArrayEquals(validPng(), image.readBytes())
        ZipFile(epub).use { zip ->
            val body = zip.getInputStream(zip.getEntry("OEBPS/chapters/chapter_1_b11_c12.xhtml"))
                .bufferedReader().use { it.readText() }
            assertTrue(body.contains("../images/img_0.png"))
        }
    }

    @Test fun deferredCacheCannotWriteOutsideTheChapterCacheRoots() {
        val other = File(paths.output, "Other.txt").apply { writeText("保留") }
        assertThrows(IllegalArgumentException::class.java) { publish("正文", invalidTarget = other) }
        assertEquals("保留", other.readText())
        assertFalse(text.exists())
        assertFalse(online.exists())
    }

    @Test fun keptTextRetainsItsImageInventoryAcrossDeletionAndNormalImageChanges() {
        seed()
        publish("第一版$tag")
        outputs.deleteOutputs(listOf(epub.name))
        assertFalse(epub.exists())
        assertEquals(1, EpubChapters.local(paths.output, "Test")!!.illustrations.size)
        for (replacement in listOf("第二版", "第二版$missing")) {
            assertThrows(IllegalStateException::class.java) { publish(replacement) }
            assertEquals("第一版$tag", text.readText())
            assertArrayEquals(validPng(), image.readBytes())
        }
        val changed = File(image.parentFile, "img_0.gif")
        publish("第二版<img src='offline:changed'>") { validGif() }
        assertTrue(epub.exists())
        assertArrayEquals(validGif(), changed.readBytes())
        assertFalse(image.exists())
    }

    @Test fun imageCacheHitsMustMatchTheCommittedUrlAndPosition() {
        val body = "$tag<img src='offline:second'>"
        publish(body) { if (it == "offline:cached") validPng() else validGif() }
        val good = epub.readBytes()
        val original = map.readText()
        image.writeBytes(validGif())
        assertThrows(IllegalStateException::class.java) { publish(body) }
        assertArrayEquals(good, epub.readBytes())
        val fetched = mutableListOf<String>()
        publish(body) { url -> fetched += url; validPng() }
        assertEquals(listOf("offline:cached"), fetched)
        assertArrayEquals(validPng(), image.readBytes())
        assertArrayEquals(validGif(), File(image.parentFile, "img_1.gif").readBytes())
        outputs.deleteOutputs(listOf(epub.name))
        JsonFiles.write(map, JSONObject(original).put("offline:cached", "img_1.gif"))
        assertThrows(IllegalStateException::class.java) { publish(body) }
        assertFalse(epub.exists())
        assertEquals(body, text.readText())
    }

    @Test fun aVerifiedEmptyImageListExcludesUnexpectedFilesFromExportsAndArchives() {
        publish("纯文字")
        settings.saveAutoCleanup(true)
        image.writeBytes(validPng())
        val options = OutputOptions(images = true)
        val files = outputs.select(listOf(text.name)).first
        for (retainEpub in listOf(true, false)) {
            if (!retainEpub) outputs.deleteOutputs(listOf(epub.name))
            val result = outputs.exportToBackend(files, emptyList(), destination.path, options)
            assertEquals(listOf("图片/Test"), result.optionalMissing)
            assertTrue(result.optionalCopied.isEmpty())
            assertTrue(result.cleaned.isEmpty())
            assertTrue(text.isFile && image.isFile)
            val (archive, errors) = outputs.buildArchive(files, options)
            assertEquals(result.optionalMissing, errors)
            ZipFile(archive).use { assertNull(it.getEntry("图片/Test/img_0.png")) }
        }
        assertTrue(image.delete())
        assertEquals(listOf(text.name), outputs.exportToBackend(files, emptyList(), destination.path, options).cleaned)
    }

    @Test fun olderIndexesUseRemainingImagesAndNewIndexesSurviveCacheLoss() {
        seed()
        publish("第一版$tag")
        outputs.deleteOutputs(listOf(epub.name))
        val index = EpubChapters.index(paths.output, "Test")
        val data = JsonFiles.readObject(index)!!
        val saved = data.toString()
        data.remove("illustrations")
        JsonFiles.write(index, data)
        assertThrows(IllegalStateException::class.java) { publish("未请求图片") }
        index.writeText(saved)
        assertTrue(image.delete())
        assertThrows(IllegalStateException::class.java) { publish("未请求图片") }
        assertEquals("第一版$tag", text.readText())
    }

    @Test fun corruptAttachmentsCannotOverwriteVerifiedExportsOrTriggerCleanup() {
        seed()
        publish("正文$tag")
        val options = OutputOptions(images = true)
        val names = listOf(text.name, epub.name)
        val files = outputs.select(names).first
        fun exportImages() = outputs.exportToBackend(files, emptyList(), destination.path, options)
        assertEquals(names, exportImages().copied)
        val external = File(destination, "图片/Test/img_0.png")
        assertArrayEquals(validPng(), external.readBytes())
        settings.saveAutoCleanup(true)
        for (damaged in listOf(byteArrayOf(), byteArrayOf(1, 2), validPng().apply { this[22] = 1 })) {
            image.writeBytes(damaged)
            val (archive, missing) = outputs.buildArchive(files, options)
            assertEquals(listOf("图片/Test"), missing)
            ZipFile(archive).use { assertNull(it.getEntry("图片/Test/img_0.png")) }
            val result = exportImages()
            assertEquals(missing, result.optionalMissing)
            assertTrue(result.optionalCopied.isEmpty())
            assertTrue(result.cleaned.isEmpty())
            assertEquals(names, result.cleanupFailed)
            assertArrayEquals(validPng(), external.readBytes())
            assertTrue(files.all { it.file.isFile })
        }
        image.writeBytes(validPng())
        assertEquals(names, exportImages().cleaned)
    }

    @Test fun retainedIndexRejectsShiftedImagesButKeepsEveryLegitimateDuplicate() {
        seed()
        val other = File(image.parentFile, "previous.gif").apply { writeBytes(validGif()) }
        JsonFiles.write(map, JSONObject().put("offline:cached", image.name)
            .put("offline:second", image.name).put("offline:third", other.name))
        publish("正文$tag<img src='offline:second'><img src='offline:third'>")
        outputs.deleteOutputs(listOf(epub.name))
        val files = outputs.select(listOf(text.name)).first
        fun plan() = outputs.optionalPlan(files, OutputOptions(images = true))
        assertTrue(plan().missing.isEmpty())
        assertEquals(3, plan().entries.size)
        val duplicate = File(image.parentFile, "img_1.png")
        val third = File(image.parentFile, "img_2.gif")
        assertTrue(image.delete())
        assertEquals(listOf("图片/Test"), plan().missing)
        assertEquals(listOf(duplicate, third), plan().entries.map { it.source })

        // Equal file count and the same multiset of bytes still cannot justify
        // overwriting an earlier picture under a different sequence number.
        image.writeBytes(validGif())
        third.writeBytes(validPng())
        assertEquals(listOf("图片/Test"), plan().missing)
        assertEquals(listOf(duplicate), plan().entries.map { it.source })
        image.writeBytes(validPng())
        third.writeBytes(validGif())
        assertTrue(plan().missing.isEmpty())
        assertEquals(3, plan().entries.size)

        // Older image directories use filenames unrelated to the EPUB.
        for ((i, source) in listOf(image, duplicate, third).withIndex()) {
            assertTrue(source.renameTo(File(source.parentFile, "page-$i.${source.extension}")))
        }
        assertTrue(plan().missing.isEmpty())
        assertEquals(3, plan().entries.size)
        File(image.parentFile, "page-2.gif").writeBytes(validPng())
        assertEquals(listOf("图片/Test"), plan().missing)
        assertEquals(2, plan().entries.size)
    }
}

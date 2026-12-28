package com.avalon.cwm.backend.core

import com.avalon.cwm.backend.export.BookPublication
import com.avalon.cwm.backend.export.EpubChapters
import com.avalon.cwm.backend.export.ChapterRevisions
import com.avalon.cwm.backend.server.resolveDownload
import com.avalon.cwm.backend.server.expectedAutoCleanup
import com.avalon.cwm.backend.export.EpubWriter
import com.avalon.cwm.backend.net.WebContentClient
import com.avalon.cwm.backend.output.OutputOptions
import com.avalon.cwm.backend.output.OutputRepository
import com.avalon.cwm.backend.output.OutputSettingsRepository
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OutputSafetyTest {
    @get:Rule val temp = TemporaryFolder()
    private fun book(paths: RuntimePaths, body: String, fail: Boolean = false, failures: Int = 0) {
        BookPublication.write(paths, "示例", { failures }) { txt, epub, chapters, images ->
            File(images, "img_0.png").writeText(body)
            JsonFiles.write(File(images.parentFile, ".示例.urlmap.json"), JSONObject().put("url", body))
            txt.writeText(body)
            File(chapters, "$body.txt").writeText(body)
            if (fail) error("EPUB failed")
            epub.writeText("epub:$body")
        }
    }

    @Test fun generationFailurePreservesOldChaptersAndFormats() {
        val paths = RuntimePaths(temp.newFolder())
        book(paths, "old")
        assertThrows(IllegalStateException::class.java) { book(paths, "new", fail = true) }
        assertEquals("old", File(paths.output, "示例.txt").readText())
        assertEquals("epub:old", File(paths.output, "示例.epub").readText())
        assertEquals("old", File(paths.imageCache, "示例/img_0.png").readText())
        assertEquals("old", JsonFiles.readObject(File(paths.imageCache, ".示例.urlmap.json"))!!.getString("url"))
        assertEquals(listOf("old.txt"), File(paths.chapterOutput, "示例").list()!!.toList())
        book(paths, "new")
        assertEquals(listOf("new.txt"), File(paths.chapterOutput, "示例").list()!!.toList())
        assertEquals("new", File(paths.output, "示例.txt").readText())
        assertEquals("new", File(paths.imageCache, "示例/img_0.png").readText())
        assertEquals("epub:new", File(paths.output, "示例.epub").readText())
    }

    private fun writeBookWithChapterIds(paths: RuntimePaths, bookId: Long) {
        val chapters = mutableListOf(Chapter(10, "甲", content = "正文"), Chapter(11, "乙", content = "后文"))
        val book = Book(bookId, "同名", divisions = mutableListOf(Division(1, "卷", chapters = chapters)))
        BookPublication.write(paths, "同名") { txt, epub, parts, _ ->
            txt.writeText("book-$bookId")
            chapters.forEach { File(parts, "${it.title}.txt").writeText(it.content) }
            EpubWriter(WebContentClient()).write(book, epub, null)
        }
    }

    @Test fun localBookCannotPurgeOrAttachAnotherBooksOnlyOnlineCache() {
        val paths = RuntimePaths(temp.newFolder())
        writeBookWithChapterIds(paths, 100)
        val cache = File(paths.outputCache, "200").apply { mkdirs() }
        JsonFiles.write(File(cache, ".meta.json"), JSONObject().put("safe", "同名"))
        val images = File(paths.data, "decrypted/200/images").apply { mkdirs() }
        File(images, "other.png").writeText("other")
        assertTrue(File(paths.imageCache, "同名").delete())
        val outputs = OutputRepository(paths, OutputSettingsRepository(paths), { false }, {})
        val names = listOf("同名.epub", "同名.txt")
        val plan = outputs.optionalPlan(outputs.select(names).first, OutputOptions(images = true))
        assertTrue(plan.entries.isEmpty())
        outputs.deleteOutputs(names)
        assertTrue(cache.isDirectory)
        assertFalse(File(paths.output, "同名.txt").exists())
    }

    @Test fun externalChapterDirectoryProtectsTextWhenEpubIsGone() {
        val paths = RuntimePaths(temp.newFolder())
        writeBookWithChapterIds(paths, 100)
        val destination = temp.newFolder()
        val parts = File(destination, "逐章目录/同名").apply { mkdirs() }
        for (i in 1..3) File(parts, "$i.txt").writeText("旧章")
        assertThrows(IllegalStateException::class.java) {
            BookPublication.checkExport(paths, destination, "同名", true)
        }
        // A merged external folder may contain renamed chapters from older exports.
        File(paths.output, "同名.epub").copyTo(File(destination, "同名.epub"))
        BookPublication.checkExport(paths, destination, "同名", true)
    }

    @Test fun textWithRenumberedIllustrationsCannotOverwriteExternalImagesEvenAfterEpubDeletion() {
        val paths = RuntimePaths(temp.newFolder())
        val destination = temp.newFolder()
        val old = File(destination, "图片/同名/img_0.png").apply { parentFile!!.mkdirs(); writeText("A") }
        File(paths.imageCache, "同名").mkdirs()
        File(paths.imageCache, "同名/img_0.png").writeText("B")
        File(paths.output, "同名.txt").writeText("updated")
        val epub = File(paths.output, "同名.epub")
        java.util.zip.ZipOutputStream(epub.outputStream()).use { zip ->
            zip.setComment("cwm-missing:illustrations")
            zip.putNextEntry(java.util.zip.ZipEntry("OEBPS/chapters/chapter_1_b100_c10.xhtml"))
            zip.write("正文".toByteArray())
            zip.closeEntry()
        }
        val repo = OutputRepository(paths, OutputSettingsRepository(paths), { false }, {})
        for (withEpub in listOf(true, false)) {
            if (!withEpub) {
                EpubChapters.keepTextIndex(epub)
                assertTrue(epub.delete())
            }
            val (files, missing) = repo.select(listOf("同名.txt"))
            val result = repo.exportToBackend(files, missing, destination.path, OutputOptions(images = true))
            assertEquals(listOf("同名.txt"), result.failed)
            assertFalse(File(destination, "同名.txt").exists())
            assertEquals("A", old.readText())
            BookPublication.checkExport(paths, destination, "同名", false, false)
        }
    }

    @Test fun missingCoverInFirstDownloadCannotRemoveOnlyExternalCover() {
        val paths = RuntimePaths(temp.newFolder())
        val destination = temp.newFolder()
        val chapter = Chapter(10, "甲", content = "正文")
        val book = Book(100, "同名", divisions = mutableListOf(Division(1, "卷", chapters = mutableListOf(chapter))),
            coverUrl = "https://example.invalid/missing")
        val writer = EpubWriter(WebContentClient())
        writer.write(book, File(paths.output, "同名.epub"))
        book.cover = com.avalon.cwm.validJpeg()
        writer.write(book, File(destination, "同名.epub"))
        assertThrows(IllegalStateException::class.java) {
            BookPublication.checkExport(paths, destination, "同名", true)
        }
        BookPublication.checkExport(paths, destination, "同名", false)
    }

    @Test fun exportCollisionKeepsBothFormatsAndSourceEvenWhenTextWasSelectedFirst() {
        val previous = RuntimePaths(temp.newFolder())
        val paths = RuntimePaths(temp.newFolder())
        writeBookWithChapterIds(previous, 100)
        writeBookWithChapterIds(paths, 200)
        val settings = OutputSettingsRepository(paths)
        settings.saveAutoCleanup(true)
        val outputs = OutputRepository(paths, settings, { false }, {})
        val names = listOf("同名.txt", "同名.epub")
        val (selected, missing) = outputs.select(names)
        val result = outputs.exportToBackend(selected, missing, previous.output.path, OutputOptions())
        assertEquals(names, result.failed)
        assertTrue(result.cleaned.isEmpty())
        assertEquals("book-100", File(previous.output, "同名.txt").readText())
        assertEquals("100", EpubChapters.local(previous.output, "同名")?.bookId)
        assertTrue(selected.all { it.file.exists() })
    }

    @Test fun selectionAndPublicationProtectTextAfterDeletingOnlyTheEpub() {
        val paths = RuntimePaths(temp.newFolder())
        writeBookWithChapterIds(paths, 100)
        val outputs = OutputRepository(paths, OutputSettingsRepository(paths), { false }, {})
        outputs.deleteOutputs(listOf("同名.epub"))
        assertFalse(File(paths.output, "同名.epub").exists())
        val ids = setOf("10", "11")
        BookPublication.checkSelection(paths, "同名", "100", ids)
        assertThrows(IllegalStateException::class.java) { BookPublication.checkSelection(paths, "同名", "200", ids) }
        assertThrows(IllegalStateException::class.java) { writeBookWithChapterIds(paths, 200) }
        assertEquals("book-100", File(paths.output, "同名.txt").readText())
        EpubChapters.index(paths.output, "同名").writeText("""{"ids":[],"count":0,"book_id":null}""")
        assertThrows(IllegalStateException::class.java) { BookPublication.checkSelection(paths, "同名", "200", ids) }
        outputs.deleteOutputs(listOf("同名.txt"))
        assertFalse(EpubChapters.index(paths.output, "同名").exists())
        assertFalse(File(paths.output, "同名.txt").exists())
        assertFalse(ChapterRevisions.load(paths, "100").permits("10", "online", "old"))
        writeBookWithChapterIds(paths, 200)
    }

    @Test fun ambiguousTitleDoesNotDeleteEitherBooksResumeCache() {
        val paths = RuntimePaths(temp.newFolder())
        book(paths, "old")
        val directories = listOf("101", "102").map { id ->
            File(paths.outputCache, id).also { dir ->
                dir.mkdir()
                JsonFiles.write(File(dir, ".meta.json"), JSONObject().put("safe", "示例").put("book_id", id))
            }
        }
        val outputs = OutputRepository(paths, OutputSettingsRepository(paths), { false }, {})
        outputs.deleteOutputs(listOf("示例.txt", "示例.epub"))
        assertFalse(File(paths.output, "示例.epub").exists())
        assertTrue(directories.all { it.isDirectory })
    }

    @Test fun invalidEpubTargetDoesNotReplaceTextOrDirectory() {
        val paths = RuntimePaths(temp.newFolder())
        book(paths, "old")
        val epub = File(paths.output, "示例.epub")
        assertTrue(epub.delete() && epub.mkdir())
        assertThrows(IllegalStateException::class.java) { book(paths, "new") }
        assertEquals("old", File(paths.output, "示例.txt").readText())
        assertEquals(listOf("old.txt"), File(paths.chapterOutput, "示例").list()!!.toList())
        assertTrue(File(paths.root.parentFile, "${paths.root.name}.work").list()!!.isEmpty())
    }

    @Test fun epubReusesExistingImagesAndPublishesOnlyTheImagesInTheBook() {
        val paths = RuntimePaths(temp.newFolder())
        val image = File(paths.imageCache, "示例").apply { mkdir() }
        val url = "https://example.invalid/sample.jpg"
        val bytes = com.avalon.cwm.validJpeg()
        File(image, "previous.jpg").writeBytes(bytes)
        File(image, "unused.jpg").writeBytes(bytes)
        val map = File(paths.imageCache, ".示例.urlmap.json")
        JsonFiles.write(map, JSONObject().put(url, "previous.jpg"))
        val chapter = Chapter(1, "章", content = "正文<img src='$url'>")
        val book = Book(1, "示例", divisions = mutableListOf(Division(1, "卷", chapters = mutableListOf(chapter))))
        BookPublication.write(paths, "示例") { txt, epub, chapters, images ->
            txt.writeText(chapter.content)
            File(chapters, "章.txt").writeText(chapter.content)
            assertEquals(1, EpubWriter(WebContentClient()).write(book, epub, images, image).images)
            assertTrue(File(image, "previous.jpg").exists())
        }
        assertEquals(listOf("img_0.jpg"), image.list()!!.toList())
        assertEquals("img_0.jpg", JsonFiles.readObject(map)!!.getString(url))
        java.util.zip.ZipFile(File(paths.output, "示例.epub")).use { zip ->
            val entry = zip.getEntry("OEBPS/images/img_0.jpg")
            assertArrayEquals(bytes, zip.getInputStream(entry).use { it.readBytes() })
        }
    }

    @Test fun deletingOneFormatDoesNotPurgeSharedFiles() {
        val paths = RuntimePaths(temp.newFolder())
        book(paths, "copy")
        var busy = true
        val repo = OutputRepository(paths, OutputSettingsRepository(paths), { busy }, {})
        assertThrows(IllegalStateException::class.java) { repo.deleteOutputs(listOf("示例.txt")) }
        busy = false
        assertEquals(1, repo.deleteOutputs(listOf("示例.txt")).getJSONArray("deleted").length())
        val chapter = File(paths.chapterOutput, "示例/copy.txt")
        assertTrue(chapter.isFile)
        repo.deleteOutputs(listOf("示例.epub"))
        assertFalse(chapter.exists())
    }

    @Test fun autoCleanupAndProbePreserveUnselectedFiles() {
        val paths = RuntimePaths(temp.newFolder())
        book(paths, "copy")
        val output = temp.newFolder()
        val userFile = File(output, ".cwm_write_test").apply { writeText("existing") }
        val settings = OutputSettingsRepository(paths)
        settings.saveExportDirectory(output.absolutePath)
        assertEquals("existing", userFile.readText())
        settings.saveAutoCleanup(true)
        val repo = OutputRepository(paths, settings, { false }, {})
        val (files, missing) = repo.select(listOf("示例.txt"))
        val result = repo.exportToBackend(files, missing, output.absolutePath, OutputOptions(chapters = true))
        assertEquals(listOf("示例.txt"), result.cleaned)
        assertEquals("copy", File(output, "示例.txt").readText())
        assertTrue(File(paths.chapterOutput, "示例/copy.txt").isFile)
        assertTrue(File(paths.output, "示例.epub").isFile)
    }

    @Test fun removedShortcutsStayRemovedEvenWhenTheyAreDefaultOrSelected() {
        val paths = RuntimePaths(temp.newFolder())
        val settings = OutputSettingsRepository(paths)
        val defaults = settings.suggestions()
        val selected = settings.saveExportDirectory(temp.newFolder().path)
        assertEquals(listOf(selected) + defaults, settings.addFavouriteDirectory(selected))
        for (path in defaults + selected) settings.removeFavouriteDirectory(path)
        val reloaded = OutputSettingsRepository(paths).settingsJson()
        assertEquals(selected, reloaded.getString("dir"))
        assertEquals(0, reloaded.getJSONArray("suggestions").length())
    }

    @Test fun unreadableFavouritesCannotBeReplacedWithAnEmptyList() {
        val paths = RuntimePaths(temp.newFolder())
        val settings = OutputSettingsRepository(paths)
        val files = listOf(".export_favdirs", ".export_favdirs_hidden").map { paths.stateFile(it) }
        for (damaged in listOf("[", "[null]")) {
            files.forEach { it.writeText(damaged) }
            assertThrows(IllegalStateException::class.java) { settings.addFavouriteDirectory("/new") }
            assertThrows(IllegalStateException::class.java) { settings.removeFavouriteDirectory("/old") }
            assertTrue(files.all { it.readText() == damaged })

        }
    }

    @Test fun cleanupMustMatchTheExportPageBeforeTouchingEitherDirectory() {
        val paths = RuntimePaths(temp.newFolder())
        book(paths, "copy")
        val destination = File(temp.newFolder(), "out")
        val settings = OutputSettingsRepository(paths)
        val repo = OutputRepository(paths, settings, { false }, {})
        val (files, missing) = repo.select(listOf("示例.txt"))
        fun export(payload: JSONObject) = repo.exportToBackend(
            files, missing, destination.path, OutputOptions(), payload.expectedAutoCleanup(),
        )
        assertNull(JSONObject().expectedAutoCleanup())
        for (invalid in listOf(JSONObject.NULL, 0, "true")) {
            assertThrows(IllegalArgumentException::class.java) {
                export(JSONObject().put("expected_auto_cleanup", invalid))
            }
        }
        for (actual in listOf(false, true)) {
            settings.saveAutoCleanup(actual)
            assertThrows(IllegalStateException::class.java) {
                export(JSONObject().put("expected_auto_cleanup", !actual))
            }
            assertFalse(destination.exists())
            assertEquals("copy", files.single().file.readText())
        }
        val result = export(JSONObject().put("expected_auto_cleanup", true))
        assertEquals(listOf("示例.txt"), result.cleaned)
        assertEquals("copy", File(destination, "示例.txt").readText())
    }

    @Test fun staleExportDirectoryCannotReceiveFilesOrTriggerCleanup() {
        val paths = RuntimePaths(temp.newFolder())
        book(paths, "copy")
        val stale = temp.newFolder()
        val current = temp.newFolder()
        val settings = OutputSettingsRepository(paths)
        settings.saveAutoCleanup(true)
        settings.saveExportDirectory(current.path)
        val repo = OutputRepository(paths, settings, { false }, {})
        val (files, missing) = repo.select(listOf("示例.txt"))
        assertThrows(IllegalStateException::class.java) {
            repo.exportToBackend(files, missing, stale.path, OutputOptions(), true, stale.path)
        }
        assertTrue(stale.list()!!.isEmpty())
        assertEquals("copy", files.single().file.readText())
        assertEquals(current.path, settings.exportDirectory())
        val result = repo.exportToBackend(files, missing, current.path, OutputOptions(), true, current.path)
        assertEquals(listOf("示例.txt"), result.cleaned)
    }

    @Test fun downloadAndDeleteUseTheExactNameShownInTheOutputList() {
        val paths = RuntimePaths(temp.newFolder())
        val names = listOf("C++.txt", "C  .txt", "100%.epub", "A%20B.txt", "A B.txt", " 1.txt", "1.txt")
        for (name in names) File(paths.output, name).writeText(name)
        for (name in names) {
            val version = FileTools.outputVersion(File(paths.output, name))
            assertEquals(name, resolveDownload(paths.output, "/download/$name", version)!!.readText())
        }
        val repo = OutputRepository(paths, OutputSettingsRepository(paths), { false }, {})
        repo.deleteOutputs(listOf(" 1.txt"))
        assertFalse(File(paths.output, " 1.txt").exists())
        assertEquals("1.txt", File(paths.output, "1.txt").readText())
    }

    @Test fun generatedChaptersGetDistinctNamesBeforeCaseInsensitiveExport() {
        val used = mutableSetOf<String>()
        assertEquals("Intro", FileTools.uniqueChapterName("Intro", used))
        assertEquals("INTRO (2)", FileTools.uniqueChapterName("INTRO", used))
        assertEquals("intro (3)", FileTools.uniqueChapterName("intro", used))
    }

    @Test fun automaticCleanupNeverDeletesTheOnlyExportedCopy() {
        val paths = RuntimePaths(temp.newFolder())
        book(paths, "copy")
        val settings = OutputSettingsRepository(paths)
        settings.saveAutoCleanup(true)
        val repo = OutputRepository(paths, settings, { false }, {})
        val (files, missing) = repo.select(listOf("示例.txt", "示例.epub"))
        for (target in listOf("cache/images/示例", "output/../cache/texts/示例", "output/txt/示例")) {
            assertThrows(IllegalArgumentException::class.java) {
                repo.exportToBackend(files, missing, File(paths.root, target).path, OutputOptions())
            }
            assertTrue(files.all { it.file.isFile })
            assertFalse(File(paths.root, "$target/示例.txt").exists())
        }
        assertEquals("copy", File(paths.imageCache, "示例/img_0.png").readText())
        assertEquals("", settings.exportDirectory())
    }

    @Test fun caseOnlyDifferencesDoNotOverwriteAnEarlierChapterOnSharedStorage() {
        val paths = RuntimePaths(temp.newFolder())
        val source = File(paths.output, "示例.txt").apply { writeText("book") }
        val chapters = File(paths.chapterOutput, "示例").apply { mkdir() }
        File(chapters, "A.txt").writeText("first")
        File(chapters, "a.txt").writeText("second")
        val settings = OutputSettingsRepository(paths)
        settings.saveAutoCleanup(true)
        val repo = OutputRepository(paths, settings, { false }, {})
        val (files, missing) = repo.select(listOf(source.name))
        val result = repo.exportToBackend(files, missing, temp.newFolder().path, OutputOptions(chapters = true))
        assertTrue(result.optionalFailed.isNotEmpty())
        assertEquals(listOf(source.name), result.cleanupFailed)
        assertTrue(source.isFile)
        assertEquals(2, chapters.list()!!.size)
    }

    @Test fun retryDoesNotOverwriteAnEarlierExportWithDifferentCasing() {
        val paths = RuntimePaths(temp.newFolder())
        val destination = temp.newFolder()
        val settings = OutputSettingsRepository(paths)
        settings.saveAutoCleanup(true)
        val repo = OutputRepository(paths, settings, { false }, {})
        fun export(vararg names: String) = repo.exportToBackend(
            repo.select(names.toList()).first, emptyList(), destination.path, OutputOptions(),
        )
        for (name in listOf("A.txt", "a.txt")) {
            File(paths.output, name).writeText(name)
            val sample = Book(11, name, divisions = mutableListOf(
                Division(1, "卷", chapters = mutableListOf(Chapter(12, "章", content = name))),
            ))
            EpubWriter(WebContentClient()).write(sample, File(paths.output, name.removeSuffix(".txt") + ".epub"))
        }
        assertEquals(listOf("A.txt"), export("A.txt", "a.txt").cleaned)
        assertEquals(listOf("a.txt"), export("a.txt").failed)
        assertEquals("A.txt", File(destination, "A.txt").readText())
        assertEquals("a.txt", File(paths.output, "a.txt").readText())

        File(paths.output, "A.txt").writeText("updated")
        assertEquals(listOf("A.txt"), export("A.txt").cleaned)
        assertEquals("updated", File(destination, "A.txt").readText())
    }

    @Test fun retryChecksExistingChapterNamesAndEveryDirectoryComponent() {
        val paths = RuntimePaths(temp.newFolder())
        val source = File(paths.output, "Book.txt").apply { writeText("book") }
        val chapters = File(paths.chapterOutput, "Book/Part").apply { mkdirs() }
        File(chapters, "intro.txt").writeText("chapter")
        val settings = OutputSettingsRepository(paths)
        settings.saveAutoCleanup(true)
        val repo = OutputRepository(paths, settings, { false }, {})
        val (files, missing) = repo.select(listOf(source.name))
        for (other in listOf("book/Part/x.txt", "Book/part/x.txt", "Book/Part/INTRO.txt")) {
            val destination = temp.newFolder()
            val existing = File(destination, "逐章目录/$other")
            existing.parentFile!!.mkdirs()
            existing.writeText("earlier")
            val result = repo.exportToBackend(files, missing, destination.path, OutputOptions(chapters = true))
            assertTrue(result.optionalFailed.isNotEmpty())
            assertTrue(result.optionalCopied.isEmpty())
            assertEquals("earlier", existing.readText())
            assertTrue(source.isFile)
            assertEquals(listOf(source.name), result.cleanupFailed)
        }
    }

    @Test fun invalidChapterSelectionsNeverExpandToWholeBook() {
        assertNull(ChapterSelection.parse(null))
        assertEquals(setOf(2, 3, 4, 9), ChapterSelection.parse("4－2，9")!!.orderedIndexes)
        assertEquals(setOf("11", "12"), ChapterSelection.parse(null, JSONArray("[11,12]"))!!.chapterIds)
        for (ids in listOf(JSONArray(), JSONArray("[null]"), "bad", JSONObject.NULL)) {
            assertThrows(IllegalArgumentException::class.java) { ChapterSelection.parse(null, ids) }
        }
        for (range in listOf("1-2147483647", "1-90000,2-80000", "0", ",", "-5")) {
            assertThrows(IllegalArgumentException::class.java) { ChapterSelection.parse(range) }
        }
        assertThrows(IllegalArgumentException::class.java) { ChapterSelection.parse("1", JSONArray("[1]")) }
    }

    @Test fun partialDownloadCannotOverwriteAnExistingBook() {
        val paths = RuntimePaths(temp.newFolder())
        book(paths, "first", failures = 1)
        assertThrows(IllegalStateException::class.java) { book(paths, "incomplete", failures = 2) }
        assertEquals("first", File(paths.output, "示例.txt").readText())
        assertEquals("epub:first", File(paths.output, "示例.epub").readText())
        assertEquals("first", File(paths.imageCache, "示例/img_0.png").readText())
    }

    @Test fun restartRecoversAnInterruptedPublicationAndDiscardsOnlyUncommittedFiles() {
        val paths = RuntimePaths(temp.newFolder())
        book(paths, "first")
        val work = File(paths.root.parentFile, "${paths.root.name}.work/${java.util.UUID.randomUUID()}")
        val staged = File(work, "new/output")
        assertTrue(staged.mkdirs())
        val journal = JSONArray()
        fun record(path: String, existed: Boolean) {
            journal.put(JSONObject().put("path", "output/$path").put("existed", existed))
        }
        record("示例.txt", true)
        record("extra.txt", false)
        record("示例.epub", true)
        JsonFiles.write(File(work, "pending.json"), journal)
        val txt = File(paths.output, "示例.txt")
        assertTrue(txt.renameTo(File(work, "old-0")))
        txt.writeText("partial")
        File(paths.output, "extra.txt").writeText("partial")
        assertTrue(File(paths.output, "示例.epub").renameTo(File(work, "old-2")))
        File(staged, "示例.epub").writeText("replacement")
        RuntimePublication.recover(paths.root)
        RuntimePublication.recover(paths.root)
        assertEquals("first", txt.readText())
        assertEquals("epub:first", File(paths.output, "示例.epub").readText())
        assertFalse(File(paths.output, "extra.txt").exists())
        assertFalse(work.exists())
    }

    @Test fun failureAfterMovingOldDataRollsBackAllDirectoriesAndSettings() {
        val paths = RuntimePaths(temp.newFolder())
        val source = paths.stateFile(".cache_config")
        source.writeText("old")
        File(paths.data, "old").writeText("content")
        val missingParent = File(paths.root, "absent/file")
        assertThrows(IllegalStateException::class.java) {
            RuntimePublication.publish(paths.root, listOf(paths.data, source, missingParent)) { stage ->
                File(stage, "data").mkdir()
                File(stage, ".cache_config").writeText("new")
                File(stage, "absent").mkdir()
                File(stage, "absent/file").writeText("trigger rename failure")
            }
        }
        assertEquals("old", source.readText())
        assertEquals("content", File(paths.data, "old").readText())
        assertFalse(missingParent.exists())
    }

    @Test fun staleDeletionOrExportCannotAffectAnyConfirmedFile() {
        val paths = RuntimePaths(temp.newFolder())
        book(paths, "same")
        val repo = OutputRepository(paths, OutputSettingsRepository(paths), { false }, {})
        val other = File(paths.output, "other.txt").apply { writeText("other") }
        val first = File(paths.output, "示例.txt")
        val versions = JSONObject().put(other.name, FileTools.outputVersion(other))
            .put(first.name, FileTools.outputVersion(first))
        val names = listOf(other.name, first.name)
        book(paths, "same")
        assertThrows(IllegalStateException::class.java) { repo.deleteOutputs(names, versions) }
        assertThrows(IllegalStateException::class.java) { repo.selectDownload(names, versions) }
        assertThrows(IllegalStateException::class.java) { repo.selectDownload(names, JSONObject()) }
        for (stale in listOf(null, versions.getString(first.name))) {
            assertThrows(IllegalStateException::class.java) { resolveDownload(paths.output, "/download/${first.name}", stale) }
        }
        val dest = temp.newFolder()
        assertThrows(IllegalStateException::class.java) {
            repo.exportToBackend(repo.select(names).first, emptyList(), dest.path, OutputOptions(),
                expectedVersions = versions)
        }
        assertTrue(other.exists() && first.exists() && dest.list()!!.isEmpty())
        versions.put(first.name, FileTools.outputVersion(first))
        assertEquals(names, repo.selectDownload(names, versions).first.map { it.name })
        assertEquals(2, repo.deleteOutputs(names, versions).getJSONArray("deleted").length())
    }

    @Test fun autoCleanupChecksBothTheNewVersionAndTheDestinationContents() {
        for (modifySource in listOf(false, true)) {
            val paths = RuntimePaths(temp.newFolder())
            val dest = temp.newFolder()
            val file = File(paths.output, "test.txt").apply { writeText("old") }
            val copy = File(dest, file.name)
            val settings = OutputSettingsRepository(paths)
            settings.saveAutoCleanup(true)
            var checks = 0
            val repo = OutputRepository(paths, settings, {
                if (++checks == 2) (if (modifySource) file else copy).writeText("new")
                false
            }, {})
            val result = repo.exportToBackend(repo.select(listOf(file.name)).first, emptyList(), dest.path, OutputOptions())
            assertTrue(result.cleaned.isEmpty())
            assertEquals(listOf(file.name), result.cleanupFailed)
            assertEquals(if (modifySource) "new" else "old", file.readText())
        }
    }

    @Test fun sameTitleBooksAndDifferentChapterSetsGetIndependentNames() {
        val paths = RuntimePaths(temp.newFolder())
        val base = "同名_节选1-3"
        val sparse = setOf("11", "13")
        val all = setOf("11", "12", "13")
        val chapters = sparse.map { Chapter(it.toLong(), it, content = "正文") }.toMutableList()
        val book = Book(9, "同名", divisions = mutableListOf(Division(1, "卷", chapters = chapters)))
        BookPublication.write(paths, base, selectionIds = sparse) { text, epub, _, _ ->
            text.writeText("fixture")
            EpubWriter(WebContentClient()).write(book, epub)
        }
        assertEquals(base, BookPublication.outputStem(paths, base, "9", sparse))
        assertNotEquals(base, BookPublication.outputStem(paths, base, "9", all))
        assertNotEquals(base, BookPublication.outputStem(paths, base, "10", sparse))
        assertNotEquals(base, BookPublication.outputStem(paths, base, "9"))
        assertThrows(IllegalStateException::class.java) {
            BookPublication.write(paths, base, selectionIds = all) { text, epub, _, _ ->
                text.writeText("unrelated")
                EpubWriter(WebContentClient()).write(book, epub)
            }
        }
        assertEquals("fixture", File(paths.output, "$base.txt").readText())
    }

    @Test fun resumeCacheSurvivesUntilBothTheFullBookAndExcerptsAreRemoved() {
        val paths = RuntimePaths(temp.newFolder())
        writeBookWithChapterIds(paths, 100)
        val cache = File(paths.outputCache, "100").apply { mkdir() }
        JsonFiles.write(File(cache, ".meta.json"), JSONObject().put("book_id", "100").put("safe", "同名"))
        val chapters = mutableListOf(Chapter(10, "甲", content = "正文"))
        val book = Book(100, "同名", divisions = mutableListOf(Division(1, "卷", chapters = chapters)))
        BookPublication.write(paths, "同名_节选1", selectionIds = setOf("10")) { txt, epub, _, _ ->
            txt.writeText("正文")
            EpubWriter(WebContentClient()).write(book, epub)
        }
        val repo = OutputRepository(paths, OutputSettingsRepository(paths), { false }, {})
        repo.deleteOutputs(listOf("同名.txt", "同名.epub"))
        assertTrue(cache.isDirectory)
        repo.deleteOutputs(listOf("同名_节选1.txt", "同名_节选1.epub"))
        assertFalse(cache.exists())
    }
}

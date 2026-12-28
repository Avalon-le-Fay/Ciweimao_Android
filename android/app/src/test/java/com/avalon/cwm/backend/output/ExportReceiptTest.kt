package com.avalon.cwm.backend.output

import com.avalon.cwm.backend.core.Book
import com.avalon.cwm.backend.core.Chapter
import com.avalon.cwm.backend.core.Division
import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.export.BookPublication
import com.avalon.cwm.backend.export.EpubWriter
import com.avalon.cwm.backend.server.resolveDownload
import com.avalon.cwm.validPng
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class ExportReceiptTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.newFolder()) }
    private val destination by lazy { temp.newFolder() }
    private val settings by lazy { OutputSettingsRepository(paths).apply { saveAutoCleanup(true) } }
    private val repo by lazy { OutputRepository(paths, settings, { false }, {}) }
    private val writer = EpubWriter { url ->
        check(url.startsWith("offline:"))
        validPng()
    }
    private val tag = "<img src='offline:first'>"

    private fun publish(
        id: Long, vararg bodies: String, stem: String = "Sample", unavailable: Int = 0, notice: Long? = null,
        firstTitle: String = "章0",
    ) {
        val chapters = bodies.mapIndexed { i, text ->
            Chapter(i + 1L, if (i == 0) firstTitle else "章$i", content = text, pendingNotice = i + 1L == notice)
        }.toMutableList()
        val book = Book(id, stem, divisions = mutableListOf(Division(1, "卷", chapters = chapters)))
        BookPublication.write(paths, stem, unavailable = { unavailable }) { txt, epub, parts, images ->
            txt.writeText(bodies.joinToString("\n"))
            for (chapter in chapters.filterNot { it.pendingNotice }) {
                File(parts, "${chapter.title}.txt").writeText(chapter.content)
            }
            writer.write(book, epub, images)
        }
    }

    private fun export(vararg names: String, options: OutputOptions = OutputOptions()): OutputExportResult {
        val (files, missing) = repo.select(names.toList())
        return repo.exportToBackend(files, missing, destination.path, options)
    }

    @Test fun refreshedSelectionsNeverAuthorizeTruncatedOrSubstitutedProducts() {
        settings.saveAutoCleanup(false)
        publish(1, "甲", "乙")
        val txt = "Sample.txt"
        assertEquals(listOf(txt), export(txt).copied)
        assertEquals(1, repo.deleteOutputs(listOf("Sample.epub")).getJSONArray("deleted").length())
        settings.saveAutoCleanup(true)
        val file = File(paths.output, txt)
        for (invalid in listOf("", "甲", "丙\n丁")) {
            file.writeText(invalid)
            val selection = repo.select(listOf(txt)).first
            val version = FileTools.outputVersion(file)
            val result = repo.exportToBackend(selection, emptyList(), destination.path, OutputOptions(),
                expectedVersions = JSONObject().put(txt, version))
            assertEquals(listOf(txt), result.failed)
            assertTrue(result.cleaned.isEmpty())
            assertEquals("甲\n乙", File(destination, txt).readText())
            assertEquals("乙", File(paths.chapterOutput, "Sample/章1.txt").readText())
            assertThrows(IllegalStateException::class.java) { repo.prepareDownload(selection, OutputOptions()) }
            assertThrows(IllegalStateException::class.java) { repo.buildArchive(selection, OutputOptions(true)) }
            assertThrows(IllegalStateException::class.java) { resolveDownload(paths.output, "/download/$txt", version) }
        }
        assertEquals(1, repo.deleteOutputs(listOf(txt), JSONObject().put(txt, FileTools.outputVersion(file)))
            .getJSONArray("deleted").length())
        assertFalse(file.exists())
    }

    @Test fun damagedEpubCanBeRemovedWithoutDiscardingTheRemainingTextIndex() {
        publish(1, "甲", "乙")
        val broken = File(paths.output, "Sample.epub").apply { writeText("truncated") }
        val names = listOf("Sample.txt", broken.name)
        assertEquals(names, export(*names.toTypedArray()).failed)
        assertTrue(destination.list()!!.isEmpty())
        assertEquals(1, repo.deleteOutputs(listOf(broken.name)).getJSONArray("deleted").length())
        assertThrows(IllegalStateException::class.java) { publish(1, "缩短") }
        assertEquals(listOf("Sample.txt"), export("Sample.txt").cleaned)
        assertEquals("甲\n乙", File(destination, "Sample.txt").readText())
    }

    @Test fun emptyLegacyFilesAreRejectedButMayBeDeleted() {
        val empty = File(paths.output, "Legacy.txt").apply { createNewFile() }
        assertEquals(listOf(empty.name), export(empty.name).failed)
        assertEquals(0, repo.deleteOutputs(listOf(empty.name)).getJSONArray("failed").length())
        assertFalse(empty.exists())
    }

    @Test fun updatingOnlyTheShorterTextDoesNotTouchALongerExternalEpub() {
        publish(1, "original")
        val txt = "Sample.txt"
        val epub = "Sample.epub"
        assertEquals(listOf(txt), export(txt).cleaned)
        repo.deleteOutputs(listOf(epub))
        publish(1, "original", "second")
        assertEquals(listOf(epub), export(epub).cleaned)
        val saved = destination.resolve(epub).readBytes()
        repo.deleteOutputs(listOf(txt))
        publish(1, "revision")
        assertEquals(listOf(txt), export(txt).cleaned)
        assertArrayEquals(saved, destination.resolve(epub).readBytes())
        assertEquals("revision", destination.resolve(txt).readText())
    }

    @Test fun receiptRecoveryRequiresTheExactBytesOfTheInterruptedCopy() {
        val txt = "Sample.txt"
        settings.saveAutoCleanup(false)
        publish(1, "original")
        export(txt)
        publish(1, "new")
        val target = destination.resolve(txt)
        ExportReceipt(paths, destination, "Sample").copy(paths.output.resolve(txt), target)
        publish(1, "next")
        assertEquals(listOf(txt), export(txt).copied)
        assertEquals("next", target.readText())
        publish(1, "later")
        ExportReceipt(paths, destination, "Sample").copy(paths.output.resolve(txt), target)
        target.writeText("external")
        publish(1, "final")
        assertEquals(listOf(txt), export(txt).failed)
        assertEquals("external", target.readText())
    }

    @Test fun verifiedPendingCopyReplacesTheReceiptOfAMovedBook() {
        val txt = "Sample.txt"
        publish(1, "旧书")
        assertEquals(listOf(txt), export(txt).cleaned)
        repo.deleteOutputs(listOf("Sample.epub"))
        val target = destination.resolve(txt)
        val moved = destination.resolve("旧书.txt")
        assertTrue(target.renameTo(moved))
        publish(2, "第二本")
        settings.saveAutoCleanup(false)
        // Simulate a restart after the file was installed but before receipt.save().
        ExportReceipt(paths, destination, "Sample").copy(paths.output.resolve(txt), target)
        assertEquals(listOf(txt), export(txt).copied)
        publish(2, "第二本修订")
        assertEquals(listOf(txt), export(txt).copied)
        assertEquals("第二本修订", target.readText())
        assertEquals("旧书", moved.readText())
    }

    @Test fun cacheCleanupCanRecognizeBothInterruptedAndCompletedExportsByDirectoryAndStem() {
        publish(1, "正文", stem = "102")
        val name = "102.txt"
        assertFalse(ExportReceipt.exists(paths, destination, "102"))
        val receipt = ExportReceipt(paths, destination, "102")
        receipt.copy(paths.output.resolve(name), destination.resolve(name))
        assertTrue(ExportReceipt.exists(paths, destination.resolve("."), "102"))
        assertFalse(ExportReceipt.exists(paths, temp.newFolder(), "102"))
        assertFalse(ExportReceipt.exists(paths, destination, "103"))
        receipt.save()
        assertTrue(ExportReceipt.exists(paths, destination, "102"))
    }

    @Test fun recoveryDoesNotTakeOwnershipOfUnmatchedFilesFromAnotherBook() {
        val txt = "Sample.txt"
        val epub = "Sample.epub"
        publish(1, "旧书")
        assertEquals(listOf(txt, epub), export(txt, epub).cleaned)
        val target = destination.resolve(txt)
        val archive = destination.resolve(epub)
        val moved = destination.resolve("旧书.epub")
        assertTrue(target.delete())
        assertTrue(archive.renameTo(moved))
        publish(2, "第二本")
        ExportReceipt(paths, destination, "Sample").copy(paths.output.resolve(txt), target)
        assertTrue(moved.renameTo(archive))
        val old = archive.readBytes()
        assertEquals(listOf(txt, epub), export(txt, epub).failed)
        assertArrayEquals(old, archive.readBytes())
        assertTrue(archive.renameTo(moved))
        target.writeText("读者批注")
        assertEquals(listOf(txt), export(txt).failed)
        assertEquals("读者批注", target.readText())
        target.writeText("第二本")
        assertEquals(listOf(txt), export(txt).cleaned)
    }

    @Test fun pendingReceiptKeepsChapterCoverageWhenTheReplacementWasAlreadyShortened() {
        val txt = "Sample.txt"
        publish(1, "旧书")
        assertEquals(listOf(txt), export(txt).cleaned)
        repo.deleteOutputs(listOf("Sample.epub"))
        val target = destination.resolve(txt)
        assertTrue(target.delete())
        publish(2, "甲", "乙")
        ExportReceipt(paths, destination, "Sample").copy(paths.output.resolve(txt), target)
        repo.deleteOutputs(listOf(txt, "Sample.epub"))
        publish(2, "甲")
        assertEquals(listOf(txt), export(txt).failed)
        assertEquals("甲\n乙", target.readText())
        publish(2, "甲", "修订")
        assertEquals(listOf(txt), export(txt).cleaned)
        assertEquals("甲\n修订", target.readText())
    }

    @Test fun textReceiptKeepsPageCountsByChapterAfterCleanupAndRecovery() {
        val txt = "Sample.txt"
        val options = OutputOptions(images = true)
        val second = "<img src='offline:second'>"
        val third = "<img src='offline:third'>"
        val original = tag + second
        publish(1, original, "第二章")
        assertEquals(listOf(txt), export(txt, options = options).cleaned)
        repo.deleteOutputs(listOf("Sample.epub"))
        publish(1, tag, "第二章$third")
        val result = export(txt, options = options)
        assertEquals(listOf(txt), result.failed)
        assertTrue(result.cleaned.isEmpty())
        assertEquals("$original\n第二章", destination.resolve(txt).readText())

        // A new URL in the same chapter retains its page count. Interrupt after copying.
        repo.deleteOutputs(listOf(txt, "Sample.epub"))
        publish(1, tag + third, "第二章")
        ExportReceipt(paths, destination, "Sample").copy(paths.output.resolve(txt), destination.resolve(txt))
        repo.deleteOutputs(listOf(txt, "Sample.epub"))
        publish(1, tag, "第二章$third")
        assertEquals(listOf(txt), export(txt).failed)
        assertEquals("$tag$third\n第二章", destination.resolve(txt).readText())
        repo.deleteOutputs(listOf(txt, "Sample.epub"))
        publish(1, original, "修订第二章")
        assertEquals(listOf(txt), export(txt, options = options).cleaned)
    }

    @Test fun exportingAnotherFormatDoesNotForgetTheOriginalFormatsPageCounts() {
        val txt = "Sample.txt"
        val epub = "Sample.epub"
        val second = "<img src='offline:second'>"
        publish(1, tag + second, "第二章")
        assertEquals(listOf(txt), export(txt, options = OutputOptions(chapters = true, images = true)).cleaned)
        repo.deleteOutputs(listOf(epub))
        publish(1, tag, "第二章$second")
        for (options in listOf(OutputOptions(chapters = true), OutputOptions(images = true))) {
            assertEquals(listOf(epub), export(epub, options = options).failed)
            assertFalse(destination.resolve(epub).exists())
            assertEquals(tag + second, destination.resolve("逐章目录/Sample/章0.txt").readText())
        }
        assertEquals(listOf(epub), export(epub).cleaned)
        assertEquals(listOf(txt), export(txt).failed)
        assertEquals("$tag$second\n第二章", destination.resolve(txt).readText())
    }

    @Test fun oldReceiptsRecoverPageCountsFromMatchingEpubOrVerifiedParts() {
        val both = OutputOptions(chapters = true, images = true)
        val second = "<img src='offline:second'>"
        for (withEpub in listOf(true, false)) {
            val stem = if (withEpub) "Ebook" else "Parts"
            val txt = "$stem.txt"
            val epub = "$stem.epub"
            publish(1, tag + second, "第二章", stem = stem)
            val options = if (withEpub) OutputOptions(images = true) else both
            assertEquals(listOf(txt, epub), export(txt, epub, options = options).cleaned)
            val receipt = paths.root.resolve(".exports/${FileTools.sha256(destination.canonicalPath + "/" + stem)}.json")
            val record = JsonFiles.readObject(receipt)!!
            record.getJSONArray("groups").getJSONObject(0).remove("image_counts")
            JsonFiles.write(receipt, record)
            if (!withEpub) assertTrue(destination.resolve(epub).delete())
            publish(1, tag, "第二章$second", stem = stem)
            val failed = export(txt, options = options)
            assertEquals(listOf(txt), failed.failed)
            assertTrue(failed.cleaned.isEmpty())
            assertEquals("$tag$second\n第二章", destination.resolve(txt).readText())
            repo.deleteOutputs(listOf(txt, epub))
            publish(1, tag + "<img src='offline:third'>", "第二章", stem = stem)
            assertEquals(listOf(txt), export(txt, options = options).cleaned)
        }
    }

    @Test fun legacyIllustratedTextWithoutPartsOrEpubRequiresAnIdenticalRetry() {
        val second = "<img src='offline:second'>"
        for (images in listOf(false, true)) {
            val stem = if (images) "Pictures" else "Text"
            val txt = "$stem.txt"
            val epub = "$stem.epub"
            val options = OutputOptions(images = images)
            publish(1, tag + second, "第二章", stem = stem)
            assertEquals(listOf(txt), export(txt, options = options).cleaned)
            repo.deleteOutputs(listOf(epub))
            val receipt = paths.root.resolve(".exports/${FileTools.sha256(destination.canonicalPath + "/" + stem)}.json")
            val record = JsonFiles.readObject(receipt)!!
            record.getJSONArray("groups").getJSONObject(0).remove("image_counts")
            JsonFiles.write(receipt, record)
            publish(1, tag, "第二章$second", stem = stem)
            val result = export(txt, options = options)
            assertEquals(listOf(txt), result.failed)
            assertTrue(result.cleaned.isEmpty() && result.optionalCopied.isEmpty())
            assertEquals("$tag$second\n第二章", destination.resolve(txt).readText())
            repo.deleteOutputs(listOf(txt, epub))
            publish(1, tag + second, "第二章", stem = stem)
            assertEquals(listOf(txt), export(txt, options = options).cleaned)
        }
    }

    @Test fun interruptedLastFormatRemovalIsRecoveredOnlyForTheOriginalGeneration() {
        for (matching in listOf(false, true)) {
            publish(1, "one", "two")
            val marker = JsonFiles.readObject(FileTools.publicationInfo(paths.output, "Sample"))!!
            val pending = paths.stateFile(".pending-output-cleanup")
            JsonFiles.write(pending, JSONObject().put("stem", "Sample")
                .put("generation", if (matching) marker.getString("generation") else "other"))
            if (matching) {
                paths.output.resolve("Sample.txt").delete()
                paths.output.resolve("Sample.epub").delete()
            }
            OutputRepository(paths, settings, { false }, {}).close()
            assertEquals(!matching, paths.chapterOutput.resolve("Sample").exists())
            assertFalse(pending.exists())
        }
    }

    @Test fun differentFormatsKeepIndependentChapterRangesAfterCleanupAndRestart() {
        val txt = "Sample.txt"
        val epub = "Sample.epub"
        publish(1, "一", "二")
        assertEquals(listOf(txt), export(txt).cleaned)
        repo.deleteOutputs(listOf(epub))
        publish(1, "一章版")
        assertEquals(listOf(epub), export(epub).cleaned)
        assertEquals(listOf(txt), export(txt).failed)
        assertEquals("一\n二", File(destination, txt).readText())
        repo.deleteOutputs(listOf(txt))
        publish(1, "修订", "二", "三")
        val reopened = OutputRepository(paths, settings, { false }, {})
        val result = reopened.exportToBackend(reopened.select(listOf(txt)).first, emptyList(),
            destination.path, OutputOptions())
        assertEquals(listOf(txt), result.cleaned)
        assertEquals("修订\n二\n三", File(destination, txt).readText())
    }

    @Test fun legacyTextReceiptPreventsAnUnrelatedEpubAndCanStillBeUpgraded() {
        val txt = File(destination, "Sample.txt").apply { writeText("第一版") }
        val receipt = File(paths.root, ".exports/${FileTools.sha256(destination.canonicalPath + "/Sample")}.json")
        JsonFiles.write(receipt, JSONObject().put("book_id", "1").put("ids", org.json.JSONArray(listOf("1")))
            .put("files", JSONObject().put(txt.name, FileTools.sha256(txt.readText()))))
        val old = receipt.readText()
        publish(2, "第一版")
        assertEquals(listOf("Sample.epub"), export("Sample.epub").failed)
        assertEquals(listOf(txt.name), export(txt.name).failed)
        assertFalse(File(destination, "Sample.epub").exists())
        assertEquals(old, receipt.readText())
        repo.deleteOutputs(listOf(txt.name, "Sample.epub"))
        publish(1, "第二版", "新增")
        assertEquals(listOf(txt.name), export(txt.name).cleaned)
        assertEquals("第二版\n新增", txt.readText())
        assertTrue(JsonFiles.readObject(receipt)!!.has("groups"))
    }

    @Test fun independentTextRejectsShorterAndUnrelatedBooksEvenAfterCleanupAndRestart() {
        val target = File(destination, "Sample.txt")
        publish(1, "甲", "乙")
        assertEquals(listOf(target.name), export(target.name).cleaned)
        repo.deleteOutputs(listOf("Sample.epub"))
        for ((id, bodies) in listOf(1L to arrayOf("甲"), 2L to arrayOf("丙", "丁"))) {
            publish(id, *bodies)
            val reopened = OutputRepository(paths, settings, { false }, {})
            val result = reopened.exportToBackend(reopened.select(listOf(target.name)).first,
                emptyList(), destination.path, OutputOptions())
            assertEquals(listOf(target.name), result.failed)
            assertTrue(result.cleaned.isEmpty())
            assertTrue(File(paths.output, target.name).exists())
            assertEquals("甲\n乙", target.readText())
            repo.deleteOutputs(listOf(target.name, "Sample.epub"))
        }
        publish(1, "修订", "乙", "丙")
        assertEquals(listOf(target.name), export(target.name).cleaned)
        assertEquals("修订\n乙\n丙", target.readText())
    }

    @Test fun unknownOrExternallyModifiedTargetOnlyAllowsIdenticalWrites() {
        val target = File(destination, "Sample.txt").apply { writeText("读者批注") }
        publish(1, "初版")
        assertEquals(listOf(target.name), export(target.name).failed)
        assertEquals("读者批注", target.readText())
        target.writeText("初版")
        assertEquals(listOf(target.name), export(target.name).cleaned)
        target.writeText("批注版")
        publish(1, "新版")
        val result = export("Sample.epub", target.name)
        assertEquals(2, result.failed.size)
        assertFalse(File(destination, "Sample.epub").exists())
        assertEquals("批注版", target.readText())
    }

    @Test fun modifiedStandaloneChaptersAndPicturesSurviveAnExportRetry() {
        val options = OutputOptions(chapters = true, images = true)
        publish(1, "初版$tag")
        assertEquals(listOf("Sample.txt"), export("Sample.txt", options = options).cleaned)
        val chapter = File(destination, "逐章目录/Sample/章0.txt").apply { writeText("我的批注") }
        val image = File(destination, "图片/Sample/img_0.png").apply { writeText("手工修图") }
        publish(1, "修订$tag")
        val result = export("Sample.txt", options = options)
        assertEquals(2, result.optionalFailed.size)
        assertTrue(result.cleaned.isEmpty())
        assertTrue(File(paths.output, "Sample.txt").exists())
        assertEquals("我的批注", chapter.readText())
        assertEquals("手工修图", image.readText())
    }

    @Test fun knownMissingImagesAreReportedInZipAndOnlyBlockTheirOwnBooksCleanup() {
        publish(1, "正文$tag<img src='missing.jpg'>")
        publish(2, "纯文字", stem = "Text")
        val options = OutputOptions(images = true)
        val files = repo.select(listOf("Sample.txt", "Sample.epub", "Text.txt")).first
        val expected = listOf("图片/Sample")
        val (zip, missing) = repo.buildArchive(files, options)
        assertEquals(expected, missing)
        ZipFile(zip).use { assertNotNull(it.getEntry("图片/Sample/")) }
        val result = export("Sample.txt", "Sample.epub", "Text.txt", options = options)
        assertEquals(expected, result.optionalMissing)
        assertEquals(listOf("图片/Sample/img_0.png"), result.optionalCopied)
        assertEquals(listOf("Text.txt"), result.cleaned)
        assertEquals(listOf("Sample.txt", "Sample.epub"), result.cleanupFailed)
        repo.deleteOutputs(listOf("Sample.epub"))
        val retry = export("Sample.txt", options = options)
        assertEquals(expected, retry.optionalMissing)
        assertEquals(listOf("Sample.txt"), retry.cleanupFailed)
        val plan = repo.optionalPlan(repo.select(listOf("Sample.txt")).first, options)
        assertEquals(expected, plan.missing)
        assertEquals(1, plan.entries.size)
    }

    @Test fun coveredBodyIdsPermitCorrectionsWithLockedChaptersButNotReplacingTextWithANotice() {
        publish(1, "原文", unavailable = 1)
        publish(1, "修订", "新增", unavailable = 1)
        assertThrows(IllegalStateException::class.java) {
            publish(1, "待审", "新增", "第三章", unavailable = 1, notice = 1L)
        }
        assertEquals("修订\n新增", File(paths.output, "Sample.txt").readText())
    }

    @Test fun unrelatedFilesInTheExportFolderNeverBecomeOwnedByNameAlone() {
        publish(1, "Sample$tag")
        for (file in listOf("Sample.epub", "逐章目录/Sample/章0.txt", "图片/Sample/img_0.png")) {
            val existing = File(destination, file)
            existing.parentFile!!.mkdirs()
            existing.writeText("user content")
        }
        assertEquals(listOf("Sample.epub"), export("Sample.epub").failed)
        val result = export("Sample.txt", options = OutputOptions(true, true))
        assertEquals(setOf("逐章目录/Sample/章0.txt", "图片/Sample/img_0.png"), result.optionalFailed.toSet())
        assertTrue(result.cleaned.isEmpty())
        for (file in result.optionalFailed + "Sample.epub") {
            assertEquals("user content", File(destination, file).readText())
        }
    }

    @Test fun omittedImageUrlsCannotRenumberAndOverwriteTheOnlyExternalPictures() {
        val options = OutputOptions(images = true)
        val previous = "旧版$tag<img src='offline:second'>"
        publish(1, previous)
        assertEquals(listOf("Sample.txt"), export("Sample.txt", options = options).cleaned)
        repo.deleteOutputs(listOf("Sample.epub"))

        publish(1, "新版<img src='offline:second'>")
        val result = export("Sample.txt", options = options)
        assertEquals(listOf("Sample.txt"), result.failed)
        assertTrue(result.cleaned.isEmpty())
        assertTrue(File(paths.output, "Sample.txt").isFile)
        assertEquals(previous, File(destination, "Sample.txt").readText())
        assertArrayEquals(validPng(), File(destination, "图片/Sample/img_0.png").readBytes())
        assertArrayEquals(validPng(), File(destination, "图片/Sample/img_1.png").readBytes())
    }

    @Test fun renamedChaptersAllowIdenticalRetriesOnlyWhileTheMergedDirectoryIsFullyAccountedFor() {
        val options = OutputOptions(chapters = true)
        settings.saveAutoCleanup(false)
        publish(1, "甲", "乙")
        assertEquals(listOf("Sample.txt"), export("Sample.txt", options = options).copied)
        publish(1, "甲修订", "乙", firstTitle = "章0修订")
        assertEquals(listOf("Sample.txt"), export("Sample.txt", options = options).copied)
        val externalParts = File(destination, "逐章目录/Sample")
        assertEquals(3, externalParts.list()!!.size)
        assertEquals(listOf("Sample.txt"), export("Sample.txt", options = options).copied)
        File(externalParts, "章0.txt").writeText("我的旧章批注")
        assertEquals(listOf("Sample.txt"), export("Sample.txt", options = options).failed)
        assertEquals("我的旧章批注", File(externalParts, "章0.txt").readText())
    }

    @Test fun sameCountAndSizeCannotHideSubstitutedChaptersOrDamageOriginalExports() {
        val options = OutputOptions(chapters = true)
        settings.saveAutoCleanup(false)
        publish(1, "甲", "乙")
        val name = "Sample.txt"
        assertEquals(listOf(name), export(name, options = options).copied)
        repo.deleteOutputs(listOf("Sample.epub"))
        settings.saveAutoCleanup(true)
        val second = File(paths.chapterOutput, "Sample/章1.txt")
        val original = File(destination, "逐章目录/Sample/章1.txt")
        val expected = listOf("逐章目录/Sample")
        second.writeText("甲")
        val result = export(name, options = options)
        assertEquals(expected, result.optionalMissing)
        assertTrue(result.cleaned.isEmpty())
        assertEquals("乙", original.readText())
        val files = repo.select(listOf(name)).first
        val (archive, missing) = repo.buildArchive(files, options)
        assertEquals(expected, missing)
        ZipFile(archive).use { assertNull(it.getEntry("逐章目录/Sample/章1.txt")) }
        second.writeText("乙")
        val renamed = File(second.parentFile, "其他.txt")
        assertTrue(second.renameTo(renamed))
        assertEquals(expected, repo.optionalPlan(files, options).missing)
        assertTrue(renamed.renameTo(second))
        val index = BookPublication.partsIndex(paths.output, "Sample")
        val saved = index.readText()
        assertTrue(index.delete())
        assertEquals(expected, repo.optionalPlan(files, options).missing)
        index.writeText("{}")
        assertEquals(expected, repo.optionalPlan(files, options).missing)
        index.writeText(saved)
        assertEquals(listOf(name), export(name, options = options).cleaned)
        assertFalse(index.exists())
    }

    @Test fun missingOrEmptyChapterFilesAreReportedAndOnlyBlockTheirOwnCleanup() {
        publish(1, "甲", "待审", "乙", notice = 2)
        publish(2, "对照组", stem = "Other")
        val options = OutputOptions(chapters = true)
        val names = listOf("Sample.txt", "Sample.epub")
        val selected = repo.select(names).first
        val expected = listOf("逐章目录/Sample")
        val parts = File(paths.chapterOutput, "Sample")
        assertEquals(2, parts.list()!!.size)
        assertTrue(repo.optionalPlan(selected, options).missing.isEmpty())
        val first = File(parts, "章0.txt")
        val second = File(parts, "章2.txt")
        second.writeText("   ")
        val (zip, missing) = repo.buildArchive(selected, options)
        assertEquals(expected, missing)
        ZipFile(zip).use {
            assertNotNull(it.getEntry("逐章目录/Sample/章0.txt"))
            assertNull(it.getEntry("逐章目录/Sample/章2.txt"))
        }
        assertTrue(second.delete())
        assertEquals(expected, repo.optionalPlan(selected, options).missing)
        assertTrue(first.delete())
        val result = export("Sample.txt", "Sample.epub", "Other.txt", options = options)
        assertEquals(expected, result.optionalMissing)
        assertEquals(listOf("Other.txt"), result.cleaned)
        assertEquals(names, result.cleanupFailed)
        assertTrue(selected.all { it.file.isFile })
        repo.deleteOutputs(listOf("Sample.epub"))
        val retry = export("Sample.txt", options = options)
        assertEquals(expected, retry.optionalMissing)
        assertTrue(retry.cleaned.isEmpty())
        first.writeText("甲")
        assertEquals(expected, repo.optionalPlan(selected.take(1), options).missing)
        second.writeText("乙")
        assertEquals(listOf("Sample.txt"), export("Sample.txt", options = options).cleaned)
    }
}

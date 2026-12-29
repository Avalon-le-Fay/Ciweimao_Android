package com.avalon.cwm.backend.export

import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.core.Book
import com.avalon.cwm.backend.core.Chapter
import com.avalon.cwm.backend.core.Division
import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.net.WebContentClient
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BookPublicationTest {
    @get:Rule val temp = TemporaryFolder()

    private fun publishLocal(paths: RuntimePaths, ids: List<Int>, changed: Pair<Int, String>? = null) {
        val chapters = ids.mapIndexed { i, id ->
            Chapter(id.toLong(), "第$id 章 & 示例", content = changed?.takeIf { it.first == i }?.second ?: "正文$id")
        }.toMutableList()
        val book = Book(1, "同名", divisions = mutableListOf(Division(1, "卷", chapters = chapters)))
        BookPublication.write(paths, "同名") { text, epub, parts, _ ->
            val names = mutableSetOf<String>()
            text.bufferedWriter().use { out ->
                for (chapter in chapters) {
                    out.append(chapter.title).append("\n\n").append(chapter.content).append("\n\n")
                    val file = FileTools.uniqueChapterName(FileTools.sanitizeName(chapter.title), names)
                    File(parts, "$file.txt").writeText(chapter.content)
                }
            }
            EpubWriter(WebContentClient()).write(book, epub)
        }
    }

    @Test fun deduplicatingRepeatedChaptersOrVolumesRequiresMatchingOriginalBodies() {
        for (ids in listOf(listOf(1, 1, 2), listOf(1, 2, 1, 2), listOf(1, 1, 2, 1, 1, 2))) {
            val paths = RuntimePaths(temp.newFolder())
            publishLocal(paths, ids)
            // Legacy records used the EPUB itself as the source of the chapter index.
            assertTrue(FileTools.publicationInfo(paths.output, "同名").delete())
            assertTrue(EpubChapters.index(paths.output, "同名").delete())
            val old = File(paths.output, "同名.txt").readText()
            assertThrows(IllegalStateException::class.java) { publishLocal(paths, listOf(1, 3)) }
            assertThrows(IllegalStateException::class.java) { publishLocal(paths, listOf(1, 2), 0 to "不同") }
            assertEquals(old, File(paths.output, "同名.txt").readText())
            publishLocal(paths, listOf(1, 2))
            assertEquals(2, EpubChapters.local(paths.output, "同名")!!.count)
            assertEquals(2, File(paths.chapterOutput, "同名").list()!!.size)
        }
    }

    @Test fun conflictingRepeatedBodiesAndAdditionalTextCannotBeDeduplicated() {
        for (conflict in listOf("body", "text", "part")) {
            val paths = RuntimePaths(temp.newFolder())
            publishLocal(paths, listOf(1, 1, 2), if (conflict == "body") 1 to "另一个版本" else null)
            if (conflict == "text") File(paths.output, "同名.txt").appendText("额外正文")
            if (conflict == "part") File(paths.chapterOutput, "同名").listFiles()!!.first().appendText("额外正文")
            val old = File(paths.output, "同名.txt").readText()
            assertThrows(IllegalStateException::class.java) { publishLocal(paths, listOf(1, 2)) }
            assertThrows(IllegalStateException::class.java) { publishLocal(paths, listOf(1, 2, 3)) }
            assertEquals(old, File(paths.output, "同名.txt").readText())
        }
    }

    @Test fun sameChapterCountCannotHideMissingBodiesOrDifferentBook() {
        val paths = RuntimePaths(temp.newFolder())
        val writer = EpubWriter(WebContentClient())
        fun publish(id: Long, vararg ids: Long, notice: Long? = null) {
            val chapters = ids.map { Chapter(it, "第${it}章", content = "正文", pendingNotice = it == notice) }
            val book = Book(id, "同名", divisions = mutableListOf(Division(1, "卷", chapters = chapters.toMutableList())))
            BookPublication.write(paths, "同名") { text, epub, parts, _ ->
                text.writeText(ids.joinToString())
                for (ch in chapters.filterNot { it.pendingNotice }) File(parts, "${ch.id}.txt").writeText(ch.content)
                writer.write(book, epub, null)
            }
        }
        publish(1, 10, 11, 12, notice = 12)
        val old = File(paths.output, "同名.epub")
        val index = requireNotNull(EpubChapters.read(old))
        assertEquals(setOf("10", "11"), index.ids)
        assertThrows(IllegalStateException::class.java) { index.checkReplacement("2", index.ids) }
        assertTrue(File(paths.chapterOutput, "同名/11.txt").delete())
        assertThrows(IllegalStateException::class.java) { publish(1, 10) }
        assertThrows(IllegalStateException::class.java) { publish(1, 10, 12) }
        assertThrows(IllegalStateException::class.java) { publish(1, 10, 11, 12, notice = 11) }
        assertThrows(IllegalStateException::class.java) { publish(2, 10, 11) }
        assertEquals("10, 11, 12", File(paths.output, "同名.txt").readText())
        publish(1, 10, 11)
        publish(1, 10, 11, 12)
        assertEquals(3, EpubChapters.read(old)?.ids?.size)
    }

    @Test fun legacyChapterBodiesMustBeCoveredEvenWhenCountIsUnchanged() {
        val paths = RuntimePaths(temp.newFolder())
        fun entries(vararg ids: Int, legacy: Boolean = false) = buildMap {
            put("OEBPS/content.opf", "<dc:identifier>ciweimao_123_abc</dc:identifier>")
            ids.forEachIndexed { i, id ->
                val suffix = if (legacy) "" else "_b123_c$id"
                put("OEBPS/chapters/chapter_${i + 1}$suffix.xhtml", "<body><h1>第$id 章</h1><p>正文$id</p></body>")
            }
        }
        publishEntries(paths, "original", entries(1, 2, legacy = true))
        for (ids in listOf(intArrayOf(1, 3), intArrayOf(1, 3, 4), intArrayOf(2, 1))) {
            assertThrows(IllegalStateException::class.java) {
                publishEntries(paths, "lost", entries(*ids))
            }
            assertEquals("original", paths.output.resolve("示例.txt").readText())
        }
        publishEntries(paths, "append", entries(1, 2, 3))
        assertEquals("append", paths.output.resolve("示例.txt").readText())
    }

    @Test fun legacyEpubStillProtectsBookNumberAndChapterCount() {
        val paths = RuntimePaths(temp.newFolder())
        publishEntries(paths, "v1", mapOf(
            "OEBPS/chapters/chapter_1.xhtml" to "甲", "OEBPS/chapters/chapter_2.xhtml" to "乙",
            "OEBPS/chapters/chapter_3.xhtml" to "<body><h1>第三章</h1><p>本章节内容未审核通过</p></body>",
            "OEBPS/content.opf" to "<dc:identifier>ciweimao_00123_abc</dc:identifier>",
        ))
        val old = requireNotNull(EpubChapters.read(File(paths.output, "示例.epub")))
        assertThrows(IllegalStateException::class.java) { old.checkReplacement("123", setOf("10")) }
        assertThrows(IllegalStateException::class.java) { old.checkReplacement("456", setOf("10", "11")) }
        old.checkReplacement("123", setOf("10", "11"))
        old.checkReplacement(old)
    }

    @Test fun failedImageRequestsCannotStripIllustrationsOrCoverFromAnExistingEpub() {
        val paths = RuntimePaths(temp.newFolder())
        fun publish(version: String, missing: Int, coverMissing: Boolean, illustration: String?) {
            val result = EpubWriter.Result(1, if (illustration == null) 0 else 1, missing, coverMissing)
            BookPublication.write(paths, "示例", epubResult = { result }) { txt, epub, _, images ->
                txt.writeText(version)
                java.util.zip.ZipOutputStream(epub.outputStream()).use { zip ->
                    fun entry(name: String, text: String) {
                        zip.putNextEntry(java.util.zip.ZipEntry("OEBPS/images/$name.jpg"))
                        zip.write(text.toByteArray())
                        zip.closeEntry()
                    }
                    if (!coverMissing) entry("cover", "cover")
                    if (illustration != null) {
                        entry("img_$version", illustration)
                        File(images, "img.jpg").writeText(illustration)
                    }
                }
            }
        }
        publish("1", 1, true, null)
        publish("2", 0, false, "图")
        assertThrows(IllegalStateException::class.java) { publish("3", 1, false, null) }
        assertThrows(IllegalStateException::class.java) { publish("4", 1, false, "新图") }
        assertThrows(IllegalStateException::class.java) { publish("5", 0, true, "图") }
        assertEquals("2", File(paths.output, "示例.txt").readText())
        assertEquals("图", File(paths.imageCache, "示例/img.jpg").readText())
        publish("6", 1, false, "图")
        assertEquals("6", File(paths.output, "示例.txt").readText())
    }

    private fun publishEntries(
        paths: RuntimePaths,
        version: String,
        entries: Map<String, String>,
        missing: Int = 0,
        missingCover: Boolean = false,
    ) {
        val result = EpubWriter.Result(1, entries.size, missing, missingCover)
        BookPublication.write(paths, "示例", epubResult = { result }) { txt, epub, _, _ ->
            txt.writeText(version)
            java.util.zip.ZipOutputStream(epub.outputStream()).use { zip ->
                for ((path, data) in entries) {
                    zip.putNextEntry(java.util.zip.ZipEntry(path))
                    zip.write(data.toByteArray())
                    zip.closeEntry()
                }
            }
        }
    }

    @Test fun losingOneOfTwoEqualImagesIsStillDataLoss() {
        val paths = RuntimePaths(temp.newFolder())
        val first = "OEBPS/images/img_0.png" to "同图"
        val second = "OEBPS/images/img_1.png" to "同图"
        publishEntries(paths, "old", mapOf(first, second))
        assertThrows(IllegalStateException::class.java) {
            publishEntries(paths, "lost", mapOf(first), missing = 1)
        }
        assertEquals("old", File(paths.output, "示例.txt").readText())
        publishEntries(paths, "renumbered", mapOf(first, "OEBPS/images/img_2.png" to "同图"), missing = 1)
        assertEquals("renumbered", File(paths.output, "示例.txt").readText())
    }

    @Test fun protectsLegacyEbooklibCoverAndIllustrationsWithoutCountingCoverPages() {
        val paths = RuntimePaths(temp.newFolder())
        val legacy = mapOf(
            "EPUB/cover.xhtml" to "page",
            "EPUB/cover.jpg" to "旧封面",
            "EPUB/images/3f517cbe1d444e5fa04ce973918cbee8.png" to "甲",
            "EPUB/images/img_0.png" to "乙",
        )
        publishEntries(paths, "old", legacy)
        val images = mapOf("OEBPS/images/img_0.png" to "甲", "OEBPS/images/img_1.png" to "乙")
        assertThrows(IllegalStateException::class.java) {
            publishEntries(paths, "lost cover", images, missingCover = true)
        }
        val updated = images + ("OEBPS/images/cover.png" to "新封面")
        for (path in images.keys) {
            assertThrows(IllegalStateException::class.java) {
                publishEntries(paths, "lost image", updated - path, missing = 1)
            }
        }
        assertEquals("old", File(paths.output, "示例.txt").readText())
        publishEntries(paths, "migrated", updated, missing = 1)
        assertThrows(IllegalStateException::class.java) { publishEntries(paths, "no cover URL", images) }
        assertThrows(IllegalStateException::class.java) {
            publishEntries(paths, "no image URLs", mapOf("OEBPS/images/cover.png" to "新封面"))
        }
        val pageOnly = RuntimePaths(temp.newFolder())
        publishEntries(pageOnly, "page only", mapOf("EPUB/cover.xhtml" to "page"))
        publishEntries(pageOnly, "no old cover", images, missingCover = true)
        assertEquals("no old cover", File(pageOnly.output, "示例.txt").readText())
    }

    @Test fun unavailableChaptersCannotReplaceEarlierTextButSerialsCanGrow() {
        val paths = RuntimePaths(temp.newFolder())
        val images = File(paths.imageCache, "示例").apply { mkdir() }
        fun publish(version: String, vararg chapters: String) {
            BookPublication.write(paths, "示例", unavailable = { 1 }) { txt, epub, parts, stagedImages ->
                txt.writeText(version)
                epub.writeText(version)
                chapters.forEachIndexed { i, body -> File(parts, "$i.txt").writeText(body) }
                File(stagedImages, "img.jpg").writeText(version)
                File(stagedImages.parentFile, ".示例.urlmap.json").writeText(version)
            }
        }
        publish("first", "甲")
        publish("updated", "甲", "乙")
        assertThrows(IllegalStateException::class.java) { publish("partial", "甲") }
        assertThrows(IllegalStateException::class.java) { publish("shifted", "乙", "丙") }
        assertEquals("updated", File(paths.output, "示例.txt").readText())
        assertEquals("updated", File(paths.output, "示例.epub").readText())
        assertEquals("updated", File(images, "img.jpg").readText())
        assertEquals("updated", File(images.parentFile, ".示例.urlmap.json").readText())
        assertEquals("乙", File(paths.chapterOutput, "示例/1.txt").readText())
        assertTrue(File(paths.chapterOutput, "示例").deleteRecursively())
        assertThrows(IllegalStateException::class.java) { publish("unverifiable", "甲") }
        assertEquals("updated", File(paths.output, "示例.txt").readText())
    }

    @Test fun stoppingDuringEpubGenerationCannotPublishOverAnExistingBook() {
        val paths = RuntimePaths(temp.newFolder())
        var active = true
        val original = File(paths.output, "示例.txt").apply { writeText("previous") }
        assertThrows(IllegalStateException::class.java) {
            BookPublication.write(paths, "示例", checkActive = { check(active) }) { txt, epub, _, _ ->
                txt.writeText("replacement")
                epub.writeText("epub")
                active = false
            }
        }
        assertEquals("previous", original.readText())
        assertFalse(File(paths.output, "示例.epub").exists())
    }

    @Test fun concurrentGeneratorsReadTheMapAndImagesFromOnePublication() {
        val paths = RuntimePaths(temp.newFolder())
        val pool = Executors.newFixedThreadPool(3)
        val firstEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        fun publish(name: String, value: String, beforeWrite: () -> Unit = {}) {
            BookPublication.write(paths, name) { text, epub, _, images ->
                beforeWrite()
                text.writeText(value)
                epub.writeText(value)
                File(images, "img_0.jpg").writeText(value)
                File(images.parentFile, ".$name.urlmap.json").writeText(value)
            }
        }
        try {
            val first = pool.submit {
                publish("A", "first") {
                    firstEntered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                }
            }
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
            val second = pool.submit {
                secondStarted.countDown()
                publish("A", "second") {
                    secondEntered.countDown()
                    assertEquals("first", File(paths.imageCache, ".A.urlmap.json").readText())
                    assertEquals("first", File(paths.imageCache, "A/img_0.jpg").readText())
                }
            }
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
            pool.submit { publish("B", "other") }.get(5, TimeUnit.SECONDS)
            assertFalse(secondEntered.await(150, TimeUnit.MILLISECONDS))
            release.countDown()
            first.get(5, TimeUnit.SECONDS)
            second.get(5, TimeUnit.SECONDS)
            assertEquals("second", File(paths.imageCache, "A/img_0.jpg").readText())
            assertEquals("other", File(paths.imageCache, "B/img_0.jpg").readText())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun legacyRecommendationsAndProseLabelsRequireMatchingPartsAndRenderedContent() {
        val paths = RuntimePaths(temp.newFolder())
        val recommendation = """<Book {"book_name":"我的书","book_id":"123"}>"""
        val originals = listOf("<span style='color:red'>红字</span>", "正文\n——作者的话——\n$recommendation",
            "状态<NPC>\n<img src='page'>\n尾段",
            "状态<NPC>台词</NPC>和<npc>\n<img src='page'>",
            "正文<a href='link'>链接</a><sup>2</sup><del>修订</del>")
        val image = """<img src="../images/page.png" />"""
        val old = listOf("<p>&lt;span style='color:red'&gt;红字&lt;/span&gt;</p>",
            "<p>正文</p><p>——作者的话——</p><p>$recommendation</p>".replace(recommendation,
                recommendation.replace("<", "&lt;").replace(">", "&gt;")),
            "状态<npc>$image 尾段</npc>",
            "状态<npc>  台词 </npc> 和  <npc>  $image </npc>",
            "<p>正文&lt;a href=&apos;link&apos;&gt;链接&lt;/a&gt;&lt;sup&gt;2&lt;/sup&gt;&lt;del&gt;修订&lt;/del&gt;</p>")
        val updated = listOf("<p>红字</p>", "<p>正文</p><p>——作者的话——</p><p>此为作者推书，书名：我的书，ID：123</p>",
            "<p>状态&lt;NPC&gt;</p>$image<p>尾段</p>",
            "<p>状态&lt;NPC&gt;台词&lt;/NPC&gt;和&lt;npc&gt;</p>$image",
            "<p>正文链接<sup>2</sup></p><del>修订</del>", "<p>新增</p>")
        fun publish(bodies: List<String>, first: String = originals.first()) {
            BookPublication.write(paths, "示例") { txt, epub, parts, _ ->
                txt.writeText(bodies.joinToString())
                java.util.zip.ZipOutputStream(epub.outputStream()).use { zip ->
                    zip.putNextEntry(java.util.zip.ZipEntry("OEBPS/images/page.png"))
                    zip.write("image".toByteArray())
                    bodies.forEachIndexed { i, body ->
                        val suffix = if (bodies === old) "" else "_b10_c" + (i + 1)
                        zip.putNextEntry(java.util.zip.ZipEntry("OEBPS/chapters/chapter_$i$suffix.xhtml"))
                        zip.write("<body><h1>章$i</h1>$body</body>".toByteArray())
                        parts.resolve("章$i.txt").writeText(if (i == 0) first else originals.getOrElse(i) { "新增" })
                    }
                }
            }
        }
        publish(old)
        assertThrows(IllegalStateException::class.java) { publish(updated, "红字") }
        assertThrows(IllegalStateException::class.java) { publish(updated.map { it.replace("123", "456") }) }
        assertThrows(IllegalStateException::class.java) { publish(updated.map { it.replace("&lt;NPC&gt;", "") }) }
        assertThrows(IllegalStateException::class.java) { publish(updated.map { it.replace("&lt;/NPC&gt;", "") }) }
        assertThrows(IllegalStateException::class.java) { publish(updated.map { it.replace("修订", "") }) }
        assertEquals(old.joinToString(), paths.output.resolve("示例.txt").readText())
        publish(updated)
        assertEquals(updated.joinToString(), paths.output.resolve("示例.txt").readText())
    }

    @Test fun legacyLayoutMayChangeWithoutLosingSwappingOrMovingAnIllustration() {
        val paths = RuntimePaths(temp.newFolder())
        fun entries(body: String, asset: String, old: Boolean = false): Map<String, String> {
            val name = if (old) "chapter_1" else "chapter_1_b10_c1"
            return mapOf(
                "OEBPS/content.opf" to "<dc:identifier>ciweimao_10_a</dc:identifier>",
                "OEBPS/chapters/$name.xhtml" to "<body><h1>第一章</h1>$body</body>",
                "OEBPS/images/page.png" to asset,
            )
        }
        val image = """<img src="../images/page.png" alt="插图" />"""
        val same = "<p>首段</p>$image<p>尾段</p>"
        publishEntries(paths, "old", entries("　　首段\n　　$image\n　　尾段", "original", true))
        for (attempt in listOf(entries(same, "different"), entries("$image<p>首段</p><p>尾段</p>", "original"),
            entries("<p>首段</p>$image", "original"), entries("<p>首段</p><p>尾段</p>", "original"))) {
            assertThrows(IllegalStateException::class.java) { publishEntries(paths, "loss", attempt) }
        }
        assertEquals("old", paths.output.resolve("示例.txt").readText())
        publishEntries(paths, "new", entries(same, "original"))
        assertEquals("new", paths.output.resolve("示例.txt").readText())
    }

    @Test fun legacyPureImageIndentationDoesNotChangeThePageIdentity() {
        val paths = RuntimePaths(temp.newFolder())
        val image = """<img src="../images/page.png" alt="插图" />"""
        fun entries(suffix: String, indent: String, page: String) = mapOf(
            "OEBPS/content.opf" to "<dc:identifier>ciweimao_10_a</dc:identifier>",
            "OEBPS/chapters/chapter_1$suffix.xhtml" to "<body><h1>第一章</h1>$indent$image</body>",
            "OEBPS/images/page.png" to page,
        )
        publishEntries(paths, "old", entries("", "　　", "original"))
        assertThrows(IllegalStateException::class.java) {
            publishEntries(paths, "new", entries("_b10_c1", "", "changed"))
        }
        publishEntries(paths, "new", entries("_b10_c1", "", "original"))
        assertEquals("new", paths.output.resolve("示例.txt").readText())
    }
}

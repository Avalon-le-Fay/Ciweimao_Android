package com.avalon.cwm.backend.export

import com.avalon.cwm.backend.core.Book
import com.avalon.cwm.backend.core.Chapter
import com.avalon.cwm.backend.core.Division
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.net.WebContentClient
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.zip.ZipFile

class EpubImageTest {
    @get:Rule val temp = TemporaryFolder()
    private val image = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
    )

    private fun sample(body: String) = Book(1, "样书", divisions = mutableListOf(
        Division(1, "卷", chapters = mutableListOf(Chapter(2, "第一章", content = body))),
    ))

    private fun chapter(zip: ZipFile): String =
        zip.getInputStream(zip.getEntry("OEBPS/chapters/chapter_1_b1_c2.xhtml"))
            .bufferedReader().use { it.readText() }

    @Test fun encodedLiteralsRemainVisibleAndEntitiesAreDecodedOnlyOnce() {
        val epub = temp.newFile("entities.epub")
        val content = "A &amp; B\n示例 &lt;br&gt; 和 &lt;b&gt;\n&amp;lt; 字面量"
        EpubWriter(WebContentClient()).write(sample(content), epub)
        ZipFile(epub).use { zip ->
            val xml = chapter(zip)
            assertTrue(xml, xml.contains("<p>A &amp; B</p>"))
            assertTrue(xml, xml.contains("<p>示例 &lt;br&gt; 和 &lt;b&gt;</p>"))
            assertTrue(xml, xml.contains("<p>&amp;lt; 字面量</p>"))
        }
    }

    @Test fun preservesParagraphsAroundAnImageAndInsideExistingBlocks() {
        val cache = temp.newFolder("images")
        val url = "https://example.invalid/1.png"
        File(cache, "previous.png").writeBytes(image)
        JsonFiles.write(File(cache.parentFile, ".images.urlmap.json"), JSONObject().put(url, "previous.png"))
        val epub = temp.newFile("test.epub")
        val content = "第一段\n第二段 &amp;\n<img src='$url'>\n第三段<p>第四段\n第五段</p>"
        val result = EpubWriter(WebContentClient()).write(sample(content), epub, cache)
        assertEquals(1, result.images)
        assertEquals(0, result.missingImages)
        ZipFile(epub).use { zip ->
            val html = chapter(zip)
            assertTrue(html, html.contains("<p>第一段</p><p>第二段 &amp;</p><img"))
            assertTrue(html, html.contains("<p>第三段</p><p>第四段<br"))
            assertTrue(html, html.contains("第五段</p>"))
            val saved = zip.getInputStream(zip.getEntry("OEBPS/images/img_0.png")).use { it.readBytes() }
            assertArrayEquals(image, saved)
        }
    }

    @Test fun missingImageShowsANoticeAndNeverEscapesTheOriginalTag() {
        val epub = temp.newFile("test.epub")
        val content = "第一段\n<img src='lost.jpg'>\n最后一段"
        val result = EpubWriter(WebContentClient()).write(sample(content), epub)
        assertEquals(1, result.missingImages)
        ZipFile(epub).use { zip ->
            val html = chapter(zip)
            assertTrue(html, html.contains("<p>第一段</p><p>【插图暂缺】</p><p>最后一段</p>"))
            assertFalse(html.contains("lost.jpg"))
            assertFalse(html.contains("&lt;img"))
        }
        assertEquals(setOf("illustrations"), EpubChapters.read(epub)!!.missingImages)
    }

    @Test fun writesIllustrationsInSourceOrderAcrossBatchesAndRemovesTemporaryFiles() {
        val cache = temp.newFolder("old")
        val urls = List(9) { "https://example.invalid/$it.png" }
        val mapping = JSONObject()
        urls.forEachIndexed { i, url ->
            val name = "file-${8 - i}.png"
            mapping.put(url, name)
            File(cache, name).writeBytes(image)
        }
        JsonFiles.write(File(cache.parentFile, ".old.urlmap.json"), mapping)
        val epub = temp.newFile("many.epub")
        val content = (urls + urls.first()).joinToString("\n") { "<img src='$it'>" }
        val result = EpubWriter(WebContentClient()).write(sample(content), epub, previousImages = cache)
        assertEquals(9, result.images)
        ZipFile(epub).use { zip ->
            val html = chapter(zip)
            val files = Regex("""images/img_(\d+)\.png""").findAll(html).map { it.groupValues[1].toInt() }
            assertEquals((0..8).toList() + 0, files.toList())
            assertEquals(9, zip.entries().asSequence().count { it.name.startsWith("OEBPS/images/") })
        }
        assertTrue(epub.parentFile!!.listFiles()!!.none { it.name.startsWith(".epub-images-") })
    }

    @Test fun cancellationDuringStagingLeavesThePreviousEpubIntact() {
        val epub = temp.newFile("cancel.epub").apply { writeText("old") }
        val cache = temp.newFolder("old")
        val names = List(6) { "https://example.invalid/$it.png" }
        val map = JSONObject()
        names.forEachIndexed { index, name ->
            File(cache, "$index.png").writeBytes(image)
            map.put(name, "$index.png")
        }
        JsonFiles.write(File(cache.parentFile, ".old.urlmap.json"), map)
        val content = names.joinToString("\n") { "<img src='$it'>" }
        val writer = EpubWriter(WebContentClient())
        assertThrows(IllegalStateException::class.java) {
            writer.write(sample(content), epub, previousImages = cache, checkActive = {
                val staged = epub.parentFile!!.listFiles()!!.firstOrNull { it.name.startsWith(".epub-images-") }
                check(staged?.list().isNullOrEmpty()) { "stop after one batch" }
            })
        }
        assertEquals("old", epub.readText())
        assertTrue(epub.parentFile!!.listFiles()!!.none { it.name.startsWith(".epub-images-") })
    }

    @Test fun xmlReadersSeeLiteralGameLabelsAndValidMetadata() {
        val epub = temp.newFile("labels.epub")
        val book = sample("你获得了<NPC>称号。\n状态<HP:100>，继续。\nA\u000cB\n" +
            "<p bad:100='x'>标记<b>加粗</b><br>表情😊</p>\n" +
            """<Book {"book_name":"<NPC>外传","book_id":"9"}>""")
        book.name = "测试\u000c书"
        book.author = "作\u0001者"
        val chapter = book.divisions.single().chapters.single()
        book.divisions.single().chapters[0] = chapter.copy(title = "第一\uFFFF章")
        EpubWriter(WebContentClient()).write(book, epub)
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder()
        ZipFile(epub).use { zip ->
            val documents = zip.entries().asSequence()
                .filter { it.name.substringAfterLast('.') in setOf("xhtml", "opf", "xml", "ncx") }
                .associate { entry ->
                    entry.name to zip.getInputStream(entry).use { parser.parse(it).documentElement.textContent }
                }
            val text = documents.getValue("OEBPS/chapters/chapter_1_b1_c2.xhtml")
            for (part in listOf("你获得了<NPC>称号。", "状态<HP:100>，继续。", "AB", "标记加粗", "😊", "<NPC>外传")) {
                assertTrue(text, text.contains(part))
            }
            assertTrue(documents.getValue("OEBPS/nav.xhtml").contains("第一章"))
            assertTrue(documents.getValue("OEBPS/content.opf").contains("作者"))
            assertTrue(documents.getValue("OEBPS/toc.ncx").contains("测试书"))
        }
    }
}

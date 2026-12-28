package com.avalon.cwm.backend.export

import com.avalon.cwm.backend.core.Book
import com.avalon.cwm.backend.core.Chapter
import com.avalon.cwm.backend.core.Division
import com.avalon.cwm.backend.net.WebContentClient
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 导出的 EPUB 必须带卷名：每卷一个标题页（spine 里排在该卷正文前），
 * 目录（nav + ncx）按卷嵌套；没有卷名的分组不能生成空标题页。
 */
class EpubVolumeTest {
    private fun book(): Book {
        val book = Book(id = 100454912, name = "测试书", author = "作者")
        var id = 1L
        fun division(title: String, vararg chapterTitles: String) {
            val division = Division(id = book.divisions.size.toLong() + 1, title = title)
            chapterTitles.forEach { chapterTitle ->
                division.chapters.add(
                    Chapter(
                        id = id++,
                        title = chapterTitle,
                        content = "　　${chapterTitle}的正文。",
                    ),
                )
            }
            book.divisions.add(division)
        }
        division(
            "金与红的圆舞，与触及繁星之人",
            "第一章 遐蝶的夏宁初体验",
            "第二章 夏宁医生的按摩侍奉",
        )
        division("", "无卷名章节")
        division("剑骑，君主，与往昔的涟漪", "第一章 昔涯")
        return book
    }

    @Test
    fun volumesBecomeTitlePagesOrderedBeforeTheirChapters() {
        val root = File(System.getProperty("java.io.tmpdir"), "cwm-epub-volume-${System.nanoTime()}")
        root.mkdirs()
        try {
            val target = File(root, "book.epub")
            EpubWriter(WebContentClient()).write(book(), target, null)
            val zip = ZipFile(target)
            try {
                val names = zip.entries().toList().map { it.name }
                assertTrue(names.contains("OEBPS/chapters/volume_1.xhtml"))
                assertTrue(names.contains("OEBPS/chapters/volume_2.xhtml"))
                assertFalse(names.any { it.contains("volume_3") })

                val volumeOne = zip.getInputStream(zip.getEntry("OEBPS/chapters/volume_1.xhtml"))
                    .bufferedReader(Charsets.UTF_8).readText()
                val volumeTwo = zip.getInputStream(zip.getEntry("OEBPS/chapters/volume_2.xhtml"))
                    .bufferedReader(Charsets.UTF_8).readText()
                assertTrue(volumeOne.contains("金与红的圆舞，与触及繁星之人"))
                assertTrue(volumeTwo.contains("剑骑，君主，与往昔的涟漪"))

                val nav = zip.getInputStream(zip.getEntry("OEBPS/nav.xhtml"))
                    .bufferedReader(Charsets.UTF_8).readText()
                assertTrue(
                    nav.contains(
                        "<a href=\"chapters/volume_1.xhtml\">金与红的圆舞，与触及繁星之人</a><ol>",
                    ),
                )
                assertTrue(
                    nav.contains(
                        "<a href=\"chapters/volume_2.xhtml\">剑骑，君主，与往昔的涟漪</a><ol>",
                    ),
                )

                val opf = zip.getInputStream(zip.getEntry("OEBPS/content.opf"))
                    .bufferedReader(Charsets.UTF_8).readText()
                val spine = Regex("<spine[^>]*>(.*?)</spine>", RegexOption.DOT_MATCHES_ALL)
                    .find(opf)!!.groupValues[1]
                assertEquals(
                    listOf("volume_1", "chapter_1", "chapter_2", "chapter_3", "volume_2", "chapter_4"),
                    Regex("idref=\"([^\"]+)\"").findAll(spine).map { it.groupValues[1] }.toList(),
                )

                val ncx = zip.getInputStream(zip.getEntry("OEBPS/toc.ncx"))
                    .bufferedReader(Charsets.UTF_8).readText()
                assertEquals(
                    (1..6).toList(),
                    Regex("playOrder=\"(\\d+)\"").findAll(ncx).map { it.groupValues[1].toInt() }.toList(),
                )
            } finally {
                zip.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }
}

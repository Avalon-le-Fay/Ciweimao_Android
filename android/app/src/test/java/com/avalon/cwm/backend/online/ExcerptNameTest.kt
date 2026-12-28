package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.core.ChapterAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure JVM regression for the "_节选起-止" output name.
 *
 * The picker shows the number printed in the chapter title, so that number is
 * what a reader expects to see in the finished file name. The TOC sequence is
 * only a positional index and drifts from the printed numbering whenever a book
 * carries front matter or skips a number — that drift is exactly how a 138–152
 * selection came out as "节选141-155".
 */
class ExcerptNameTest {
    private fun chapter(sequence: Int, title: String) = OrderedOnlineChapter(
        sequence = sequence,
        divisionName = "卷",
        chapterId = "id-$sequence",
        fallbackTitle = title,
        access = ChapterAccess.LOCKED,
    )

    @Test fun sparseSelectionsWithTheSameEndpointsHaveSeparateNames() {
        val chapters = (1..4).map { chapter(it, "$it.标题").copy(chapterId = (9 + it).toString()) }
        assertEquals("", excerptSuffix(chapters))
        assertEquals("-38cc318141", excerptSuffix(listOf(chapters[0], chapters[2])))
        val first = excerptSuffix(listOf(chapters[0], chapters[1], chapters[3]))
        val second = excerptSuffix(listOf(chapters[0], chapters[2], chapters[3]))
        org.junit.Assert.assertNotEquals(first, second)
    }

    @Test fun ambiguousContiguousExcerptsHaveSeparateNames() {
        val catalog = listOf(chapter(1, "序言"), chapter(2, "第一章"), chapter(3, "第二章"), chapter(4, "后记"))
        val range = catalog.subList(1, 3)
        val variants = listOf(catalog, catalog.take(3), catalog.drop(1), range)
        assertEquals(setOf("1-2"), variants.map(::excerptSpan).toSet())
        assertEquals(4, variants.map { excerptSuffix(it, catalog) }.toSet().size)
        assertEquals("", excerptSuffix(range, catalog))
        // An index selection "1-2" starts at the preface and must not overwrite the printed "1-2".
        org.junit.Assert.assertNotEquals("", excerptSuffix(catalog.take(2), catalog, byIndex = true))
        val repeated = range + listOf(chapter(4, "第一章"), chapter(5, "第二章"))
        org.junit.Assert.assertNotEquals(excerptSuffix(range, repeated), excerptSuffix(repeated.takeLast(2), repeated))
    }

    @Test fun simpleContiguousSelectionsKeepExistingNames() {
        val catalog = (1..8).map { chapter(it, "第${it}章") }
        assertEquals("", excerptSuffix(catalog.subList(2, 7), catalog))
        assertEquals("", excerptSuffix(catalog.subList(2, 7), catalog, byIndex = true))
        val unnumbered = listOf(chapter(1, "序言"), chapter(2, "后记"))
        assertEquals("", excerptSuffix(unnumbered))
    }

    @Test fun dottedArabicTitlesWinOverThePositionalIndex() {
        // Positional 141..155 but printed 138..152 — the reported bug.
        val selected = (0..14).map { offset ->
            chapter(sequence = 141 + offset, title = "${138 + offset}.所谓的半身")
        }
        assertEquals("138-152", excerptSpan(selected))
    }

    /**
     * The exact titles from the reported book, with the positional index the
     * TOC actually had (141..155). The printed numbering is 138..152, so the
     * finished file must be named 节选138-152 — it used to come out as 141-155.
     */
    @Test fun realBookTitlesProduceThePrintedRange() {
        val selected = listOf(
            chapter(sequence = 141, title = "138.所谓的半身"),
            chapter(sequence = 142, title = "139.吹奏部和家"),
            chapter(sequence = 143, title = "140.你希望我……怎么回答你呢？"),
            chapter(sequence = 144, title = "141.先进来喝杯茶吧"),
            chapter(sequence = 145, title = "142.只觉有趣"),
            chapter(sequence = 146, title = "143.你有时候……真的很烦啊"),
            chapter(sequence = 147, title = "144.莫名其妙的……兴奋"),
            chapter(sequence = 148, title = "145.将生命，掌握在手里的感觉"),
            chapter(sequence = 149, title = "146.差一点"),
            chapter(sequence = 150, title = "147.围巾"),
            chapter(sequence = 151, title = "148.灯主人"),
            chapter(sequence = 152, title = "149.灯的笔记本"),
            chapter(sequence = 153, title = "150.泳池"),
            chapter(sequence = 154, title = "151.脑内小剧场"),
            chapter(sequence = 155, title = "152.玩具？"),
        )
        assertEquals("138-152", excerptSpan(selected))
    }

    @Test fun chineseChapterNumbersAreParsed() {
        val selected = listOf(
            chapter(1, "第一百三十八章：所谓的半身"),
            chapter(2, "第一百五十二章：玩具？"),
        )
        assertEquals("138-152", excerptSpan(selected))
    }

    @Test fun positionalChineseDigitsStayDistinctFromDecimalUnits() {
        assertEquals(102, titleChapterNumber("第一〇二章"))
        assertEquals(102, titleChapterNumber("第一零二章"))
        assertEquals(201, titleChapterNumber("第二〇一回"))
        assertEquals(123, titleChapterNumber("第一二三章"))
        assertEquals(102, titleChapterNumber("第一百零二章"))
        assertEquals(12, titleChapterNumber("第十二章"))
        assertNull(titleChapterNumber("第九九九九九九九九九九九九章"))
        assertEquals("102-123", excerptSpan(listOf(chapter(1, "第一零二章"), chapter(2, "第一二三章"))))
    }

    @Test fun arabicAfterChapterMarkerIsParsed() {
        val selected = listOf(chapter(9, "第138章 半身"), chapter(10, "第139章 玩具"))
        assertEquals("138-139", excerptSpan(selected))
    }

    @Test fun aSingleChapterUsesJustItsNumber() {
        assertEquals("138", excerptSpan(listOf(chapter(1, "138.所谓的半身"))))
    }

    @Test fun unnumberedTitlesFallBackToThePositionalIndex() {
        assertEquals("7-8", excerptSpan(listOf(chapter(7, "序章"), chapter(8, "后记"))))
    }

    @Test fun placeholderChapterDoesNotBreakThePrintedRange() {
        // 未审核占位章没有标题编号；整批不能因此退回 TOC 序号——那正是
        // “实际 154-183，文件名却写成序号区间”的 bug。
        val selected = listOf(
            chapter(157, "154.薯片"),
            chapter(158, "155.那你不得骂死我啊"),
            chapter(159, "该章节未审核通过"),
            chapter(160, "156.考上了呢"),
            chapter(161, "157.你原来现在才退出"),
        )
        assertEquals("154-157", excerptSpan(selected))
    }

    @Test fun numberedNeighboursLetAPlaceholderBeInferred() {
        val selected = listOf(
            chapter(157, "154.薯片"),
            chapter(158, "155.甲"),
            chapter(159, "该章节未审核通过"),
            chapter(160, "157.乙"),
        )
        // 155 与 157 之间正好缺一个位置 -> 推断为 156；文件名仍取印号区间。
        assertEquals(listOf(154, 155, 156, 157), chapterDisplayNumbers(selected))
        assertEquals("154-157", excerptSpan(selected))
    }

    @Test fun printedNumbersWinEvenWhenOneTitleIsUnnumbered() {
        // 规则变化（2026-09-27）：只要有一章带印号就用印号，不再因为个别没有编号的
        // 条目（未审核占位章、后记）把整批退回位置序号。
        assertEquals("138", excerptSpan(listOf(chapter(3, "138.所谓的半身"), chapter(4, "后记"))))
    }

    @Test fun emptySelectionHasNoSpan() {
        assertNull(excerptSpan(emptyList()))
    }

    @Test fun compoundChineseNumbersAreHandled() {
        assertEquals(108, chineseNumber("一百零八"))
        assertEquals(200, chineseNumber("二百"))
        assertEquals(10, chineseNumber("十"))
        assertEquals(152, chineseNumber("一百五十二"))
        assertNull(chineseNumber("abc"))
    }

    @Test fun unnumberedTitleIsRejected() {
        assertNull(titleChapterNumber("序章"))
        assertNull(titleChapterNumber(""))
        assertEquals(138, titleChapterNumber("138.所谓的半身"))
        assertEquals(138, titleChapterNumber("第138章：半身"))
    }
}

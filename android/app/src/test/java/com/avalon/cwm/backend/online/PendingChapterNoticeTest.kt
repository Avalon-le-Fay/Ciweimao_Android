package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.core.ChapterAccess
import org.junit.Assert.assertEquals
import org.junit.Test

/** 未审核章在 txt/epub 里的占位小节：标题与正文格式。 */
class PendingChapterNoticeTest {
    private fun chapter(sequence: Int, title: String, displayNumber: Int? = null) = OrderedOnlineChapter(
        sequence = sequence,
        divisionName = "卷",
        chapterId = "id-$sequence",
        fallbackTitle = title,
        access = ChapterAccess.FREE,
        displayNumber = displayNumber,
    )

    @Test fun placeholderKeepsOriginalTitleDespiteInferredNumber() {
        val c = chapter(375, "该章节未审核通过", displayNumber = 372)
        assertEquals("该章节未审核通过", pendingChapterHeading(c))
    }

    @Test fun placeholderWithoutInferredNumberStaysBare() {
        // 推断不出章号（跳号 / 首尾缺口）时保持原样，绝不拿 TOC 序号顶上。
        val c = chapter(168, "该章节未审核通过")
        assertEquals("该章节未审核通过", pendingChapterHeading(c))
    }

    @Test fun numberedPlaceholderKeepsItsNumber() {
        // 标题自带编号时原样保留，绝不二次拼接；推断号也不能覆盖原标题。
        val c = chapter(166, "165.该章节未审核通过", displayNumber = 372)
        assertEquals("165.该章节未审核通过", pendingChapterHeading(c))
    }

    @Test fun titledChapterKeepsItsOwnTitle() {
        val c = chapter(7, "165.婚礼？生日？")
        assertEquals("165.婚礼？生日？", pendingChapterHeading(c))
    }

    @Test fun blankTitleFallsBackToTheStatusText() {
        for (title in listOf("", "   ", "\t\n")) {
            val c = chapter(375, title, displayNumber = 372)
            assertEquals("审核未通过", pendingChapterHeading(c))
        }
    }

    @Test fun noticeIsIndentedLikeABodyParagraph() {
        // 官方对未审核章节显示：标题“该章节未审核通过” + 正文“本章节内容未审核通过”；
        // 写进成品时正文按书里的段落格式缩进两个全角空格。
        assertEquals("　　本章节内容未审核通过", pendingChapterNotice())
    }

    @Test fun sectionComposesExactlyLikeTheReaderShowsIt() {
        val c = chapter(375, "该章节未审核通过", displayNumber = 372)
        val section = pendingChapterHeading(c) + "\n\n" + pendingChapterNotice()
        assertEquals("该章节未审核通过\n\n　　本章节内容未审核通过", section)
    }

    @Test fun inferredNumbersRemainAvailableForRecordsAndExcerptNames() {
        val selected = listOf(
            chapter(374, "371.前一章"),
            chapter(375, "该章节未审核通过"),
            chapter(376, "373.后一章"),
        )
        val numbers = chapterDisplayNumbers(selected)
        assertEquals(listOf(371, 372, 373), numbers)
        assertEquals("371-373", excerptSpan(selected))
        val pending = chapter(375, "该章节未审核通过", displayNumber = numbers[1])
        assertEquals(372, chapterDisplayNumber(pending))
        assertEquals("该章节未审核通过", pendingChapterHeading(pending))
    }
}

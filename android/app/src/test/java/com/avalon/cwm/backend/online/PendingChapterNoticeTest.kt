package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.core.ChapterAccess
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 目录、正文和导出时的未审核提示。 */
class PendingChapterNoticeTest {
    private fun chapter(sequence: Int, title: String, displayNumber: Int? = null) = OrderedOnlineChapter(
        sequence = sequence,
        divisionName = "卷",
        chapterId = "id-$sequence",
        fallbackTitle = title,
        access = ChapterAccess.FREE,
        displayNumber = displayNumber,
    )

    @Test fun invalidRecordOrWholeReviewNoticeSkipsTheChapterIndependently() {
        assertTrue(isUnreviewedChapterMeta("普通章节", 0))
        assertTrue(isUnreviewedChapterMeta(null, " 0 "))
        assertFalse(isUnreviewedChapterMeta(null, null))
        for (title in listOf(
            "该章节未审核通过", "该章节未审核通过#f42G", "165.该章节未审核通过",
            "第171章：【该章节 未审核通过】", "第一百七十一章 章节未审核通过。",
            "本章节内容未审核通过", "该章节审核未通过", "章节未审核", "内容未审核通过", "审核不通过",
        )) {
            assertTrue(title, isUnreviewedChapterMeta(title, "1"))
            assertTrue(title, isUnreviewedChapterMeta(title, null))
            assertEquals(title, pendingChapterHeading(chapter(2, title)))
        }
        for (title in listOf(
            "前一章审核不通过，今天补更", "关于上一章内容未审核通过的说明",
            "第12章 计划审核不通过怎么办？", "章节未审核通过的原因", "该章节未审核通过#作者说明",
        )) {
            assertFalse(title, isUnreviewedChapterMeta(title, 1))
        }
    }

    @Test fun laterReviewStatusStopsBothProtocolsBeforeReadingText() {
        for (info in listOf(JSONObject().put("is_valid", 0), JSONObject().put("is_valid", "0"),
            JSONObject().put("chapter_title", "该章节未审核通过"),
            JSONObject().put("chapter_title", "该章节未审核通过#f42G").put("is_valid", "1"))) {
            info.put("chapter_id", 1).put("txt_content", "https://example.invalid/preview")
            val latest = parseChapterBatch(listOf("1"), JSONArray().put(info)) { error("unexpected CDN") }
            val legacy = parseLegacyChapter("1", info) { error("unexpected decryption") }
            for (result in listOf(latest.getValue("1"), legacy)) {
                assertEquals("pending", result.status)
                assertNull(result.content)
            }
        }
    }

    @Test fun bothProtocolsKeepShortAnnouncementsAndRejectOnlyPlaceholderBodies() {
        val title = "关于上一章内容未审核通过的说明"
        val notice = "前一章审核不通过，今天补更"
        for ((body, status) in listOf(notice to "ok", "<p>本章节内容未审核通过</p>" to "pending")) {
            val info = JSONObject().put("chapter_id", "1").put("chapter_title", title)
                .put("is_valid", "1").put("txt_content", body)
            val latest = parseChapterBatch(listOf("1"), JSONArray().put(info)) { error("unexpected CDN") }
            val legacy = parseLegacyChapter("1", info) { body.toByteArray() }
            for (result in listOf(latest.getValue("1"), legacy)) {
                assertEquals(status, result.status)
                assertEquals(if (status == "ok") notice else null, result.content)
            }
        }
    }

    @Test fun printedNumbersAreConsistentEvenForATrailingPlaceholder() {
        for (title in listOf(
            "165.该章节未审核通过", "165．该章节未审核通过", "１６５．该章节未审核通过",
            "第１６５章：该章节未审核通过", "第一百六十五章．该章节未审核通过",
            "【１６５ ．该章节未审核通过】", "第 １６５ 章：该章节未审核通过#f42G",
        )) {
            val last = chapter(168, title)
            assertTrue(title, isUnreviewedChapterMeta(title, 1))
            assertEquals(title, 165, chapterDisplayNumber(last))
            assertEquals("164-165", excerptSpan(listOf(chapter(167, "164.上篇"), last)))
            assertEquals(title, pendingChapterHeading(last))
        }
    }

    @Test fun cdnFailuresDoNotHideCancellationVerificationOrInvalidBatchIds() {
        val info = JSONObject().put("chapter_id", "1").put("txt_content", "https://example.invalid/1")
        val rows = listOf(chapter(1, "章").copy(chapterId = "1"))
        for (cause in listOf(InterruptedException(), java.util.concurrent.CancellationException(),
            DownloadVerificationFailed(Exception()), CiweimaoAuthException("300001", "expired"),
            CiweimaoApiException("310017", "verify"))) {
            val thrown = assertThrows(cause.javaClass) {
                ChapterBatchDownloader().downloadWithFetcher(rows, onDone = { error("unexpected result") }) { _, _ ->
                    parseChapterBatch(listOf("1"), JSONArray().put(info)) { throw cause }
                }
            }
            assertEquals(cause, thrown)
        }
        assertThrows(CiweimaoException::class.java) {
            parseChapterBatch(listOf("1"), JSONArray().put(info).put(info)) { throw java.io.IOException() }
        }
        val malformed = parseChapterBatch(listOf("1"), JSONArray().put(info)) { throw IllegalArgumentException() }
        assertEquals(ChapterFailure.CDN, malformed.getValue("1").failure)
    }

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

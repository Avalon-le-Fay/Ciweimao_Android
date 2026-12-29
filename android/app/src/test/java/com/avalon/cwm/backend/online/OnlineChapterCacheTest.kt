package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.FileTools
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class OnlineChapterCacheTest {
    @get:Rule val temp = TemporaryFolder()
    private val directory get() = temp.root
    private val title get() = directory.resolve("42.title")
    private val body get() = directory.resolve("42.txt")
    private val backup get() = directory.resolve(".42.previous.json")
    private val stamp get() = directory.resolve(".42.sha256")
    private fun digest(title: String, body: String) = FileTools.chapterDigest(directory.name, "42", title, body)
    private fun read() = readChapterCache(directory, "42")

    @Test fun cachedPlaceholdersAndEmptyMarkupDoNotSkipDownloadButImageChaptersDo() {
        title.writeText("旧标题")
        for (raw in listOf("本章节内容未审核通过", "　该章节未审核通过　", "<p>章节未审核</p>",
            "<p>本章节内容未审核通过</p>\n<p>本章节内容未审核通过</p>", "　该章节 未审核通过。",
            "<p><br></p>", "<div><span>&nbsp;</span></div>", "&#160;", "&nbsp;",
            " &nbsp;\n\n\n——作者的话——\n\n只有附言")) {
            body.writeText(raw)
            stamp.writeText(digest(title.readText(), raw))
            assertNull(raw, read())
        }
        for (raw in listOf("<p><img src='https://example.invalid/a.png'/></p>", "正文", "<img src='a'/>",
            "前一章审核不通过，今天补更", "该章节未审核通过\n这是小说里的台词",
            "正文\n\n\n——作者的话——\n\n前一章审核不通过")) {
            body.writeText(raw)
            stamp.writeText(digest(title.readText(), raw))
            assertEquals("旧标题" to raw, read())
        }
    }

    @Test fun rejectsInvisibleAndReviewBodiesButKeepsLiteralStoryLabels() {
        writeChapterCache(directory, "42", "旧标题", "可读正文")
        for (value in listOf("<img src=''>", "<style>p { color:red }</style>", "<script>noop</script>",
            "该章节审核未通过", "章节未审核通过。", "【该章节未审核通过】", "\uFEFF\u200B",
            "\u200d\u200c", "\u202e\ufe0f", "\ufffd", "&#8205;&#8204;")) {
            assertNotNull(value, unavailableBody(value))
            assertThrows(IllegalArgumentException::class.java) { writeChapterCache(directory, "42", "New", value) }
            assertEquals("可读正文", read()?.second)
        }
        assertTrue(isUnreviewedChapterMeta("165.该章节审核未通过", null))
        for (value in listOf("审核未通过", "第8章 审核未通过", "第23章 该章节审核未通过。",
            "<NPC>", "<HP:100>", "他说，该章节审核未通过。", "前一章审核不通过，我改了结局。")) {
            assertNull(value, unavailableBody(value))
            writeChapterCache(directory, "42", "标题", value)
            assertEquals(value, read()?.second)
        }
    }

    @Test fun changedTruncatedOrMovedPairsMustBeRefetchedEvenIfTheyStillLookReadable() {
        writeChapterCache(directory, "42", "标题", "原来完整的正文")
        for (change in listOf("原", "长度相同的正文")) {
            body.writeText(change)
            assertNull(read())
        }
        writeChapterCache(directory, "42", "标题", "甲")
        assertEquals("甲", read()?.second)
        val moved = temp.newFolder()
        for (part in listOf(title, body, stamp)) {
            part.copyTo(moved.resolve(part.name))
            part.copyTo(directory.resolve(part.name.replace("42", "43")))
        }
        assertNull(readChapterCache(moved, "42"))
        assertNull(readChapterCache(directory, "43"))
        title.writeText("别题")
        assertNull(read())
        title.writeText("标题")
        assertTrue(stamp.delete())
        assertNull(read())
        writeChapterCache(directory, "42", "标题", "甲")
        assertEquals("标题" to "甲", read())
    }

    @Test fun onlyWholeNoticesAndIdenticalRepetitionsArePlaceholders() {
        writeChapterCache(directory, "42", "标题", "可读正文")
        for (text in listOf("该章节未审核通过", "【本章节内容未审核通过】",
            "该章节未审核通过\n该章节未审核通过", "<p>本章节内容未审核通过</p><p>本章节内容未审核通过</p>")) {
            assertEquals(text, "pending", unavailableBody(text))
            assertThrows(IllegalArgumentException::class.java) { writeChapterCache(directory, "42", "标题", text) }
            assertEquals("可读正文", read()?.second)
        }
        for (story in listOf("👨‍👧", "该章节审核未通过！她念出了提示。", "第一章 启程", "第1章", "一", "0", "审核未通过。第一章",
            "请稍后重试。", "该章节审核未通过\n请稍后重试。", "审核未通过\n12",
            "该章节未审核通过\n本章节内容未审核通过", "<p>该章节未审核通过</p><img src='https://example.invalid/a.png'>")) {
            assertNull(story, unavailableBody(story))
            writeChapterCache(directory, "42", "标题", story)
            assertEquals(story, read()?.second)
        }
    }

    @Test fun unchangedPairSkipsWritesAndInvalidReplacementKeepsValidPair() {
        writeChapterCache(directory, "42", "标题", "正文")
        writeChapterCache(directory, "42", "标题", "正文") { _, _ -> fail("unexpected write") }
        assertThrows(IllegalArgumentException::class.java) {
            writeChapterCache(directory, "42", "新标题", "<br>&nbsp;")
        }
        assertEquals("标题" to "正文", read())
        assertFalse(backup.exists())
    }

    @Test fun interruptionsBeforeBackupBodyAndTitleKeepPreviousPairAcrossRetries() {
        writeChapterCache(directory, "42", "旧标题", "旧正文")
        for (failure in listOf(backup, body, stamp, title, body, stamp, title)) {
            assertThrows(IOException::class.java) {
                writeChapterCache(directory, "42", "新标题", "新正文") { file, value ->
                    if (file == failure) throw IOException("injected")
                    JsonFiles.writeTextAtomic(file, value)
                }
            }
            assertEquals("旧标题" to "旧正文", read())
            if (failure == backup) {
                assertTrue(title.isFile)
                assertFalse(backup.exists())
            } else {
                assertFalse(title.exists())
                assertTrue(backup.isFile)
            }
        }
        writeChapterCache(directory, "42", "新标题", "新正文")
        assertEquals("新标题" to "新正文", read())
        assertFalse(backup.exists())
    }

    @Test fun backupIsValidatedAndNeverUsedToHideCorruptOrReplaceCompletePair() {
        for (raw in listOf("{", """{"title":"旧标题","body":1}""", """{"title":"","body":"正文"}""",
            """{"title":"旧标题","body":"&nbsp;"}""", """{"title":"旧标题","body":"该章节未审核通过"}""")) {
            backup.writeText(raw)
            assertNull(raw, read())
        }
        val previous = JSONObject().put("title", "旧标题").put("body", "旧正文")
        backup.writeText(previous.toString())
        assertNull(read())
        backup.writeText(previous.put("digest", digest("旧标题", "旧正文")).toString())
        title.writeText("新标题")
        assertEquals("旧标题" to "旧正文", read())
        body.writeText(" ")
        assertNull(read())
        body.writeText("新正文")
        stamp.writeText(digest("新标题", "新正文"))
        assertEquals("新标题" to "新正文", read())
        writeChapterCache(directory, "42", "新标题", "新正文") { _, _ -> fail("unexpected write") }
        assertFalse(backup.exists())
    }

    @Test fun invalidUtf8InsideACompleteCompressedStreamIsRejected() {
        val method = com.avalon.cwm.backend.online.latest.LatestCdn::class.java
            .getDeclaredMethod("inflateUtf8", ByteArray::class.java).apply { isAccessible = true }
        fun inflate(bytes: ByteArray): String {
            val buffer = java.io.ByteArrayOutputStream()
            java.util.zip.DeflaterOutputStream(buffer).use { it.write(bytes) }
            return method.invoke(com.avalon.cwm.backend.online.latest.LatestCdn, buffer.toByteArray()) as String
        }
        assertEquals("中", inflate("中".toByteArray()))
        val error = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
            inflate("中".toByteArray().copyOf(2))
        }
        assertTrue(error.cause is java.nio.charset.CharacterCodingException)
    }
}

package com.avalon.cwm.backend.export

import com.avalon.cwm.backend.core.FileTools
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ChapterPagesTest {
    @get:Rule val temp = TemporaryFolder()
    private val a = "<img src='a'>"
    private val b = "<img src='b'>"

    private fun recover(vararg raw: String, next: File? = null, urls: Set<String>? = null): ChapterPages? {
        val dir = temp.newFolder()
        val parts = raw.mapIndexed { i, body ->
            dir.resolve("$i.txt").apply { writeText(body) } to FileTools.sha256(body)
        }.reversed().toMap()
        val text = dir.resolve("whole.txt")
        text.writeText(raw.joinToString("") { "标题\n\n$it\n\n" })
        val ids = raw.indices.mapTo(linkedSetOf()) { (91 - it).toString() }
        return recoverPartPages(text, ids, parts, urls, next)
    }

    @Test fun aShorterChapterCanComeBeforeOrAfterItsLongerMatch() {
        val first = "　　同上"
        val longer = "$first\n\n　　$a$b"
        val longest = "$longer\n\n　　$a"
        assertEquals(mapOf("91" to 3, "89" to 2), recover(longest, first, longer, first)!!.total)
        assertEquals(mapOf("90" to 2, "89" to 3), recover(first, longer, longest, first)!!.body)
    }

    @Test fun decodedExamplesCannotHideLaterImagesEvenWhenTheSameAddressIsReused() {
        for (text in listOf("<script>", "<style>", "<iframe>", "<!--", "<object>", "<img alt=\"", "<img alt=\">", "<IMG src='unfinished")) {
            val pages = recover("$a$text\n$a$b")!!
            assertEquals(mapOf("91" to 3), pages.body)
            assertEquals("91", pages.missingFrom(recover("$a$a")!!))
        }
    }

    @Test fun verifiedStandaloneSeparatorWinsEvenInsideAnUnclosedContainer() {
        val text = "<div>正文$a\n\n　　——作者的话——\n\n$b"
        val next = temp.newFolder()
        next.resolve("0.txt").writeText(text)
        val pages = recover(text, next = next, urls = setOf("a", "b"))!!
        assertEquals(mapOf("91" to 2), pages.total)
        assertEquals(mapOf("91" to 1), pages.body)
        assertEquals(mapOf("91" to 2), recover("$a<p>——作者的话——</p>$b")!!.body)
    }

    @Test fun aRepeatedImageIsNotGenerallyDeduplicatedWhenACodeSampleIsRemoved() {
        val next = temp.newFolder()
        val original = "正文$a$b"
        val updated = next.resolve("0.txt").apply { writeText(original) }
        val example = original + "示例：$a"
        assertEquals(3, recover(example)!!.body!!["91"])
        val urls = setOf("a", "b")
        fun count(raw: String) = recover(raw, next = next, urls = urls)!!.body!!["91"]
        // The decoded example is indistinguishable from a real third
        // illustration. When no EPUB or count survives, retain the reference.
        assertEquals(3, count(example))
        assertEquals(2, count(original + "示例：<img src='unrelated'>"))
        assertEquals(3, count(original + a))
        assertEquals(3, count(original + "原图：$a"))
        updated.writeText("正文$a")
        val separate = recover("正文${a}示例：$b", b, next = next, urls = urls)!!
        assertEquals(2, separate.body!!["91"])
        updated.writeText("改动$a$b")
        assertEquals(3, count(example))
    }

    @Test fun anEntityDecodedNoteTitleDoesNotAuthorizeReplacingABodyImage() {
        val text = "$a\n\n　　——作者的话——\n\n$b"
        val next = temp.newFolder()
        val part = next.resolve("0.txt")
        val urls = setOf("a", "b")
        assertEquals(2, recover(text)!!.body!!["91"])
        part.writeText(text.replace(b, "<img src='other'>"))
        assertEquals(2, recover(text, next = next, urls = urls)!!.body!!["91"])
        part.writeText(text)
        assertEquals(1, recover(text, next = next, urls = urls)!!.body!!["91"])
    }
}

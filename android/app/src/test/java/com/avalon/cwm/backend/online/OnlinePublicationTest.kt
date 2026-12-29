package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.core.Book
import com.avalon.cwm.backend.core.Chapter
import com.avalon.cwm.backend.core.ChapterAccess
import com.avalon.cwm.backend.core.Division
import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.export.BookPublication
import com.avalon.cwm.backend.export.EpubChapters
import com.avalon.cwm.backend.export.EpubWriter
import com.avalon.cwm.backend.output.OutputRepository
import com.avalon.cwm.backend.output.OutputSettingsRepository
import com.avalon.cwm.backend.net.WebContentClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OnlinePublicationTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.newFolder()) }
    private val images = mutableMapOf<String, ByteArray>()
    private val downloader by lazy {
        val web = WebContentClient()
        OnlineBookDownloader(paths, OnlineAccountRepository(temp.root.resolve("account"), null), web,
            EpubWriter { images.getValue(it) })
    }
    private val txt get() = paths.output.resolve("Sample.txt")
    private val epub get() = paths.output.resolve("Sample.epub")
    private val cache get() = paths.outputCache.resolve("10").apply { mkdirs() }

    private fun assemble(vararg contents: String?): OnlineBookResult {
        val ordered = contents.indices.map {
            OrderedOnlineChapter(it + 1, "Vol", (it + 1).toString(), "Heading", ChapterAccess.FREE)
        }
        val responses = ordered.associate { c ->
            val text = contents[c.sequence - 1]
            c.chapterId to ChapterFetchResult(c, "Heading", text, if (text == null) "error" else "ok")
        }
        return downloader.assembleOutputs({}, Book(10, "Sample"), "Sample", ordered, responses,
            cache, paths.imageCache.resolve("Sample"), 0, null)
    }

    @Test fun resumeRequiresCurrentTitleAndPublishedBodyEvenAfterLocalRevision() {
        val row = OrderedOnlineChapter(1, "Vol", "1", "Heading", ChapterAccess.FREE)
        writeChapterCache(cache, "1", "Heading", "original")
        assemble("original")
        val published = EpubChapters.local(paths.output, "Sample")!!
        assertEquals("original", reusableChapter(cache, row, published)?.second)
        assertNull(reusableChapter(cache, row.copy(fallbackTitle = "Revision"), published))
        val book = Book(10, "Sample", divisions = mutableListOf(com.avalon.cwm.backend.core.Division(
            1, "Vol", chapters = mutableListOf(com.avalon.cwm.backend.core.Chapter(1, "Heading", content = "local")),
        )))
        BookPublication.write(paths, "Sample") { text, archive, parts, _ ->
            text.writeText("local")
            parts.resolve("Heading.txt").writeText("local")
            EpubWriter(WebContentClient()).write(book, archive)
        }
        assertNull(reusableChapter(cache, row, EpubChapters.local(paths.output, "Sample")))
    }

    @Test fun failedMixedIllustrationRefreshDoesNotKeepRetryingItsExpiredUrl() {
        val row = OrderedOnlineChapter(1, "Vol", "1", "Heading", ChapterAccess.FREE)
        images["first"] = com.avalon.cwm.validPng()
        assemble("正文 <img src='first'>")
        val expired = "修订 <img src='expired'>"
        writeChapterCache(cache, "1", "Heading", expired)
        assertThrows(IllegalStateException::class.java) { assemble(expired) }
        assertNull(reusableChapter(cache, row, EpubChapters.local(paths.output, "Sample")))
        images["new"] = com.avalon.cwm.validPng()
        val fixed = "修订 <img src='new'>"
        writeChapterCache(cache, "1", "Heading", fixed)
        assemble(fixed)
        assertEquals(fixed, reusableChapter(cache, row, EpubChapters.local(paths.output, "Sample"))?.second)
    }

    @Test fun truncatedEpubCanBeRebuiltFromIntactIndexWithoutAllowingMissingChapters() {
        assemble("甲", "乙")
        epub.writeText("truncated")
        assertThrows(IllegalStateException::class.java) { assemble("甲") }
        assertEquals("truncated", epub.readText())
        assemble("甲", "乙")
        BookPublication.requireIntact(epub)
    }

    @Test fun cleanupOnlyRemovesPublishedVersionsAndLeavesOtherBooksAndInterruptedWrites() {
        assemble("old", "retained")
        cache.resolve(".meta.json").writeText("""{"safe":"Sample","book_id":"10"}""")
        writeChapterCache(cache, "1", "Heading", "updated")
        writeChapterCache(cache, "2", "Heading", "retained")
        writeChapterCache(cache, "3", "new", "unpublished")
        val foreign = paths.textCache.resolve("Sample/99/1.txt")
        foreign.parentFile!!.mkdirs()
        foreign.writeText("local")
        val repo = OutputRepository(paths, OutputSettingsRepository(paths), { false }, {})
        repo.deleteOutputs(listOf(txt.name, epub.name))
        assertEquals("updated", readChapterCache(cache, "1")?.second)
        assertNull(readChapterCache(cache, "2"))
        assertEquals("unpublished", readChapterCache(cache, "3")?.second)
        assertEquals("local", foreign.readText())
    }

    @Test fun onlyWholeShortReviewNoticesAreDiscarded() {
        for (notice in listOf("章节未审核通过", "本章节内容未审核通过", "该章节未审核通过")) {
            assertEquals("pending", unavailableBody(notice))
            assertNull(unavailableBody("他说，$notice"))
            assertNull(unavailableBody("$notice 123"))
        }
    }

    @Test fun reviewPlaceholderStaysBetweenReadableChaptersWithoutFetchingOrCachingIt() {
        val titles = listOf("前一章", "该章节未审核通过", "关于上一章内容未审核通过的说明")
        val rows = JSONArray()
        for ((index, title) in titles.withIndex()) {
            rows.put(JSONObject().put("chapter_id", (114333762 + index).toString())
                .put("chapter_title", title).put("is_valid", "1").put("is_paid", "0").put("auth_access", "0"))
        }
        applyChapterPermissions(JSONArray().put(JSONObject().put("chapters", rows)), JSONArray())
        val ordered = titles.indices.map { index ->
            val row = rows.getJSONObject(index)
            assertEquals(index != 1, row.getBoolean("downloadable"))
            OrderedOnlineChapter(index + 1, "卷", row.getString("chapter_id"), row.getString("chapter_title"),
                ChapterAccess.FREE, pending = row.getBoolean("pending"))
        }
        val fetched = ChapterBatchDownloader().downloadWithFetcher(ordered, onDone = {}) { batch, _ ->
            assertEquals(listOf("114333762", "114333764"), batch.map { it.chapterId })
            batch.associate { it.chapterId to ChapterTextResult(it.fallbackTitle, "正文" + it.sequence, "ok") }
        }
        val result = downloader.assembleOutputs({}, Book(10, "Sample"), "Sample", ordered, fetched,
            cache, paths.imageCache.resolve("Sample"), 0, null)
        assertEquals(2, result.got)
        assertEquals(1, result.pending)
        assertEquals(0, result.failed)
        assertEquals(2, paths.chapterOutput.resolve("Sample").listFiles()!!.size)
        assertFalse(cache.resolve("114333763.txt").exists())
        assertTrue(txt.readText().contains("正文1\n\n该章节未审核通过\n\n　　本章节内容未审核通过\n\n" + titles.last()))
        java.util.zip.ZipFile(epub).use { zip ->
            fun read(name: String) = zip.getInputStream(zip.getEntry("OEBPS/$name")).bufferedReader().use { it.readText() }
            val nav = read("nav.xhtml")
            val positions = titles.map { nav.indexOf(">$it<") }
            assertTrue(nav, positions.first() >= 0 && positions.zipWithNext().all { (a, b) -> a < b })
            val page = read("chapters/chapter_2_b10_p114333763.xhtml")
            assertTrue(page, page.contains(titles[1]) && page.contains("本章节内容未审核通过"))
        }
    }

    @Test fun pureImageChapterCommitsTheResumePairOnlyTogetherWithItsIllustration() {
        val url = "missing.png"
        val body = "<img src='$url'>"
        writeChapterCache(cache, "1", "Old", "old chapter")
        assemble("old chapter")
        val original = epub.readBytes()
        for (empty in listOf("<style>p { color:red }</style>", "该章节审核未通过", "<img src=''>")) {
            assertThrows(CiweimaoException::class.java) { assemble(empty) }
        }
        assertThrows(IllegalStateException::class.java) { assemble(body) }
        assertEquals("Old" to "old chapter", readChapterCache(cache, "1"))
        assertArrayEquals(original, epub.readBytes())
        assertTrue(txt.readText().contains("old chapter"))
        images[url] = com.avalon.cwm.validPng()
        assertEquals(1, assemble(body).got)
        assertEquals("Heading" to body, readChapterCache(cache, "1"))
        assertTrue(txt.readText().contains(body))
    }

    @Test fun longUnicodeTitlesKeepTheirOriginalHeadingAndHaveDistinctWritableNames() {
        val title = "章".repeat(45) + "🌒".repeat(60)
        val ordered = (1..3).map {
            OrderedOnlineChapter(it, "Vol", it.toString(), title, ChapterAccess.FREE)
        }
        val fetched = ordered.associate { c ->
            val heading = if (c.sequence == 3) title + "终" else title
            c.chapterId to ChapterFetchResult(c, heading, "<NPC>", "ok")
        }
        val book = Book(10, title)
        val stem = book.safeName
        assertTrue(stem.toByteArray().size <= 150)
        assertEquals(3, downloader.assembleOutputs({}, book, stem, ordered, fetched,
            cache, paths.imageCache.resolve(stem), 0, null).got)
        assertTrue(paths.output.resolve("$stem.txt").readText().contains(title + "终"))
        assertTrue(paths.output.resolve("$stem.epub").length() > 0)
        val parts = paths.chapterOutput.resolve(stem).listFiles()!!
        assertEquals(3, parts.size)
        assertTrue(parts.all { it.name.toByteArray().size <= 255 && it.readText().contains("<NPC>") })
    }

    @Test fun failedOrIncompleteBookNeverReplacesAnExistingEdition() {
        assertEquals(2, assemble("first", "last").got)
        val oldText = txt.readText()
        val oldEpub = epub.readBytes()
        assertThrows(CiweimaoException::class.java) { assemble(null) }
        assertThrows(IllegalStateException::class.java) { assemble("first", null) }
        assertEquals(oldText, txt.readText())
        assertArrayEquals(oldEpub, epub.readBytes())
        val files = paths.chapterOutput.resolve("Sample").listFiles()!!
        assertEquals(setOf("first", "last"), files.map { it.readText().trim() }.toSet())
    }

    @Test fun failedRefreshCannotReportPreviouslyCachedOrWhitespaceAsNewText() {
        writeChapterCache(cache, "1", "Heading", "previous")
        assertThrows(CiweimaoException::class.java) { assemble(null) }
        assertThrows(CiweimaoException::class.java) { assemble("  \n　") }
        assertFalse(txt.exists())
        assertFalse(epub.exists())
        assertEquals("previous", readChapterCache(cache, "1")?.second)
    }

    @Test fun firstPartialEditionAlsoIdentifiesTheMissingChapterResponse() {
        val result = assemble("有效首章", null)
        assertEquals(1, result.got)
        assertEquals(1, result.failed)
        assertTrue(result.completionMessage().contains("章节响应不完整"))
        assertEquals(ChapterFailure.RESPONSE.description, result.toJson().getString("first_failure"))
    }

    @Test fun rejectedResumeOrBatchFailureKeepsTheCompleteEditionAndReportsActualReasons() {
        assemble("一个完整的章节")
        val original = epub.readBytes()
        writeChapterCache(cache, "1", "Heading", "一个完整的章节")
        cache.resolve("1.txt").writeText("一")
        val rows = (1..10).map { OrderedOnlineChapter(it, "Vol", it.toString(), "Heading", ChapterAccess.FREE) }
        fun errorFor(chapters: List<OrderedOnlineChapter>, batch: Map<String, ChapterFetchResult>) =
            assertThrows(CiweimaoException::class.java) {
                downloader.assembleOutputs({}, Book(10, "Sample"), "Sample", chapters, batch,
                    cache, paths.imageCache.resolve("Sample"), 0, null)
            }.message.orEmpty()
        val skipped = mapOf("1" to ChapterFetchResult(rows.first(), null, null, "skip"))
        assertTrue(errorFor(rows.take(1), skipped).contains("续传缓存无效"))
        for ((error, reason) in listOf(
            CiweimaoDecryptException("章节 CDN 读取失败") to "CDN",
            CiweimaoException("private detail") to "章号",
            CiweimaoHttpException("private detail", "timeout") to "超时",
            CiweimaoApiException("200000", "private detail") to "拒绝",
        )) {
            val batch = ChapterBatchDownloader().downloadWithFetcher(rows, onDone = {}) { _, _ -> throw error }
            val message = errorFor(rows, batch)
            assertTrue(message, message.contains("10 章读取失败") && message.contains(reason))
            assertFalse(message, message.contains("private") || message.contains("权限"))
            assertTrue(txt.readText().contains("一个完整的章节"))
            assertArrayEquals(original, epub.readBytes())
        }
        val mixed = listOf(rows[0], rows[1].copy(pending = true), rows[2].copy(access = ChapterAccess.LOCKED))
        val batch = ChapterBatchDownloader().downloadWithFetcher(mixed, onDone = {}) { _, _ -> null }
        val message = errorFor(mixed, batch)
        for (reason in listOf("1 章读取失败", "1 章无阅读权限", "1 章未通过审核")) {
            assertTrue(message, message.contains(reason))
        }
    }

    @Test fun literalAuthorHeadingKeepsBothBodyImagesThroughParsingResumeAndRefresh() {
        val heading = "——作者的话——"
        val a = "<img src='a'>"
        val b = "<img src='b'>"
        val c = "<img src='c'>"
        images["a"] = com.avalon.cwm.validPng()
        images["b"] = com.avalon.cwm.validGif()
        images["c"] = com.avalon.cwm.validJpeg()
        fun parse(body: String, note: String = ""): String {
            val info = JSONObject().put("chapter_id", "1").put("chapter_title", "Heading")
                .put("txt_content", body).put("author_say", note)
            val batch = parseChapterBatch(listOf("1"), JSONArray().put(info)) { error("unexpected CDN") }
            val result = batch.getValue("1")
            assertEquals("ok", result.status)
            assertEquals(result, parseLegacyChapter("1", info) { body.toByteArray() })
            return result.content!!
        }
        val first = parse(a + "<p>$heading</p>" + b)
        assertEquals(first, parse("$a\r\n$heading\r\n$b"))
        writeChapterCache(cache, "1", "Heading", first)
        assemble(first)
        val row = OrderedOnlineChapter(1, "Vol", "1", "Heading", ChapterAccess.FREE)
        val index = EpubChapters.local(paths.output, "Sample")!!
        assertEquals(first, reusableChapter(cache, row, index)?.second)
        val skipped = mapOf("1" to ChapterFetchResult(row, null, null, "skip"))
        downloader.assembleOutputs({}, Book(10, "Sample"), "Sample", listOf(row), skipped,
            cache, paths.imageCache.resolve("Sample"), 1, null)
        val original = epub.readBytes()
        assertEquals(mapOf("1" to 2), EpubChapters.read(epub)!!.pages!!.body)
        for (file in listOf(txt, paths.chapterOutput.resolve("Sample/Heading.txt"))) {
            assertTrue(file.readText().contains("　　$heading\n"))
        }
        java.util.zip.ZipFile(epub).use { zip ->
            val chapter = zip.getEntry("OEBPS/chapters/chapter_1_b10_c1.xhtml")
            val xml = zip.getInputStream(chapter).bufferedReader().use { it.readText() }
            assertTrue(xml, xml.contains("<p>$heading</p>"))
        }
        assertThrows(IllegalStateException::class.java) { assemble(parse(a, c)) }
        assertArrayEquals(original, epub.readBytes())
        assertArrayEquals(images["b"], paths.imageCache.resolve("Sample/img_1.gif").readBytes())
        assemble(parse("$a\n　　$heading\n$b", c))
        val pages = EpubChapters.read(epub)!!.pages!!
        assertEquals(2, pages.body!!["1"])
        assertEquals(3, pages.total["1"])
    }

    @Test fun failedCdnObjectLeavesItsBatchSiblingsAndPendingPlaceholderIntact() {
        val rows = (1..11).map { OrderedOnlineChapter(it, "Vol", "$it", "标题$it", ChapterAccess.FREE) }
        val result = ChapterBatchDownloader().downloadWithFetcher(rows, onDone = { item ->
            if (item.status == "ok") writeChapterCache(cache, item.chapter.chapterId, item.title!!, item.content!!)
        }) { batch, _ ->
            val infos = JSONArray(batch.map { row ->
                JSONObject().put("chapter_id", row.chapterId).put("is_valid", if (row.sequence == 2) 0 else 1)
                    .put("txt_content", if (row.sequence == 10) "https://example.invalid/10" else "正文[" + row.sequence + "]")
            })
            parseChapterBatch(batch.map { it.chapterId }, infos) { throw java.io.IOException("offline") }
        }
        assertEquals(ChapterFailure.CDN, result.getValue("10").failure)
        assertFalse(ChapterBatchDownloader().allBatchesSucceeded(rows.map { it.chapterId }, result))
        val book = downloader.assembleOutputs({}, Book(10, "Sample"), "Sample", rows, result,
            cache, paths.imageCache.resolve("Sample"), 0, null)
        assertEquals(listOf(9, 1, 1), listOf(book.got, book.pending, book.failed))
        assertEquals(ChapterFailure.CDN, book.firstFailure)
        val text = txt.readText()
        assertTrue(text.indexOf("本章节内容未审核通过") in (text.indexOf("正文[1]") + 1) until text.indexOf("正文[3]"))
        for (row in rows) {
            val got = row.sequence !in listOf(2, 10)
            assertEquals(got, text.contains("正文[" + row.sequence + "]"))
            assertEquals(got, readChapterCache(cache, row.chapterId) != null)
        }
    }

    @Test fun escapedLiteralTagsRemainReadableInTxtChaptersAndEpubOnResume() {
        val body = normalizeChapterText("<p>例子 &lt;br&gt; &amp; &#60;b&#62;</p><br>换行 &amp;lt;")
        writeChapterCache(cache, "1", "Heading", body)
        val row = OrderedOnlineChapter(1, "Vol", "1", "Heading", ChapterAccess.FREE)
        val skipped = mapOf("1" to ChapterFetchResult(row, null, null, "skip"))
        downloader.assembleOutputs({}, Book(10, "Sample"), "Sample", listOf(row), skipped,
            cache, paths.imageCache.resolve("Sample"), 1, null)
        val part = paths.chapterOutput.resolve("Sample").listFiles()!!.single()
        for (file in listOf(txt, part)) {
            assertTrue(file.readText().contains("例子 <br> & <b>"))
            assertTrue(file.readText().contains("换行 &lt;"))
        }
        java.util.zip.ZipFile(epub).use { zip ->
            val chapter = zip.getEntry("OEBPS/chapters/chapter_1_b10_c1.xhtml")
            val xml = zip.getInputStream(chapter).bufferedReader().use { it.readText() }
            assertTrue(xml, xml.contains("例子 &lt;br&gt; &amp; &lt;b&gt;"))
            assertTrue(xml, xml.contains("换行 &amp;lt;"))
        }
    }

    @Test fun missingOrReplacedAuthorNoteImageRequiresFreshChapterEvenWithUsableText() {
        val row = OrderedOnlineChapter(1, "Vol", "1", "Heading", ChapterAccess.FREE)
        val body = "正文\n\n\n——作者的话——\n\n附图 <img src='note'>"
        writeChapterCache(cache, "1", "Heading", body)
        fun usable() = reusableChapter(cache, row, EpubChapters.local(paths.output, "Sample"))
        assertEquals(1, assemble(body).missingImages)
        assertNull(usable())
        images["note"] = com.avalon.cwm.validPng()
        assertEquals(0, assemble(body).missingImages)
        assertEquals(body, usable()?.second)
        val page = paths.imageCache.resolve("Sample/img_0.png")
        page.writeBytes(com.avalon.cwm.validGif())
        assertNull(usable())
        assertTrue(page.delete())
        assertNull(usable())
    }

    @Test fun damagedAvifCannotDisplaceAPublishedPngOrItsChapterCache() {
        val original = "<img src='old'>"
        images["old"] = com.avalon.cwm.validPng()
        assemble(original)
        val before = epub.readBytes()
        images["damaged"] = com.avalon.cwm.validAvif().apply {
            fill(0, String(this, Charsets.ISO_8859_1).indexOf("mdat") + 4)
        }
        assertThrows(IllegalStateException::class.java) { assemble("<img src='damaged'>") }
        assertArrayEquals(before, epub.readBytes())
        assertArrayEquals(images.getValue("old"), paths.imageCache.resolve("Sample/img_0.png").readBytes())
        assertEquals(original, readChapterCache(cache, "1")?.second)
    }

    @Test fun retryOfFailedPureImageRefreshCannotSilentlyUseTheOldPage() {
        val row = OrderedOnlineChapter(1, "Vol", "1", "Heading", ChapterAccess.FREE)
        val old = "<img src='old'>"
        val new = "<img src='new'>"
        images["old"] = com.avalon.cwm.validPng()
        assemble(old)
        val before = epub.readBytes()
        assertThrows(IllegalStateException::class.java) { assemble(new) }
        assertArrayEquals(before, epub.readBytes())
        assertEquals(old, readChapterCache(cache, "1")?.second)
        assertNull(reusableChapter(cache, row, EpubChapters.local(paths.output, "Sample")))
        images["new"] = com.avalon.cwm.validGif()
        assemble(new)
        assertEquals(new, reusableChapter(cache, row, EpubChapters.local(paths.output, "Sample"))?.second)
    }

    @Test fun pagesAreProtectedPerChapterEvenWhenUrlsRepeatOrNewChaptersAddImages() {
        images["A"] = com.avalon.cwm.validPng()
        images["B"] = com.avalon.cwm.validGif()
        val a = "<img src='A'>"
        val b = "<img src='B'>"
        assemble(a + a)
        assertEquals(mapOf("1" to 2), EpubChapters.local(paths.output, "Sample")!!.pageCounts)
        val old = epub.readBytes()
        assertThrows(IllegalStateException::class.java) { assemble(a, b) }
        assertArrayEquals(old, epub.readBytes())
        assemble(a + b, "新增")
        assertEquals(mapOf("1" to 2), EpubChapters.read(epub)!!.pageCounts)
    }

    @Test fun legacyLocalRevisionRejectsStaleOnlineTextAcrossNamesAndLastFormatRemoval() {
        val row = OrderedOnlineChapter(1, "Vol", "1", "Heading", ChapterAccess.FREE)
        writeChapterCache(cache, "1", "Heading", "old")
        writeChapterCache(cache, "2", "Heading", "unpublished")
        val local = Chapter(1, "Heading", content = "revision")
        val book = Book(10, "Sample", divisions = mutableListOf(Division(1, "Vol", chapters = mutableListOf(local))))
        val digests = mapOf("1" to FileTools.chapterDigest("10", "1", "", local.content))
        BookPublication.write(paths, "Sample", cacheDigests = digests) { text, archive, parts, _ ->
            text.writeText(local.content)
            parts.resolve("Heading.txt").writeText(local.content)
            EpubWriter(WebContentClient()).write(book, archive)
        }
        // Simulate an upgrade with the former per-stem index only.
        assertTrue(paths.stateFile(".chapter-revisions-10.json").delete())
        assertNull(reusableChapter(cache, row, EpubChapters.local(paths.output, "New title")))
        val repo = OutputRepository(paths, OutputSettingsRepository(paths), { false }, {})
        try {
            repo.deleteOutputs(listOf(epub.name, txt.name))
            assertFalse(epub.exists() || txt.exists())
            assertEquals("old", readChapterCache(cache, "1")?.second)
            assertNull(reusableChapter(cache, row, EpubChapters.local(paths.output, "Sample_节选1")))
            assertEquals("unpublished", reusableChapter(cache, row.copy(chapterId = "2"), null)?.second)
        } finally {
            repo.close()
        }
    }

    @Test fun aLaterPublicationWinsOverAnExcerptAlreadyPreparedFromOlderCache() {
        assemble("first")
        val hash = FileTools.chapterDigest("10", "1", "Heading", "first")
        val book = Book(10, "Sample", divisions = mutableListOf(Division(1, "Vol",
            chapters = mutableListOf(Chapter(1, "Heading", content = "first")))))
        assertThrows(IllegalStateException::class.java) {
            BookPublication.write(paths, "Excerpt", online = true, cacheDigests = mapOf("1" to hash),
                reusedIds = setOf("1")) { text, archive, parts, _ ->
                text.writeText("first")
                parts.resolve("Heading.txt").writeText("first")
                EpubWriter(WebContentClient()).write(book, archive)
                assemble("later")
            }
        }
        assertFalse(paths.output.resolve("Excerpt.epub").exists())
        assertTrue(txt.readText().contains("later"))
    }
}

package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.export.BookPublication
import com.avalon.cwm.backend.core.RuntimePublication
import com.avalon.cwm.backend.core.Book
import com.avalon.cwm.backend.core.ChapterAccess
import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.formatBodyParagraphs
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.export.EpubWriter
import com.avalon.cwm.backend.export.EpubChapters
import com.avalon.cwm.backend.export.ChapterRevisions
import com.avalon.cwm.backend.export.extractImageUrls
import com.avalon.cwm.backend.export.chapterBodyContent
import com.avalon.cwm.backend.net.WebContentClient
import org.json.JSONObject
import java.io.File

class OnlineBookDownloader(
    private val paths: RuntimePaths,
    private val accounts: OnlineAccountRepository,
    private val web: WebContentClient,
    private val epubWriter: EpubWriter,
    private val chapterDownloader: ChapterBatchDownloader = ChapterBatchDownloader(),
) {
    data class Progress(
        val done: Int,
        val total: Int,
        val message: String,
    )

    fun download(
        request: OnlineDownloadRequest,
        onProgress: (Progress) -> Unit,
    ): OnlineBookResult {
        request.checkActive()
        val client = accounts.client(request.loginRevision)
        request.checkActive()
        val info: JSONObject = client.getBookInfo(request.bookId)
        request.checkActive()
        val allChapters = orderedChapters(client, request.bookId, request::checkActive)
        val name = info.optString("book_name", "Book_${request.bookId}")
        val author = info.optString("author_name", "未知作者")
        val safeName = FileTools.sanitizeName(name).ifBlank { "Book_${request.bookId}" }
        val selected = request.selectChapters(allChapters)
        val ids = selected.mapTo(linkedSetOf()) { it.chapterId }
        val selectionIds = ids.takeIf { request.selection != null }
        val suffix = request.selection?.let {
            excerptSuffix(selected, allChapters, byIndex = it.orderedIndexes.isNotEmpty())
        }.orEmpty()
        val base = outputSafeName(safeName, request, selected) + suffix
        val outputSafeName = BookPublication.outputStem(paths, base, request.bookId, selectionIds)
        BookPublication.checkSelection(paths, outputSafeName, request.bookId, ids)
        val wholeBook = if (selectionIds == null) outputSafeName else
            BookPublication.outputStem(paths, safeName, request.bookId)

        val cacheDirectory = File(paths.outputCache, request.bookId)
        val imageCache = File(paths.imageCache, outputSafeName)
        synchronized(RuntimePublication) {
            RuntimePublication.requireRecovered(paths.root)
            request.checkActive()
            FileTools.ensureDirectory(cacheDirectory)
            JsonFiles.write(
                File(cacheDirectory, ".meta.json"),
                JSONObject()
                    .put("book_id", request.bookId)
                    .put("name", name)
                    .put("safe", wholeBook),
            )
        }

        val cachedIds = if (request.resume) {
            val published = resumeIndex(outputSafeName)
            val revisions = ChapterRevisions.load(paths, request.bookId)
            selected.asSequence().filter { !it.pending && it.access != ChapterAccess.LOCKED }
                .filter { reusableChapter(cacheDirectory, it, published, revisions) != null }
                .map { it.chapterId }.toSet()
        } else {
            emptySet()
        }

        request.checkActive()
        val book = Book(
            id = request.bookId.toLongOrNull() ?: 0L,
            name = name,
            author = author,
            coverUrl = info.optString("cover"),
        )
        book.cover = try {
            book.coverUrl.takeIf(String::isNotBlank)?.let { web.getBytes(it) } ?: byteArrayOf()
        } catch (_: Exception) {
            byteArrayOf()
        }

        val cachedSelected = selected.count { it.chapterId in cachedIds }
        if (cachedSelected > 0) {
            onProgress(
                Progress(
                    0,
                    selected.size.coerceAtLeast(1),
                    "断点续传：已有 $cachedSelected 章缓存，只补剩余",
                ),
            )
        }
        var completed = 0
        fun onChapterDone(result: ChapterFetchResult) {
            if (result.status == "ok" && !result.content.isNullOrBlank()) {
                synchronized(RuntimePublication) {
                    RuntimePublication.requireRecovered(paths.root)
                    request.checkActive()
                    saveChapterCache(cacheDirectory, result)
                }
            }
            completed += 1
            onProgress(
                Progress(
                    completed,
                    selected.size.coerceAtLeast(1),
                    progressMessage(result),
                ),
            )
        }

        val results = chapterDownloader.download(
            client = client,
            chapters = selected,
            retries = ONLINE_DOWNLOAD_RETRY_LIMIT,
            skipIds = cachedIds,
            checkActive = request::checkActive,
            onDone = ::onChapterDone,
        )
        return assembleOutputs(
            book = book,
            checkActive = request::checkActive,
            selectionIds = selectionIds,
            outputSafeName = outputSafeName,
            ordered = selected,
            fetched = results,
            cacheDirectory = cacheDirectory,
            imageCache = imageCache,
            resumed = cachedSelected,
        )
    }

    private fun orderedChapters(
        client: CiweimaoClient,
        bookId: String,
        checkActive: () -> Unit,
    ): List<OrderedOnlineChapter> {
        val toc = client.getToc(bookId)
        checkActive()
        applyChapterPermissions(toc, client.getChapterPermissionList(bookId))
        val output = mutableListOf<OrderedOnlineChapter>()
        var sequence = 0
        for (divisionIndex in 0 until toc.length()) {
            val division = toc.optJSONObject(divisionIndex) ?: continue
            val divisionName = division.optString("division_name")
            val chapters = division.optJSONArray("chapters") ?: continue
            for (chapterIndex in 0 until chapters.length()) {
                val chapter = chapters.optJSONObject(chapterIndex) ?: continue
                sequence += 1
                output += OrderedOnlineChapter(
                    sequence = sequence,
                    divisionName = divisionName,
                    chapterId = chapter.opt("chapter_id")?.toString().orEmpty(),
                    fallbackTitle = chapter.optString("chapter_title"),
                    access = when (chapter.optString("access")) {
                        ChapterAccess.OWNED.wireValue -> ChapterAccess.OWNED
                        ChapterAccess.LOCKED.wireValue -> ChapterAccess.LOCKED
                        else -> ChapterAccess.FREE
                    },
                    pending = isUnreviewedChapterMeta(
                        chapter.opt("chapter_title"),
                        chapter.opt("is_valid"),
                    ),
                )
            }
        }
        val ordered = output
        // 未审核占位章没有标题编号：先按整本目录推断编号，让文件名、记录和成品里的小节
        // 都用同一个“读者认得的”章号（165），而不是会漂移的 TOC 序号（168）。
        val numbers = chapterDisplayNumbers(ordered)
        return ordered.mapIndexed { index, chapter ->
            val number = numbers[index]
            if (number == null || number == chapter.displayNumber) chapter
            else chapter.copy(displayNumber = number)
        }
    }

    private fun outputSafeName(
        base: String,
        request: OnlineDownloadRequest,
        selected: List<OrderedOnlineChapter>,
    ): String {
        val indexes = request.selection?.orderedIndexes
        if (!indexes.isNullOrEmpty()) {
            val first = indexes.minOrNull() ?: return base
            val last = indexes.maxOrNull() ?: first
            val span = if (first == last) "$first" else "$first-$last"
            return "${base}_节选$span"
        }
        val ids = request.selection?.chapterIds
        if (!ids.isNullOrEmpty()) {
            // The 指定章节 modal selects by chapter id; name the partial output
            // after the numbers printed in the chapter titles, because that is
            // what the reader picked in the picker. The TOC sequence is only a
            // positional index and drifts from the printed numbering whenever a
            // book carries front matter or skips a number, which is how a
            // 138-152 selection ended up written as "节选141-155".
            val span = excerptSpan(selected) ?: return base
            return "${base}_节选$span"
        }
        return base
    }

    private fun saveChapterCache(directory: File, result: ChapterFetchResult) {
        val id = result.chapter.chapterId
        val title = result.title?.takeIf { it.isNotBlank() } ?: result.chapter.fallbackTitle.ifBlank { id }
        val content = result.content.orEmpty()
        // Image-only chapters are staged later, once the EPUB has usable illustrations.
        if (chapterBodyContent(content).text.isNotEmpty()) writeChapterCache(directory, id, title, content)
    }

    private fun progressMessage(result: ChapterFetchResult): String {
        val label = result.title?.ifBlank { result.chapter.fallbackTitle }
            ?: result.chapter.fallbackTitle
        return when (result.status) {
            "ok" -> "下载: $label"
            "skip" -> "已有缓存，跳过: $label"
            "locked" -> "未购买，跳过: $label"
            "pending" -> "第${chapterDisplayNumber(result.chapter)}章 该章节审核未通过"
            else -> "失败: $label"
        }
    }

    internal fun assembleOutputs(
        checkActive: () -> Unit,
        book: Book,
        outputSafeName: String,
        ordered: List<OrderedOnlineChapter>,
        fetched: Map<String, ChapterFetchResult>,
        cacheDirectory: File,
        imageCache: File,
        resumed: Int,
        selectionIds: Set<String>?,
    ): OnlineBookResult {
        var got = 0
        var locked = 0
        var failed = 0
        var firstFailure: ChapterFailure? = null
        var pending = 0
        val pendingChapters = mutableListOf<PendingChapter>()
        val divisions = mutableListOf<com.avalon.cwm.backend.core.Division>()
        val chapterNames = mutableSetOf<String>()
        var currentDivision: com.avalon.cwm.backend.core.Division? = null
        var currentDivisionName: String? = null

        fun ensureDivision(divisionName: String) {
            val normalized = divisionName.trim()
            if (currentDivisionName == normalized) return
            val division = com.avalon.cwm.backend.core.Division(
                id = divisions.size.toLong() + 1,
                title = normalized,
            )
            divisions += division
            currentDivision = division
            currentDivisionName = normalized
        }

        var epubResult: EpubWriter.Result? = null
        val deferredCache = linkedMapOf<File, String>()
        val cacheDigests = mutableMapOf<String, String>()
        val reusedIds = mutableSetOf<String>()
        val freshImages = fetched.values.filter { result ->
            result.status == "ok" && !result.content.isNullOrBlank() &&
                result.content.contains("<img", ignoreCase = true) && chapterBodyContent(result.content).text.isEmpty()
        }.map { it.chapter.chapterId }
        // The old pair stays readable until publication. A failed update must
        // still force a fresh chapter request on the next attempt.
        if (freshImages.isNotEmpty()) synchronized(RuntimePublication) {
            checkActive()
            ChapterRevisions.load(paths, book.id.toString()).invalidateImages(freshImages)
        }
        BookPublication.write(
            paths, outputSafeName, deferredCache = deferredCache, cacheDigests = cacheDigests,
            online = true, reusedIds = reusedIds, failures = { failed }, unavailable = { locked + pending },
            epubResult = { epubResult },
            selectionIds = selectionIds,
            checkActive = checkActive,
        ) { completeTemporary, epub, chapterOutput, images ->
            val published = if (resumed > 0) resumeIndex(outputSafeName) else null
            val revisions = if (resumed > 0) ChapterRevisions.load(paths, book.id.toString()) else null
            completeTemporary.bufferedWriter(Charsets.UTF_8).use { writer ->
                // 卷名只在“真正写出本章”时落一行，避免某卷开头几章都未购买 /
                // 未审核时留下一段只有卷名、没有正文的空壳。
                var lastVolumeHeading: String? = null
                fun writeVolumeHeading(divisionName: String) {
                    val heading = divisionName.trim()
                    if (heading.isEmpty() || heading == lastVolumeHeading) return
                    lastVolumeHeading = heading
                    writer.append(heading).append("\n\n")
                }
                ordered.forEach { orderedChapter ->
                    checkActive()
                    val loaded = loadChapter(orderedChapter, fetched, cacheDirectory, published, revisions)
                    if (loaded == null) {
                        when (fetched[orderedChapter.chapterId]?.status ?: "error") {
                            "locked" -> locked += 1
                            "pending" -> {
                                pending += 1
                                pendingChapters += PendingChapter(
                                    sequence = chapterDisplayNumber(orderedChapter),
                                    title = orderedChapter.fallbackTitle,
                                )
                                // 未审核章不再静默跳过：txt / epub 里保留一个小节，
                                // 有正文的章会走下面的正常分支。
                                val heading = pendingChapterHeading(orderedChapter)
                                val notice = formatBodyParagraphs(pendingChapterNotice())
                                ensureDivision(orderedChapter.divisionName)
                                writeVolumeHeading(orderedChapter.divisionName)
                                writer.append(heading).append("\n\n").append(notice).append("\n\n")
                                currentDivision?.chapters?.add(
                                    com.avalon.cwm.backend.core.Chapter(
                                        id = orderedChapter.chapterId.toLongOrNull() ?: 0L,
                                        title = heading,
                                        content = notice,
                                        pendingNotice = true,
                                    ),
                                )
                            }
                            else -> {
                                failed++
                                val result = fetched[orderedChapter.chapterId]
                                if (firstFailure == null) firstFailure = result?.failure ?: when (result?.status) {
                                    "skip" -> ChapterFailure.CACHE
                                    "ok", "empty" -> ChapterFailure.EMPTY
                                    else -> ChapterFailure.RESPONSE
                                }
                            }
                        }
                        return@forEach
                    }

                    val (title, content) = loaded
                    if (fetched[orderedChapter.chapterId]?.status == "skip") reusedIds += orderedChapter.chapterId
                    cacheDigests[orderedChapter.chapterId] =
                        FileTools.chapterDigest(cacheDirectory.name, orderedChapter.chapterId, title, content)
                    if (fetched[orderedChapter.chapterId]?.status == "ok" && chapterBodyContent(content).text.isEmpty()) {
                        val id = orderedChapter.chapterId
                        deferredCache[File(cacheDirectory, ".$id.sha256")] =
                            FileTools.chapterDigest(cacheDirectory.name, id, title, content)
                        deferredCache[File(cacheDirectory, "$id.txt")] = content
                        deferredCache[File(cacheDirectory, "$id.title")] = title
                    }
                    // 成品排版：段首两个全角空格，段间空一行；缓存里仍是原始正文。
                    val formatted = formatBodyParagraphs(content)
                    val text = onlinePlainText(formatted)
                    ensureDivision(orderedChapter.divisionName)
                    writeVolumeHeading(orderedChapter.divisionName)
                    writer.append(title).append("\n\n").append(text).append("\n\n")
                    val safeTitle = FileTools.sanitizeName(title)
                        .ifBlank { orderedChapter.chapterId }
                    val uniqueTitle = FileTools.uniqueChapterName(safeTitle, chapterNames)
                    File(chapterOutput, "$uniqueTitle.txt").writeText(text, Charsets.UTF_8)
                    currentDivision?.chapters?.add(
                        com.avalon.cwm.backend.core.Chapter(
                            id = orderedChapter.chapterId.toLongOrNull() ?: 0L,
                            title = title,
                            content = formatted,
                        ),
                    )
                    got += 1
                }
            }

            if (got == 0) {
                val reasons = listOfNotNull(
                    firstFailure?.let { "$failed 章读取失败（${it.description}）" },
                    if (locked > 0) "$locked 章无阅读权限" else null,
                    if (pending > 0) "$pending 章未通过审核" else null,
                )
                throw CiweimaoException(reasons.joinToString("，").ifBlank { "未下载到章节" })
            }
            book.divisions.clear()
            book.divisions += divisions
            epubResult = epubWriter.write(book, epub, images, imageCache, previousOutput = paths.output, checkActive = checkActive)
            checkActive()
        }
        return OnlineBookResult(
            name = book.name,
            got = got,
            locked = locked,
            failed = failed,
            pending = pending,
            pendingChapters = pendingChapters,
            resumed = resumed,
            missingImages = epubResult?.missingImages ?: 0,
            missingCover = epubResult?.missingCover == true,
            firstFailure = firstFailure,
        )
    }

    private fun resumeIndex(stem: String) = synchronized(RuntimePublication) {
        EpubChapters.local(paths.output, stem)
    }

    private fun loadChapter(
        chapter: OrderedOnlineChapter,
        fetched: Map<String, ChapterFetchResult>,
        cacheDirectory: File,
        published: EpubChapters?,
        revisions: ChapterRevisions?,
    ): Pair<String, String>? {
        val fresh = fetched[chapter.chapterId]
        if (fresh?.status == "ok" && !fresh.content.isNullOrBlank() && unavailableBody(fresh.content) == null) {
            val title = fresh.title?.takeIf(String::isNotBlank)
                ?: chapter.fallbackTitle.ifBlank { chapter.chapterId }
            return title to fresh.content
        }
        if (fresh?.status != "skip" || revisions == null) return null
        return reusableChapter(cacheDirectory, chapter, published, revisions)
    }
}

// A cache checksum proves the pair is intact. The publication record also
// tells us whether a local import or a failed refresh has superseded it.
@JvmOverloads
internal fun reusableChapter(
    directory: File, chapter: OrderedOnlineChapter, published: EpubChapters?,
    revisions: ChapterRevisions = ChapterRevisions.load(requireNotNull(directory.parentFile?.parentFile), directory.name),
): Pair<String, String>? {
    val id = chapter.chapterId
    val pair = readChapterCache(directory, id) ?: return null
    if (cleanChapterTitle(chapter.fallbackTitle) != cleanChapterTitle(pair.first)) return null
    val digest = FileTools.chapterDigest(directory.name, id, pair.first, pair.second)
    if (!revisions.permits(id, "online", digest)) return null
    // Include the author's note here. Body validation intentionally excludes it.
    val urls = extractImageUrls(pair.second)
    if (urls.isNotEmpty() || published != null && (!published.hasCompleteIds || id in published.ids)) {
        if (published?.cacheKind != "online" || published.bookId != directory.name ||
            published.cacheDigests?.opt(id) != digest) return null
        if (urls.any { published.cachedImages?.read(it) == null }) return null
    }
    return pair
}

// A nonempty file alone cannot certify a usable chapter. Validate both pieces before
// skipping the download and when assembling the book from the on-disk cache.
internal fun readChapterCache(directory: File, id: String): Pair<String, String>? = synchronized(RuntimePublication) {
    val titleFile = File(directory, "$id.title")
    val bodyFile = File(directory, "$id.txt")
    fun digest(title: String, body: String) = FileTools.chapterDigest(directory.name, id, title, body)
    val pair = if (titleFile.exists() && bodyFile.exists()) {
        val title = FileTools.readCachedText(titleFile) ?: return@synchronized null
        val body = FileTools.readCachedText(bodyFile) ?: return@synchronized null
        if (FileTools.readCachedText(File(directory, ".$id.sha256")) != digest(title, body)) return@synchronized null
        title to body
    } else {
        val raw = FileTools.readCachedText(File(directory, ".$id.previous.json")) ?: return@synchronized null
        val backup = try { JSONObject(raw) } catch (_: org.json.JSONException) { return@synchronized null }
        val title = backup.opt("title") as? String ?: return@synchronized null
        val body = backup.opt("body") as? String ?: return@synchronized null
        if (backup.opt("digest") != digest(title, body)) return@synchronized null
        title to body
    }
    pair.takeIf { it.first.isNotBlank() && unavailableBody(it.second) == null }
}

internal fun writeChapterCache(
    directory: File,
    id: String,
    title: String,
    body: String,
    write: (File, String) -> Unit = JsonFiles::writeTextAtomic,
): Unit = synchronized(RuntimePublication) {
    val content = chapterBodyContent(body)
    require(title.isNotBlank() && content.text.isNotEmpty() && unavailableBody(content) == null) { "章节内容无效，不能写入断点缓存" }
    val titleFile = File(directory, "$id.title")
    val bodyFile = File(directory, "$id.txt")
    val backup = File(directory, ".$id.previous.json")
    if (titleFile.exists() && bodyFile.exists()) {
        val previous = readChapterCache(directory, id)
        if (previous != null) {
            if (previous.first == title && previous.second == body) {
                if (backup.exists()) backup.delete()
                return@synchronized
            }
            write(backup, JSONObject().put("title", previous.first).put("body", previous.second)
                .put("digest", FileTools.chapterDigest(directory.name, id, previous.first, previous.second)).toString())
        } else if (backup.exists()) {
            check(backup.delete()) { "无法清理旧章节备份" }
        }
    }
    // The title commits the pair. An unfinished retry must keep the original backup.
    if (titleFile.exists()) check(titleFile.delete()) { "无法更新章节缓存" }
    write(bodyFile, body)
    write(File(directory, ".$id.sha256"), FileTools.chapterDigest(directory.name, id, title, body))
    write(titleFile, title)
    if (backup.exists()) backup.delete()
}

package com.avalon.cwm.backend.local

import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.export.BookPublication
import com.avalon.cwm.backend.core.Chapter
import com.avalon.cwm.backend.core.CiweimaoCrypto
import com.avalon.cwm.backend.core.Division
import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.formatBodyParagraphs
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.core.RuntimePublication
import com.avalon.cwm.backend.export.EpubWriter
import com.avalon.cwm.backend.export.chapterBodyContent
import com.avalon.cwm.backend.net.WebContentClient
import com.avalon.cwm.backend.online.unavailableBody
import org.json.JSONObject
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class LocalDecryptService(
    private val paths: RuntimePaths,
    private val web: WebContentClient,
    private val epubWriter: EpubWriter,
    private val onOutputsChanged: () -> Unit,
    private val worker: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "cwm-local-decrypt")
    },
) {
    private data class CompletedBook(
        val name: String, val written: Int, val reused: Int, val failures: Int, val placeholders: Int,
        val epub: EpubWriter.Result,
    ) {
        fun summary() = buildString {
            append("完成，导出 $written 章")
            if (reused > 0) append("，其中复用正文 $reused 章")
            if (placeholders > 0) append("，跳过 $placeholders 章占位内容")
            if (failures > 0) append("，另有 $failures 章处理失败")
            if (epub.missingImages > 0) append("，缺少 ${epub.missingImages} 张插图")
            if (epub.missingCover) append("，缺少封面")
        }
    }

    private data class Task(
        var status: String,
        var percent: Int,
        var message: String,
        var name: String? = null,
        var error: String? = null,
    )

    private val lock = Any()
    private val queue = ArrayDeque<String>()
    private val tasks = linkedMapOf<String, Task>()
    private var running = false
    private var updatingCache = false
    @Volatile private var stopped = false
    private var current: String? = null
    @Volatile var taskRevision: Long = System.currentTimeMillis()
        private set

    private fun checkActive() = check(!stopped) { "本地解密队列已停止" }

    internal fun stop() {
        synchronized(lock) {
            if (stopped) return
            stopped = true
            taskRevision++
            queue.forEach { id ->
                tasks[id] = Task("error", 0, "解密队列已停止，任务未执行", error = "本地解密队列已停止")
            }
            queue.clear()
            if (current == null) running = false
        }
        (worker as? ExecutorService)?.shutdown()
    }

    fun enqueue(rawIds: Iterable<Any?>): List<String> {
        val ids = rawIds.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
        require(ids.isNotEmpty()) { "未提供书籍 ID" }
        require(ids.all { id -> id.toLongOrNull()?.let { it > 0 && it.toString() == id } == true }) { "书籍 ID 无效" }
        val added = mutableListOf<String>()
        synchronized(lock) {
            checkActive()
            check(!updatingCache) { "正在更新本地缓存，请稍后再解密" }
            val previous = mutableMapOf<String, Task>()
            ids.forEach { id ->
                val status = tasks[id]?.status
                if (status != "queued" && status != "running") {
                    if (!running) tasks[id]?.let { previous[id] = it }
                    queue.addLast(id)
                    tasks[id] = Task("queued", 0, "排队中...")
                    added += id
                }
            }
            if (!running && queue.isNotEmpty()) {
                running = true
                try {
                    worker.execute(::drainQueue)
                } catch (error: RuntimeException) {
                    running = false
                    queue.clear()
                    added.forEach { tasks.remove(it) }
                    tasks.putAll(previous)
                    throw error
                }
            }
            if (added.isNotEmpty()) taskRevision++
        }
        return added
    }

    fun snapshot(): JSONObject = synchronized(lock) {
        val items = JSONObject()
        tasks.forEach { (id, task) -> items.put(id, task.toJson()) }
        JSONObject()
            .put("task_revision", taskRevision)
            .put("running", running)
            .put("current", current ?: JSONObject.NULL)
            .put("items", items)
    }

    fun isRunning(): Boolean = synchronized(lock) { running }

    fun <T> runWhileIdle(rawIds: Iterable<String>, action: () -> T): T {
        val ids = rawIds.map(String::trim).filter(String::isNotEmpty).toSet()
        synchronized(lock) {
            checkActive()
            check(!updatingCache) { "正在更新本地缓存" }
            check(!running && current == null && queue.isEmpty()) {
                "解密任务正在运行，请完成后再更新本地缓存"
            }
            updatingCache = true
        }
        // A root source may take minutes to update. Keep the queue reserved,
        // but let stop() on the UI thread acquire the monitor immediately.
        var updated = false
        try {
            return action().also { updated = true }
        } finally {
            synchronized(lock) {
                updatingCache = false
                if (updated) {
                    // Imports replace the entire database. Deletion only retires the selected books.
                    if (ids.isEmpty()) tasks.clear() else ids.forEach { tasks.remove(it) }
                    taskRevision++
                }
            }
        }
    }

    internal fun resolveChapterText(
        file: File, current: String?, deferredCache: MutableMap<File, String>? = null,
        resume: LocalResume? = null,
        onPlaceholder: () -> Unit = {},
    ): String {
        checkActive()
        val directory = requireNotNull(file.parentFile)
        val stamp = File(directory, ".${file.name}.sha256")
        fun digest(text: String) = FileTools.chapterDigest(directory.name, file.nameWithoutExtension, "", text)
        val cached = if (current == null && resume != null) resume.read(file.nameWithoutExtension)
            else verifiedLocalText(file)
        // A present but unreadable revision must never silently use an earlier version.
        val candidate = current ?: cached ?: return ""
        val body = chapterBodyContent(candidate)
        if (unavailableBody(body) != null) {
            if (candidate.isNotBlank()) onPlaceholder()
            return ""
        }
        if (current == null || current == cached) return candidate
        if (body.text.isEmpty()) {
            // A pure illustration is usable only after EPUB embedded a real image.
            deferredCache?.put(file, current)
            deferredCache?.put(stamp, digest(current))
        } else synchronized(RuntimePublication) {
            RuntimePublication.requireRecovered(paths.root)
            checkActive()
            JsonFiles.writeTextAtomic(file, current)
            JsonFiles.writeTextAtomic(stamp, digest(current))
        }
        return current
    }

    private fun drainQueue() {
        while (true) {
            val id = synchronized(lock) {
                if (queue.isEmpty()) {
                    running = false
                    current = null
                    taskRevision++
                    return
                }
                queue.removeFirst().also { next ->
                    current = next
                    taskRevision++
                    tasks[next] = Task("running", 0, "开始...")
                }
            }
            try {
                val result = decryptBook(id) { done, total, message ->
                    synchronized(lock) {
                        tasks[id]?.apply {
                            percent = if (total <= 0) 0 else done * 100 / total
                            this.message = message
                        }
                    }
                }
                synchronized(lock) {
                    tasks[id]?.apply {
                        taskRevision++
                        status = "done"
                        percent = 100
                        name = result.name
                        message = result.summary()
                    }
                }
                onOutputsChanged()
            } catch (error: Throwable) {
                val detail = error.message?.trim().takeUnless { it.isNullOrEmpty() }
                    ?: error.javaClass.simpleName
                synchronized(lock) {
                    tasks[id]?.apply {
                        taskRevision++
                        status = "error"
                        this.error = detail
                        message = "失败: $detail"
                    }
                }
            }
        }
    }

    internal fun chapterCacheDirectory(stem: String, bookId: Long) =
        File(File(paths.textCache, stem), bookId.toString())

    private fun decryptBook(
        rawBookId: String,
        progress: (done: Int, total: Int, message: String) -> Unit,
    ): CompletedBook {
        val bookId = rawBookId.toLongOrNull()
            ?: throw IllegalArgumentException("无效的书籍 ID: $rawBookId")
        checkActive()
        val book = CiweimaoDatabase.openReadOnly(paths.database).use { database ->
            database.getBook(bookId)
        }
        require(book.divisions.isNotEmpty()) { "数据库中未找到分卷信息" }

        checkActive()
        book.cover = try {
            book.coverUrl.takeIf(String::isNotBlank)?.let { web.getBytes(it) } ?: byteArrayOf()
        } catch (_: Exception) {
            byteArrayOf()
        }
        checkActive()
        book.description = web.getBookDescription(bookId).ifBlank { "简介获取失败" }
        checkActive()

        val stem = BookPublication.outputStem(paths, book.safeName, book.id.toString())
        val textCache = chapterCacheDirectory(stem, bookId)
        val imageCache = File(paths.imageCache, stem)

        val encryptedBook = File(paths.data, bookId.toString())
        val chapterFiles = indexVerifiedChapterFiles(encryptedBook, ::checkActive)
        requireRetainedCatalogue(rawBookId, emptySet(), book.divisions.chapterIds(), chapterFiles.keys)
        val keyFiles = indexCacheKeys(paths.keys, chapterFiles.keys, ::checkActive,
            cachedChapterIds(paths.data, ::checkActive))
        val total = book.divisions.sumOf { it.chapters.size }.coerceAtLeast(1)
        var done = 0
        var processed = 0
        val reusedIds = mutableSetOf<String>()
        var failed = 0
        var placeholders = 0
        val validDivisions = mutableListOf<Division>()
        val chapterNames = mutableSetOf<String>()

        var epubResult: EpubWriter.Result? = null
        val deferredCache = linkedMapOf<File, String>()
        val cacheDigests = mutableMapOf<String, String>()
        BookPublication.write(
            paths, stem, deferredCache = deferredCache, cacheDigests = cacheDigests, reusedIds = reusedIds,
            failures = { failed },
            // Even chapters marked as never downloaded may exist in an earlier online export.
            unavailable = { total - processed - failed },
            epubResult = { epubResult }, checkActive = ::checkActive,
        ) { outputTemporary, epub, chapterOutput, images ->
            val resume by lazy { LocalResume(paths, rawBookId, stem) }
            outputTemporary.bufferedWriter(Charsets.UTF_8).use { completeBook ->
                book.divisions.forEach { division ->
                    val validChapters = mutableListOf<Chapter>()
                    division.chapters.forEach chapterLoop@ { chapter ->
                        checkActive()
                        done += 1
                        progress(done, total, "解密: ${chapter.title}")
                        val chapterId = chapter.id.toString()
                        val encrypted = chapterFiles[chapterId]
                        val key = keyFiles[chapterId]
                        val decrypted = File(textCache, "$chapterId.txt")
                        chapter.encryptedFile = encrypted
                        chapter.keyFile = key
                        chapter.decryptedFile = decrypted

                        val current = if (encrypted != null && key != null) {
                            runCatching {
                                CiweimaoCrypto.decryptChapter(
                                    encrypted.readText(Charsets.UTF_8),
                                    key.readText(Charsets.UTF_8),
                                )
                            }.getOrDefault("")
                        } else if (encrypted == null) null else ""
                        var placeholder = false
                        chapter.content = resolveChapterText(decrypted, current, deferredCache,
                            if (current == null) resume else null) { placeholder = true }
                        if (placeholder) {
                            placeholders++
                            return@chapterLoop
                        }
                        if (chapter.content.isBlank()) {
                            if (encrypted != null || decrypted.exists() || chapter.downloaded) failed += 1
                            return@chapterLoop
                        }

                        if (current == null) reusedIds += chapterId
                        cacheDigests[chapterId] = FileTools.chapterDigest(bookId.toString(), chapterId, "", chapter.content)
                        // 成品排版：段首两个全角空格，段间空一行；缓存里仍是原始正文。
                        chapter.content = formatBodyParagraphs(chapter.content)
                        completeBook.append(chapter.title).append("\n\n")
                            .append(chapter.content).append("\n\n")
                        val safeTitle = FileTools.uniqueChapterName(
                            FileTools.sanitizeName(chapter.title).ifBlank { chapterId },
                            chapterNames,
                        )
                        File(chapterOutput, "$safeTitle.txt").writeText(chapter.content, Charsets.UTF_8)
                        validChapters += chapter
                        processed += 1
                    }
                    if (validChapters.isNotEmpty()) {
                        validDivisions += division.copy(chapters = validChapters)
                    }
                }
            }

            if (processed == 0) {
                if (chapterFiles.isNotEmpty() && keyFiles.isEmpty()) {
                    error("已找到 ${chapterFiles.size} 章缓存，但未匹配到配套文件，请核对同一来源的缓存目录")
                }
                if (keyFiles.isNotEmpty() && placeholders == 0) {
                    error("已匹配 ${keyFiles.size} 章配套文件，但未能读取有效正文，请核对缓存是否来自同一批次")
                }
                val detail = if (placeholders > 0) "，已跳过 $placeholders 章占位内容" else ""
                throw IllegalStateException("解密数量为 0$detail，请检查本地缓存文件是否完整")
            }
            book.divisions.clear()
            book.divisions += validDivisions
            progress(total, total, "正在生成 EPUB...")
            checkActive()
            epubResult = epubWriter.write(book, epub, images, imageCache, previousOutput = paths.output, checkActive = ::checkActive)
        }
        return CompletedBook(book.name, processed, reusedIds.size, failed, placeholders, checkNotNull(epubResult))
    }

    private fun Task.toJson(): JSONObject = JSONObject()
        .put("status", status)
        .put("percent", percent)
        .put("message", message)
        .put("name", name ?: JSONObject.NULL)
        .put("error", error ?: JSONObject.NULL)
}

/** Index once per book. A request for chapter 12 must never return chapter 123. */
internal fun indexChapterFiles(folder: File): Map<String, File> {
    val entries = mutableMapOf<String, File>()
    fun rank(id: String, name: String) = when (name) {
        id -> 0
        "$id.txt" -> 1
        else -> 2
    }
    if (!folder.exists()) return entries
    for (file in checkNotNull(folder.listFiles()) { "无法读取章节目录" }) {
        val id = chapterFileId(file.name) ?: continue
        if (!file.hasCacheContent() || FileTools.isSymbolicLink(file)) continue
        val previous = entries[id]
        if (previous == null || rank(id, file.name) < rank(id, previous.name) ||
            (rank(id, file.name) == rank(id, previous.name) && file.name < previous.name)) {
            entries[id] = file
        }
    }
    return entries
}

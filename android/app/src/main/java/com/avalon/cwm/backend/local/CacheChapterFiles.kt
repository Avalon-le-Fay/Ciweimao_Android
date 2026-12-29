package com.avalon.cwm.backend.local

import com.avalon.cwm.backend.core.FileTools
import java.io.File
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

// The reader and the importer must agree about what constitutes a chapter.
// A numeric prefix alone is not sufficient, for example for an attached PNG.
private val chapterName = Regex("""([1-9][0-9]*)(?:_[0-9]+)?(?:\.txt)?""")

internal fun chapterFileId(name: String): String? =
    chapterName.matchEntire(name)?.groupValues?.get(1)?.takeIf { it.toLongOrNull() != null }

// Read-only evidence for retention. Some legacy databases use TEXT ids,
// while the reader loads chapter_id as a Long. A noncanonical spelling
// can protect a key but must never authorize deleting it.
internal fun retainedChapterId(raw: String): String? {
    val prefix = raw.trimStart().removePrefix("+").takeWhile(Char::isDigit)
    return prefix.toLongOrNull()?.takeIf { it > 0L }?.toString()
}

/**
 * The key directory is shared by all books. A reference from an unselected book,
 * in either the catalogue or the actual files, always takes precedence.
 */
internal class CacheChapterReferences(
    private val selected: Set<String>,
    private val readable: Map<String, Set<String>>? = null,
) {
    private val catalogue = mutableMapOf<String, MutableSet<String>>()
    private val candidates = mutableSetOf<String>()
    private val retained = mutableSetOf<String>()
    val checkedFiles = mutableMapOf<String, Set<String>>()

    fun record(book: String?, chapter: String) {
        val canonical = retainedChapterId(chapter) ?: return
        if (chapter != canonical || book == null || book !in selected) {
            retained += canonical
        } else {
            catalogue.getOrPut(book) { mutableSetOf() } += chapter
            candidates += chapter
        }
    }

    fun inspectBooks(books: File, external: Boolean, checkActive: () -> Unit) {
        for (book in books.checkedChildren()) {
            checkActive()
            if (!book.name.all(Char::isDigit)) continue
            check(!FileTools.isSymbolicLink(book)) { "无法核对缓存目录中的链接" }
            if (!book.isDirectory) continue
            val chosen = book.name in selected
            val children = book.checkedChildren()
            for (file in children) {
                checkActive()
                if (!chosen) {
                    // An unknown legacy alias can only narrow deletion, never widen it.
                    retainedChapterId(file.name)?.let { retained += it }
                    continue
                }
                val chapter = chapterFileId(file.name)
                val regular = chapter != null && file.hasCacheContent() && !FileTools.isSymbolicLink(file)
                if (external) {
                    // The entire directory is staged. Never include unrelated files,
                    // subdirectories, empty placeholders or uncatalogued chapters.
                    require(regular && chapter in catalogue[book.name].orEmpty()) {
                        "原来源有无法确认归属的文件或子目录，仅可删除内部副本"
                    }
                    require(readable == null || chapter in readable[book.name].orEmpty()) {
                        "原来源有未登记为已下载的章节文件，可能包含已导出的 TXT，仅可删除内部副本"
                    }
                }
                if (chapter != null && regular) candidates += chapter
            }
            if (external && chosen) checkedFiles[book.name] = children.mapTo(mutableSetOf()) { it.name }
        }
    }

    fun deletable(external: Boolean = false): Set<String> {
        val owned = if (external) checkedFiles.values.flatMapTo(mutableSetOf()) { names ->
            names.mapNotNull(::chapterFileId)
        } else candidates
        return owned - retained
    }
}

// Only recognise a composite filename when its chapter exists. Keep the
// unqualified parser for deletion, which must not infer ownership from a prefix.
private val encodedFile = Regex("[a-zA-Z0-9+]+={0,2}")
private val attachedDocument = Regex("""(?i).*\.(?:txt|json|png|jpg|jpeg|gif|webp|epub|zip|pdf)""")
@OptIn(ExperimentalEncodingApi::class)
internal fun keyChapterId(name: String, knownChapters: Set<String> = emptySet()): String? {
    if (!encodedFile.matches(name)) return null
    val decoded = try {
        String(Base64.decode(name), Charsets.UTF_8)
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (attachedDocument.matches(decoded)) return null
    val digits = decoded.takeWhile { it in '0'..'9' }
        .takeIf { it.toLongOrNull()?.toString() == it && it != "0" } ?: return null
    // Some reader versions concatenate a nine-digit chapter and seven more
    // digits without a separator. Never match arbitrary shorter IDs.
    if (digits.length == 16 && digits == decoded && digits !in knownChapters) {
        val chapter = digits.take(9)
        if (chapter in knownChapters) return chapter
    }
    return digits
}

internal fun cachedChapterIds(books: File, checkActive: () -> Unit): Set<String> = buildSet {
    if (!books.exists()) return@buildSet
    for (book in books.checkedChildren()) {
        checkActive()
        if (!book.name.all(Char::isDigit) || !book.isDirectory || FileTools.isSymbolicLink(book)) continue
        for (file in book.checkedChildren()) {
            checkActive()
            chapterFileId(file.name)?.let(::add)
        }
    }
}

private fun sameContent(first: File, second: File): Boolean =
    first.length() == second.length() && FileTools.digest(first).contentEquals(FileTools.digest(second))

private fun indexVerifiedFiles(
    folder: File, label: String, checkActive: () -> Unit, identify: (String) -> String?,
): Map<String, File> {
    if (!folder.exists()) return emptyMap()
    val result = mutableMapOf<String, File>()
    for (file in folder.checkedChildren()) {
        checkActive()
        val id = identify(file.name) ?: continue
        if (!file.hasCacheContent() || FileTools.isSymbolicLink(file)) continue
        val previous = result[id]
        require(previous == null || sameContent(previous, file)) {
            "章节 $id 存在内容不同的多个$label，请核对来源后重新导入"
        }
        if (previous == null || file.name < previous.name) result[id] = file
    }
    return result
}

internal fun indexVerifiedChapterFiles(folder: File, checkActive: () -> Unit = {}): Map<String, File> =
    indexVerifiedFiles(folder, "正文文件", checkActive, ::chapterFileId)

internal fun indexCacheKeys(
    folder: File, chapters: Set<String>? = null, checkActive: () -> Unit = {},
    knownChapters: Set<String> = chapters.orEmpty(),
): Map<String, File> = indexVerifiedFiles(folder, "密钥文件", checkActive) { name ->
    keyChapterId(name, knownChapters)?.takeIf { chapters == null || it in chapters }
}

/** Do not combine a new body and an old key (or vice versa). Unchanged
 * components may be retained on an incremental refresh, including a key
 * shared by another book which is absent from this batch. */
internal fun checkCacheMerge(
    previous: File, incoming: File, incomingKeys: Map<String, File>, checkActive: () -> Unit = {},
    knownChapters: Set<String> = cachedChapterIds(previous, checkActive) + cachedChapterIds(incoming, checkActive),
): Int {
    fun books(root: File) = root.checkedChildren().filter { it.isDirectory && it.name.all(Char::isDigit) }
    val previousKeys = File(previous, "key").takeIf { it.isDirectory }?.checkedChildren().orEmpty()
        .filter { checkActive(); it.hasCacheContent() && !FileTools.isSymbolicLink(it) }
        .mapNotNull { file -> keyChapterId(file.name, knownChapters)?.let { it to file } }
        .groupBy({ it.first }, { it.second })
    val updated = mutableMapOf<String, Set<String>>()
    val message = "只更新了正文或密钥，无法确认属于同一批次，已保留原缓存。请同时导入配套文件"
    for (book in books(incoming)) {
        checkActive()
        val chapters = indexVerifiedChapterFiles(book, checkActive)
        updated[book.name] = chapters.keys
        val old by lazy { indexVerifiedChapterFiles(File(previous, book.name), checkActive) }
        for ((id, body) in chapters) {
            checkActive()
            if (id in incomingKeys || id !in previousKeys) continue
            require(old[id]?.let { sameContent(it, body) } == true) { message }
        }
    }
    if (incomingKeys.isNotEmpty()) for (book in books(previous)) {
        checkActive()
        for (file in book.checkedChildren()) {
            checkActive()
            val id = chapterFileId(file.name) ?: continue
            val replacement = incomingKeys[id] ?: continue
            if (!file.hasCacheContent() || id in updated[book.name].orEmpty()) continue
            val old = previousKeys[id]
            require(!old.isNullOrEmpty() && old.all { sameContent(it, replacement) }) { message }
        }
    }
    return updated.values.sumOf { it.size }
}

package com.avalon.cwm.backend.core

import java.io.File

data class Chapter(
    val id: Long,
    val title: String,
    val authAccess: Boolean = false,
    val downloaded: Boolean = false,
    var content: String = "",
    var encryptedFile: File? = null,
    var keyFile: File? = null,
    var decryptedFile: File? = null,
    val pendingNotice: Boolean = false,
)

data class Division(
    val id: Long,
    val title: String,
    val maxChapterIndex: Int = 0,
    val chapters: MutableList<Chapter> = mutableListOf(),
)

data class Book(
    val id: Long,
    var name: String = "未命名",
    var author: String = "佚名",
    var coverUrl: String = "",
    var cover: ByteArray = byteArrayOf(),
    var description: String = "",
    val divisions: MutableList<Division> = mutableListOf(),
) {
    val safeName: String
        get() = FileTools.sanitizeName(name).ifBlank { "Book_$id" }
}

data class LocalBookSummary(
    val id: String,
    val name: String,
    val author: String,
    val cover: String,
    val chaptersCached: Int,
    val unknown: Boolean,
    val chaptersPaired: Int = 0,
)

data class LibraryBookSummary(
    val id: String,
    val name: String,
    val author: String,
    val cover: String,
)

data class OutputSummary(
    val name: String,
    val size: Long,
    val type: String,
    /** Last write time (epoch millis): the generated file's "download finished" stamp. */
    val mtime: Long = 0L,
    val version: String = "",
)

enum class ChapterAccess(val wireValue: String) {
    FREE("free"),
    OWNED("owned"),
    LOCKED("locked");

    companion object {
        fun from(isPaid: Any?, authAccess: Any?): ChapterAccess {
            val paid = isPaid?.toString() == "1"
            val authorised = authAccess?.toString() == "1"
            return if (!paid) FREE else if (authorised) OWNED else LOCKED
        }
    }
}

data class ChapterSelection(
    val orderedIndexes: Set<Int> = emptySet(),
    val chapterIds: Set<String> = emptySet(),
) {
    companion object {
        private const val MAX_CHAPTERS = 100_000

        fun parse(raw: Any?, ids: Any? = null): ChapterSelection? {
            val chapterIds = linkedSetOf<String>()
            if (ids != null) {
                require(ids is org.json.JSONArray && ids.length() in 1..MAX_CHAPTERS) { "章节选择无效，请重新选择" }
                for (index in 0 until ids.length()) {
                    val id = ids.optString(index).trim()
                    require(id.isNotEmpty() && id.all { it in '0'..'9' }) { "章节 ID 无效" }
                    chapterIds += id
                }
            }
            val text = raw?.toString()?.trim().orEmpty()
            // A chapter-ids-only selection is complete on its own: the 指定章节
            // modal sends chapter_ids without a range string, and returning null
            // here made "download the checked chapters" fall back to the whole book.
            if (text.isEmpty() && chapterIds.isEmpty()) return null
            require(text.isEmpty() || chapterIds.isEmpty()) { "请使用章节 ID 或序号中的一种" }
            var remaining = MAX_CHAPTERS
            val indexes = linkedSetOf<Int>()
            text.replace('，', ',').replace('－', '-').split(',').forEach { rawPart ->
                val part = rawPart.trim()
                if (part.isEmpty()) return@forEach
                if ('-' in part) {
                    val pieces = part.split('-', limit = 2)
                    val first = pieces[0].trim().toIntOrNull()
                        ?: throw IllegalArgumentException("章节范围格式错误: $part")
                    val last = pieces[1].trim().toIntOrNull()
                        ?: throw IllegalArgumentException("章节范围格式错误: $part")
                    require(first > 0 && last > 0) { "章节序号必须为正整数" }
                    val range = if (first <= last) first..last else last..first
                    val size = range.last - range.first + 1
                    require(size <= remaining) { "章节范围超出限制" }
                    remaining -= size
                    indexes.addAll(range)
                } else {
                    val number = part.toIntOrNull()
                        ?: throw IllegalArgumentException("章节序号格式错误: $part")
                    require(number > 0 && remaining > 0) { "章节序号或范围超出限制" }
                    remaining -= 1
                    indexes += number
                }
            }
            return if (indexes.isNotEmpty() || chapterIds.isNotEmpty()) ChapterSelection(indexes, chapterIds)
            else throw IllegalArgumentException("未选择章节")
        }
    }
}

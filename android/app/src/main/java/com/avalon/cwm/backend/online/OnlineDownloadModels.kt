package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.core.ChapterSelection
import org.json.JSONArray
import org.json.JSONObject

data class OnlineDownloadRequest(
    val bookId: String,
    val displayName: String,
    val resume: Boolean,
    val selection: ChapterSelection?,
    val requestId: String = "",
    val loginRevision: String = "",
    val loginActive: () -> Boolean = { true },
    val queueActive: () -> Boolean = { true },
) {
    internal fun checkActive() {
        if (!queueActive()) throw CiweimaoException("下载队列已停止")
        if (!loginActive()) throw CiweimaoException("登录已变化，原下载任务已停止，请重新选择")
    }

    internal fun submissionDigest(): ByteArray {
        val choices = JSONArray().put(loginRevision).put(bookId).put(resume)
            .put(JSONArray(selection?.chapterIds.orEmpty().sorted()))
            .put(JSONArray(selection?.orderedIndexes.orEmpty().sorted()))
        return java.security.MessageDigest.getInstance("SHA-256").digest(choices.toString().toByteArray())
    }

    companion object {
        private val requestIdPattern = Regex("[A-Za-z0-9_-]{8,80}")

        internal fun parseBookId(value: String): String {
            val id = value.trim().trimStart('0')
            require(id.toLongOrNull()?.let { it > 0 && it.toString() == id } == true) { "书籍 ID 无效" }
            return id
        }

        internal fun parseRequestId(payload: JSONObject): String {
            if (!payload.has("request_id")) return ""
            val value = payload.opt("request_id")
            require(value is String && requestIdPattern.matches(value)) { "下载请求 ID 无效" }
            return value
        }
    }
}

internal fun OnlineDownloadRequest.selectChapters(
    chapters: List<OrderedOnlineChapter>,
): List<OrderedOnlineChapter> {
    val ids = selection?.chapterIds.orEmpty()
    val indexes = selection?.orderedIndexes.orEmpty()
    val selected = when {
        ids.isNotEmpty() -> chapters.filter { it.chapterId in ids }
        selection != null -> chapters.filter { it.sequence in indexes }
        else -> chapters
    }
    val seen = hashSetOf<String>()
    if (selected.any { chapter ->
            val id = chapter.chapterId
            id.toLongOrNull()?.let { it > 0 && it.toString() == id } != true
        }) throw CiweimaoException("目录包含无效章节 ID")
    if (selected.any { !seen.add(it.chapterId) }) {
        throw CiweimaoException("目录包含重复章节 ID，请刷新目录后重新选择")
    }
    if (ids.isNotEmpty() && seen != ids) {
        throw CiweimaoException("指定的章节已变化，请重新选择")
    }
    if (selection != null && ids.isEmpty() && (selected.isEmpty() || selected.size != indexes.size)) {
        throw CiweimaoException("指定的章节序号超出范围（本书共 ${chapters.size} 章）")
    }
    return selected
}

data class PendingChapter(
    val sequence: Int,
    val title: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("sequence", sequence)
        .put("title", title)
}

data class OnlineBookResult(
    val name: String,
    val got: Int,
    val locked: Int,
    val failed: Int,
    val pending: Int,
    val pendingChapters: List<PendingChapter>,
    val resumed: Int,
    val missingImages: Int = 0,
    val missingCover: Boolean = false,
    val firstFailure: ChapterFailure? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name)
        .put("got", got)
        .put("locked", locked)
        .put("failed", failed)
        .put("pending", pending)
        .put("pending_chaps", JSONArray(pendingChapters.map { listOf(it.sequence, it.title) }))
        .put("resumed", resumed)
        .put("missing_images", missingImages)
        .put("missing_cover", missingCover)
        .put("first_failure", firstFailure?.description)

    /**
     * Human-readable result, one concern per line.
     *
     * The old single line glued every field together with " · " and wrapped
     * badly on a phone: the counters ran together and the account name could
     * be split in the middle of its digits. Each logical group now owns its
     * own line so the task panel and the download log stay readable at any
     * width.
     */
    fun completionMessage(): String {
        val lines = mutableListOf<String>()
        val head = StringBuilder("完成: ").append(got).append(" 章")
        if (resumed > 0) head.append(" - 续传复用 ").append(resumed)
        lines += head.toString()

        val counts = mutableListOf<String>()
        if (locked > 0) counts += "未购 $locked"
        if (pending > 0) counts += "未审核 $pending"
        if (failed > 0) counts += "失败 $failed"
        if (missingImages > 0) counts += "缺少插图 $missingImages 张"
        if (missingCover) counts += "缺少封面"
        if (counts.isNotEmpty()) lines += counts.joinToString(" + ")
        firstFailure?.let { lines += it.description }

        if (pending > 0) {
            val shown = pendingChapters.joinToString(",") { it.sequence.toString() }
            if (shown.isNotEmpty()) lines += "第${shown}章 审核未通过"
        }
        return lines.joinToString("\n")
    }
}

/** Official BuyDownThread uses one fixed ten-slot download window. */
const val ONLINE_DOWNLOAD_WORKERS = 10
const val ONLINE_DOWNLOAD_BATCH_SIZE = 10
const val ONLINE_DOWNLOAD_RETRY_LIMIT = 5

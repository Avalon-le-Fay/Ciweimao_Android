package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.core.ChapterAccess
import com.avalon.cwm.backend.export.ChapterBodyContent
import com.avalon.cwm.backend.export.chapterBodyContent
import com.avalon.cwm.backend.core.CiweimaoCrypto
import com.avalon.cwm.backend.online.latest.LatestCdn
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.parser.Parser
import java.io.IOException

/** Read the catalogue shape used by each protocol generation. */
fun CiweimaoClient.getToc(bookId: String): JSONArray {
    val response = if (config.isLatest) {
        // This is the exact request shape observed in the 2.9.365 capture.
        call(
            "chapter/get_updated_chapter_by_division_new",
            mapOf("book_id" to bookId, "division_id" to "0"),
            method = "POST",
        )
    } else {
        call("chapter/get_updated_chapter_by_division_new", mapOf("book_id" to bookId))
    }
    return parseOnlineToc(response, bookId)
}

// Older responses omit book_id. When the server supplies it, never combine
// another book's metadata, chapter IDs or permissions with this request.
internal fun JSONObject.requireMatchingBookId(bookId: String) {
    if (isNull("book_id")) return
    val actual = opt("book_id")?.toString()?.trim().orEmpty()
    if (actual.isNotEmpty() && actual.trimStart('0') != bookId.trim().trimStart('0')) {
        throw CiweimaoException("返回的书籍 ID 与请求不符，请刷新后重试")
    }
}

internal fun JSONArray.requireMatchingBookIds(bookId: String) {
    for (index in 0 until length()) optJSONObject(index)?.requireMatchingBookId(bookId)
}

// An explicit empty volume is valid. Silently dropping a malformed volume can
// shift chapter selections and publish a partial book over a complete one.
internal fun parseOnlineToc(response: JSONObject, bookId: String): JSONArray {
    val data = response.optJSONObject("data")
    data?.requireMatchingBookId(bookId)
    val source = data?.optJSONArray("chapter_list")
        ?: throw CiweimaoException("书籍目录不完整，请刷新后重试")
    val divisions = JSONArray()
    var hasChapters = false
    for (divisionIndex in 0 until source.length()) {
        val division = source.optJSONObject(divisionIndex)
            ?: throw CiweimaoException("分卷目录不完整，请刷新后重试")
        division.requireMatchingBookId(bookId)
        val sourceChapters = division.optJSONArray("chapter_list")
            ?: throw CiweimaoException("分卷目录不完整，请刷新后重试")
        val chapters = JSONArray()
        for (chapterIndex in 0 until sourceChapters.length()) {
            val chapter = sourceChapters.optJSONObject(chapterIndex)
                ?: throw CiweimaoException("目录包含无效章节，请刷新后重试")
            chapter.requireMatchingBookId(bookId)
            hasChapters = true
            chapters.put(
                JSONObject()
                    .put("chapter_id", chapter.opt("chapter_id") ?: JSONObject.NULL)
                    .put("chapter_title", chapter.optString("chapter_title"))
                    .put("unit_hlb", chapter.opt("unit_hlb") ?: JSONObject.NULL)
                    .put("is_paid", chapter.opt("is_paid") ?: JSONObject.NULL)
                    .put("auth_access", chapter.opt("auth_access") ?: JSONObject.NULL)
                    .put("is_valid", chapter.opt("is_valid") ?: JSONObject.NULL)
                    .put("is_download", chapter.opt("is_download") ?: JSONObject.NULL)
                    .put(
                        "access",
                        ChapterAccess.from(
                            chapter.opt("is_paid"),
                            chapter.opt("auth_access"),
                        ).wireValue,
                    ),
            )
        }
        divisions.put(
            JSONObject()
                .put("division_id", division.opt("division_id") ?: JSONObject.NULL)
                .put("division_index", division.opt("division_index") ?: JSONObject.NULL)
                .put("division_name", division.optString("division_name"))
                .put("chapters", chapters),
        )
    }
    if (!hasChapters) throw CiweimaoException("书籍目录为空，请刷新后重试")
    return divisions
}

/** The 2.9.365 app obtains chapter content through its official batch chain. */
fun CiweimaoClient.getChapterText(chapterId: String): ChapterTextResult {
    if (config.isLatest) {
        val command = getChapterDownloadCommand(listOf(chapterId))
        val result = downloadChapterBatch(listOf(chapterId), command)[chapterId]
            ?: ChapterTextResult(null, null, "error")
        if (result.status == "ok" && !result.content.isNullOrBlank()) completeChapterDownload()
        return result
    }

    val commandResponse = call("chapter/get_chapter_cmd", mapOf("chapter_id" to chapterId))
    val command = commandResponse.optJSONObject("data")?.optString("command").orEmpty()
    if (command.isEmpty()) return ChapterTextResult(null, null, "locked")

    val info = call(
        "chapter/get_cpt_ifm",
        mapOf("chapter_id" to chapterId, "chapter_command" to command),
    ).optJSONObject("data")?.optJSONObject("chapter_info") ?: JSONObject()
    return parseLegacyChapter(chapterId, info) { encrypted ->
        CiweimaoCrypto.decryptOnlineResponse(encrypted, command)
    }
}

internal fun parseLegacyChapter(
    chapterId: String,
    info: JSONObject,
    decrypt: (String) -> ByteArray,
): ChapterTextResult {
    if (info.has("chapter_id") && info.opt("chapter_id")?.toString() != chapterId) {
        throw CiweimaoDecryptException("章节 ID 与请求不符")
    }
    val title = cleanChapterTitle((info.opt("chapter_title") as? String).orEmpty())
    unavailableChapter(title, info)?.let { return it }

    val encrypted = info.opt("txt_content") as? String
    if (encrypted.isNullOrBlank()) return ChapterTextResult(title, null, "empty")
    val text = try {
        decrypt(encrypted).decodeToString(throwOnInvalidSequence = true)
    } catch (error: Throwable) {
        throw CiweimaoDecryptException("章节正文解密失败", error)
    }
    return chapterBody(title, text, info)
}

fun CiweimaoClient.getChapterDownloadCommand(
    chapterIds: List<String>,
    retries: Int = config.retries,
): String {
    require(chapterIds.isNotEmpty()) { "批量章节不能为空" }
    val response = call(
        "chapter/get_chapter_download_cmd",
        mapOf("chapter_id" to chapterIds.joinToString(",")),
        method = "POST",
        retries = retries,
    )
    return response.optJSONObject("data")?.optString("command").orEmpty()
        .ifEmpty { throw CiweimaoException("批量下载命令为空") }
}

/** Decode data.chapter_infos with SHA-256(batch-command) and map by chapter_id. */
fun CiweimaoClient.downloadChapterBatch(
    chapterIds: List<String>,
    command: String,
    retries: Int = config.retries,
): Map<String, ChapterTextResult> {
    require(chapterIds.isNotEmpty()) { "批量章节不能为空" }
    require(command.isNotEmpty()) { "批量下载命令不能为空" }
    val response = call(
        "chapter/download_cpt",
        mapOf(
            "chapter_command" to command,
            "chapter_id" to chapterIds.joinToString(","),
        ),
        method = "POST",
        retries = retries,
    )
    val encrypted = response.optJSONObject("data")?.optString("chapter_infos").orEmpty()
    if (encrypted.isEmpty()) throw CiweimaoDecryptException("批量章节数据为空")

    val infos = try {
        JSONArray(
            CiweimaoCrypto.decryptOnlineResponse(encrypted, command)
                .decodeToString(throwOnInvalidSequence = true),
        )
    } catch (error: Throwable) {
        throw CiweimaoDecryptException("批量章节数据解密失败", error)
    }

    return parseChapterBatch(chapterIds, infos) { url -> LatestCdn.fetchText(url, config.userAgent()) }
}

internal fun parseChapterBatch(
    chapterIds: List<String>,
    infos: JSONArray,
    fetchText: (String) -> String,
): Map<String, ChapterTextResult> {
    val requested = chapterIds.toHashSet()
    val results = linkedMapOf<String, ChapterTextResult>()
    for (index in 0 until infos.length()) {
        val info = infos.optJSONObject(index) ?: continue
        val chapterId = info.opt("chapter_id")?.toString().orEmpty()
        if (chapterId !in requested || chapterId in results) {
            throw CiweimaoException("章节响应包含未知或重复的章节，请重新下载")
        }
        val title = (info.opt("chapter_title") as? String)?.let(::cleanChapterTitle)?.takeIf(String::isNotBlank)
        val blocked = unavailableChapter(title, info)
        if (blocked != null) {
            results[chapterId] = blocked
            continue
        }
        val raw = (info.opt("txt_content") as? String).orEmpty()
        val text = if (raw.startsWith("http://") || raw.startsWith("https://")) {
            try {
                fetchText(raw)
            } catch (error: Exception) {
                // Only this chapter depends on the CDN object. A failed request,
                // invalid URL or malformed payload must not discard its siblings.
                if (error !is IOException && error !is IllegalArgumentException) throw error
                results[chapterId] = ChapterTextResult(title, null, "error", ChapterFailure.CDN)
                continue
            }
        } else raw
        results[chapterId] = chapterBody(title, text, info)
    }
    return results
}

// Review and permission status may have changed since the catalogue was read.
// Check the actual response before decrypting content or following a CDN URL.
private fun unavailableChapter(title: String?, info: JSONObject): ChapterTextResult? = when {
    isUnreviewedChapterMeta(info.opt("chapter_title"), info.opt("is_valid")) -> ChapterTextResult(title, null, "pending")
    ChapterAccess.from(info.opt("is_paid"), info.opt("auth_access")) == ChapterAccess.LOCKED ->
        ChapterTextResult(title, null, "locked")
    else -> null
}

private const val AUTHOR_NOTE_SEPARATOR = "\n\n\n——作者的话——\n\n"

private fun chapterBody(title: String?, raw: String, info: JSONObject): ChapterTextResult {
    var text = normalizeChapterText(raw)
    unavailableBody(text)?.let { return ChapterTextResult(title, null, it) }
    val authorSay = normalizeChapterText((info.opt("author_say") as? String).orEmpty().trim())
    if (authorSay.isNotBlank()) {
        text = text.trimEnd() + AUTHOR_NOTE_SEPARATOR + authorSay
    }
    return ChapterTextResult(title, text, "ok")
}

fun CiweimaoClient.completeChapterDownload() {
    call("chapter/check_download_cpt", method = "POST")
}

// Preserve entity boundaries until rendering. Decoding &lt;br&gt; before the EPUB
// parser would turn a literal example in the story into a line break.
private val paragraphBreak = Regex("""</?p\b[^>]*>|<br\b[^>]*>""", RegexOption.IGNORE_CASE)
private val imageTag = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)

internal fun normalizeChapterText(value: String): String {
    val normalized = if (!paragraphBreak.containsMatchIn(value)) value
    else paragraphBreak.replace(value, "\n").lineSequence()
        .map { it.trim(' ', '\t') }
        .filter(String::isNotEmpty)
        .joinToString("\n")
    // Escape a literal heading before joining the separate author_say field.
    // The cache preserves entities and both TXT and EPUB decode them once.
    if ("——作者的话——" !in normalized) return normalized
    return normalized.lineSequence().joinToString("\n") { line ->
        if (line.trim() == "——作者的话——") line.replaceFirst("—", "&#8212;") else line
    }
}

internal fun onlinePlainText(value: String): String {
    if ('&' !in value) return value
    return buildString {
        var start = 0
        for (image in imageTag.findAll(value)) {
            append(Parser.unescapeEntities(value.substring(start, image.range.first), false))
            append(image.value)
            start = image.range.last + 1
        }
        append(Parser.unescapeEntities(value.substring(start), false))
    }
}

// Apply the same rules to resume files, freshly fetched text and the EPUB body.
internal fun unavailableBody(value: String): String? = unavailableBody(chapterBodyContent(value))

internal fun unavailableBody(body: ChapterBodyContent): String? = when {
    body.text.isBlank() && body.imageUrls.isEmpty() -> "empty"
    body.imageUrls.isEmpty() && isUnreviewedChapterBody(body.text) -> "pending"
    else -> null
}

/** Shared by the picker and queue. A missing price is not evidence of free access. */
internal fun applyChapterPermissions(divisions: JSONArray, permissions: JSONArray) {
    val byId = mutableMapOf<String, JSONObject>()
    for (index in 0 until permissions.length()) {
        val permission = permissions.optJSONObject(index) ?: continue
        val id = permission.optString("chapter_id")
        require(byId.put(id, permission) == null) { "章节权限重复，请刷新目录" }
    }
    for (index in 0 until divisions.length()) {
        val chapters = divisions.getJSONObject(index).getJSONArray("chapters")
        for (i in 0 until chapters.length()) {
            val row = chapters.getJSONObject(i)
            val permission = byId[row.optString("chapter_id")]
            fun field(name: String) = permission?.opt(name)?.takeUnless { it == JSONObject.NULL } ?: row.opt(name)
            val amount = ChapterWallet.parseAmount(field("unit_hlb"))
            val authorized = field("auth_access")?.toString() == "1"
            val paid = field("is_paid")?.toString()
            val free = paid != "1" && (amount?.signum() == 0 || (amount == null && paid == "0"))
            val access = when {
                free -> ChapterAccess.FREE
                authorized -> ChapterAccess.OWNED
                else -> ChapterAccess.LOCKED
            }
            val pending = isUnreviewedChapterMeta(row.opt("chapter_title"), row.opt("is_valid"))
            val downloaded = field("is_download")?.toString() == "1"
            row.put("auth_access", field("auth_access") ?: JSONObject.NULL)
                .put("unit_hlb", amount?.toPlainString() ?: JSONObject.NULL)
                .put("price_unknown", amount == null)
                .put("access", access.wireValue)
                .put("owned", access == ChapterAccess.OWNED)
                .put("readable", access != ChapterAccess.LOCKED)
                .put("pending", pending)
                .put("is_download", downloaded)
                .put("downloadable", access != ChapterAccess.LOCKED && !pending)
        }
    }
}

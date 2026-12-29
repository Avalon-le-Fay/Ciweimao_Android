package com.avalon.cwm.backend.export

import com.avalon.cwm.backend.core.FileTools
import org.json.JSONObject
import java.io.File

/** Counts are occurrences, not unique URLs. An absent inventory is distinct from a
 * verified text-only publication. Older inventories only counted the whole chapter. */
internal data class ChapterPages(val total: Map<String, Int>, val body: Map<String, Int>?) {
    fun writeTo(record: JSONObject) {
        record.put("image_counts", JSONObject(total))
        record.put("body_image_counts", body?.let { JSONObject(it) })
        record.put("explicit_body_boundary", body != null)
    }

    fun missingFrom(next: ChapterPages): String? = total.keys.firstOrNull { id ->
        (next.total[id] ?: 0) < total.getValue(id) ||
            (body != null && (next.body?.get(id) ?: 0) < (body[id] ?: 0))
    }

    // A total from an old index is an upper bound on its body count. When
    // the new body alone meets it, an author's note cannot mask a loss.
    fun needsPartCheck(next: ChapterPages?): Boolean = body == null && total.any { (id, count) ->
        (next?.body?.get(id) ?: 0) < count
    }

    companion object {
        val EMPTY = ChapterPages(emptyMap(), emptyMap())

        fun read(record: JSONObject, ids: Set<String>): ChapterPages? {
            if (!record.has("image_counts")) return null
            fun counts(key: String): Map<String, Int> {
                val map = record.getJSONObject(key)
                return map.keys().asSequence().associateWith { id ->
                    val count = map.opt(id)
                    check(id in ids && count is Int && count > 0) { "无法核对原有章节插图" }
                    count
                }
            }
            val total = counts("image_counts")
            val body = if (record.has("body_image_counts")) counts("body_image_counts") else null
            check(body == null || body.all { (id, n) -> n <= (total[id] ?: 0) }) { "正文插图数与章节不符" }
            // Older body counts were inferred from visible paragraph text.
            // Both undercounts and overcounts are possible with old markup.
            return ChapterPages(total, body?.takeIf { total.isEmpty() || record.optBoolean("explicit_body_boundary") })
        }
    }
}

/**
 * Old writers serialized the ID array in reading order. Reconstruct that order
 * from whole, verified chapter bodies in the combined TXT, never from filenames
 * (titles may be corrected or repeated) or the order of JSON object keys.
 */
internal fun recoverPartPages(
    text: File, ids: Set<String>, parts: Map<File, String>, embeddedUrls: Set<String>? = null,
    retainedParts: File? = null, minimumAssets: Int = 0,
): ChapterPages? {
    if (!text.isFile || FileTools.isSymbolicLink(text) || parts.size != ids.size) return null
    // Keep only fingerprints and line counts in memory while scanning a large book.
    val lengths = mutableMapOf<String, MutableSet<Int>>()
    val originals = mutableMapOf<String, File?>()
    val remaining = parts.values.groupingBy { it }.eachCount().toMutableMap()
    for ((part, expected) in parts) {
        val raw = FileTools.readCachedText(part) ?: return null
        if (FileTools.sha256(raw) != expected) return null
        // Repeated bodies have no unique filename for comparing an edit.
        originals[expected] = if (expected in originals) null else part
        val key = FileTools.sha256(raw.substringBefore('\n'))
        val lines = raw.count { it == '\n' }
        lengths.getOrPut(key) { sortedSetOf() }.add(lines)
    }
    val totals = mutableMapOf<String, Int>()
    val bodies = mutableMapOf<String, Int>()
    val order = ids.iterator()
    val observed = mutableSetOf<String>()
    fun countPages(fragment: String): Int {
        if (!fragment.contains("<img", ignoreCase = true)) return 0
        // TXT can contain a decoded, unfinished example (including an
        // unclosed quoted attribute) before a real tag. Parse each candidate
        // independently so one token cannot hide the following images.
        var start = imageStart.find(fragment) ?: return 0
        var count = 0
        while (true) {
            val next = start.next()
            val candidate = fragment.substring(start.range.first, next?.range?.first ?: fragment.length)
            val url = parseChapterBody(candidate).selectFirst("img")?.attr("src")?.trim()
            if (!url.isNullOrEmpty() && (embeddedUrls == null || url in embeddedUrls)) {
                observed.add(url)
                count++
            }
            start = next ?: break
        }
        return count
    }
    text.bufferedReader().use { input ->
        // Look ahead only as far as the longest candidate. Do not consume a
        // later heading or body when a short chapter is followed by a long one.
        val ahead = ArrayDeque<String>()
        while (remaining.isNotEmpty()) {
            val line = if (ahead.isEmpty()) input.readLine() ?: return null else ahead.removeFirst()
            if (line.isBlank()) continue
            val candidates = lengths[FileTools.sha256(line)] ?: continue
            val buffer = StringBuilder(line)
            var read = 0
            var consume = 0
            var matched: String? = null
            var length = 0
            lookAhead@ for (lines in candidates) {
                while (read < lines) {
                    if (read == ahead.size) ahead.addLast(input.readLine() ?: break@lookAhead)
                    buffer.append('\n').append(ahead[read++])
                }
                val digest = FileTools.sha256(buffer.toString())
                if (digest in remaining) {
                    consume = read
                    matched = digest
                    length = buffer.length
                }
            }
            // A volume or heading can share the opening of a chapter.
            val digest = matched ?: continue
            repeat(consume) { ahead.removeFirst() }
            val copies = remaining.getValue(digest)
            if (copies == 1) remaining.remove(digest) else remaining[digest] = copies - 1
            val id = order.next()
            val part = originals.getValue(digest)
            val raw = buffer.substring(0, length)
            // Decoding entities can turn ordinary prose into an apparent separator.
            // Only discount note images when the entire chapter is unchanged and
            // the caller verified that its original assets are still in place.
            val note = chapterNoteRange(raw)?.takeIf {
                retainedParts != null && part != null &&
                    FileTools.readCachedText(File(retainedParts, part.name)) == raw
            }
            val body = countPages(if (note == null) raw else raw.substring(0, note.first))
            val total = body + if (note == null) 0 else countPages(raw.substring(note.last + 1))
            if (total > 0) totals[id] = total
            if (body > 0) bodies[id] = body
        }
    }
    if (observed.size < minimumAssets || embeddedUrls != null && observed != embeddedUrls) return null
    return ChapterPages(totals, bodies)
}

// A labelled example can also be a real, repeated image in decoded TXT.
// Only a verified inventory may exclude an unrelated URL.
private val imageStart = Regex("""<img(?=[\s/>])""", RegexOption.IGNORE_CASE)

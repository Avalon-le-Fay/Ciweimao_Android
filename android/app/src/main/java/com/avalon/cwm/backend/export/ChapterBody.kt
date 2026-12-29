package com.avalon.cwm.backend.export

import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser

internal const val CHAPTER_BODY_END = "<!--cwm-body-end-->"

internal data class ChapterBodyContent(val text: String, val imageUrls: Set<String>)

private val authorNote = Regex("""(?m)^[\t\p{Zs}]*——作者的话——[\t\p{Zs}]*\r?$""")
private val invisible = Regex("""[\p{Cf}\u034F\uFE00-\uFE0F\uFFFD]""")

internal fun chapterNoteRange(raw: String): IntRange? =
    if ("——作者的话——" in raw) authorNote.find(raw)?.range else null

internal fun chapterMainBody(raw: String): String =
    chapterNoteRange(raw)?.let { raw.substring(0, it.first) } ?: raw

/** Inspect only the main body. An author's note cannot replace a missing chapter. */
internal fun chapterBodyContent(raw: String): ChapterBodyContent {
    val body = chapterMainBody(raw)
    if ('<' !in body) {
        val text = if ('&' in body) Parser.unescapeEntities(body, false) else body
        return ChapterBodyContent(visibleText(text), emptySet())
    }
    val rendered = parseChapterBody(body).body()
    val images = rendered.select("img").mapNotNullTo(linkedSetOf()) {
        it.attr("src").trim().takeIf(String::isNotEmpty)
    }
    return ChapterBodyContent(visibleText(rendered.text()), images)
}

private fun visibleText(text: String): String =
    invisible.replace(XML_ILLEGAL.replace(text, ""), "").trim()

internal val XML_ILLEGAL = Regex("""[\x00-\x08\x0B\x0C\x0E-\x1F\uFFFE\uFFFF]""")
private val TAG_START = Regex("""</?([a-zA-Z][a-zA-Z0-9]*)(?=[/>\s])|<""")
private val BODY_TAGS = setOf(
    "p", "br", "img", "div", "span", "a", "section", "blockquote", "pre", "code", "hr",
    "strong", "b", "em", "i", "u", "del", "s", "sup", "sub", "small", "ruby", "rt", "rp",
    "ul", "ol", "li", "table", "thead", "tbody", "tr", "td", "th", "figure", "figcaption",
    "h1", "h2", "h3", "h4", "h5", "h6", "script", "style", "iframe", "object", "embed",
)

// Angle-bracket dialogue and game status labels are ordinary prose. Protect
// them before HTML parsing so names such as <NPC> and <HP:100> survive.
internal fun isProseTag(name: String) = name.lowercase() !in BODY_TAGS

internal fun parseChapterBody(raw: String): Document {
    val text = XML_ILLEGAL.replace(replaceBookTags(raw), "")
    val markup = TAG_START.replace(text) { match ->
        if (!isProseTag(match.groupValues[1])) match.value else "&lt;" + match.value.drop(1)
    }
    return Jsoup.parseBodyFragment(markup).apply {
        select("script,style,iframe,object,embed").remove()
        select("span,a").unwrap()
    }
}

internal fun replaceBookTags(raw: String): String {
    val output = StringBuilder(raw.length)
    var cursor = 0
    while (cursor < raw.length) {
        val start = raw.indexOf("<Book", cursor)
        if (start < 0) {
            output.append(raw, cursor, raw.length)
            break
        }
        output.append(raw, cursor, start)
        var jsonStart = start + "<Book".length
        while (jsonStart < raw.length && raw[jsonStart].isWhitespace()) jsonStart += 1
        if (jsonStart >= raw.length || raw[jsonStart] != '{') {
            output.append("<Book")
            cursor = start + "<Book".length
            continue
        }
        val jsonEnd = findJsonObjectEnd(raw, jsonStart)
        if (jsonEnd < 0) {
            output.append(raw, start, raw.length)
            break
        }
        var tagEnd = jsonEnd + 1
        while (tagEnd < raw.length && raw[tagEnd].isWhitespace()) tagEnd += 1
        if (tagEnd >= raw.length || raw[tagEnd] != '>') {
            output.append(raw, start, jsonEnd + 1)
            cursor = jsonEnd + 1
            continue
        }
        val data = runCatching {
            JSONObject(raw.substring(jsonStart, jsonEnd + 1))
        }.getOrNull()
        if (data == null) {
            output.append(raw, start, tagEnd + 1)
        } else {
            output.append("此为作者推书，书名：")
                .append(escapeXml(data.optString("book_name")))
                .append("，ID：")
                .append(escapeXml(data.optString("book_id")))
        }
        cursor = tagEnd + 1
    }
    return output.toString()
}

private fun findJsonObjectEnd(value: String, start: Int): Int {
    var depth = 0
    var inString = false
    var escaped = false
    for (index in start until value.length) {
        val character = value[index]
        if (inString) {
            when {
                escaped -> escaped = false
                character == 92.toChar() -> escaped = true
                character == '\"' -> inString = false
            }
            continue
        }
        when (character) {
            '\"' -> inString = true
            '{' -> depth += 1
            '}' -> {
                depth -= 1
                if (depth == 0) return index
                if (depth < 0) return -1
            }
        }
    }
    return -1
}

internal fun escapeXml(value: String): String = value
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
    .replace("'", "&apos;")

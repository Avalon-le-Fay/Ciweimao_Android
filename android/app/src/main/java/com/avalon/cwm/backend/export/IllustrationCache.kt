package com.avalon.cwm.backend.export

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.server.readImageBytes
import org.json.JSONObject
import java.io.File
import java.util.zip.CRC32

/** Both the resume decision and the writer must reject missing or substituted images. */
internal class IllustrationCache(
    private val previous: File, private val output: File?, private val illustrations: List<String>?,
) {
    private val byUrl by lazy { readUrlMap() }

    // Recover the URL inventory of an old export only when every recorded
    // attachment is still present in the new cache with exactly the same bytes.
    fun retainedUrls(files: Map<String, String>): Set<String>? {
        if (files.isEmpty()) return null
        val retained = byUrl.filterValues { it.name in files }
        if (retained.values.map { it.name }.toSet() != files.keys || retained.size != files.size) return null
        return retained.keys.takeIf {
            retained.values.all { entry ->
                val file = File(previous, entry.name)
                file.isFile && !FileTools.isSymbolicLink(file) &&
                    FileTools.hexDigest(FileTools.digest(file)) == files[entry.name]
            }
        }
    }

    fun read(url: String): ByteArray? {
        val entry = byUrl[url] ?: return null
        val file = File(previous, entry.name)
        if (!file.isFile || FileTools.isSymbolicLink(file)) return null
        val bytes = runCatching { file.inputStream().use { readImageBytes(it, file.length()) } }.getOrNull()
            ?: return null
        if (bytes.isEmpty()) return null
        if (entry.expected != null && entry.expected != "${bytes.size}:${CRC32().apply { update(bytes) }.value}") return null
        return bytes.takeIf { runCatching { FileTools.detectImage(it) }.isSuccess }
    }

    private data class CachedImage(val name: String, val expected: String?)

    private fun readUrlMap(): Map<String, CachedImage> {
        val file = File(previous.parentFile, ".${previous.name}.urlmap.json")
        val raw = FileTools.readCachedText(file) ?: return emptyMap()
        val marker = output?.let { FileTools.publicationInfo(it, previous.name) }
        if (marker != null && marker.exists()) {
            val info = JsonFiles.readObject(marker) ?: return emptyMap()
            if (info.has("urlmap_sha256") && info.opt("urlmap_sha256") != FileTools.sha256(raw)) return emptyMap()
        }
        val json = try { JSONObject(raw) } catch (_: org.json.JSONException) { return emptyMap() }
        val numbered = Regex("""img_([0-9]+)\.[^.]+""")
        return buildMap {
            json.keys().forEach { key ->
                val name = json.optString(key).trim()
                if (name.isNotEmpty() && '/' !in name && '\\' !in name && name != "." && name != "..") {
                    val expected = if (illustrations != null) {
                        val at = numbered.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
                        illustrations.getOrNull(at) ?: return@forEach
                    } else null
                    put(key, CachedImage(name, expected))
                }
            }
        }
    }
}

internal fun extractImageUrls(raw: String): List<String> {
    if (!raw.contains("<img", ignoreCase = true) && !raw.contains("<Book")) {
        return emptyList()
    }
    fun urls(fragment: String) = parseChapterBody(fragment).select("img").map { it.attr("src").trim() }
    val note = chapterNoteRange(raw) ?: return urls(raw).distinct()
    return (urls(raw.substring(0, note.first)) + urls(raw.substring(note.last + 1))).distinct()
}

package com.avalon.cwm.backend.export

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.parser.Parser
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** Track real chapters across updates. A pending notice is not retained body text. */
internal class EpubChapters(
    val bookId: String?,
    val ids: Set<String>,
    val count: Int,
    val missingImages: Set<String> = emptySet(),
    val illustrations: List<String> = emptyList(),
    val illustrationsKnown: Boolean = false,
    val cacheKind: String? = null,
    val cacheDigests: JSONObject? = null,
) {
    val hasCompleteIds: Boolean get() = bookId != null && count > 0 && ids.size == count

    fun toJson(): JSONObject = JSONObject()
        .put("book_id", bookId ?: JSONObject.NULL)
        .put("missing_illustrations", "illustrations" in missingImages)
        .put("illustrations", JSONArray(illustrations))
        .put("ids", JSONArray(ids)).put("count", count)

    fun checkReplacement(next: EpubChapters?) {
        checkNotNull(next) { "无法核对新成品的章节，已保留原成品" }
        checkReplacement(next.bookId, next.ids, next.count)
    }

    fun checkReplacement(nextBook: String?, nextIds: Set<String>, nextCount: Int = nextIds.size) {
        check(bookId == null || nextBook == bookId) {
            "已有同名成品属于另一本书，已保留原成品，请先导出并移走同名文件"
        }
        check(nextCount >= count && nextIds.containsAll(ids)) {
            "新目录缺少原有章节，已保留原成品，请核对目录"
        }
    }

    /** Older local catalogues could repeat a volume or chapter. The chapter count
     * may shrink only if all three representations prove that the copies agree. */
    fun canDeduplicate(oldEpub: File, nextEpub: File, next: EpubChapters?): Boolean {
        if (next == null || !next.hasCompleteIds || bookId != next.bookId || count <= ids.size ||
            ids.isEmpty() || !next.ids.containsAll(ids) || illustrations.isNotEmpty() ||
            next.illustrations.isNotEmpty() || missingImages.isNotEmpty() || next.missingImages.isNotEmpty()) return false
        val old = localBodies(oldEpub) ?: return false
        val updated = next.localBodies(nextEpub) ?: return false
        return old.all { (id, body) -> body == updated[id] }
    }

    // Editions before 2.1.7 lack chapter IDs. Compare the rendered body
    // (including the heading), preserving multiplicity and order on append.
    fun coversLegacy(previous: File, replacement: File): Boolean {
        if (!previous.isFile || FileTools.isSymbolicLink(previous)) return false
        fun bodies(file: File): List<String> = ZipFile(file).use { zip ->
            zip.entries().asSequence().mapNotNull { entry ->
                val match = chapter.matchEntire(entry.name) ?: return@mapNotNull null
                if (match.groupValues[2] == "p") return@mapNotNull null
                val html = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                val body = html.substringAfter("<body>", "").substringBefore("</body>", "")
                if (body.endsWith("</h1><p>本章节内容未审核通过</p>")) return@mapNotNull null
                check(body.isNotBlank()) { "无法核对旧版章节内容，请保留原件并另存" }
                FileTools.sha256(body)
            }.toList()
        }
        val old = bodies(previous)
        if (old.size != count) return false
        val updated = bodies(replacement).iterator()
        return old.all { expected -> updated.asSequence().any { it == expected } }
    }

    private fun localBodies(epub: File): Map<String, Pair<String, String>>? {
        val output = epub.parentFile ?: return null
        val text = File(output, "${epub.nameWithoutExtension}.txt")
        val parts = File(output, "txt/${epub.nameWithoutExtension}")
        if (!text.isFile || !epub.isFile || parts.list()?.size != count ||
            listOf(epub, parts, text).any(FileTools::isSymbolicLink)) return null
        val whole = MessageDigest.getInstance("SHA-256")
        val seenNames = mutableSetOf<String>()
        val bodies = mutableMapOf<String, Pair<String, String>>()
        ZipFile(epub).use { zip ->
            for (entry in zip.entries()) {
                val match = chapter.matchEntire(entry.name) ?: continue
                val (book, kind, id) = match.destructured
                if (book != bookId || kind != "c" || id !in ids) return null
                val heading = prefix(zip, entry).substringAfter("<title>", "").substringBefore("</title>", "")
                if (heading.isBlank()) return null
                val title = Parser.unescapeEntities(heading, false)
                val name = FileTools.uniqueChapterName(FileTools.sanitizeName(title).ifBlank { id }, seenNames)
                val body = FileTools.readCachedText(File(parts, "$name.txt")) ?: return null
                whole.update("$title\n\n$body\n\n".toByteArray(Charsets.UTF_8))
                val digest = MessageDigest.getInstance("SHA-256")
                zip.getInputStream(entry).use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val length = input.read(buffer)
                        if (length < 0) break
                        digest.update(buffer, 0, length)
                    }
                }
                val value = digest.digest().joinToString("") { "%02x".format(it) } to FileTools.sha256(body)
                val previous = bodies.put(id, value)
                if (previous != null && previous != value) return null
            }
        }
        return bodies.takeIf { it.keys == ids && seenNames.size == count && whole.digest().contentEquals(FileTools.digest(text)) }
    }

    companion object {
        fun index(output: File, stem: String) = File(output, ".$stem.chapters.json")
        const val MISSING_IMAGE_PREFIX = "cwm-missing:"
        private val digits = Regex("[0-9]+")

        // Preserve duplicates. Two URLs may yield identical images.
        fun isCover(path: String): Boolean {
            val name = path.substringAfterLast('/').lowercase()
            return name.startsWith("cover.") && name != "cover.xhtml"
        }

        fun illustrationKeys(zip: ZipFile): List<String> = zip.entries().asSequence()
            .filter { !it.isDirectory && "/images/" in it.name && !isCover(it.name) }
            .map { "${it.size}:${it.crc}" }.toList()

        // If only the TXT will remain, keep its identity before removing the EPUB.
        fun keepTextIndex(epub: File) {
            val output = requireNotNull(epub.parentFile)
            val stem = epub.nameWithoutExtension
            if (!File(output, "$stem.txt").isFile) return
            // New publications already committed the TXT index with both formats.
            // Rebuilding it from a damaged EPUB would destroy that evidence.
            if (JsonFiles.readObject(FileTools.publicationInfo(output, stem))?.has("chapters_sha256") == true) return
            val cache = index(output, stem)
            val entry = read(epub)
            if (entry == null) {
                check(!cache.exists() || cache.delete()) { "无法清理旧章节索引" }
                return
            }
            JsonFiles.write(cache, entry.toJson())
        }

        @JvmOverloads
        fun local(output: File, stem: String, includeRemoved: Boolean = false): EpubChapters? {
            val epub = File(output, "$stem.epub")
            val cache = index(output, stem)
            val digest = JsonFiles.readObject(FileTools.publicationInfo(output, stem))?.opt("chapters_sha256")
            if (digest == null && epub.exists()) return read(epub)
            if ((!includeRemoved || digest == null) && !epub.exists() && !File(output, "$stem.txt").isFile) return null
            if (digest == null && !cache.exists()) return null
            val error = "无法核对成品章节，已保留原成品"
            check(!FileTools.isSymbolicLink(cache)) { error }
            val contents = checkNotNull(FileTools.readCachedText(cache)) { error }
            check(digest == null || FileTools.sha256(contents) == digest) { error }
            val value = JSONObject(contents)
            val array = value.getJSONArray("ids")
            val ids = (0 until array.length()).mapTo(mutableSetOf()) {
                checkNotNull((array.opt(it) as? String)?.takeIf(digits::matches)) { error }
            }
            val id = value.opt("book_id")
            val count = value.opt("count")
            check(id === JSONObject.NULL || (id is String && digits.matches(id))) { error }
            check(count is Int && count > 0 && count >= array.length() && ids.size == array.length()) { error }
            val missing = if (value.optBoolean("missing_illustrations")) setOf("illustrations") else emptySet()
            val images = if (value.has("illustrations")) value.getJSONArray("illustrations") else JSONArray()
            val illustrations = List(images.length()) { images.getString(it) }
            return EpubChapters(id as? String, ids, count, missing, illustrations, value.has("illustrations"),
                value.opt("cache_kind") as? String, value.optJSONObject("cache_digests"))
        }

        private val chapter = Regex("""(?:OEBPS/chapters/chapter|EPUB/chap)_[0-9]+(?:_b([0-9]+)_([cp])([0-9]+))?\.xhtml""")
        private val identifier = Regex(""">ciweimao_([0-9]+)(?:_|<)""")

        private fun prefix(zip: ZipFile, entry: ZipEntry): String {
            val bytes = ByteArray(4096)
            var size = 0
            zip.getInputStream(entry).use { stream ->
                while (size < bytes.size) {
                    val read = stream.read(bytes, size, bytes.size - size)
                    if (read <= 0) break
                    size += read
                }
            }
            return String(bytes, 0, size, Charsets.UTF_8)
        }

        fun read(file: File): EpubChapters? {
            if (!file.isFile) return null
            check(!FileTools.isSymbolicLink(file)) { "无法核对 EPUB 链接，已保留原成品" }
            val zip = try { ZipFile(file) } catch (_: ZipException) { return null }
            return zip.use {
                val ids = mutableSetOf<String>()
                var bookId: String? = null
                var count = 0
                for (entry in zip.entries()) {
                    val match = chapter.matchEntire(entry.name) ?: continue
                    val (book, kind, id) = match.destructured
                    if (book.isNotEmpty()) {
                        val normalized = book.trimStart('0').ifEmpty { "0" }
                        check(bookId == null || bookId == normalized) { "旧 EPUB 书号不一致，已保留原成品" }
                        bookId = normalized
                    }
                    if (kind == "p") continue
                    if (kind.isEmpty() && entry.name.startsWith("OEBPS/") && entry.size in 1L..2048L &&
                        prefix(zip, entry).contains("</h1><p>本章节内容未审核通过</p></body>")) continue
                    if (kind == "c") ids += id
                    count++
                }
                if (count == 0) return null
                // Older editions only included the book ID in the OPF identifier.
                if (bookId == null) {
                    val opf = zip.getEntry("OEBPS/content.opf") ?: zip.getEntry("EPUB/content.opf")
                    if (opf != null) bookId = identifier.find(prefix(zip, opf))?.groupValues?.get(1)
                        ?.trimStart('0')?.ifEmpty { "0" }
                }
                val missing = zip.comment?.takeIf { it.startsWith(MISSING_IMAGE_PREFIX) }
                    ?.removePrefix(MISSING_IMAGE_PREFIX)?.split(',')?.toSet().orEmpty()
                EpubChapters(bookId, ids, count, missing, illustrationKeys(zip), illustrationsKnown = true)
            }
        }
    }
}

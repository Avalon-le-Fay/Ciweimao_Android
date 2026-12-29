package com.avalon.cwm.backend.export

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePublication
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.TextNode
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
    val pages: ChapterPages? = ChapterPages.EMPTY,
    val cachedImages: IllustrationCache? = null,
) {
    val pageCounts: Map<String, Int>? get() = pages?.total
    val hasCompleteIds: Boolean get() = bookId != null && count > 0 && ids.size == count

    fun toJson(): JSONObject = JSONObject()
        .put("book_id", bookId ?: JSONObject.NULL)
        .put("missing_illustrations", "illustrations" in missingImages)
        .put("illustrations", JSONArray(illustrations))
        .also { pages?.writeTo(it) }
        .put("ids", JSONArray(ids)).put("count", count)

    fun checkReplacement(next: EpubChapters?) {
        checkNotNull(next) { "无法核对新成品的章节，已保留原成品" }
        checkReplacement(next.bookId, next.ids, next.count)
        if (pages != null && pages.total.isNotEmpty()) {
            val updated = checkNotNull(next.pages) { "无法核对新成品的章节插图，已保留原成品" }
            val missing = pages.missingFrom(updated)
            check(missing == null) { "章节 $missing 插图不完整，已保留原成品，请稍后重试" }
        }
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
    fun coversLegacy(previous: File, replacement: File, verifiedParts: Boolean = false): Boolean {
        if (!previous.isFile || FileTools.isSymbolicLink(previous)) return false
        fun bodies(file: File): List<String> = ZipFile(file).use { zip ->
            val names = mutableSetOf<String>()
            val originals = if (file == previous && verifiedParts) File(file.parentFile, "txt/${file.nameWithoutExtension}") else null
            zip.entries().asSequence().mapNotNull { entry ->
                val match = chapter.matchEntire(entry.name) ?: return@mapNotNull null
                if (match.groupValues[2] == "p") return@mapNotNull null
                val html = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                val body = html.substringAfter("<body>", "").substringBefore("</body>", "")
                if (body.endsWith("</h1><p>本章节内容未审核通过</p>")) return@mapNotNull null
                check(body.isNotBlank()) { "无法核对旧版章节内容，请保留原件并另存" }
                legacyFingerprint(body, zip, originals, names)
            }.toList()
        }
        val old = bodies(previous)
        if (old.size != count) return false
        val updated = bodies(replacement).iterator()
        return old.all { expected -> updated.asSequence().any { it == expected } }
    }

    // 2.1.6 did not wrap the text around an illustration in paragraphs.
    // Compare the heading separately and keep each image in its reading position.
    // Only verified original chapter files justify interpreting escaped inline
    // formatting and the extra layer of entity escaping in older text-only pages.
    private fun legacyFingerprint(
        html: String, zip: ZipFile, originals: File?, names: MutableSet<String>,
    ): String {
        var body = Jsoup.parseBodyFragment(html).body()
        val title = body.selectFirst("h1") ?: return FileTools.sha256(html)
        val heading = title.text()
        title.remove()
        // Old illustrated pages parsed prose labels as elements and inserted
        // whitespace around them. Restore only tokens found in the verified
        // source, in order, preserving case and explicit closing labels.
        if (originals != null) {
            val name = FileTools.uniqueChapterName(FileTools.sanitizeName(heading), names)
            if (body.getAllElements().any { it !== body && isProseTag(it.normalName()) }) {
                val raw = checkNotNull(FileTools.readCachedText(File(originals, "$name.txt")))
                val restored = restoreLabels(html, raw)
                body = Jsoup.parseBodyFragment(restored).body()
                body.selectFirst("h1")?.remove()
            }
        }
        val images = body.select("img")
        for (image in images) {
            val path = image.attr("src").removePrefix("../")
            val asset = checkNotNull(zip.getEntry("OEBPS/$path") ?: zip.getEntry("EPUB/$path")) {
                "无法核对旧版 EPUB 插图，请保留原件并另存"
            }
            // Jsoup trims control characters at text boundaries. Keep the
            // delimiters inside brackets even for a page containing only an image.
            image.replaceWith(TextNode(" [\u0000${asset.size}:${asset.crc}\u0000] "))
        }
        var text = body.text()
        if (originals != null && images.isEmpty()) {
            // The renderer puts del in a separate block, so preserve its
            // word boundaries just as body.text() does on the new page.
            val plain = legacyInline.replace(text) {
                if (it.groupValues[1].equals("del", ignoreCase = true)) " " else ""
            }
            text = Parser.unescapeEntities(replaceBookTags(plain), false)
        }
        return FileTools.sha256("$heading\u0000" + whitespace.replace(text, " ").trim())
    }

    private fun restoreLabels(html: String, raw: String): String = buildString {
        var copied = 0
        var cursor = 0
        for (tag in proseLabel.findAll(html)) {
            if (!isProseTag(tag.groupValues[1])) continue
            val start = raw.indexOf(tag.value, cursor, ignoreCase = true)
            if (start < 0) continue // automatic closing tag
            cursor = start + tag.value.length
            var end = tag.range.first
            if (start == 0 || !raw[start - 1].isWhitespace()) {
                while (end > copied && html[end - 1].isWhitespace()) end--
            }
            append(html, copied, end)
            append(escapeXml(raw.substring(start, cursor)))
            copied = tag.range.last + 1
            if (cursor == raw.length || !raw[cursor].isWhitespace()) {
                while (copied < html.length && html[copied].isWhitespace()) copied++
            }
        }
        append(html, copied, html.length)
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
                val value = zip.digest(entry).joinToString("") { "%02x".format(it) } to FileTools.sha256(body)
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

        private fun ZipFile.digest(entry: ZipEntry): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            getInputStream(entry).use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest()
        }

        // Old EPUBs lack a reliable body/note boundary. A strict append can
        // still be verified without the TXT. Compare chapter names (including
        // IDs), content and the actual embedded assets at their original paths.
        fun retainsChapters(previous: File, replacement: File, ids: Set<String>): Boolean {
            if (ids.isEmpty() || listOf(previous, replacement).any { !it.isFile || FileTools.isSymbolicLink(it) })
                return false
            val seen = mutableSetOf<String>()
            ZipFile(previous).use { old ->
                ZipFile(replacement).use { next ->
                    for (entry in old.entries()) {
                        if (entry.isDirectory) continue
                        val name = entry.name
                        if ("/images/" in name && !isCover(name)) {
                            val updated = next.getEntry(name) ?: return false
                            if (entry.size != updated.size || !old.digest(entry).contentEquals(next.digest(updated)))
                                return false
                            continue
                        }
                        val match = chapter.matchEntire(name) ?: continue
                        val (_, kind, id) = match.destructured
                        if (kind != "c") continue
                        if (!seen.add(id)) return false
                        val updated = next.getEntry(name) ?: return false
                        val initial = old.getInputStream(entry).bufferedReader().use { it.readText() }
                        val current = next.getInputStream(updated).bufferedReader().use { it.readText() }
                        if (initial != current && (CHAPTER_BODY_END in initial ||
                                initial != current.replaceFirst(CHAPTER_BODY_END, ""))) return false
                    }
                }
            }
            return seen.toList() == ids.toList()
        }

        // If only the TXT will remain, keep its identity before removing the EPUB.
        fun keepTextIndex(epub: File) {
            val output = requireNotNull(epub.parentFile)
            val stem = epub.nameWithoutExtension
            if (!File(output, "$stem.txt").isFile) return
            val cache = index(output, stem)
            val marker = FileTools.publicationInfo(output, stem)
            val info = JsonFiles.readObject(marker)
            if (info?.has("chapters_sha256") == true) {
                // Upgrade only a verified inventory. Never reconstruct a damaged
                // index or discard its resume digests when deleting one format.
                val raw = FileTools.readCachedText(cache) ?: return
                if (FileTools.sha256(raw) != info.opt("chapters_sha256")) return
                val data = JsonFiles.readObject(cache) ?: return
                if (data.has("body_image_counts") && data.optBoolean("explicit_body_boundary")) return
                val counts = local(output, stem)?.pages ?: return
                if (counts.body == null || counts.total.isEmpty()) return
                counts.writeTo(data)
                val contents = data.toString()
                val root = requireNotNull(output.parentFile)
                RuntimePublication.publish(root, listOf(cache, marker)) { stage ->
                    JsonFiles.writeTextAtomic(File(stage, cache.relativeTo(root).path), contents)
                    JsonFiles.write(File(stage, marker.relativeTo(root).path),
                        info.put("chapters_sha256", FileTools.sha256(contents)))
                }
                return
            }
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
            val stored = ChapterPages.read(value, ids)
            val pages = when {
                stored?.body != null -> stored
                value.has("illustrations") && illustrations.isEmpty() && stored?.total.isNullOrEmpty() -> ChapterPages.EMPTY
                else -> {
                    // A corrupt ZIP member must not prevent a separately verified
                    // TXT from being rescued. Only trust the original publication.
                    val recovered = if (epub.isFile) try {
                        BookPublication.requireIntact(epub)
                        read(epub)?.takeIf {
                            it.bookId == id && it.ids == ids && it.count == count &&
                                (!value.has("illustrations") || it.illustrations == illustrations) &&
                                (stored == null || it.pageCounts == stored.total)
                        }?.pages
                    } catch (_: java.io.IOException) {
                        null
                    } catch (_: IllegalStateException) {
                        null
                    } else null
                    recovered ?: stored
                }
            }
            val imageCache = IllustrationCache(File(output.parentFile, "cache/images/$stem"), output,
                illustrations.takeIf { value.has("illustrations") })
            return EpubChapters(id as? String, ids, count, missing, illustrations, value.has("illustrations"),
                value.opt("cache_kind") as? String, value.optJSONObject("cache_digests"), pages, imageCache)
        }

        private val chapter = Regex("""(?:OEBPS/chapters/chapter|EPUB/chap)_[0-9]+(?:_b([0-9]+)_([cp])([0-9]+))?\.xhtml""")
        private val whitespace = Regex("""[\s\p{Zs}]+""")
        private val proseLabel = Regex("""</?([a-zA-Z][a-zA-Z0-9:-]*)>""")
        private val legacyInline = Regex("""</?(b|strong|i|em|span|u|del|s|sup|sub|small|a)(?:\s+[^<>]*)?>""", RegexOption.IGNORE_CASE)
        private val image = Regex("""<img[\s/>]""", RegexOption.IGNORE_CASE)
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
                val pictures = illustrationKeys(zip)
                val pages = mutableMapOf<String, Int>()
                val bodyPages = mutableMapOf<String, Int>()
                var knownBoundaries = true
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
                    if (kind == "c") {
                        ids += id
                        // Count rendered occurrences. Multiple pages can share one asset.
                        if (pictures.isNotEmpty()) {
                            val html = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                            val end = html.indexOf(CHAPTER_BODY_END)
                            val boundary = if (end >= 0) end else html.length
                            // Legacy HTML can turn prose into a p element, or absorb
                            // the real separator in an unclosed div. Verify the
                            // original chapter files before accepting fewer body pages.
                            if (end < 0 && html.substringAfter("</h1>").contains("——作者的话——") &&
                                image.containsMatchIn(html)) knownBoundaries = false
                            var total = 0
                            var body = 0
                            for (occurrence in image.findAll(html)) {
                                total++
                                if (occurrence.range.first < boundary) body++
                            }
                            if (total > 0) pages[id] = total
                            if (body > 0) bodyPages[id] = body
                        }
                    }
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
                EpubChapters(bookId, ids, count, missing, pictures, illustrationsKnown = true,
                    pages = ChapterPages(pages, bodyPages.takeIf { knownBoundaries }))
            }
        }
    }
}

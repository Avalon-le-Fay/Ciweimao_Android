package com.avalon.cwm.backend.export

import com.avalon.cwm.backend.core.Book
import com.avalon.cwm.backend.core.Chapter
import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.net.WebContentClient
import com.avalon.cwm.backend.server.readImageBytes
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.nodes.Entities
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubWriter internal constructor(
    private val download: (String) -> ByteArray,
) {
    constructor(web: WebContentClient) : this(web::getBytes)

    data class Result(val chapters: Int, val images: Int, val missingImages: Int, val missingCover: Boolean)

    private data class ImageAsset(
        val id: String,
        val href: String,
        val mime: String,
        val file: File,
        val crc: Long,
    )

    private data class FetchedImage(
        val url: String,
        val bytes: ByteArray,
        val type: FileTools.ImageType,
    )

    /** 一个分卷在 EPUB 里的独立标题页（目录里可点，正文里分页）。 */
    private data class VolumeAsset(
        val id: String,
        val href: String,
        val title: String,
    )

    private data class ChapterAsset(
        val id: String,
        val href: String,
        val title: String,
        val content: String,
    )

    /** 按目录顺序切出的连续段：一卷（或没有卷名的一组章节）。 */
    private data class Section(
        val volume: VolumeAsset?,
        val chapters: List<ChapterAsset>,
    )

    private data class DivisionContent(
        val title: String,
        val chapters: List<Chapter>,
    )

    fun write(
        book: Book,
        destination: File,
        imageCache: File? = null,
        previousImages: File? = imageCache,
        previousOutput: File? = null,
        checkActive: () -> Unit = {},
    ): Result {
        checkActive()
        destination.parentFile?.let(FileTools::ensureDirectory)
        imageCache?.let(FileTools::ensureDirectory)

        // Publication supplies a fresh directory. A standalone writer also
        // needs a private spool so renumbering cannot overwrite an unread image.
        val temporaryImages = imageCache == null || imageCache == previousImages
        val spool = if (temporaryImages) File(destination.parentFile, ".epub-images-${UUID.randomUUID()}")
            else requireNotNull(imageCache)
        try {
            return writeBook(book, destination, imageCache, previousImages, previousOutput, spool, checkActive)
        } finally {
            if (temporaryImages) FileTools.deleteTree(spool)
        }
    }

    private fun writeBook(
        book: Book, destination: File, imageCache: File?, previousImages: File?, previousOutput: File?, spool: File,
        checkActive: () -> Unit,
    ): Result {
        val divisions = book.divisions.mapNotNull { division ->
            if (division.chapters.isEmpty()) return@mapNotNull null
            DivisionContent(division.title.trim(), division.chapters)
        }
        require(divisions.isNotEmpty()) { "没有可写入 EPUB 的章节" }
        val imageUrls = linkedSetOf<String>()
        divisions.forEach { division ->
            division.chapters.forEach { chapter ->
                checkActive()
                imageUrls += extractImageUrls(chapter.content)
            }
        }
        val imagesByUrl = stageImages(imageUrls, previousImages, previousOutput, spool, checkActive)

        var chapterIndex = 0
        var volumeIndex = 0
        val sections = divisions.map { division ->
            // 没有卷名的书不要生成空标题页，也不要在目录里套一层空节点。
            val volume = if (division.title.isEmpty()) {
                null
            } else {
                volumeIndex += 1
                VolumeAsset(
                    id = "volume_$volumeIndex",
                    href = "chapters/volume_$volumeIndex.xhtml",
                    title = division.title,
                )
            }
            val chapters = division.chapters.map { chapter ->
                if (!chapter.pendingNotice) {
                    val body = chapterBodyContent(chapter.content)
                    check(body.text.isNotBlank() || body.imageUrls.any(imagesByUrl::containsKey)) {
                        "章节「${chapter.title}」缺少正文或可用插图，已停止生成，请重试"
                    }
                }
                chapterIndex += 1
                ChapterAsset(
                    id = "chapter_$chapterIndex",
                    href = "chapters/chapter_${chapterIndex}_b${book.id}_${if (chapter.pendingNotice) "p" else "c"}${chapter.id}.xhtml",
                    title = chapter.title,
                    content = chapter.content,
                )
            }
            Section(volume, chapters)
        }
        val chapters = sections.flatMap { it.chapters }

        val coverType = book.cover.takeIf { it.isNotEmpty() }
            ?.let { runCatching { FileTools.detectImage(it) }.getOrNull() }
        val result = Result(chapters.size, imagesByUrl.size, imageUrls.size - imagesByUrl.size,
            book.coverUrl.isNotBlank() && coverType == null)
        val identifier = "ciweimao_${book.id}_${UUID.randomUUID()}"
        val temporary = File(destination.parentFile, ".${destination.name}.${System.nanoTime()}.tmp")
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(temporary), ZIP_BUFFER_SIZE)).use { zip ->
                zip.setLevel(Deflater.BEST_SPEED)
                val missing = buildList {
                    if (result.missingCover) add("cover")
                    if (result.missingImages > 0) add("illustrations")
                }
                if (missing.isNotEmpty()) zip.setComment(EpubChapters.MISSING_IMAGE_PREFIX + missing.joinToString(","))
                putStored(zip, "mimetype", "application/epub+zip".toByteArray(StandardCharsets.US_ASCII))
                putText(zip, "META-INF/container.xml", containerXml())
                putText(zip, "OEBPS/styles/book.css", stylesheet())
                coverType?.let { putStored(zip, "OEBPS/images/cover.${it.extension}", book.cover) }
                imagesByUrl.values.forEach { image ->
                    checkActive()
                    val length = image.file.length()
                    zip.putNextEntry(ZipEntry("OEBPS/${image.href}").apply {
                        method = ZipEntry.STORED
                        size = length
                        compressedSize = length
                        crc = image.crc
                    })
                    image.file.inputStream().use { it.copyTo(zip, bufferSize = 64 * 1024) }
                    zip.closeEntry()
                }
                sections.forEach { section ->
                    section.volume?.let { volume ->
                        putText(zip, "OEBPS/${volume.href}", volumeXhtml(volume))
                    }
                    section.chapters.forEach { chapter ->
                        checkActive()
                        putText(zip, "OEBPS/${chapter.href}", chapterXhtml(chapter, imagesByUrl))
                    }
                }
                putText(zip, "OEBPS/nav.xhtml", navigationXhtml(book, sections))
                putText(zip, "OEBPS/toc.ncx", ncx(book, identifier, sections))
                putText(zip, "OEBPS/content.opf", packageDocument(book, identifier, sections, imagesByUrl.values, coverType))
            }
            checkActive()
            if (imageCache != null) {
                val map = JSONObject()
                imagesByUrl.forEach { (url, asset) ->
                    if (imageCache != spool) FileTools.replaceFile(asset.file, File(imageCache, asset.file.name))
                    map.put(url, asset.file.name)
                }
                JsonFiles.write(File(imageCache.parentFile, ".${imageCache.name}.urlmap.json"), map)
            }
            // Same-directory rename replaces the destination atomically on the
            // supported filesystems. Deleting first could lose a valid EPUB if
            // the final rename failed. File.renameTo also keeps this writer
            // usable in JVM tests where android.system.Os is not mocked.
            checkActive()
            FileTools.replaceFile(temporary, destination)
        } finally {
            if (temporary.exists()) temporary.delete()
        }
        return result
    }

    private fun stageImages(
        urls: Set<String>, previous: File?, previousOutput: File?, spool: File, checkActive: () -> Unit,
    ): Map<String, ImageAsset> {
        if (urls.isEmpty()) return emptyMap()
        FileTools.ensureDirectory(spool)
        val cached = readUrlMap(previous, previousOutput)
        val assets = linkedMapOf<String, ImageAsset>()
        val pool = Executors.newFixedThreadPool(minOf(IMAGE_FETCH_THREADS, urls.size))
        try {
            // Bound both the pending futures and the retained byte arrays.
            for (batch in urls.chunked(IMAGE_FETCH_THREADS)) {
                checkActive()
                val tasks = batch.map { url -> Callable { fetchImage(url, previous, cached) } }
                for (future in pool.invokeAll(tasks)) {
                    val image = future.get() ?: continue
                    val id = "img_${assets.size}"
                    val file = File(spool, "$id.${image.type.extension}")
                    file.writeBytes(image.bytes)
                    val crc = CRC32().apply { update(image.bytes) }.value
                    assets[image.url] = ImageAsset(id, "images/${file.name}", image.type.mime, file, crc)
                }
            }
        } finally {
            pool.shutdownNow()
        }
        return assets
    }

    private data class CachedImage(val name: String, val expected: String?)

    private fun readUrlMap(previous: File?, output: File?): Map<String, CachedImage> {
        if (previous == null) return emptyMap()
        val file = File(previous.parentFile, ".${previous.name}.urlmap.json")
        val raw = FileTools.readCachedText(file) ?: return emptyMap()
        val marker = output?.let { FileTools.publicationInfo(it, previous.name) }
        if (marker != null && marker.exists()) {
            val info = JsonFiles.readObject(marker) ?: return emptyMap()
            if (info.has("urlmap_sha256") && info.opt("urlmap_sha256") != FileTools.sha256(raw)) return emptyMap()
        }
        val json = try { JSONObject(raw) } catch (_: org.json.JSONException) { return emptyMap() }
        val index = output?.let { EpubChapters.local(it, previous.name) }
        val numbered = Regex("""img_([0-9]+)\.[^.]+""")
        return buildMap {
            json.keys().forEach { key ->
                val name = json.optString(key).trim()
                if (name.isNotEmpty() && '/' !in name && '\\' !in name && name != "." && name != "..") {
                    val expected = if (index?.illustrationsKnown == true) {
                        val at = numbered.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull() ?: return@forEach
                        index.illustrations.getOrNull(at) ?: return@forEach
                    } else null
                    put(key, CachedImage(name, expected))
                }
            }
        }
    }

    private fun fetchImage(
        url: String,
        imageCache: File?,
        cachedUrlMap: Map<String, CachedImage>,
    ): FetchedImage? {
        if (url.isBlank()) return null
        if (imageCache != null) {
            val cached = cachedUrlMap[url]
            if (cached != null) {
                val cachedFile = File(imageCache, cached.name)
                if (cachedFile.isFile && !FileTools.isSymbolicLink(cachedFile)) {
                    val bytes = runCatching {
                        cachedFile.inputStream().use { readImageBytes(it, cachedFile.length()) }
                    }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) {
                        val type = runCatching { FileTools.detectImage(bytes) }.getOrNull()
                        if (type != null && (cached.expected == null ||
                                cached.expected == "${bytes.size}:${CRC32().apply { update(bytes) }.value}")) {
                            return FetchedImage(url, bytes, type)
                        }
                    }
                }
            }
        }
        val bytes = try {
            download(url)
        } catch (_: Exception) {
            return null
        }
        if (bytes.isEmpty()) return null
        val type = try {
            FileTools.detectImage(bytes)
        } catch (_: Exception) {
            return null
        }
        return FetchedImage(url, bytes, type)
    }

    private fun extractImageUrls(raw: String): List<String> {
        if (!raw.contains("<img", ignoreCase = true) && !raw.contains("<Book")) {
            return emptyList()
        }
        val document = parseChapterBody(raw)
        return document.select("img").map { it.attr("src").trim() }.distinct()
    }

    private fun chapterBody(
        title: String,
        raw: String,
        images: Map<String, ImageAsset>,
    ): String {
        if ('<' !in raw && '&' !in raw) {
            val markup = raw.lines().map(String::trim).filter(String::isNotEmpty)
                .joinToString("") { "<p>${escapeXml(it)}</p>" }
            return "<h1>${escapeXml(title)}</h1>$markup"
        }
        val document = parseChapterBody(raw)
        document.outputSettings()
            .prettyPrint(false)
            .syntax(Document.OutputSettings.Syntax.xml)
            .escapeMode(Entities.EscapeMode.xhtml)
            .charset(StandardCharsets.UTF_8)
        document.select("img").forEach { image ->
            val source = image.attr("src").trim()
            val asset = images[source]
            if (asset == null) {
                image.replaceWith(TextNode("【插图暂缺】"))
            } else {
                val alt = image.attr("alt").ifBlank { "插图" }
                image.clearAttributes().attr("src", "../${asset.href}").attr("alt", alt)
            }
        }

        val body = document.body()
        // A single inline image should not collapse the surrounding plain lines.
        // Existing block markup stays intact. Newlines inside it get explicit breaks.
        for (element in body.getAllElements()) {
            if (element.normalName() == "img") continue
            // Source attributes are not necessarily valid XML names or namespaces.
            element.clearAttributes()
            if (element === body || element.normalName() == "pre") continue
            for (node in element.textNodes()) {
                val lines = node.wholeText.lines().filter { it.isNotBlank() }
                if (lines.size <= 1) continue
                lines.forEachIndexed { index, line ->
                    if (index > 0) node.before(Element("br"))
                    node.before(TextNode(line.trim()))
                }
                node.remove()
            }
        }
        val markup = buildString {
            val paragraph = StringBuilder()
            fun flush() {
                if (paragraph.isNotBlank()) append("<p>").append(paragraph.toString().trim()).append("</p>")
                paragraph.clear()
            }
            for (node in body.childNodes()) {
                when (node) {
                    is TextNode -> node.wholeText.lineSequence().forEachIndexed { index, line ->
                        if (index > 0) flush()
                        paragraph.append(escapeXml(line))
                    }
                    is Element -> when {
                        node.normalName() == "br" -> flush()
                        node.isBlock || node.normalName() == "img" -> {
                            flush()
                            append(node.outerHtml())
                        }
                        else -> paragraph.append(node.outerHtml())
                    }
                }
            }
            flush()
        }
        return "<h1>${escapeXml(title)}</h1>$markup"
    }

    private fun chapterXhtml(chapter: ChapterAsset, images: Map<String, ImageAsset>): String = xmlHeader() + """
        <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="zh-CN" lang="zh-CN">
          <head>
            <title>${escapeXml(chapter.title)}</title>
            <link rel="stylesheet" type="text/css" href="../styles/book.css"/>
          </head>
          <body>${chapterBody(chapter.title, chapter.content, images)}</body>
        </html>
    """.trimIndent()

    private fun volumeXhtml(volume: VolumeAsset): String = xmlHeader() + """
        <html xmlns="http://www.w3.org/1999/xhtml" xml:lang="zh-CN" lang="zh-CN">
          <head>
            <title>${escapeXml(volume.title)}</title>
            <link rel="stylesheet" type="text/css" href="../styles/book.css"/>
          </head>
          <body>
            <section class="volume-title">
              <h1>${escapeXml(volume.title)}</h1>
            </section>
          </body>
        </html>
    """.trimIndent()

    private fun navigationXhtml(book: Book, sections: List<Section>): String {
        val list = buildString {
            append("<ol>")
            sections.forEach { section ->
                val volume = section.volume
                if (volume != null) {
                    append("<li><a href=\"").append(volume.href).append("\">")
                        .append(escapeXml(volume.title)).append("</a><ol>")
                    section.chapters.forEach { chapter ->
                        append("<li><a href=\"").append(chapter.href).append("\">")
                            .append(escapeXml(chapter.title)).append("</a></li>")
                    }
                    append("</ol></li>")
                } else {
                    section.chapters.forEach { chapter ->
                        append("<li><a href=\"").append(chapter.href).append("\">")
                            .append(escapeXml(chapter.title)).append("</a></li>")
                    }
                }
            }
            append("</ol>")
        }
        return xmlHeader() + """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="zh-CN" lang="zh-CN">
              <head><title>${escapeXml(book.name)}</title></head>
              <body><nav epub:type="toc" id="toc"><h1>目录</h1>$list</nav></body>
            </html>
        """.trimIndent()
    }

    private fun ncx(book: Book, identifier: String, sections: List<Section>): String {
        var playOrder = 0
        val points = buildString {
            sections.forEach { section ->
                val volume = section.volume
                if (volume != null) {
                    playOrder += 1
                    append("<navPoint id=\"navPoint-$playOrder\" playOrder=\"$playOrder\">")
                        .append("<navLabel><text>").append(escapeXml(volume.title)).append("</text></navLabel>")
                        .append("<content src=\"").append(volume.href).append("\"/>")
                    section.chapters.forEach { chapter ->
                        playOrder += 1
                        append("<navPoint id=\"navPoint-$playOrder\" playOrder=\"$playOrder\">")
                            .append("<navLabel><text>").append(escapeXml(chapter.title)).append("</text></navLabel>")
                            .append("<content src=\"").append(chapter.href).append("\"/>")
                            .append("</navPoint>")
                    }
                    append("</navPoint>")
                } else {
                    section.chapters.forEach { chapter ->
                        playOrder += 1
                        append("<navPoint id=\"navPoint-$playOrder\" playOrder=\"$playOrder\">")
                            .append("<navLabel><text>").append(escapeXml(chapter.title)).append("</text></navLabel>")
                            .append("<content src=\"").append(chapter.href).append("\"/>")
                            .append("</navPoint>")
                    }
                }
            }
        }
        return xmlHeader() + """
            <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
              <head><meta name="dtb:uid" content="${escapeXml(identifier)}"/></head>
              <docTitle><text>${escapeXml(book.name)}</text></docTitle>
              <navMap>$points</navMap>
            </ncx>
        """.trimIndent()
    }

    private fun packageDocument(
        book: Book,
        identifier: String,
        sections: List<Section>,
        images: Collection<ImageAsset>,
        coverType: FileTools.ImageType?,
    ): String {
        val manifest = buildString {
            append("<item id=\"nav\" href=\"nav.xhtml\" media-type=\"application/xhtml+xml\" properties=\"nav\"/>")
            append("<item id=\"ncx\" href=\"toc.ncx\" media-type=\"application/x-dtbncx+xml\"/>")
            append("<item id=\"style\" href=\"styles/book.css\" media-type=\"text/css\"/>")
            coverType?.let {
                append("<item id=\"cover-image\" href=\"images/cover.${it.extension}\" media-type=\"")
                    .append(it.mime).append("\" properties=\"cover-image\"/>")
            }
            images.forEach { image ->
                append("<item id=\"").append(image.id).append("\" href=\"")
                    .append(image.href).append("\" media-type=\"").append(image.mime).append("\"/>")
            }
            sections.mapNotNull { it.volume }.forEach { volume ->
                append("<item id=\"").append(volume.id).append("\" href=\"")
                    .append(volume.href).append("\" media-type=\"application/xhtml+xml\"/>")
            }
            sections.forEach { section ->
                section.chapters.forEach { chapter ->
                    append("<item id=\"").append(chapter.id).append("\" href=\"")
                        .append(chapter.href).append("\" media-type=\"application/xhtml+xml\"/>")
                }
            }
        }
        val spine = buildString {
            sections.forEach { section ->
                section.volume?.let { append("<itemref idref=\"").append(it.id).append("\"/>") }
                section.chapters.forEach { append("<itemref idref=\"").append(it.id).append("\"/>") }
            }
        }
        return xmlHeader() + """
            <package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="book-id" xml:lang="zh-CN">
              <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                <dc:identifier id="book-id">${escapeXml(identifier)}</dc:identifier>
                <dc:title>${escapeXml(book.name)}</dc:title>
                <dc:creator>${escapeXml(book.author)}</dc:creator>
                <dc:language>zh-CN</dc:language>
                <meta property="dcterms:modified">2000-01-01T00:00:00Z</meta>
              </metadata>
              <manifest>$manifest</manifest>
              <spine toc="ncx">$spine</spine>
            </package>
        """.trimIndent()
    }

    private fun containerXml(): String = xmlHeader() + """
        <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
          <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
        </container>
    """.trimIndent()

    private fun stylesheet(): String = """
        html { writing-mode: horizontal-tb; }
        body { margin: 5%; line-height: 1.75; }
        h1 { font-size: 1.45em; margin: 0 0 1.4em; }
        p { margin: 0.6em 0; text-indent: 2em; }
        img { display: block; max-width: 100%; height: auto; margin: 1em auto; }
        .volume-title { break-before: page; page-break-before: always; text-align: center; margin: 30% 8% 0; }
        .volume-title h1 { font-size: 1.9em; line-height: 1.45; margin: 0; }
    """.trimIndent()

    private fun putStored(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        val crc = CRC32().apply { update(bytes) }
        val entry = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            this.crc = crc.value
        }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun putText(zip: ZipOutputStream, name: String, text: String) =
        putBytes(zip, name, XML_ILLEGAL.replace(text, "").toByteArray(StandardCharsets.UTF_8))

    private fun putBytes(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun xmlHeader(): String = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"

    companion object {
        private const val IMAGE_FETCH_THREADS = 2
        private const val ZIP_BUFFER_SIZE = 64 * 1024
    }
}

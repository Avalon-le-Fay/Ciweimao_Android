package com.avalon.cwm.backend.core

import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

object FileTools {
    data class ImageType(val mime: String, val extension: String)

    fun sanitizeName(value: String): String {
        var result = value
        linkedMapOf(
            ':' to '：',
            '?' to '？',
            '"' to '”',
            '<' to '《',
            '>' to '》',
            '*' to ' ',
            '|' to ' ',
            '/' to ' ',
            '\\' to ' ',
        ).forEach { (before, after) -> result = result.replace(before, after) }
        val safe = result.filterNot { it < ' ' }.trim().takeUnless { it == "." || it == ".." }.orEmpty()
        // Leave room for excerpt ranges, identity suffixes, temporary EPUB and index names.
        return shortenName(safe, 150)
    }

    private fun shortenName(value: String, budget: Int): String {
        if (value.toByteArray(Charsets.UTF_8).size <= budget) return value
        val suffix = "-" + sha256(value).take(10)
        var index = 0
        var remaining = budget - suffix.length
        while (index < value.length) {
            val point = value.codePointAt(index)
            remaining -= when {
                point < 0x80 -> 1
                point < 0x800 -> 2
                point < 0x10000 -> 3
                else -> 4
            }
            if (remaining < 0) break
            index += Character.charCount(point)
        }
        return value.substring(0, index).trimEnd() + suffix
    }

    /** Keep chapter filenames distinct when exported to case-insensitive shared storage. */
    internal fun uniqueChapterName(base: String, used: MutableSet<String>): String {
        val stem = shortenName(base, 230)
        var name = stem
        var index = 2
        while (!used.add(name.lowercase(Locale.ROOT))) name = "$stem (${index++})"
        return name
    }

    fun detectImage(bytes: ByteArray): ImageType {
        require(bytes.isNotEmpty()) { "图片内容为空" }
        val type = when {
            startsWith(bytes, 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a) ->
                ImageType("image/png", "png")
            startsWith(bytes, 0xff, 0xd8, 0xff) -> ImageType("image/jpeg", "jpg")
            asciiAt(bytes, 0, "GIF87a") || asciiAt(bytes, 0, "GIF89a") ->
                ImageType("image/gif", "gif")
            bytes.size >= 12 && asciiAt(bytes, 0, "RIFF") && asciiAt(bytes, 8, "WEBP") ->
                ImageType("image/webp", "webp")
            startsWith(bytes, 0x42, 0x4d) -> ImageType("image/bmp", "bmp")
            bytes.size >= 12 && asciiAt(bytes, 4, "ftyp") &&
                (asciiAt(bytes, 8, "avif") || asciiAt(bytes, 8, "avis")) ->
                ImageType("image/avif", "avif")
            bytes.size >= 12 && asciiAt(bytes, 4, "ftyp") &&
                listOf("heic", "heix", "hevc", "hevx").any { asciiAt(bytes, 8, it) } ->
                ImageType("image/heic", "heic")
            bytes.size >= 12 && asciiAt(bytes, 4, "ftyp") &&
                listOf("mif1", "msf1").any { asciiAt(bytes, 8, it) } ->
                ImageType("image/heif", "heif")
            else -> throw IllegalArgumentException("无法识别图片格式")
        }
        require(ImageIntegrity(bytes).valid(type.extension)) { "图片数据不完整" }
        return type
    }

    fun isWithin(file: File, root: File): Boolean = try {
        val candidate = file.canonicalFile
        val base = root.canonicalFile
        candidate == base || candidate.path.startsWith(base.path + File.separator)
    } catch (_: Exception) {
        false
    }

    fun directOutputFile(outputRoot: File, name: String): File? {
        if (name.isEmpty() || name != File(name).name) return null
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (extension != "txt" && extension != "epub") return null
        val candidate = File(outputRoot, name)
        if (isSymbolicLink(candidate)) return null
        return candidate.takeIf {
            isWithin(it, outputRoot) && it.canonicalFile.parentFile == outputRoot.canonicalFile
        }
    }

    fun walkRegularFiles(root: File): List<Pair<String, File>> {
        if (!root.isDirectory || isSymbolicLink(root)) return emptyList()
        val canonicalRoot = root.canonicalFile
        val result = mutableListOf<Pair<String, File>>()
        fun visit(directory: File) {
            val children = directory.listFiles() ?: error("无法读取导出目录：${directory.name}")
            children.sortedBy { it.name }.forEach { child ->
                if (isSymbolicLink(child) || !isWithin(child, canonicalRoot)) return@forEach
                when {
                    child.isDirectory -> visit(child)
                    child.isFile -> {
                        val relative = child.canonicalFile.relativeTo(canonicalRoot).invariantSeparatorsPath
                        if (relative.isNotBlank() && !relative.startsWith("../")) {
                            result += relative to child
                        }
                    }
                    else -> error("无法读取导出文件：${child.name}")
                }
            }
        }
        visit(canonicalRoot)
        return result
    }

    /** Bind the complete text to its owner. Legacy pairs without a digest are cache misses. */
    internal fun chapterDigest(bookId: String, chapterId: String, title: String, body: String): String =
        sha256("$bookId/$chapterId/${title.length}:$title/${body.length}:$body")

    /** readText quietly inserts replacement characters for invalid UTF-8. */
    internal fun readCachedText(file: File): String? {
        if (!file.isFile || isSymbolicLink(file)) return null
        return try {
            val bytes = file.readBytes()
            val text = String(bytes, Charsets.UTF_8)
            text.takeIf { it.isNotBlank() && bytes.contentEquals(it.toByteArray(Charsets.UTF_8)) }
        } catch (_: java.io.IOException) {
            null
        }
    }

    fun copyVerified(source: File, destination: File) {
        require(source.isFile && !isSymbolicLink(source)) {
            "源文件不存在或不是普通文件"
        }
        require(source.canonicalFile != destination.canonicalFile) { "源文件与目标文件相同" }
        val parent = requireNotNull(destination.absoluteFile.parentFile)
        ensureDirectory(parent)
        val temporary = File.createTempFile(".copy-", ".part", parent)
        try {
            copyContents(source, temporary)
            replaceFile(temporary, destination)
        } finally {
            temporary.delete()
        }
    }

    /** Publish only complete files. Never unlink the current destination first. */
    internal fun replaceFile(temporary: File, destination: File) {
        try {
            Os.rename(temporary.absolutePath, destination.absolutePath)
            check(!temporary.exists()) { "无法保存 ${destination.name}" }
        } catch (_: RuntimeException) {
            // Android's Os methods are stubs in local JVM tests.
            check(temporary.renameTo(destination)) { "无法保存 ${destination.name}" }
        }
    }

    private fun copyContents(source: File, destination: File) {
        val expectedLength = source.length()
        val channelCopied = runCatching {
            source.inputStream().channel.use { srcCh ->
                FileOutputStream(destination, false).channel.use { dstCh ->
                    var pos = 0L
                    while (pos < expectedLength) {
                        val transferred = srcCh.transferTo(pos, expectedLength - pos, dstCh)
                        if (transferred <= 0L) break
                        pos += transferred
                    }
                    pos == expectedLength
                }
            }
        }.getOrDefault(false)
        if (!channelCopied) {
            source.inputStream().use { input ->
                FileOutputStream(destination, false).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
        }
        check(destination.isFile && source.length() == expectedLength && destination.length() == expectedLength) { "复制结果校验失败" }
    }

    fun ensureDirectory(directory: File) {
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory) { "无法创建目录：${directory.absolutePath}" }
    }

    fun sha256(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
        return hexDigest(bytes)
    }

    internal fun hexDigest(bytes: ByteArray): String {
        // Avoid a Formatter per byte while recording thousands of chapters.
        val hex = "0123456789abcdef"
        return buildString(bytes.size * 2) {
            for (byte in bytes) {
                val n = byte.toInt() and 255
                append(hex[n ushr 4])
                append(hex[n and 15])
            }
        }
    }

    internal fun digest(file: File): ByteArray = digest(file, Long.MAX_VALUE)

    internal fun digest(file: File, limit: Long): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            var left = limit
            while (left > 0) {
                val length = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (length < 0) break
                digest.update(buffer, 0, length)
                left -= length
            }
        }
        return digest.digest()
    }

    internal fun publicationInfo(output: File, stem: String) = File(output, ".$stem.publication.json")

    // The generation changes even when a new download has exactly the same bytes.
    // Avoid reading entire books during UI refreshes on Android.
    internal fun outputVersion(file: File): String {
        val info = publicationInfo(requireNotNull(file.parentFile), file.nameWithoutExtension)
        val generation = JsonFiles.readObject(info)?.optString("generation").orEmpty()
        val identity = runCatching { Os.lstat(file.absolutePath).st_ino.toString() }
            .getOrElse { digest(file).joinToString("") { "%02x".format(it) } }
        return sha256("$generation:$identity:${file.name}:${file.lastModified()}:${file.length()}")
    }

    fun isSymbolicLink(file: File): Boolean = try {
        OsConstants.S_ISLNK(Os.lstat(file.absolutePath).st_mode)
    } catch (_: Exception) {
        // lstat can be unavailable in JVM tests. Compare just this component
        // so Android's /sdcard alias does not mark every child as a link.
        try {
            val parent = file.absoluteFile.parentFile?.canonicalFile
            parent != null && File(parent, file.name) != file.canonicalFile
        } catch (_: Exception) {
            true
        }
    }

    /** Imported trees can contain directory links. Only remove the link itself. */
    internal fun deleteTree(entry: File): Boolean {
        if (entry.isDirectory && !isSymbolicLink(entry)) {
            val children = entry.listFiles() ?: return false
            for (child in children) {
                if (!deleteTree(child)) return false
            }
        }
        return entry.delete() || !entry.exists()
    }

    private fun startsWith(bytes: ByteArray, vararg expected: Int): Boolean =
        bytes.size >= expected.size && expected.indices.all { (bytes[it].toInt() and 0xff) == expected[it] }

    private fun asciiAt(bytes: ByteArray, offset: Int, value: String): Boolean {
        val expected = value.toByteArray(StandardCharsets.US_ASCII)
        if (offset < 0 || bytes.size < offset + expected.size) return false
        return expected.indices.all { bytes[offset + it] == expected[it] }
    }
}

object JsonFiles {
    fun readObject(file: File): JSONObject? = try {
        file.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.let(::JSONObject)
    } catch (_: Exception) {
        null
    }

    fun readArray(file: File): JSONArray? = try {
        file.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.let(::JSONArray)
    } catch (_: Exception) {
        null
    }

    fun write(file: File, value: JSONObject) = writeTextAtomic(file, value.toString())

    fun write(file: File, value: JSONArray) = writeTextAtomic(file, value.toString())

    fun writeTextAtomic(file: File, value: String) {
        file.parentFile?.let(FileTools::ensureDirectory)
        val temporary = File.createTempFile(".write-", ".tmp", file.absoluteFile.parentFile)
        try {
            temporary.writeText(value, Charsets.UTF_8)
            FileTools.replaceFile(temporary, file)
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    fun stringList(file: File, strict: Boolean = false): MutableList<String> {
        val array = readArray(file) ?: run {
            check(!strict || !file.exists()) { "无法读取原有收藏，未覆盖" }
            return mutableListOf()
        }
        val output = mutableListOf<String>()
        for (index in 0 until array.length()) {
            if (array.opt(index) !is String) {
                check(!strict) { "收藏目录格式无效，未覆盖" }
                continue
            }
            array.optString(index).trim().trimEnd('/', '\\').takeIf { it.isNotEmpty() }?.let {
                if (it !in output) output += it
            }
        }
        return output
    }

    fun writeStringList(file: File, values: Iterable<String>): List<String> {
        val distinct = values.map { it.trim().trimEnd('/', '\\') }
            .filter { it.isNotEmpty() }.distinct()
        write(file, JSONArray(distinct))
        return distinct
    }
}

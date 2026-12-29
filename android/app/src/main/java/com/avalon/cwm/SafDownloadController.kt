package com.avalon.cwm

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.avalon.cwm.backend.core.FileTools
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors

internal fun versionedDownloadPath(name: String, versions: JSONObject): String {
    val version = versions.opt(name) as? String
    require(version != null && version.matches(Regex("[0-9a-f]{64}"))) { "请刷新后重新选择成品" }
    val encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
    return "/download/$encoded?version=$version"
}

internal fun archiveRequest(names: List<String>, options: JSONObject): JSONObject =
    JSONObject().put("names", JSONArray(names))
        .put("options", JSONObject()
            .put("chapters", options.optBoolean("chapters"))
            .put("images", options.optBoolean("images")))
        .put("expected_versions", options.getJSONObject("expected_versions"))

private fun readResponse(connection: HttpURLConnection): String {
    val stream = if (connection.responseCode in 200..299) {
        connection.inputStream
    } else {
        connection.errorStream ?: connection.inputStream
    }
    return stream.use { it.readBytes().toString(Charsets.UTF_8) }
}

// Some providers can create documents but cannot delete them after a failed
// preflight. Only hand a confirmed, nonempty response to the document writer.
internal fun <T> withDownloadResponse(
    connection: HttpURLConnection, requestedName: String, save: (InputStream, Long?) -> T,
): T {
    try {
        connection.setRequestProperty("Accept-Encoding", "identity")
        val status = connection.responseCode
        if (status == 409 || status == 404) {
            val message = runCatching { JSONObject(readResponse(connection)).getString("error") }
                .getOrDefault("成品已变化或不存在，请重新选择")
            error("$requestedName：$message")
        }
        check(status == 200) { "下载请求失败：HTTP $status" }
        val expected = connection.getHeaderField("Content-Length")?.toLongOrNull()
        check(expected == null || expected > 0) { "下载内容为空，请重试" }
        return connection.inputStream.buffered().use { input ->
            input.mark(1)
            check(input.read() != -1) { "下载内容为空，请重试" }
            input.reset()
            save(input, expected)
        }
    } finally {
        connection.disconnect()
    }
}

// A provider can acknowledge the entire write and retain only a prefix. Reopen
// after close so a failed read or delayed commit never confirms a download.
internal fun verifySavedDocument(name: String, expected: ByteArray, reopen: () -> InputStream?) {
    val actual = try {
        val digest = MessageDigest.getInstance("SHA-256")
        checkNotNull(reopen()).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                check(count > 0)
                digest.update(buffer, 0, count)
            }
        }
        digest.digest()
    } catch (error: Exception) {
        throw IllegalStateException("无法读取已写入的「$name」，保存结果未确认，请核对文件", error)
    }
    check(actual.contentEquals(expected)) { "「$name」保存后内容不一致，请核对文件并重试" }
}

class SafDownloadController(
    context: Context,
    private val nativeToken: String,
    private val onEvent: (JSONObject) -> Unit,
) : Closeable {
    private val appContext = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "cwm-saf-download")
    }
    /** 封面下载独立通道，避免被大文件批量下载任务阻塞。 */
    private val coverWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "cwm-saf-cover")
    }
    private val baseUrl = URL("http://127.0.0.1:8080/")

    internal fun downloadOutputs(treeUri: Uri, request: PendingNativeDownload) {
        worker.execute {
            val savedNames = mutableListOf<String>()
            val savedFiles = mutableListOf<String>()
            var names = emptyList<String>()
            try {
                names = parseNames(requireNotNull(request.namesJson))
                val options = request.options
                require(names.isNotEmpty()) { "未选择要下载的文件" }
                val versions = requireNotNull(options.optJSONObject("expected_versions")) { "请刷新后重新选择成品" }
                onEvent(request.event("started").put("count", names.size))
                val tree = requireWritableTree(treeUri)
                val existingNames = queryExistingNames(treeUri)
                var missing: JSONArray? = null
                val saved = if (options.optBoolean("chapters") || options.optBoolean("images")) {
                    val prepared = prepareArchive(names, options)
                    missing = prepared.optJSONArray("optional_missing")
                    val filename = prepared.optString("filename", "cwm-outputs.zip")
                    listOf(saveUrl(tree, existingNames, prepared.getString("url"), filename, "application/zip"))
                        .also { runCatching { confirmPrepared(prepared.getString("url")) } }
                } else {
                    names.map { name ->
                        saveUrl(
                            tree,
                            existingNames,
                            versionedDownloadPath(name, versions),
                            name,
                            mimeForName(name),
                        ).also { actual ->
                            savedNames += name
                            savedFiles += actual
                        }
                    }
                }
                onEvent(
                    request.event("completed")
                        .put("files", JSONArray(saved))
                        .put("optional_missing", missing ?: JSONArray())
                        .put("clear_selection", true)
                        .put("directory", directoryLabel(tree)),
                )
            } catch (error: Throwable) {
                onEvent(
                    request.event("error")
                        .put("saved_names", JSONArray(savedNames))
                        .put("files", JSONArray(savedFiles))
                        .put("failed_names", JSONArray(names - savedNames.toSet()))
                        .put("error", error.message?.take(1_000) ?: error.javaClass.simpleName),
                )
            }
        }
    }

    fun downloadDirect(
        treeUri: Uri,
        url: String,
        filename: String,
        mimeType: String?,
    ) {
        worker.execute {
            try {
                onEvent(JSONObject().put("type", "started").put("count", 1).put("batch", false))
                val tree = requireWritableTree(treeUri)
                val existingNames = queryExistingNames(treeUri)
                val saved = saveUrl(tree, existingNames, url, filename, mimeType ?: mimeForName(filename))
                preparedToken(url)?.let { runCatching { confirmPreparedToken(it) } }
                onEvent(
                    JSONObject()
                        .put("type", "completed")
                        .put("files", JSONArray(listOf(saved)))
                        .put("batch", false)
                        .put("clear_selection", false)
                        .put("directory", directoryLabel(tree)),
                )
            } catch (error: Throwable) {
                onEvent(
                    JSONObject()
                        .put("type", "error")
                        .put("batch", false)
                        .put("error", error.message?.take(1_000) ?: error.javaClass.simpleName),
                )
            }
        }
    }

    fun directoryLabel(treeUri: Uri): String {
        val tree = DocumentFile.fromTreeUri(appContext, treeUri)
        return directoryLabel(tree)
    }

    private fun directoryLabel(tree: DocumentFile?): String =
        tree?.name?.takeIf { it.isNotBlank() } ?: "已选择目录"

    private fun requireWritableTree(treeUri: Uri): DocumentFile {
        val tree = DocumentFile.fromTreeUri(appContext, treeUri)
            ?: error("下载目录授权已失效，请重新选择目录")
        require(tree.isDirectory && tree.canWrite()) { "下载目录不可写，请重新选择目录" }
        return tree
    }

    /**
     * 通过 ContentResolver 单次查询目录内全部文件名并缓存在内存 HashSet 中，
     * 避免 DocumentFile.findFile() 每次 O(N) 全目录遍历拖慢 SAF 写入。
     */
    private fun queryExistingNames(treeUri: Uri): MutableSet<String>? = runCatching {
        val documentId = DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val names = HashSet<String>(64)
        appContext.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (nameIdx >= 0) {
                while (cursor.moveToNext()) {
                    cursor.getString(nameIdx)?.let(names::add)
                }
            }
        } ?: return null
        names
    }.getOrNull()

    private fun prepareArchive(names: List<String>, options: JSONObject): JSONObject {
        val payload = archiveRequest(names, options)
        val connection = open("/api/outputs/download/prepare", "POST")
        return try {
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setFixedLengthStreamingMode(bytes.size)
            connection.doOutput = true
            connection.outputStream.use { it.write(bytes) }
            val response = readResponse(connection)
            val json = JSONObject(response)
            require(json.optBoolean("ok")) { json.optString("error", "准备下载失败") }
            json
        } finally {
            connection.disconnect()
        }
    }

    /**
     * 下载封面：先读进内存按文件头识别真实格式，再按正确扩展名/类型写进 SAF 目录。
     * （图床的 Content-Type 经常是 octet-stream，按扩展名命名会存出打不开的文件。）
     */
    fun downloadCover(treeUri: Uri, url: String, baseName: String) {
        coverWorker.execute {
            try {
                onEvent(JSONObject().put("type", "started").put("count", 1).put("batch", false))
                val connection = open(url, "GET")
                val cover = try {
                    connection.setRequestProperty("Accept-Encoding", "identity")
                    if (connection.responseCode != 200) {
                        error("封面下载失败：HTTP ${connection.responseCode}")
                    }
                    val size = connection.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
                    connection.inputStream.use { ImageSniffer.read(it, size) }
                } finally {
                    connection.disconnect()
                }
                val tree = requireWritableTree(treeUri)
                val existingNames = queryExistingNames(treeUri)
                val saved = saveBytes(tree, existingNames, baseName, cover)
                onEvent(
                    JSONObject()
                        .put("type", "completed")
                        .put("files", JSONArray(listOf(saved)))
                        .put("batch", false)
                        .put("clear_selection", false)
                        .put("directory", directoryLabel(tree)),
                )
            } catch (error: Throwable) {
                onEvent(
                    JSONObject()
                        .put("type", "error")
                        .put("batch", false)
                        .put("error", error.message?.take(1_000) ?: error.javaClass.simpleName),
                )
            }
        }
    }

    private fun saveBytes(
        tree: DocumentFile,
        existingNames: MutableSet<String>?,
        requestedName: String,
        cover: ImageSniffer.Cover,
    ): String {
        val (type, bytes) = cover
        val safeBase = FileTools.sanitizeName(requestedName)
            .ifBlank { "封面" }
        return saveFile(tree, existingNames, "$safeBase.${type.extension}", type.mime) { it.write(bytes) }
    }

    private fun saveUrl(
        tree: DocumentFile,
        existingNames: MutableSet<String>?,
        relativeUrl: String,
        requestedName: String,
        mimeType: String,
    ): String {
        val safeName = requestedName.replace('/', ' ').replace(92.toChar(), ' ').trim()
            .ifBlank { "download" }
        val connection = open(relativeUrl, "GET")
        return withDownloadResponse(connection, requestedName) { input, expected ->
            saveFile(tree, existingNames, safeName, mimeType) { output ->
                val copied = input.copyTo(output, bufferSize = STREAM_BUFFER_SIZE)
                check(expected == null || copied == expected) { "下载内容不完整，请重试" }
            }
        }
    }

    private fun saveFile(
        tree: DocumentFile,
        existingNames: MutableSet<String>?,
        requestedName: String,
        mimeType: String,
        write: (OutputStream) -> Unit,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val targetName = uniqueName(tree, requestedName, existingNames)
        val target = tree.createFile(mimeType, targetName)
            ?: error("无法在所选目录创建文件")
        try {
            appContext.contentResolver.openOutputStream(target.uri, "w")?.use { output ->
                write(DigestOutputStream(output, digest))
                output.flush()
            } ?: error("无法写入所选目录")
        } catch (error: Throwable) {
            if (!runCatching { target.delete() }.getOrDefault(false)) {
                val actual = runCatching { target.name }.getOrNull() ?: targetName
                throw IllegalStateException("可能残留不完整文件「$actual」，请核对后删除。\n" + error.message, error)
            }
            throw error
        }
        val finalName = runCatching { target.name }.getOrNull() ?: targetName
        // Keep a completed document if verification is inconclusive. Only the
        // write failure branch above may remove a partially written file.
        verifySavedDocument(finalName, digest.digest()) {
            appContext.contentResolver.openInputStream(target.uri)
        }
        existingNames?.add(finalName)
        return finalName
    }

    private fun uniqueName(
        directory: DocumentFile,
        requested: String,
        existingNames: MutableSet<String>?,
    ): String {
        fun exists(name: String): Boolean =
            if (existingNames != null) name in existingNames else directory.findFile(name) != null

        if (!exists(requested)) return requested
        val dot = requested.lastIndexOf('.')
        val base = if (dot > 0) requested.substring(0, dot) else requested
        val extension = if (dot > 0) requested.substring(dot) else ""
        var index = 1
        while (index < 10_000) {
            val candidate = "$base-$index$extension"
            if (!exists(candidate)) return candidate
            index += 1
        }
        error("同名文件过多")
    }

    private fun open(relativeUrl: String, method: String): HttpURLConnection {
        val url = if (relativeUrl.startsWith("http://") || relativeUrl.startsWith("https://")) {
            URL(relativeUrl)
        } else {
            URL(baseUrl, relativeUrl)
        }
        require(url.protocol == "http" && url.host == "127.0.0.1" && url.port == 8080) {
            "已拒绝非本地服务下载"
        }
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 120_000
            useCaches = false
            // An expired session may redirect to the login page. Never save its
            // final 200 HTML response as the requested book.
            instanceFollowRedirects = false
            setRequestProperty("X-CWM-Native-Token", nativeToken)
        }
    }

    private fun confirmPrepared(preparedUrl: String) {
        preparedToken(preparedUrl)?.let(::confirmPreparedToken)
    }

    private fun confirmPreparedToken(token: String) {
        val connection = open("/api/outputs/download/complete/$token", "POST")
        try {
            connection.setFixedLengthStreamingMode(0)
            connection.doOutput = true
            connection.outputStream.use { }
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    private fun preparedToken(url: String): String? {
        val marker = "/api/outputs/download/file/"
        if (!url.startsWith(marker)) return null
        return url.removePrefix(marker).substringBefore('/').takeIf { it.isNotBlank() }
    }

    private fun parseNames(value: String): List<String> {
        val array = JSONArray(value)
        return buildList {
            for (index in 0 until array.length()) {
                array.optString(index).takeIf { it.isNotBlank() }?.let(::add)
            }
        }
    }

    private fun mimeForName(name: String): String = when (
        name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    ) {
        "txt" -> "text/plain"
        "epub" -> "application/epub+zip"
        "zip" -> "application/zip"
        else -> "application/octet-stream"
    }

    override fun close() {
        worker.shutdownNow()
        coverWorker.shutdownNow()
    }

    companion object {
        private const val STREAM_BUFFER_SIZE = 64 * 1024
    }
}

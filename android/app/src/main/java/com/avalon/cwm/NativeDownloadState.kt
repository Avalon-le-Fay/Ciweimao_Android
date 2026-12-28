package com.avalon.cwm

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import org.json.JSONObject

internal data class PendingNativeDownload(
    val namesJson: String? = null,
    val optionsJson: String? = null,
    val url: String? = null,
    val filename: String? = null,
    val mimeType: String? = null,
    val coverBaseName: String? = null,
) {
    val options: JSONObject = runCatching { JSONObject(optionsJson ?: "{}") }.getOrDefault(JSONObject())

    fun event(type: String): JSONObject {
        val result = JSONObject().put("type", type).put("batch", namesJson != null)
        val id = options.opt("request_id") as? String
        if (!id.isNullOrBlank()) result.put("request_id", id)
        return result
    }
}

/** Retain the picker and its application-scoped worker across Activity recreation. */
internal class NativeDownloadState : ViewModel() {
    data class TreeResult(val uri: Uri?, val request: PendingNativeDownload?)

    private var request: PendingNativeDownload? = null
    private var result: TreeResult? = null
    var choosing = false
        private set
    val hasPendingDownload get() = request != null || result?.request != null

    @Synchronized
    fun launch(pending: PendingNativeDownload?, openPicker: () -> Unit) {
        check(!choosing) { "已有目录选择器正在等待操作" }
        request = pending
        choosing = true
        try {
            openPicker()
        } catch (error: Exception) {
            request = null
            choosing = false
            throw error
        }
    }

    fun onResult(uri: Uri?) {
        result = TreeResult(uri, request)
        request = null
    }

    @Synchronized
    fun takeResult(): TreeResult? {
        val current = result ?: return null
        result = null
        choosing = false
        return current
    }

    private var worker: SafDownloadController? = null
    private var listener: ((JSONObject) -> Unit)? = null
    private val pendingResults = mutableListOf<JSONObject>()
    private val acknowledged = linkedSetOf<String>()

    // Posting a worker result to an Activity does not guarantee display. The
    // window can disappear before runOnUiThread or evaluateJavascript returns.
    @Synchronized
    internal fun dispatch(event: JSONObject) {
        val id = event.optString("request_id")
        if (id.isNotBlank() && (id in acknowledged || pendingResults.any { it.optString("request_id") == id })) return
        if (event.optString("type") != "started") pendingResults += event
        listener?.invoke(event)
    }

    @Synchronized
    internal fun displayed(event: JSONObject) {
        if (!pendingResults.remove(event)) return
        val id = event.optString("request_id")
        if (id.isNotBlank()) {
            acknowledged += id
            if (acknowledged.size > 128) acknowledged.remove(acknowledged.first())
        }
    }

    @Synchronized
    internal fun listen(onEvent: (JSONObject) -> Unit) {
        listener = onEvent
        pendingResults.toList().forEach(onEvent)
    }

    fun controller(context: Context): SafDownloadController =
        worker ?: SafDownloadController(context.applicationContext, EmbeddedServer.nativeToken, ::dispatch)
            .also { worker = it }

    @Synchronized
    fun detach() {
        listener = null
    }

    override fun onCleared() {
        worker?.close()
    }
}

internal fun previousDownloadMessage(payload: JSONObject): String? {
    fun summary(key: String, label: String): String {
        val names = payload.optJSONArray(key) ?: return ""
        if (names.length() == 0) return ""
        return buildString {
            append(label).append(" ").append(names.length()).append(" 个")
            for (i in 0 until names.length()) append('\n').append(names.optString(i))
        }
    }
    val saved = summary(if (payload.has("files")) "files" else "saved_names", "已保存")
    val sections = when (payload.optString("type")) {
        "completed" -> listOf(
            "已保存到 " + payload.optString("directory", "所选目录"),
            saved,
            summary("optional_missing", "缺失的附加目录"),
        )
        "error" -> listOf(saved, summary("failed_names", "未保存"), payload.optString("error", "保存失败"))
        else -> return null
    }
    return sections.filter(String::isNotBlank).joinToString("\n\n")
}

// Detail lists are too long for a toast. Keep them pending until the dialog is dismissed.
internal fun previousDownloadDialogTitle(payload: JSONObject): String? {
    fun has(key: String) = (payload.optJSONArray(key)?.length() ?: 0) > 0
    return when (payload.optString("type")) {
        "completed" -> "文件保存结果"
        "error" -> when {
            has("files") || has("saved_names") -> "部分文件未保存"
            has("failed_names") -> "文件未保存"
            else -> null
        }
        else -> null
    }
}

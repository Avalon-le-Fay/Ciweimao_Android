package com.avalon.cwm.backend.server

import com.avalon.cwm.backend.BackendRuntime
import com.avalon.cwm.backend.output.OutputOptions
import com.avalon.cwm.backend.export.BookPublication
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun JSONObject.expectedAutoCleanup(): Boolean? {
    if (!has("expected_auto_cleanup")) return null
    return opt("expected_auto_cleanup") as? Boolean
        ?: throw IllegalArgumentException("expected_auto_cleanup 必须是布尔值")
}

private fun JSONObject.requireOutputVersions(): JSONObject =
    checkNotNull(optJSONObject("expected_versions")) { "请刷新页面，重新确认成品版本" }

internal class OutputRoutes(
    private val runtime: BackendRuntime,
) : RouteModule {
    override fun handle(
        session: NanoHTTPD.IHTTPSession,
        path: String,
    ): NanoHTTPD.Response = when {
        path == "/api/export_dirs" -> exportDirectories()
        path == "/api/settings/export_dir" && session.method == NanoHTTPD.Method.GET ->
            HttpSupport.json(runtime.outputSettings.settingsJson())
        path == "/api/settings/export_dir" && session.method == NanoHTTPD.Method.POST ->
            saveExportDirectory(session)
        path == "/api/settings/export_cleanup" -> exportCleanup(session)
        path == "/api/settings/fav_dirs" -> HttpSupport.json(
            JSONObject().put("dirs", JSONArray(runtime.outputSettings.suggestions())),
        )
        path == "/api/settings/fav_dirs/add" -> addFavourite(session)
        path == "/api/settings/fav_dirs/remove" -> removeFavourite(session)
        path == "/api/outputs/delete" -> deleteOutputs(session)
        path == "/api/outputs/export" -> exportOutputs(session)
        path == "/api/outputs/download/prepare" -> prepareDownload(session)
        path.startsWith("/api/outputs/download/file/") -> preparedFile(path)
        path.startsWith("/api/outputs/download/complete/") -> completePrepared(path)
        path == "/api/outputs/download" -> directDownload(session)
        else -> HttpSupport.error("接口不存在", NanoHTTPD.Response.Status.NOT_FOUND)
    }

    private fun exportDirectories(): NanoHTTPD.Response {
        val saved = runtime.outputSettings.exportDirectory()
        return HttpSupport.json(
            JSONObject()
                .put("saved", saved)
                .put("dirs", JSONArray(runtime.outputSettings.suggestions())),
        )
    }

    private fun saveExportDirectory(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val path = HttpSupport.requestJson(session).optString("dir")
        val saved = runtime.outputSettings.saveExportDirectory(path)
        runtime.bumpRevision()
        return HttpSupport.json(JSONObject().put("ok", true).put("dir", saved))
    }

    private fun exportCleanup(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (session.method == NanoHTTPD.Method.GET) {
            return HttpSupport.json(
                JSONObject().put("auto_cleanup", runtime.outputSettings.autoCleanup()),
            )
        }
        val payload = HttpSupport.requestJson(session)
        if (!payload.has("enabled") || payload.opt("enabled") !is Boolean) {
            return HttpSupport.error("enabled 必须是布尔值")
        }
        val enabled = payload.getBoolean("enabled")
        runtime.outputSettings.saveAutoCleanup(enabled)
        runtime.bumpRevision()
        return HttpSupport.json(
            JSONObject().put("ok", true).put("auto_cleanup", enabled),
        )
    }

    private fun addFavourite(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val path = HttpSupport.requestJson(session).optString("dir")
        val dirs = runtime.outputSettings.addFavouriteDirectory(path)
        runtime.bumpRevision()
        return HttpSupport.json(JSONObject().put("ok", true).put("dirs", JSONArray(dirs)))
    }

    private fun removeFavourite(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val path = HttpSupport.requestJson(session).optString("dir")
        val dirs = runtime.outputSettings.removeFavouriteDirectory(path)
        runtime.bumpRevision()
        return HttpSupport.json(JSONObject().put("ok", true).put("dirs", JSONArray(dirs)))
    }

    private fun deleteOutputs(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val payload = HttpSupport.requestJson(session)
        val names = jsonArrayValues(payload.optJSONArray("names"))
        return HttpSupport.json(runtime.outputs.deleteOutputs(names, payload.requireOutputVersions()))
    }

    private fun exportOutputs(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (runtime.outputGenerationRunning()) {
            return HttpSupport.error(
                "当前仍有下载或解密任务写入成品，请完成后再导出",
                NanoHTTPD.Response.Status.CONFLICT,
            )
        }
        val payload = HttpSupport.requestJson(session)
        val names = jsonArrayValues(payload.optJSONArray("names"))
        val (files, missing) = runtime.outputs.select(names)
        val destination = payload.optString("dst").trim().trimEnd('/', '\\')
        require(destination.isNotBlank()) { "未指定目录" }
        runtime.cache.requireSeparateExportDirectory(File(destination))
        val result = runtime.outputs.exportToBackend(
            files = files,
            failedSelections = missing,
            destinationPath = destination,
            options = OutputOptions.from(payload),
            expectedVersions = payload.requireOutputVersions(),
            expectedAutoCleanup = checkNotNull(payload.expectedAutoCleanup()) { "请刷新并核对自动清理设置" },
            expectedExportDir = payload.opt("expected_export_dir") as? String
                ?: throw IllegalArgumentException("导出目录设置无效，请刷新后重新导出"),
        )
        return HttpSupport.json(result.toJson())
    }

    private fun prepareDownload(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (runtime.outputGenerationRunning()) {
            return HttpSupport.error(
                "当前仍有下载或解密任务写入成品，请完成后再下载",
                NanoHTTPD.Response.Status.CONFLICT,
            )
        }
        val payload = HttpSupport.requestJson(session)
        val names = jsonArrayValues(payload.optJSONArray("names"))
        if (names.isEmpty()) return HttpSupport.error("未选择要下载的文件")
        val (files, missing) = runtime.outputs.selectDownload(names, payload.requireOutputVersions())
        if (missing.isNotEmpty()) {
            return HttpSupport.error(
                "选中的文件不存在",
                NanoHTTPD.Response.Status.NOT_FOUND,
                JSONObject().put("missing", JSONArray(missing)),
            )
        }
        val (item, optionalMissing) = runtime.outputs.prepareDownload(
            files,
            OutputOptions.from(payload),
        )
        return HttpSupport.json(
            JSONObject()
                .put("ok", true)
                .put("url", "/api/outputs/download/file/${item.token}")
                .put("filename", item.filename)
                .put("optional_missing", JSONArray(optionalMissing)),
        )
    }

    private fun preparedFile(path: String): NanoHTTPD.Response {
        val token = path.substringAfterLast('/').trim()
        val item = runtime.outputs.preparedDownload(token)
            ?: return HttpSupport.error(
                "下载已过期或不存在",
                NanoHTTPD.Response.Status.NOT_FOUND,
            )
        return HttpSupport.file(
            source = item.file,
            downloadName = item.filename,
            mimeType = item.mimeType,
            onClose = { runtime.outputs.preparedTransferClosed(token) },
        )
    }

    private fun completePrepared(path: String): NanoHTTPD.Response {
        val token = path.substringAfterLast('/').trim()
        if (token.isBlank()) return HttpSupport.error("下载令牌无效")
        runtime.outputs.completePreparedDownload(token)
        return HttpSupport.json(JSONObject().put("ok", true))
    }

    private fun directDownload(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (runtime.outputGenerationRunning()) {
            return HttpSupport.error(
                "当前仍有下载或解密任务写入成品，请完成后再下载",
                NanoHTTPD.Response.Status.CONFLICT,
            )
        }
        val payload = HttpSupport.requestJson(session)
        val names = jsonArrayValues(payload.optJSONArray("names"))
        if (names.isEmpty()) return HttpSupport.error("未选择要下载的文件")
        val (files, missing) = runtime.outputs.selectDownload(names, payload.requireOutputVersions())
        if (missing.isNotEmpty()) {
            return HttpSupport.error(
                "选中的文件不存在或不是 output/ 下的直接成品",
                NanoHTTPD.Response.Status.NOT_FOUND,
                JSONObject().put("missing", JSONArray(missing)),
            )
        }
        val options = OutputOptions.from(payload)
        if (files.size == 1 && !options.hasOptionalContent) {
            val selected = files.single()
            BookPublication.requireIntact(selected.file)
            return HttpSupport.file(selected.file, selected.name)
        }
        val (archive, optionalMissing) = runtime.outputs.buildArchive(files, options)
        return HttpSupport.file(
            source = archive,
            downloadName = "cwm-outputs.zip",
            mimeType = "application/zip",
            deleteOnClose = true,
        ).apply {
            if (optionalMissing.isNotEmpty()) {
                addHeader("X-Cwm-Optional-Missing", JSONArray(optionalMissing).toString())
            }
        }
    }
}

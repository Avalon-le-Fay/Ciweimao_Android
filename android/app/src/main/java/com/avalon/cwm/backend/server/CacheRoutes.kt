package com.avalon.cwm.backend.server

import com.avalon.cwm.RootImportGateway
import com.avalon.cwm.backend.BackendRuntime
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject

internal class CacheRoutes(
    private val runtime: BackendRuntime,
) : RouteModule {
    override fun handle(
        session: NanoHTTPD.IHTTPSession,
        path: String,
    ): NanoHTTPD.Response = when (path) {
        "/api/sources" -> sources()
        "/api/probe" -> probe(session)
        "/api/sources/fav/add" -> updateFavourite(session, add = true)
        "/api/sources/fav/remove" -> updateFavourite(session, add = false)
        "/api/import" -> runtime.localDecrypt.runWhileIdle(emptyList()) { importCache(session) }
        "/api/import/refresh" -> try {
            runtime.localDecrypt.runWhileIdle(emptyList()) { refreshImport(session) }
        } catch (_: NoSavedSource) {
            HttpSupport.error("尚未保存导入来源，请先在「导入缓存」中成功导入一次",
                extra = JSONObject().put("no_source", true))
        }
        "/api/root_import" -> runtime.localDecrypt.runWhileIdle(emptyList()) { rootImport(session) }
        "/api/decrypt" -> decrypt(session)
        "/api/cache/delete/plan" -> planDelete(session)
        "/api/cache/delete" -> deleteCache(session)
        "/api/progress" -> HttpSupport.json(runtime.localDecrypt.snapshot())
        "/api/library/refresh" -> libraryRefresh()
        else -> HttpSupport.error("接口不存在", NanoHTTPD.Response.Status.NOT_FOUND)
    }

    private fun sources(): NanoHTTPD.Response {
        val (mode, saved, split, favourites) = runtime.cache.sourceSettings()
        val candidates = buildList {
            if (saved.isNotBlank()) add(saved)
            favourites.forEach { if (it != saved) add(it) }
        }
        return HttpSupport.json(
            JSONObject()
                .put("saved", saved)
                .put("source_mode", mode)
                .put("favourites", JSONArray(favourites))
                .put("saved_split", split)
                .put(
                    "sources",
                    JSONArray(candidates.map { runtime.cache.probeCombined(it).toJson() }),
                ),
        )
    }

    private fun probe(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val payload = HttpSupport.requestJson(session)
        val path = payload.optString("path").trim()
        val source = if (path.isNotEmpty()) {
            runtime.cache.probeCombined(path)
        } else {
            val split = splitPaths(payload)
            if (split.any(String::isBlank)) {
                return HttpSupport.error("分散导入需要同时填写数据库、加密章节和密钥三个路径")
            }
            runtime.cache.probeSplit(split[0], split[1], split[2])
        }
        return HttpSupport.json(JSONObject().put("ok", true).put("info", source.toJson()))
    }

    private fun updateFavourite(session: NanoHTTPD.IHTTPSession, add: Boolean): NanoHTTPD.Response {
        val path = HttpSupport.requestJson(session).opt("path") as? String
            ?: throw IllegalArgumentException("路径不能为空")
        val saved = runtime.cache.updateFavouriteSource(path, add)
        runtime.bumpRevision()
        return HttpSupport.json(JSONObject().put("ok", true).put("dirs", JSONArray(saved)))
    }

    private fun importCache(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val payload = HttpSupport.requestJson(session)
        require(!payload.has("save_paths") && payload.optString("source_mode", "split") == "split") {
            "导入页面已更新，请刷新后重试"
        }
        val path = payload.optString("path").trim()
        val result = if (path.isNotEmpty()) {
            val resolved = requireNotNull(payload.optJSONObject("expected_resolved")) { "请先重新检测单目录路径" }
            runtime.cache.importCombined(path, resolved)
        } else {
            val split = splitPaths(payload)
            require(split.none(String::isBlank)) { "分散导入需要同时填写数据库、加密章节和密钥三个路径" }
            val resolved = requireNotNull(payload.optJSONObject("expected_resolved")) { "请先重新检测分散路径" }
            runtime.cache.importSplit(split[0], split[1], split[2], expectedResolved = resolved)
        }
        runtime.bumpRevision()
        return HttpSupport.json(JSONObject().put("ok", true).put("result", result))
    }

    private class NoSavedSource : IllegalStateException()

    private fun refreshImport(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        // File-changing routes are serialized. Check the saved import, not the changing
        // contents of the source that the user is explicitly trying to refresh.
        val mode = runtime.cache.sourceMode()
        if (mode.isBlank()) throw NoSavedSource()
        HttpSupport.requestJson(session).requireRefreshSource(mode, runtime.cache.refreshRevision())
        val result = runtime.cache.refreshSaved { db, books, keys ->
            rootImportAndMerge(db, books, keys, refreshing = true)
        } ?: throw NoSavedSource()
        runtime.bumpRevision()
        return HttpSupport.json(
            JSONObject()
                .put("ok", true)
                .put("result", result)
                .withCache(runtime.cache),
        )
    }

    private fun rootImport(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val split = splitPaths(HttpSupport.requestJson(session))
        require(split.none(String::isBlank)) { "Root 导入需要同时填写数据库、加密章节和密钥三个路径" }
        val result = rootImportAndMerge(split[0], split[1], split[2])
        runtime.bumpRevision()
        return HttpSupport.json(JSONObject().put("ok", true).put("result", result))
    }

    private fun rootImportAndMerge(
        databasePath: String,
        booksPath: String,
        keysPath: String,
        refreshing: Boolean = false,
    ): JSONObject {
        val staged = JSONObject(
            RootImportGateway.importForHttp(databasePath, booksPath, keysPath) { runtime.stopped },
        )
        if (!staged.optBoolean("ok")) {
            throw IllegalStateException(staged.optString("error", "Root 复制失败"))
        }
        val token = staged.optString("token")
        return try {
            runtime.cache.importSplit(
                staged.optString("db_path"),
                staged.optString("books_path"),
                staged.optString("keys_path"),
                JSONObject()
                    .put("db_path", databasePath)
                    .put("books_path", booksPath)
                    .put("keys_path", keysPath),
                sourceMode = "root_split",
                rootResolved = staged.getJSONObject("read_paths"),
                refreshing = refreshing,
            )
        } finally {
            if (token.isNotBlank()) RootImportGateway.cleanup(token)
        }
    }

    private fun decrypt(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val payload = HttpSupport.requestJson(session)
        val revision = payload.opt("cache_revision") as? String
            ?: return HttpSupport.error("缺少缓存批次，请刷新页面后重新选择")
        val ids = jsonArrayValues(payload.optJSONArray("ids"))
            .mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
        if (ids.isEmpty()) return HttpSupport.error("未提供书籍 ID")
        val queued = runtime.cache.withRevision(revision) { runtime.localDecrypt.enqueue(ids) }
        if (queued.isEmpty()) return HttpSupport.error("所选书籍已在队列中")
        return HttpSupport.json(
            JSONObject().put("ok", true).put("queued", JSONArray(queued)),
        )
    }

    private fun planDelete(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val payload = HttpSupport.requestJson(session)
        val ids = jsonArrayValues(payload.optJSONArray("ids"))
        val version = runtime.cache.planDelete(ids, payload.optString("cache_revision"))
        return HttpSupport.json(JSONObject().put("ok", true)
            .put("source_version", version.identity)
            .put("source_encrypted_chapters", version.chapterCount)
            .put("source_keys", version.keyFiles.size)
            .put("resolved", version.source.resolved()))
    }

    private fun deleteCache(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val payload = HttpSupport.requestJson(session)
        val revision = payload.opt("cache_revision") as? String
            ?: return HttpSupport.error("缺少缓存批次，请刷新页面后重新确认删除")
        val ids = jsonArrayValues(payload.optJSONArray("ids"))
            .mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotEmpty) }
            .distinct()
        if (ids.isEmpty()) return HttpSupport.error("未提供书籍 ID")
        val localOnly = if (!payload.has("local_only")) false else payload.opt("local_only") as? Boolean
            ?: return HttpSupport.error("删除范围无效，请重新确认")
        val result = try {
            runtime.localDecrypt.runWhileIdle(ids) {
                runtime.cache.deleteLocalBooks(ids, revision, localOnly, payload.opt("source_version") as? String)
            }
        } finally {
            // Partial failure can change the deletion scope or invalidate a previous snapshot.
            runtime.bumpRevision()
        }
        return HttpSupport.json(
            result
                .put("ok", true)
                .withCache(runtime.cache),
        )
    }

    private fun libraryRefresh(): NanoHTTPD.Response = HttpSupport.json(
        JSONObject()
            .put("ok", true)
            .withCache(runtime.cache),
    )

    private fun splitPaths(payload: JSONObject): List<String> = listOf(
        payload.optString("db_path").trim(),
        payload.optString("books_path").trim(),
        payload.optString("keys_path").trim(),
    )
}

internal fun JSONObject.requireRefreshSource(mode: String, revision: String) {
    val displayed = opt("cache_revision") as? String
    require(mode.isNotBlank() && opt("source_mode") == mode && displayed != null &&
        displayed.substringBefore('.', "") == revision && displayed.substringAfter('.', "").isNotBlank()) {
        "导入来源或批次已变化，请重新加载页面并核对来源"
    }
}

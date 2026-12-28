package com.avalon.cwm.backend.server

import android.content.Context
import com.avalon.cwm.ServerAddressProvider
import com.avalon.cwm.AppSettings
import com.avalon.cwm.backend.BackendRuntime
import com.avalon.cwm.backend.core.RuntimePublication
import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.export.BookPublication
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.File

// NanoHTTPD passes a decoded path. Decoding again would turn "+" into a space
// and interpret literal percent sequences as another file's name.
internal fun resolveDownload(output: File, path: String, version: String?): File? {
    val file = FileTools.directOutputFile(output, path.removePrefix("/download/"))?.takeIf { it.isFile }
        ?: return null
    check(version != null && version == FileTools.outputVersion(file)) { "成品已变化，请刷新列表并重新选择" }
    BookPublication.requireIntact(file)
    return file
}

internal class CoreRoutes(
    private val context: Context,
    private val runtime: BackendRuntime,
    private val accessSessions: AccessSessions,
    private val port: Int,
    private val lanEnabled: Boolean,
) : RouteModule {
    private val imageProxy = ImageProxy(context.cacheDir)

    override fun handle(
        session: NanoHTTPD.IHTTPSession,
        path: String,
    ): NanoHTTPD.Response = when (path) {
        "/login" -> if (accessSessions.isAuthenticated(session.headers["cookie"])) {
            HttpSupport.redirect("/")
        } else {
            HttpSupport.html(LOGIN_PAGE_HTML)
        }
        "/api/login" -> login(session)
        "/api/native/ping" -> HttpSupport.json(
            JSONObject().put("ok", true).put("service", "cwm").put("port", port).put("instance", runtime.instanceId),
        )
        "/api/network" -> network(session)
        "/api/state" -> state()
        "/api/revision" -> HttpSupport.json(
            JSONObject().put("ok", true).put("revision", runtime.revision.get())
                .put("login_revision", runtime.accounts.revision)
                .put("online_task_revision", runtime.onlineTasks.taskRevision)
                .put("local_task_revision", runtime.localDecrypt.taskRevision)
                .put("local_running", runtime.localDecrypt.isRunning())
                .put("online_running", runtime.onlineTasks.isRunning()),
        )
        "/" -> staticAsset(session, "index.html")
        else -> when {
            path == "/img" -> imageProxy.serve(session)
            path.startsWith("/download/") -> download(path, session.parameters["version"]?.singleOrNull())
            else -> staticAsset(session, path.removePrefix("/"))
        }
    }

    private fun login(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        if (session.method != NanoHTTPD.Method.POST) {
            return HttpSupport.error("仅支持 POST", NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED)
        }
        val password = HttpSupport.requestJson(session).optString("password")
        if (!accessSessions.validatePassword(password)) {
            return HttpSupport.error("密码错误", NanoHTTPD.Response.Status.FORBIDDEN)
        }
        return HttpSupport.json(JSONObject().put("ok", true)).apply {
            addHeader("Set-Cookie", accessSessions.setCookieHeader())
        }
    }

    private fun network(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val host = session.headers["host"].orEmpty()
        val origin = if (host.isNotBlank()) "http://$host" else "http://127.0.0.1:$port"
        return HttpSupport.json(
            JSONObject()
                .put("ok", true)
                .put("local_url", "http://127.0.0.1:$port")
                .put("lan_urls", org.json.JSONArray(if (lanEnabled) ServerAddressProvider.lanUrls() else emptyList()))
                .put("current_origin", origin.trimEnd('/'))
                .put("lan_enabled", lanEnabled)
                .put("lan_requested", AppSettings.lanAccess(context)),
        )
    }

    private fun state(): NanoHTTPD.Response = HttpSupport.json(
        JSONObject()
            .put("revision", runtime.revision.get())
            .withCache(runtime.cache)
            .put("outputs", outputsJson(runtime.cache.listOutputs()))
            .put("progress", runtime.localDecrypt.snapshot()),
    )

    private fun download(path: String, version: String?): NanoHTTPD.Response {
        RuntimePublication.requireRecovered(runtime.paths.root)
        val file = resolveDownload(runtime.paths.output, path, version)
            ?: return HttpSupport.error("文件不存在", NanoHTTPD.Response.Status.NOT_FOUND)
        return HttpSupport.file(file, file.name)
    }

    /** 每次安装/更新都会变，用来给本地 CSS/JS 做缓存版本。 */
    @Suppress("DEPRECATION")
    private val assetVersion: String by lazy {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString(36)
        }.getOrElse { System.currentTimeMillis().toString(36) }
    }

    /** 入口页只改写一次，避免每次请求都对 400KB HTML 跑正则。 */
    private val stampedIndex: ByteArray by lazy {
        val raw = context.assets.open("cwm_bundle/web/index.html").use { it.readBytes() }
        AssetVersioning.stamp(String(raw, Charsets.UTF_8), assetVersion).toByteArray(Charsets.UTF_8)
    }

    private fun staticAsset(session: NanoHTTPD.IHTTPSession, relativePath: String): NanoHTTPD.Response {
        val path = relativePath.ifBlank { "index.html" }
        if (path.startsWith('/') || path.contains("..") || path.contains('\\')) {
            return HttpSupport.error("路径无效", NanoHTTPD.Response.Status.FORBIDDEN)
        }
        return try {
            if (path == "index.html") {
                // 入口页永远不缓存，但把带版本号的引用写进去。
                HttpSupport.bytes(stampedIndex, HttpSupport.mimeFor(path))
            } else {
                val bytes = context.assets.open("cwm_bundle/web/$path").use { it.readBytes() }
                // 版本号对得上才发长缓存；否则（旧链接、动态加载的库）不缓存。
                val requested = session.queryParameterString
                    ?.split('&')
                    ?.firstOrNull { it.startsWith("v=") }
                    ?.substring(2)
                val cacheControl = if (requested == assetVersion) {
                    "public, max-age=31536000, immutable"
                } else {
                    "no-store"
                }
                HttpSupport.bytes(bytes, HttpSupport.mimeFor(path), cacheControl)
            }
        } catch (_: Exception) {
            HttpSupport.error("资源不存在", NanoHTTPD.Response.Status.NOT_FOUND)
        }
    }
}

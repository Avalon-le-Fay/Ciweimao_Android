package com.avalon.cwm.backend.server

import android.content.Context
import com.avalon.cwm.backend.BackendRuntime
import com.avalon.cwm.backend.core.RuntimePublication
import fi.iki.elonen.NanoHTTPD
import org.json.JSONException
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class NativeHttpServer(
    context: Context,
    port: Int,
    host: String,
    private val nativeToken: String,
    private val reportStartupStage: (String) -> Unit = {},
) : NanoHTTPD(host, port) {
    private companion object {
        // A previous server may still be finishing a file operation during a quick relaunch.
        val outputLock = ReentrantLock()
        var recovered = false
    }
    @Volatile private var stopped = false
    private val cacheOperations = setOf(
        "/api/import", "/api/import/refresh", "/api/root_import", "/api/cache/delete", "/api/cache/delete/plan",
    )
    private val outputOperations = setOf(
        "/api/outputs/delete", "/api/outputs/export",
        "/api/outputs/download/prepare", "/api/outputs/download",
    )
    private val appContext = initialize("获取 Application Context") { context.applicationContext }
    private val runtime = initialize("构造后端运行时") {
        // A stopped server's HTTP handler may still be importing data or
        // building an archive. Finish it before touching the same runtime tree.
        outputLock.withLock {
            reportStartupStage("恢复中断的文件操作")
            // Only cold start may discard uncommitted work without a journal.
            // On a quick restart an old worker can still own a staging folder.
            RuntimePublication.recover(File(appContext.filesDir, "cwm_runtime"), onlyPending = recovered)
            recovered = true
            BackendRuntime(appContext, reportStartupStage)
        }
    }
    val instanceId get() = runtime.instanceId
    private val sessions = initialize("初始化访问会话") { AccessSessions(appContext) }
    // The stored preference may already be set for the next launch.
    val lanEnabled = host == "0.0.0.0"
    private val coreRoutes = initialize("初始化核心与静态资源路由") {
        CoreRoutes(appContext, runtime, sessions, port, lanEnabled)
    }
    private val cacheRoutes = initialize("初始化缓存与解密路由") { CacheRoutes(runtime) }
    private val onlineRoutes = initialize("初始化在线路由") { OnlineRoutes(runtime) }
    private val outputRoutes = initialize("初始化输出路由") { OutputRoutes(runtime) }

    private fun <T> initialize(stage: String, block: () -> T): T {
        reportStartupStage(stage)
        return block()
    }

    override fun serve(session: IHTTPSession): Response {
        val prepared = try {
            HttpSupport.prepareJsonRequest(session)
        } catch (_: JSONException) {
            return HttpSupport.error("请求 JSON 无效", Response.Status.BAD_REQUEST)
                .apply { closeConnection(true) }
        } catch (error: IllegalArgumentException) {
            return HttpSupport.error(error.message ?: "请求体无效", Response.Status.BAD_REQUEST)
                .apply { closeConnection(true) }
        } catch (_: Exception) {
            return HttpSupport.error("请求体读取失败", Response.Status.BAD_REQUEST)
                .apply { closeConnection(true) }
        }
        return servePrepared(prepared)
    }

    private fun servePrepared(session: IHTTPSession): Response {
        val path = normalisePath(session.uri)
            ?: return HttpSupport.error("路径无效", Response.Status.FORBIDDEN)
        return try {
            if (!allowedWithoutLogin(path) && !nativeAuthenticated(session) &&
                !sessions.isAuthenticated(session.headers["cookie"])
            ) {
                return if (path.startsWith("/api/")) {
                    HttpSupport.error(
                        "未登录",
                        Response.Status.UNAUTHORIZED,
                        org.json.JSONObject().put("need_login", true),
                    )
                } else {
                    HttpSupport.redirect("/login")
                }
            }
            when {
                path in cacheOperations -> changeFiles {
                    check(!runtime.localDecrypt.isRunning()) { "请等待解密完成后再修改缓存" }
                    cacheRoutes.handle(session, path)
                }
                path == "/api/decrypt" -> changeFiles { cacheRoutes.handle(session, path) }
                path == "/api/online/download" -> changeFiles { onlineRoutes.handle(session, path) }
                path in outputOperations || path.startsWith("/api/settings/") -> changeFiles { outputRoutes.handle(session, path) }
                path.startsWith("/download/") -> changeFiles {
                    check(!runtime.outputGenerationRunning()) { "请等待下载或解密完成后再下载成品" }
                    coreRoutes.handle(session, path)
                }
                path == "/login" || path == "/api/login" -> coreRoutes.handle(session, path)
                path == "/" || !path.startsWith("/api/") -> coreRoutes.handle(session, path)
                path.startsWith("/api/online/") -> onlineRoutes.handle(session, path)
                path.startsWith("/api/outputs/") ||
                    path == "/api/export_dirs" -> outputRoutes.handle(session, path)
                path.startsWith("/api/sources") ||
                    path == "/api/probe" ||
                    path == "/api/progress" ||
                    path == "/api/library/refresh" -> cacheRoutes.handle(session, path)
                else -> coreRoutes.handle(session, path)
            }
        } catch (error: JSONException) {
            HttpSupport.error("请求 JSON 无效: ${error.message}", Response.Status.BAD_REQUEST)
        } catch (error: IllegalArgumentException) {
            HttpSupport.error(error.message ?: "请求参数无效", Response.Status.BAD_REQUEST)
        } catch (error: IllegalStateException) {
            HttpSupport.error(error.message ?: "当前状态不允许此操作", Response.Status.CONFLICT)
        } catch (error: Throwable) {
            HttpSupport.error(
                error.message?.take(1_000) ?: error.javaClass.simpleName,
                Response.Status.INTERNAL_ERROR,
            )
        }
    }

    internal fun stopBackend() {
        // NanoHTTPD only owns the HTTP threads. Revoke queued work before
        // dropping this runtime so reopening the app cannot leave a second queue.
        stopped = true
        try {
            runtime.close()
        } finally {
            stop()
        }
    }

    private fun changeFiles(action: () -> Response): Response = withFileOperation(outputLock) {
        check(!stopped) { "本地服务已停止" }
        action()
    }

    private fun nativeAuthenticated(session: IHTTPSession): Boolean {
        if (nativeToken.isBlank()) return false
        val supplied = session.headers["x-cwm-native-token"].orEmpty()
        return java.security.MessageDigest.isEqual(
            supplied.toByteArray(Charsets.UTF_8),
            nativeToken.toByteArray(Charsets.UTF_8),
        )
    }

    private fun allowedWithoutLogin(path: String): Boolean =
        path == "/login" ||
            path == "/api/login" ||
            path.startsWith("/lib/") ||
            path.startsWith("/fxdemo")

    private fun normalisePath(raw: String?): String? {
        // session.uri already excludes the query string. A decoded '?' belongs to the filename.
        val path = raw.orEmpty().ifBlank { "/" }
        if (!path.startsWith('/') || path.contains('\u0000')) return null
        val components = path.split('/').filter(String::isNotEmpty)
        if (components.any { it == "." || it == ".." || it.contains('\\') }) return null
        return "/" + components.joinToString("/")
    }
}

// A queued mutation must not start minutes after the page timed out. Allow a
// brief wait for concurrent short submissions, then let the client retry.
internal fun <T> withFileOperation(lock: ReentrantLock, action: () -> T): T {
    val acquired = try {
        lock.tryLock(250, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }
    check(acquired) { "正在处理其他文件操作，本次请求未执行，请稍后重试" }
    return try { action() } finally { lock.unlock() }
}

internal interface RouteModule {
    fun handle(session: NanoHTTPD.IHTTPSession, path: String): NanoHTTPD.Response
}

package com.avalon.cwm

import android.content.Context
import com.avalon.cwm.backend.core.FileTools
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Restricted synchronous bridge used by the native Kotlin HTTP server.
 *
 * It exposes no arbitrary shell command: RootCacheImporter accepts user-selected absolute paths,
 * applies path/command-injection checks, and runs its fixed cache copy script only.
 */
object RootImportGateway {
    private const val WAIT_SECONDS = 65L * 60L
    private val importer = RootCacheImporter()

    @Volatile
    private var appContext: Context? = null

    @JvmStatic
    @Synchronized
    fun initialize(context: Context) {
        // The gateway outlives HTTP restarts. Only cold start has no active copies.
        if (appContext == null) cleanupOrphanImports(File(context.applicationContext.cacheDir, "root_import"))
        appContext = context.applicationContext
    }

    @JvmStatic
    fun importForHttp(databasePath: String, booksPath: String, keysPath: String, stopped: () -> Boolean): String {
        if (stopped()) return failure("本地服务已停止")
        val context = appContext
            ?: return failure("Root 网关尚未初始化；请确认 APK 后台服务正在运行")
        val result = RootImportReply(importer::cleanup)
        importer.start(
            context = context,
            databaseInput = databasePath,
            booksInput = booksPath,
            keysInput = keysPath,
            callback = result,
        )
        return result.await(WAIT_SECONDS, stopped)
    }

    @JvmStatic
    fun cleanup(token: String) {
        importer.cleanup(token)
    }
}

internal fun cleanupOrphanImports(root: File) {
    if (FileTools.isSymbolicLink(root)) return
    for (stage in root.listFiles().orEmpty()) {
        if (runCatching { UUID.fromString(stage.name).toString() }.getOrNull() != stage.name) continue
        if (stage.isDirectory && !FileTools.isSymbolicLink(stage)) removeImportStage(stage)
    }
}

// Staged directory trees may contain links. Never follow them when reclaiming copies.
internal fun removeImportStage(entry: File) {
    FileTools.deleteTree(entry)
}

// The HTTP request and the copy can finish in either order. If the waiter leaves
// first, the copy still owns the token and must release its own staging directory.
internal class RootImportReply(private val cleanup: (String) -> Unit) : RootCacheImporter.Callback {
    private val done = CountDownLatch(1)
    private var abandoned = false
    private var token: String? = null
    private var response = failure("Root 导入未完成")

    @Synchronized
    override fun onSuccess(session: RootCacheImporter.Session) {
        if (abandoned) {
            cleanup(session.token)
            return
        }
        response = JSONObject()
            .put("ok", true)
            .put("token", session.token)
            .put("db_path", session.databasePath)
            .put("books_path", session.booksPath)
            .put("keys_path", session.keysPath)
            .put("read_paths", session.sourcePaths)
            .toString()
        token = session.token
        done.countDown()
    }

    override fun onFailure(message: String) {
        response = failure(message)
        done.countDown()
    }

    fun await(seconds: Long, stopped: () -> Boolean = { false }): String {
        // Closing a NanoHTTPD socket does not interrupt this thread. Stop waiting
        // promptly so the next server can start while an old copy winds down.
        val start = System.nanoTime()
        val budget = TimeUnit.SECONDS.toNanos(seconds)
        val error = try {
            while (!stopped()) {
                val remaining = (budget - (System.nanoTime() - start)).coerceAtLeast(0L)
                if (done.await(minOf(remaining, 200_000_000L), TimeUnit.NANOSECONDS)) {
                    if (!stopped()) return response
                    break
                }
                if (remaining == 0L) break
            }
            if (stopped()) "本地服务已停止" else "Root 导入等待超时"
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            "Root 导入等待已中断"
        }
        synchronized(this) {
            abandoned = true
            token?.let(cleanup)
        }
        return failure(error)
    }
}

private fun failure(message: String): String =
    JSONObject().put("ok", false).put("error", message).toString()

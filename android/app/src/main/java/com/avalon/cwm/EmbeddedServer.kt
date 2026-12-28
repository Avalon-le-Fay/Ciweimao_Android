package com.avalon.cwm

import android.content.Context
import android.util.Log
import com.avalon.cwm.backend.server.NativeHttpServer
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import java.util.Collections
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.Executors

/** Process-wide owner of the native Kotlin HTTP backend. */
object EmbeddedServer {
    private const val TAG = "CwmEmbeddedServer"
    private const val PORT = 8080

    /** Used only by trusted native probes; never persisted or exposed to web content. */
    val nativeToken: String = UUID.randomUUID().toString()

    enum class State {
        STOPPED,
        STARTING,
        RUNNING,
        FAILED,
    }

    private val stateLock = Any()
    private val serverWorker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "cwm-kotlin-server")
    }

    @Volatile
    var state: State = State.STOPPED
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var startupStage: String = "尚未启动"

    @Volatile
    private var server: NativeHttpServer? = null

    @Volatile
    private var startGeneration: Long = 0

    @Volatile
    private var startBlocked = false

    /** Permit a later explicit app launch to start the server again. */
    fun prepareForStart() {
        synchronized(stateLock) {
            startBlocked = false
        }
    }

    fun isExplicitlyStopped(): Boolean = startBlocked

    /** Idempotent start: Activity recreation cannot bind port 8080 twice. */
    fun ensureStarted(context: Context) {
        val appContext = context.applicationContext
        val generation: Long
        synchronized(stateLock) {
            if (startBlocked || state == State.STARTING || state == State.RUNNING) return
            state = State.STARTING
            lastError = null
            startupStage = "调度 Kotlin 服务线程"
            generation = ++startGeneration
        }
        serverWorker.execute { startServer(appContext, generation) }
    }

    fun retry(context: Context) {
        prepareForStart()
        ensureStarted(context)
    }

    /** An Activity or a restarted foreground service can perform the readiness check. */
    internal fun probeInstance(): String? {
        val instance = instanceId ?: return null
        var connection: HttpURLConnection? = null
        try {
            connection = URL(ServerAddressProvider.LOCAL_URL + "/api/native/ping").openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("X-CWM-Native-Token", nativeToken)
            connection.connectTimeout = 1000
            connection.readTimeout = 1500
            connection.useCaches = false
            if (connection.responseCode != 200) return null
            val result = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            if (result.optBoolean("ok") && result.optString("service") == "cwm" &&
                result.optInt("port") == PORT && result.optString("instance") == instance
            ) return instance
        } catch (error: Exception) {
            Log.d(TAG, "Server readiness probe failed: ${error.message}")
        } finally {
            connection?.disconnect()
        }
        return null
    }

    /** A delayed probe from a previous server cannot mark a new one ready. */
    fun markReady(instance: String): Boolean = synchronized(stateLock) {
        if (startBlocked || server?.instanceId != instance) return@synchronized false
        if (state == State.STARTING) state = State.RUNNING
        startupStage = "HTTP 探针通过"
        state == State.RUNNING
    }

    /** Cancel startup and release the currently running local HTTP server. */
    fun stop() {
        val active = synchronized(stateLock) {
            startBlocked = true
            ++startGeneration
            val current = server
            server = null
            state = State.STOPPED
            lastError = null
            startupStage = "已停止"
            current
        }
        try {
            active?.stopBackend()
        } catch (error: Throwable) {
            Log.w(TAG, "Unable to stop the native server", error)
        }
    }

    val lanEnabled: Boolean? get() = server?.lanEnabled
    val instanceId: String? get() = server?.instanceId

    private fun startServer(context: Context, generation: Long) {
        var candidate: NativeHttpServer? = null
        try {
            if (startBlocked || generation != startGeneration) return
            reportStage("初始化受限 Root 网关")
            RootImportGateway.initialize(context)
            reportStage("加载并构造 NativeHttpServer")
            val host = if (AppSettings.lanAccess(context)) "0.0.0.0" else "127.0.0.1"
            val created = NativeHttpServer(context, PORT, host, nativeToken, ::reportStage)
            candidate = created
            reportStage("绑定 $host:$PORT")
            created.start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false)

            val accepted = synchronized(stateLock) {
                if (startBlocked || generation != startGeneration) {
                    false
                } else {
                    server = created
                    true
                }
            }
            if (!accepted) {
                try {
                    created.stopBackend()
                } catch (_: Throwable) {
                    // The explicit exit path is already complete; there is no owner left to notify.
                }
                return
            }

            reportStage("等待 HTTP 探针")
            Log.i(TAG, "Native Kotlin server listening at http://$host:$PORT/")
        } catch (error: Throwable) {
            try {
                candidate?.stopBackend()
            } catch (_: Throwable) {
                // Preserve the original startup error.
            }
            val message = describeStartupFailure(startupStage, error)
            var recordFailure = false
            synchronized(stateLock) {
                if (!startBlocked && generation == startGeneration) {
                    server = null
                    lastError = message
                    state = State.FAILED
                    recordFailure = true
                }
            }
            if (recordFailure) {
                Log.e(TAG, "Native server failed during stage: $startupStage", error)
            }
        }
    }

    private fun reportStage(stage: String) {
        startupStage = stage
        Log.i(TAG, "Startup stage: $stage")
    }

    private fun describeStartupFailure(stage: String, error: Throwable): String = buildString {
        append("启动阶段：").append(stage)
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < 8 && seen.add(current)) {
            append('\n')
            if (depth > 0) append("Caused by: ")
            append(current.javaClass.name)
            current.message?.trim()?.takeIf { it.isNotEmpty() }?.let {
                append(": ").append(it.take(1_500))
            }
            val frame = current.stackTrace.firstOrNull {
                it.className.startsWith("com.avalon.cwm")
            } ?: current.stackTrace.firstOrNull()
            if (frame != null) {
                append("\n  at ").append(frame.className).append('.').append(frame.methodName)
                    .append('(').append(frame.fileName ?: "Unknown Source")
                if (frame.lineNumber >= 0) append(':').append(frame.lineNumber)
                append(')')
            }
            current = when (current) {
                is ExceptionInInitializerError -> current.exception ?: current.cause
                else -> current.cause
            }
            depth += 1
        }
    }
}

package com.avalon.cwm.backend.online

import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

internal class DownloadVerificationFailed(cause: Exception) :
    CiweimaoException(cause.message ?: "下载验证未完成", cause)

class OnlineTaskQueue internal constructor(
    private val download: (OnlineDownloadRequest, (OnlineBookDownloader.Progress) -> Unit) -> OnlineBookResult,
    private val onOutputsChanged: () -> Unit,
    private val worker: Executor,
    private val verificationGate: DownloadVerificationGate = DownloadVerificationGate(),
) {
    constructor(downloader: OnlineBookDownloader, onOutputsChanged: () -> Unit) : this(
        downloader::download,
        onOutputsChanged,
        Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "cwm-online-books") },
    )

    private data class TaskRecord(
        val request: OnlineDownloadRequest,
        val taskId: String = UUID.randomUUID().toString(),
        var verification: JSONObject? = null,
        @Volatile var verificationFailure: DownloadVerificationFailed? = null,
        var status: String = "queued",
        var percent: Int = 0,
        var chaptersDone: Int = 0,
        var chaptersTotal: Int = 0,
        var message: String = "排队中...",
        var error: String? = null,
        var resolvedName: String = request.displayName,
        val timestamp: Long = System.currentTimeMillis(),
        var finishedAt: Long? = null,
        var result: OnlineBookResult? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("task_id", taskId)
            .put("request_id", request.requestId)
            .put("verification", verification?.let { JSONObject(it.toString()) } ?: JSONObject.NULL)
            .put("book_id", request.bookId)
            .put("name", resolvedName)
            .put("status", status)
            .put("percent", percent)
            .put("chap_done", chaptersDone)
            .put("chap_total", chaptersTotal)
            .put("message", message)
            .put("error", error ?: JSONObject.NULL)
            .put("ts", timestamp / 1000.0)
            .put("finished_at", finishedAt?.let { it / 1000.0 })
            .put("result", result?.toJson())
    }

    private class Receipt(
        val digest: ByteArray,
        val taskId: String,
        val queued: Boolean,
        val position: Int,
    ) {
        fun response(requestId: String, duplicate: Boolean = false): JSONObject = JSONObject()
            .put("ok", true)
            .put("request_id", requestId)
            .put("task_id", taskId)
            .put("queued", queued)
            .apply {
                if (queued) put("position", position)
                if (duplicate) put("duplicate", true)
            }
    }

    private val lock = Any()
    // Keep compact acknowledgements for this queue's lifetime, including after
    // the user clears history. No credentials or chapter lists are retained here.
    private val receipts = mutableMapOf<String, Receipt>()
    @Volatile private var stopped = false
    private val waiting = ArrayDeque<TaskRecord>()
    private val records = mutableListOf<TaskRecord>()
    private val completedNames = mutableListOf<String>()

    // Distinct from the output revision. Failed and very short tasks must
    // also wake clients which never observed running=true between polls.
    @Volatile internal var taskRevision: Long = System.currentTimeMillis()
        private set
    private var running = false
    private var current: TaskRecord? = null
    private var queueTotal = 0
    private var queueIndex = 0
    private var startedAt = 0L

    fun enqueue(request: OnlineDownloadRequest): JSONObject = enqueue(request) { request }

    internal fun enqueue(submitted: OnlineDownloadRequest, bind: () -> OnlineDownloadRequest): JSONObject {
        require(submitted.bookId.isNotBlank()) { "书籍 ID 为空" }
        val id = submitted.requestId
        val digest = if (id.isEmpty()) ByteArray(0) else submitted.submissionDigest()
        synchronized(lock) {
            require(!stopped) { "下载队列已停止" }
            receipts[id]?.let { received ->
                require(received.digest.contentEquals(digest)) { "下载请求 ID 已用于不同的任务" }
                return received.response(id, duplicate = true)
            }
            val request = bind()
            require(request.loginActive()) { "登录已变化，请刷新后重试" }
            fun conflicts(it: TaskRecord) = it.request.bookId == request.bookId && it.request.loginActive()
            require(current?.let {
                (it.status == "running" || it.status == "verification") && conflicts(it)
            } != true) { "这本书正在下载中" }
            require(waiting.none(::conflicts)) { "这本书已在队列中" }
            val record = TaskRecord(request)
            records += record
            waiting += record
            val shouldStart = !running
            if (shouldStart) {
                current = null
                running = true
                queueTotal = 1
                queueIndex = 0
                startedAt = System.currentTimeMillis()
                // A second enqueue must only join a queue whose worker was accepted.
                try {
                    worker.execute(::drain)
                } catch (error: RuntimeException) {
                    records.remove(record)
                    waiting.remove(record)
                    running = false
                    queueTotal = 0
                    startedAt = 0L
                    throw IllegalArgumentException("无法启动下载任务，请稍后重试", error)
                }
            } else {
                queueTotal += 1
            }
            taskRevision++
            val receipt = Receipt(digest, record.taskId, !shouldStart, queueTotal)
            if (id.isNotEmpty()) receipts[id] = receipt
            return receipt.response(id)
        }
    }

    // A changed login must release a verification wait as well as queued jobs.
    internal fun loginChanged() {
        val sessionId = synchronized(lock) {
            val iterator = waiting.iterator()
            while (iterator.hasNext()) {
                val task = iterator.next()
                if (!task.request.loginActive()) {
                    iterator.remove()
                    taskRevision++
                    queueTotal -= 1
                    task.status = "error"
                    task.finishedAt = System.currentTimeMillis()
                    task.message = "登录已变化，任务未执行，请重新选择"
                    task.error = task.message
                }
            }
            current?.takeUnless { it.request.loginActive() }?.verification?.optString("session_id")
        }
        if (sessionId != null) runCatching { verificationGate.submit(sessionId, null, cancel = true) }
    }

    internal fun stop() {
        val sessionId = synchronized(lock) {
            if (stopped) return
            stopped = true
            taskRevision++
            waiting.forEach {
                it.status = "error"
                it.finishedAt = System.currentTimeMillis()
                it.message = "下载队列已停止，任务未执行"
                it.error = it.message
            }
            waiting.clear()
            if (current == null) running = false
            current?.verification?.optString("session_id")
        }
        if (sessionId != null) {
            // The user may have submitted a proof or it may have expired meanwhile.
            runCatching { verificationGate.submit(sessionId, null, cancel = true) }
        }
        (worker as? ExecutorService)?.shutdown()
    }

    fun isRunning(): Boolean = synchronized(lock) { running }

    fun progressSnapshot(): JSONObject = synchronized(lock) {
        val active = current
        JSONObject()
            .put("running", running)
            .put("book_id", active?.request?.bookId ?: JSONObject.NULL)
            .put("percent", active?.percent ?: 0)
            .put("message", active?.message.orEmpty())
            .put("done", JSONArray(completedNames))
            .put("error", active?.error ?: JSONObject.NULL)
            .put("chap_done", active?.chaptersDone ?: 0)
            .put("chap_total", active?.chaptersTotal ?: 0)
            .put("started_at", if (startedAt == 0L) 0 else startedAt / 1000.0)
            .put("queue", JSONArray(waiting.map { it.request.bookId }))
            .put("queue_total", queueTotal)
            .put("queue_index", queueIndex)
    }

    fun tasksSnapshot(): JSONObject = synchronized(lock) {
        JSONObject()
            .put("running", running)
            .put("task_revision", taskRevision)
            .put("tasks", JSONArray(records.map(TaskRecord::toJson)))
    }

    fun clearFinished(taskIds: Set<String>? = null) {
        synchronized(lock) {
            fun selected(task: TaskRecord): Boolean = task.finishedAt != null &&
                (taskIds == null || task.taskId in taskIds)
            if (!records.removeAll(::selected)) return
            taskRevision++
            completedNames.clear()
            completedNames += records.filter { it.status == "done" }.map { it.resolvedName }
            if (current?.let(::selected) == true) current = null
            if (!running) {
                queueIndex = 0
                queueTotal = 0
                startedAt = 0L
            }
        }
    }

    fun submitVerification(payload: JSONObject): JSONObject {
        synchronized(lock) {
            val active = current ?: throw IllegalStateException("当前没有下载任务")
            active.request.checkActive()
            require(!stopped && running && active.taskId == payload.optString("task_id") && active.status == "verification") {
                "下载任务已变化，请刷新任务状态"
            }
            require(active.verification?.optString("session_id") == payload.optString("session_id")) {
                "下载验证会话与任务不匹配"
            }
        }
        return verificationGate.submit(payload.optString("session_id"), payload.optJSONObject("geetest"),
            payload.optBoolean("cancel", false))
    }

    private fun abortVerification(record: TaskRecord, cause: Exception) {
        // Never take the record monitor here. Another worker holds it while awaiting proof.
        val id = synchronized(lock) {
            if (current !== record) return
            if (record.verificationFailure == null) record.verificationFailure = DownloadVerificationFailed(cause)
            record.verification?.optString("session_id")
        }
        if (id != null) runCatching { verificationGate.submit(id, null, cancel = true) }
    }

    private fun awaitDownloadProof(
        record: TaskRecord,
        account: String,
        config: CiweimaoClientConfig,
        apiPath: String,
    ): GeetestProof = synchronized(record) {
        // Do not let another batch register a second challenge after cancellation.
        // submitVerification and stop() only take the queue lock, never this monitor.
        record.verificationFailure?.let { throw it }
        if (stopped) throw CiweimaoException("下载队列已停止")
        record.request.checkActive()
        var published: JSONObject? = null
        var accepted = false
        try {
            verificationGate.awaitProof(account, config, apiPath) { options ->
                synchronized(lock) {
                    check(!stopped && current === record && running) { "下载任务已结束" }
                    record.request.checkActive()
                    record.verificationFailure?.let { throw it }
                    published = options
                    record.verification = options
                    taskRevision++
                    record.status = "verification"
                    record.message = "请在手机上完成下载验证"
                }
            }.also {
                record.request.checkActive()
                record.verificationFailure?.let { throw it }
                accepted = true
            }
        } catch (error: Exception) {
            throw synchronized(lock) {
                record.verificationFailure ?: DownloadVerificationFailed(error).also { record.verificationFailure = it }
            }
        } finally {
            synchronized(lock) {
                if (published != null && record.verification === published) {
                    record.verification = null
                    taskRevision++
                    record.status = "running"
                    record.message = if (accepted) "验证已提交，继续下载"
                        else "下载验证未完成，任务已停止"
                }
            }
        }
    }

    private fun drain() {
        while (true) {
            val record = synchronized(lock) {
                if (stopped || waiting.isEmpty()) {
                    running = false
                    taskRevision++
                    queueIndex = queueTotal
                    return
                }
                waiting.removeFirst().also { next ->
                    current = next
                    startedAt = System.currentTimeMillis()
                    taskRevision++
                    next.status = "running"
                    next.message = "准备中..."
                    next.error = null
                    queueIndex = queueTotal - waiting.size
                }
            }
            try {
                val result = DownloadRequestVerification.withHandler(
                    handler = { account, config, path -> awaitDownloadProof(record, account, config, path) },
                    abort = { cause -> abortVerification(record, cause) },
                ) {
                    val request = record.request.copy(queueActive = {
                        record.verificationFailure?.let { throw it }
                        !stopped
                    })
                    request.checkActive()
                    download(request) { progress ->
                        request.checkActive()
                        synchronized(lock) {
                            record.chaptersDone = progress.done
                            record.chaptersTotal = progress.total
                            record.percent = if (progress.total <= 0) 0 else progress.done * 100 / progress.total
                            if (record.verification == null) record.message = progress.message
                        }
                    }
                }
                synchronized(lock) {
                    val message = result.completionMessage()
                    taskRevision++
                    record.result = result
                    record.status = "done"
                    record.finishedAt = System.currentTimeMillis()
                    record.percent = 100
                    record.message = message
                    record.resolvedName = result.name
                    completedNames += result.name
                }
                onOutputsChanged()
            } catch (error: Throwable) {
                val detail = error.message?.trim().takeUnless { it.isNullOrEmpty() }
                    ?: error.javaClass.simpleName
                synchronized(lock) {
                    taskRevision++
                    record.status = "error"
                    record.finishedAt = System.currentTimeMillis()
                    record.verification = null
                    record.error = detail
                    record.message = "失败: $detail"
                }
            }
        }
    }
}

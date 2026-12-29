package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.core.ChapterAccess
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

data class OrderedOnlineChapter(
    val sequence: Int,
    val divisionName: String,
    val chapterId: String,
    val fallbackTitle: String,
    val access: ChapterAccess,
    val pending: Boolean = false,
    /**
     * 展示用章号：标题里的编号；未审核占位章按相邻编号推断（chapterDisplayNumbers）。
     * TOC 序号（sequence）会因前置章 / 跳号 / 占位章整体偏移，展示一律用它。
     */
    val displayNumber: Int? = null,
)

// Only fixed descriptions go to the task UI. Exceptions may carry private request details.
enum class ChapterFailure(val description: String) {
    NETWORK("章节请求连接失败"), TIMEOUT("章节请求超时"), CDN("章节 CDN 读取失败"),
    DECODE("章节数据解析失败"), REJECTED("服务器拒绝章节请求"),
    RESPONSE("章节响应不完整或章号不匹配"), EMPTY("章节正文为空或无效"), CACHE("续传缓存无效，请重新下载"),
}

private fun chapterFailure(error: Exception): ChapterFailure = when (error) {
    is CiweimaoHttpException -> if (error.kind == "timeout") ChapterFailure.TIMEOUT else ChapterFailure.NETWORK
    is CiweimaoDecryptException -> if (error.message == "章节 CDN 读取失败") ChapterFailure.CDN else ChapterFailure.DECODE
    is CiweimaoApiException -> ChapterFailure.REJECTED
    is java.io.IOException -> ChapterFailure.NETWORK
    else -> ChapterFailure.RESPONSE
}

data class ChapterFetchResult @JvmOverloads constructor(
    val chapter: OrderedOnlineChapter,
    val title: String?,
    val content: String?,
    val status: String,
    val failure: ChapterFailure? = null,
)

/**
 * Downloads chapters using the fixed-window behavior of the official BuyDownThread.
 * Each task is one ten-chapter batch. At most ten batches are in flight; a terminal
 * batch opens one slot for the next batch. Only transport failures are retried.
 */
class ChapterBatchDownloader(
    private val batchSize: Int = ONLINE_DOWNLOAD_BATCH_SIZE,
) {
    fun download(
        client: CiweimaoClient,
        chapters: List<OrderedOnlineChapter>,
        retries: Int = ONLINE_DOWNLOAD_RETRY_LIMIT,
        skipIds: Set<String> = emptySet(),
        checkActive: () -> Unit = {},
        onDone: (ChapterFetchResult) -> Unit,
    ): Map<String, ChapterFetchResult> {
        val result = downloadWithFetcher(
            chapters = chapters,
            retries = retries,
            skipIds = skipIds,
            checkActive = checkActive,
            onDone = onDone,
        ) { batch, retryLimit -> fetchBatch(client, batch, retryLimit, checkActive) }
        checkActive()
        val pendingIds = chapters.asSequence()
            .filter { it.chapterId !in skipIds && it.access != ChapterAccess.LOCKED && !it.pending }
            .map(OrderedOnlineChapter::chapterId)
            .toList()
        if (allBatchesSucceeded(pendingIds, result)) client.completeChapterDownload()
        return result
    }

    internal fun allBatchesSucceeded(
        requested: List<String>,
        results: Map<String, ChapterFetchResult>,
    ): Boolean = requested.isNotEmpty() && requested.all { id ->
        val result = results[id]
        result?.status == "ok" && !result.content.isNullOrBlank()
    }

    /**
     * Scheduler seam for offline tests. The fetcher represents the complete
     * 285 -> 286 operation for one batch and may throw to model a failed request.
     */
    internal fun downloadWithFetcher(
        chapters: List<OrderedOnlineChapter>,
        retries: Int = ONLINE_DOWNLOAD_RETRY_LIMIT,
        skipIds: Set<String> = emptySet(),
        checkActive: () -> Unit = {},
        onDone: (ChapterFetchResult) -> Unit,
        fetcher: (List<OrderedOnlineChapter>, Int) -> Map<String, ChapterTextResult>?,
    ): Map<String, ChapterFetchResult> {
        if (chapters.isEmpty()) return emptyMap()

        val results = linkedMapOf<String, ChapterFetchResult>()
        val pending = mutableListOf<OrderedOnlineChapter>()
        val resultLock = Any()
        val callbackError = AtomicReference<Exception?>(null)
        val abortVerification = DownloadRequestVerification.currentAbort()

        // A sibling can already be blocked on a challenge when this batch fails.
        // Record the cause before waking it, so cancellation never masks the failure.
        fun fail(error: Exception) {
            if (callbackError.compareAndSet(null, error)) abortVerification?.invoke(error)
        }

        fun emit(result: ChapterFetchResult) {
            // Cache writes and progress updates happen in this callback, so keep
            // the result map and callback serialized as one completion operation.
            synchronized(resultLock) {
                callbackError.get()?.let { throw it }
                try {
                    checkActive()
                    onDone(result)
                    results[result.chapter.chapterId] = result
                } catch (error: Exception) {
                    // Stop other callbacks before releasing the cache write lock.
                    fail(error)
                    throw error
                }
            }
        }

        chapters.forEach { chapter ->
            val immediate = when {
                chapter.pending -> ChapterFetchResult(
                    chapter = chapter,
                    title = chapter.fallbackTitle,
                    content = null,
                    status = "pending",
                )
                chapter.access == ChapterAccess.LOCKED -> ChapterFetchResult(
                    chapter = chapter,
                    title = chapter.fallbackTitle,
                    content = null,
                    status = "locked",
                )
                chapter.chapterId in skipIds -> ChapterFetchResult(
                    chapter = chapter,
                    title = null,
                    content = null,
                    status = "skip",
                )
                else -> null
            }
            if (immediate == null) pending += chapter else emit(immediate)
        }

        if (pending.isEmpty()) return results

        val batches = pending.chunked(batchSize.coerceAtLeast(1))
        val workers = minOf(ONLINE_DOWNLOAD_WORKERS, batches.size)
        val pool = Executors.newFixedThreadPool(workers)
        val remaining = CountDownLatch(workers)
        val nextToSubmit = AtomicInteger(0)
        val retryLimit = retries.coerceAtLeast(0)

        // OnlineTaskQueue installs the handler on its own worker. ThreadLocal
        // values do not cross this executor, so explicitly carry it into tasks.
        val verificationHandler = DownloadRequestVerification.currentHandler()

        // Drain only work already in flight when the queue stops or a cache
        // write fails. A normal failed HTTP batch still advances the window.
        repeat(workers) {
            pool.execute {
                try {
                    DownloadRequestVerification.withOptionalHandler(verificationHandler) {
                        while (callbackError.get() == null) {
                            val index = nextToSubmit.getAndIncrement()
                            if (index >= batches.size) break
                            checkActive()
                            val batch = batches[index]
                            var failure = ChapterFailure.RESPONSE
                            val fetched = try {
                                fetcher(batch, retryLimit)
                            } catch (error: DownloadVerificationFailed) {
                                throw error
                            } catch (error: CiweimaoAuthException) {
                                throw error
                            } catch (error: InterruptedException) {
                                throw error
                            } catch (error: java.util.concurrent.CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                if (error is CiweimaoApiException && error.code == "310017") throw error
                                failure = chapterFailure(error)
                                null
                            }
                            batch.forEach { chapter ->
                                val response = fetched?.get(chapter.chapterId)
                                    ?.takeUnless { it.status == "ok" && it.content.isNullOrBlank() }
                                emit(
                                    ChapterFetchResult(
                                        chapter = chapter,
                                        title = response?.title ?: chapter.fallbackTitle,
                                        content = response?.takeIf { it.status == "ok" }?.content,
                                        status = response?.status ?: "error",
                                        failure = when (response?.status) {
                                            "ok", "locked", "pending" -> null
                                            "empty" -> ChapterFailure.EMPTY
                                            else -> response?.failure ?: failure
                                        },
                                    ),
                                )
                            }
                        }
                    }
                } catch (error: Exception) {
                    fail(error)
                } finally {
                    remaining.countDown()
                }
            }
        }
        try {
            remaining.await()
        } catch (error: InterruptedException) {
            synchronized(resultLock) {
                fail(error)
            }
            pool.shutdownNow()
            Thread.currentThread().interrupt()
            throw CiweimaoException("下载等待被中断", error)
        } finally {
            pool.shutdown()
        }

        callbackError.get()?.let { throw it }
        return results
    }

    /** Only network-layer failures retry. The scheduler classifies the final exception. */
    private fun fetchBatch(
        client: CiweimaoClient,
        batch: List<OrderedOnlineChapter>,
        retryLimit: Int,
        checkActive: () -> Unit,
    ): Map<String, ChapterTextResult> {
        val ids = batch.map(OrderedOnlineChapter::chapterId)
        var retryCount = 0
        while (true) {
            checkActive()
            try {
                val command = client.getChapterDownloadCommand(ids, retries = 1)
                checkActive()
                return client.downloadChapterBatch(ids, command, retries = 1)
            } catch (error: CiweimaoHttpException) {
                if (!error.retryable || retryCount >= retryLimit) throw error
                retryCount += 1
            }
        }
    }
}

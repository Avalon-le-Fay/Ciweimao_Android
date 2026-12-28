package com.avalon.cwm.backend.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Stage related files outside the live tree. Serialize installation and its commit hook.
 * The journal is removed last. A process killed before that point is rolled back at startup.
 */
internal object RuntimePublication {
    private const val JOURNAL = "pending.json"
    private fun workspace(root: File) = File(root.parentFile, "${root.name}.work")
    private val blocked = mutableSetOf<File>()

    /** Unfinished scratch copies are cleaned on a cold start like other uncommitted work. */
    fun <T> withTemporaryDirectory(root: File, action: (File) -> T): T {
        requireRecovered(root)
        val work = File(workspace(root), UUID.randomUUID().toString())
        check(work.mkdirs()) { "无法创建暂存目录" }
        return try {
            action(work)
        } finally {
            FileTools.deleteTree(work)
        }
    }

    fun publish(
        root: File,
        targets: List<File>,
        checkReady: () -> Unit = {},
        beforeCommit: () -> Unit = {},
        prepare: (File) -> Unit,
    ) {
        requireRecovered(root)
        val work = File(workspace(root), UUID.randomUUID().toString())
        val next = File(work, "new")
        val journal = File(work, JOURNAL)
        check(next.mkdirs()) { "无法创建暂存目录" }
        try {
            prepare(next)
            synchronized(this) {
                requireRecovered(root)
                checkReady()
                val entries = JSONArray()
                for (target in targets) {
                    val path = target.relativeTo(root).invariantSeparatorsPath
                    val source = File(next, path)
                    check(source.exists() && !FileTools.isSymbolicLink(target) &&
                        (!target.exists() || target.isDirectory == source.isDirectory)) {
                        "无法替换文件或目录：$path"
                    }
                    entries.put(JSONObject().put("path", path).put("existed", target.exists()))
                }
                JsonFiles.write(journal, entries)
                try {
                    for ((index, target) in targets.withIndex()) {
                        if (target.exists()) FileTools.replaceFile(target, File(work, "old-$index"))
                        FileTools.replaceFile(File(next, target.relativeTo(root).path), target)
                    }
                    // External changes may be irreversible. Finish all local renames first,
                    // leaving originals and the journal intact until the callback succeeds.
                    beforeCommit()
                    check(journal.delete()) { "无法提交文件变更" }
                } catch (failure: Throwable) {
                    try {
                        rollback(root, work)
                    } catch (error: Throwable) {
                        blocked += root
                        failure.addSuppressed(error)
                        throw IllegalStateException("恢复原文件失败，已保留备份，请重启应用", failure)
                    }
                    throw failure
                }
            }
        } finally {
            if (!journal.exists()) FileTools.deleteTree(work)
        }
    }

    @Synchronized
    fun requireRecovered(root: File) {
        check(root !in blocked) { "上次文件回滚未完成，请重启应用" }
    }

    /** A warm server restart may overlap preparation or cleanup of another workspace. */
    @Synchronized
    fun recover(root: File, onlyPending: Boolean = false) {
        val parent = workspace(root)
        if (!parent.exists()) return requireRecovered(root)
        check(!FileTools.isSymbolicLink(parent)) { "文件恢复目录无效" }
        for (work in parent.listFiles() ?: error("无法读取文件恢复目录")) {
            if (!work.isDirectory || FileTools.isSymbolicLink(work) || !work.name.matches(Regex("[0-9a-f-]{36}"))) continue
            if (File(work, JOURNAL).exists()) {
                blocked += root
                rollback(root, work)
            } else if (onlyPending) continue
            FileTools.deleteTree(work)
        }
        blocked.remove(root)
    }

    private fun rollback(root: File, work: File) {
        val journal = File(work, JOURNAL)
        val entries = requireNotNull(JsonFiles.readArray(journal)) { "无法读取文件恢复记录" }
        for (index in entries.length() - 1 downTo 0) {
            val item = entries.getJSONObject(index)
            val path = item.getString("path")
            check(path.split('/').none { it.isEmpty() || it == "." || it == ".." })
            val target = File(root, path)
            val staged = File(work, "new/$path")
            val old = File(work, "old-$index")
            // Moving the replacement back before restoring the original makes undo restartable.
            if (item.getBoolean("existed") && !old.exists()) {
                check(target.exists()) { "原文件及备份均已丢失，无法恢复：$path" }
                continue
            }
            // Older releases allowed deleting the replacement after a failed
            // rollback. A surviving backup is sufficient in that state.
            if (!staged.exists() && target.exists()) FileTools.replaceFile(target, staged)
            if (old.exists()) FileTools.replaceFile(old, target)
        }
        check(journal.delete()) { "无法清除文件恢复记录" }
    }
}

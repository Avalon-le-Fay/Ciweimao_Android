package com.avalon.cwm.backend.export

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.core.RuntimePublication
import org.json.JSONObject
import java.io.File

/** The last publication of each chapter outlives individual formats and filenames.
 * A new excerpt updates only its own IDs. Unpublished cache files stay untouched. */
internal class ChapterRevisions private constructor(
    private val file: File, private val versions: JSONObject,
) {
    fun permits(id: String, kind: String, digest: String): Boolean =
        if (versions.has(id)) versions.opt(id) == "$kind:$digest" else !versions.has("*")

    private fun needsImageRefresh(id: String) = versions.opt(id) == RETRY

    /** A failed image replacement must not turn into a successful cache hit.
     * Preserve an existing local revision, which already excludes online hits. */
    fun invalidateImages(ids: Collection<String>) {
        var changed = false
        for (id in ids) {
            if (versions.optString(id).startsWith("local:") || needsImageRefresh(id)) continue
            versions.put(id, RETRY)
            changed = true
        }
        if (changed) JsonFiles.write(file, versions)
    }

    // Called under the publication lock, after preparing the book. Reread the
    // current versions here so concurrent full and excerpt commits cannot drop IDs.
    fun stage(
        directory: File, targets: MutableList<File>, kind: String,
        digests: Map<String, String>, reusedIds: Set<String>,
    ) {
        for ((id, digest) in digests) {
            check(id !in reusedIds || permits(id, kind, digest)) {
                "第 ${id} 章的成品已更新，无法使用旧续传正文，已保留原成品"
            }
            versions.put(id, "$kind:$digest")
        }
        JsonFiles.write(File(directory, file.name), versions)
        targets += file
    }

    companion object {
        private const val RETRY = "refresh-images"

        fun load(paths: RuntimePaths, bookId: String) = load(paths.output, bookId)

        fun load(output: File, bookId: String): ChapterRevisions = synchronized(RuntimePublication) {
            require(bookId.isNotEmpty() && bookId.all { it in '0'..'9' })
            val root = requireNotNull(output.parentFile)
            RuntimePublication.requireRecovered(root)
            val file = File(root, ".chapter-revisions-$bookId.json")
            check(!FileTools.isSymbolicLink(file)) { "无法核对历史章节版本" }
            val versions = if (file.exists()) {
                // Unknown versions require fresh input. Never discard an older
                // chapter just because its cache still passes a checksum.
                JsonFiles.readObject(file) ?: JSONObject().put("*", "unknown")
            } else migrate(output, bookId)
            ChapterRevisions(file, versions)
        }

        // Before the first post-upgrade publication or last-format removal,
        // collect surviving publications. Conflicting versions require a refetch.
        private fun migrate(output: File, bookId: String): JSONObject {
            val versions = JSONObject()
            for (marker in checkNotNull(output.listFiles()) { "无法核对已生成的章节" }) {
                if (!marker.name.startsWith('.') || !marker.name.endsWith(".publication.json")) continue
                if (JsonFiles.readObject(marker)?.optString("book_id") != bookId) continue
                val stem = marker.name.removePrefix(".").removeSuffix(".publication.json")
                // A damaged index must not block explicit removal of the last
                // format. Without a trustworthy chapter list no old cache for
                // this book is reusable until its chapters are republished.
                val index = try {
                    EpubChapters.local(output, stem, includeRemoved = true)
                } catch (_: Exception) {
                    null
                }
                if (index?.bookId != bookId || !index.hasCompleteIds) {
                    return JSONObject().put("*", "unknown")
                }
                for (id in index.ids) {
                    val digest = index.cacheDigests?.opt(id) as? String
                    val candidate = if (digest == null) "unknown" else "${index.cacheKind}:$digest"
                    val conflict = versions.has(id) && versions.opt(id) != candidate
                    versions.put(id, if (conflict) "unknown" else candidate)
                }
            }
            return versions
        }

        fun preserveBeforeRemoval(paths: RuntimePaths, bookId: String) = synchronized(RuntimePublication) {
            val file = paths.stateFile(".chapter-revisions-$bookId.json")
            if (!file.exists()) {
                val current = load(paths, bookId)
                if (current.versions.length() > 0) JsonFiles.write(file, current.versions)
            }
        }
    }
}

package com.avalon.cwm.backend.local

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.export.ChapterRevisions
import com.avalon.cwm.backend.export.EpubChapters
import java.io.File
import java.util.UUID

/** The stem can change after a rename. Only the book ID and a verified digest
 * establish chapter ownership, both for reuse and for retiring a cache. */
internal fun localResumeDirectories(
    paths: RuntimePaths, ids: Set<String>, checkActive: () -> Unit = {},
): Map<String, List<File>> {
    val directories = mutableMapOf<String, MutableList<File>>()
    for (stem in paths.textCache.checkedChildren()) {
        checkActive()
        if (!stem.isDirectory || FileTools.isSymbolicLink(stem)) continue
        for (book in stem.checkedChildren()) {
            if (book.name in ids && book.isDirectory && !FileTools.isSymbolicLink(book)) {
                directories.getOrPut(book.name) { mutableListOf() }.add(book)
            }
        }
    }
    return directories
}

internal fun verifiedLocalText(file: File): String? {
    val directory = requireNotNull(file.parentFile)
    val stamp = FileTools.readCachedText(File(directory, ".${file.name}.sha256")) ?: return null
    val body = FileTools.readCachedText(file) ?: return null
    return body.takeIf {
        stamp == FileTools.chapterDigest(directory.name, file.nameWithoutExtension, "", body)
    }
}

internal fun File.isVerifiedResume(): Boolean =
    chapterFileId(name)?.let { name == "$it.txt" && verifiedLocalText(this) != null } == true

internal class LocalResume(paths: RuntimePaths, private val bookId: String, stem: String) {
    private val directories = localResumeDirectories(paths, setOf(bookId))[bookId].orEmpty()
    private val published = EpubChapters.local(paths.output, stem)
    private val revisions = ChapterRevisions.load(paths, bookId)

    fun read(id: String): String? {
        var found: String? = null
        var conflict = false
        for (directory in directories) {
            val text = verifiedLocalText(File(directory, "$id.txt")) ?: continue
            val digest = FileTools.chapterDigest(bookId, id, "", text)
            if (!revisions.permits(id, "local", digest) ||
                (published != null && (!published.hasCompleteIds || id in published.ids) &&
                    (published.bookId != bookId || published.cacheKind != "local" ||
                        published.cacheDigests?.opt(id) != digest))) {
                conflict = true
                continue
            }
            check(found == null || found == text) { "第 ${id} 章存在多个本地正文版本，请重新导入原章节" }
            found = text
        }
        check(found != null || !conflict) { "第 ${id} 章的本地续传正文与成品不符，已保留原成品，请重新导入原章节" }
        return found
    }
}

internal data class LocalResumeBackup(val directory: File, val count: Int)

/** Archive verified pairs in the same commit as the deletion. They may be the
 * last copy of an unpublished chapter. Keep unrelated files in place. */
internal fun archiveLocalResumes(
    paths: RuntimePaths, stage: File, ids: Set<String>, targets: MutableList<File>, checkActive: () -> Unit,
): LocalResumeBackup? {
    val backup = paths.stateFile(".resume-backup-${UUID.randomUUID()}")
    var count = 0
    for (directory in localResumeDirectories(paths, ids, checkActive).values.flatten()) {
        val chapters = directory.checkedChildren().filter {
            checkActive()
            it.isVerifiedResume()
        }
        if (chapters.isEmpty()) continue
        val replacement = File(stage, directory.relativeTo(paths.root).path)
        val archived = File(File(stage, backup.name), directory.relativeTo(paths.textCache).path)
        FileTools.ensureDirectory(replacement)
        FileTools.ensureDirectory(archived)
        // Hard-link (or copy) into staging first. Move only verified pairs
        // within staging, leaving the live tree intact until publication.
        retainPreviousCache(directory, replacement, emptySet(), checkActive, skipDatabase = false)
        for (source in chapters) {
            checkActive()
            val body = File(replacement, source.name)
            val stamp = File(replacement, ".${source.name}.sha256")
            check(body.isVerifiedResume()) { "本地续传正文已变化，请重新确认删除" }
            FileTools.replaceFile(body, File(archived, body.name))
            FileTools.replaceFile(stamp, File(archived, stamp.name))
            count++
        }
        targets += directory
    }
    if (count == 0) return null
    targets += backup
    return LocalResumeBackup(backup, count)
}

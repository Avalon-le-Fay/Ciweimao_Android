package com.avalon.cwm.backend.export

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.core.RuntimePublication
import com.avalon.cwm.backend.core.JsonFiles
import org.json.JSONObject
import org.jsoup.parser.Parser
import java.util.UUID
import java.io.File
import java.util.zip.ZipFile

/** Publish the book, per-chapter files, exported images and image index together. */
internal object BookPublication {
    // Local and online jobs can reuse the same image filenames with different URL maps.
    // Hold a bounded stripe from the first cache read through publication. No caller
    // acquires a stripe while holding RuntimePublication's commit lock.
    private val bookLocks = Array(64) { Any() }

    // Keep the potentially large chapter list out of the small generation
    // marker read by every output listing. Both files commit with the book.
    fun partsIndex(output: File, stem: String) = File(output, ".$stem.parts.json")

    private fun fingerprint(file: File): String =
        file.length().toString() + ":" + FileTools.digest(file).joinToString("") { "%02x".format(it) }

    // A refreshed selection describes the current file, even if it was truncated
    // since publication. Only the committed fingerprints attest to its contents.
    fun requireIntact(file: File) {
        val error = "成品为空或与生成记录不符，请重新生成：${file.name}"
        check(file.isFile && !FileTools.isSymbolicLink(file) && file.length() > 0L) { error }
        val output = requireNotNull(file.parentFile)
        val stem = file.nameWithoutExtension
        val marker = FileTools.publicationInfo(output, stem)
        if (!marker.exists()) {
            check(!partsIndex(output, stem).exists()) { error }
            return
        }
        val info = checkNotNull(JsonFiles.readObject(marker)) { error }
        if (!info.has("products") && !info.has("chapters_sha256")) return // legacy
        check(info.optJSONObject("products")?.opt(file.name) == fingerprint(file)) { error }
    }

    /** null means legacy. An unreadable or stale inventory authorizes no files. */
    fun expectedParts(output: File, stem: String): JSONObject? {
        val marker = FileTools.publicationInfo(output, stem)
        val index = partsIndex(output, stem)
        if (!marker.exists()) return if (index.exists()) JSONObject() else null
        val info = JsonFiles.readObject(marker) ?: return JSONObject()
        if (!info.has("parts_sha256") && !index.exists()) return null
        val text = FileTools.readCachedText(index) ?: return JSONObject()
        if (FileTools.sha256(text) != info.opt("parts_sha256")) return JSONObject()
        return try { JSONObject(text) } catch (_: org.json.JSONException) { JSONObject() }
    }

    private fun selectionKey(ids: Set<String>?) =
        if (ids == null) "" else FileTools.sha256(ids.sorted().joinToString(","))

    /** Preserve the usual title when possible, but never merge unrelated excerpts or books. */
    fun outputStem(
        paths: RuntimePaths, base: String, bookId: String, selectionIds: Set<String>? = null,
    ): String = synchronized(RuntimePublication) {
        require(base.isNotBlank() && base != "." && base != ".." && File(base).name == base)
        val key = selectionKey(selectionIds)
        val suffix = if (key.isEmpty()) " [$bookId]" else " [$bookId-${key.take(10)}]"
        val alternate = base + suffix
        fun available(stem: String): Boolean {
            val info = FileTools.publicationInfo(paths.output, stem)
            val epub = File(paths.output, "$stem.epub")
            val txt = File(paths.output, "$stem.txt")
            if (!epub.exists() && !txt.exists()) {
                // Interrupted last-format deletion can leave the only remaining
                // chapter files behind. Leave them intact and use the other name.
                return !File(paths.chapterOutput, stem).let { it.exists() && it.list()?.isEmpty() != true }
            }
            if (info.exists()) {
                val record = JsonFiles.readObject(info) ?: return false
                return record.optString("book_id") == bookId && record.opt("selection") == key
            }
            val legacy = EpubChapters.local(paths.output, stem) ?: return false
            return legacy.bookId == bookId && (selectionIds == null || legacy.ids == selectionIds)
        }
        when {
            FileTools.publicationInfo(paths.output, alternate).exists() && available(alternate) -> alternate
            available(base) -> base
            available(alternate) -> alternate
            else -> error("同名成品已存在，请先核对后再试")
        }
    }

    fun checkSelection(paths: RuntimePaths, stem: String, bookId: String, ids: Set<String>) =
        synchronized(RuntimePublication) {
            val parts = File(paths.chapterOutput, stem)
            checkChapterCount(parts, parts.listFiles(), ids.size)
            EpubChapters.local(paths.output, stem)?.checkReplacement(bookId, ids)
        }

    private fun checkChapterCount(parts: File, previous: Array<File>?, nextCount: Int) {
        check(!parts.exists() || previous != null) { "无法读取旧分章，已保留原成品" }
        check(previous == null || previous.count { it.name.endsWith(".txt") } <= nextCount) {
            "新目录缺少原有章节，已保留原成品"
        }
    }

    private val imageExtensions = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "avif", "heic", "heif")
    private val imageNumber = Regex("img_[0-9]+")

    // Merged exports can retain several extensions for one illustration number.
    private fun imageCount(directory: File?): Int {
        if (directory == null || !directory.isDirectory) return 0
        return checkNotNull(directory.listFiles()) { "无法核对插图目录" }.asSequence()
            .filter { it.isFile && !FileTools.isSymbolicLink(it) && it.extension.lowercase() in imageExtensions }
            .map { if (imageNumber.matches(it.nameWithoutExtension)) it.nameWithoutExtension else it.name }
            .distinct().count()
    }

    fun checkExport(
        paths: RuntimePaths, destination: File, stem: String, exportEpub: Boolean, exportImages: Boolean = false,
        pictureSource: File? = File(paths.imageCache, stem),
        exportChapters: Boolean = true,
        coversChapter: (File) -> Boolean = { false },
    ) {
        val previous = File(destination, "$stem.epub")
        val next by lazy { EpubChapters.local(paths.output, stem) }
        val pictures = File(destination, "图片/$stem")
        // Successful downloads are renumbered. A missing image can shift every
        // later file onto a different original, even when exporting TXT alone.
        if (exportImages && pictures.exists()) {
            check(!FileTools.isSymbolicLink(pictures) && FileTools.isWithin(pictures, destination)) { "无法核对原插图目录" }
            // An omitted URL never produces a failed HTTP request or an EPUB warning.
            check(imageCount(pictureSource) >= imageCount(pictures)) { "新目录缺少原有插图，已保留原成品" }
        }
        if (exportImages && pictures.exists() && "illustrations" in next?.missingImages.orEmpty()) {
            val same = pictures.listFiles()?.all { old ->
                val replacement = File(pictureSource ?: return@all false, old.name)
                old.isFile && !FileTools.isSymbolicLink(old) && replacement.isFile &&
                    !FileTools.isSymbolicLink(replacement) && old.length() == replacement.length() &&
                    FileTools.digest(old).contentEquals(FileTools.digest(replacement))
            } == true
            check(same) { "插图下载失败，已保留原插图" }
        }
        // Old exports are merged by filename. Renamed chapters can remain, so
        // only use the external file count if there is no readable EPUB.
        if (!exportEpub && !exportChapters) return
        val old = (if (exportEpub) EpubChapters.read(previous) else null) ?: run {
            if (!exportChapters) return
            val parts = File(destination, "逐章目录/$stem")
            if (!parts.isDirectory) return
            check(!FileTools.isSymbolicLink(parts) && FileTools.isWithin(parts, destination)) { "无法核对旧分章目录" }
            val oldParts = checkNotNull(parts.listFiles()) { "无法读取旧分章" }
                .filter { it.isFile && it.extension == "txt" }
            val count = oldParts.size
            if (count == 0) return
            val local = File(paths.chapterOutput, stem)
            if (local.isDirectory) {
                val files = checkNotNull(local.listFiles()) { "无法读取本地分章" }
                val available = files.count { it.isFile && it.extension == "txt" }
                val knownRenames = available < count && next?.let {
                    it.hasCompleteIds && available >= it.ids.size && oldParts.all(coversChapter)
                } == true
                check(available >= count || knownRenames) {
                    "新目录缺少原有章节，已保留原成品"
                }
                return
            }
            EpubChapters(null, emptySet(), count)
        }
        old.checkReplacement(next)
        val missing = next?.missingImages.orEmpty()
        if (exportEpub && previous.isFile) {
            if (old.ids.isEmpty()) check(old.coversLegacy(previous, File(paths.output, "$stem.epub"))) {
                "无法确认旧版 EPUB 正文全部保留，请选择空目录"
            }
            checkImages(previous, File(paths.output, "$stem.epub"), pictures,
                "illustrations" in missing, "cover" in missing)
        }
    }

    fun write(
        paths: RuntimePaths,
        stem: String,
        failures: () -> Int = { 0 },
        unavailable: () -> Int = { 0 },
        epubResult: () -> EpubWriter.Result? = { null },
        checkActive: () -> Unit = {},
        selectionIds: Set<String>? = null,
        deferredCache: Map<File, String> = emptyMap(),
        cacheDigests: Map<String, String> = emptyMap(),
        online: Boolean = false,
        reusedIds: Set<String> = emptySet(),
        generate: (File, File, File, File) -> Unit,
    ) = synchronized(bookLocks[(stem.hashCode() and Int.MAX_VALUE) % bookLocks.size]) {
        checkActive()
        require(stem.isNotBlank() && stem != "." && stem != ".." && File(stem).name == stem)
        val text = File(paths.output, "$stem.txt")
        val epub = File(paths.output, "$stem.epub")
        val chapters = File(paths.chapterOutput, stem)
        val images = File(paths.imageCache, stem)
        val imageMap = File(paths.imageCache, ".$stem.urlmap.json")
        val marker = FileTools.publicationInfo(paths.output, stem)
        val parts = partsIndex(paths.output, stem)
        val targets = mutableListOf(chapters, images, imageMap, text, epub, marker, parts)
        val selection = selectionKey(selectionIds)
        lateinit var stage: File
        lateinit var newChapters: File
        lateinit var newEpub: File
        var nextChapters: EpubChapters? = null
        RuntimePublication.publish(paths.root, targets, checkReady = {
            if (marker.exists() && (text.exists() || epub.exists())) {
                check(JsonFiles.readObject(marker)?.opt("selection") == selection) {
                    "原有成品的选章已变化，请重新核对"
                }
            }
            val oldIndex = EpubChapters.local(paths.output, stem)
            val result = epubResult()
            val rebuilding = epub.isFile && oldIndex?.hasCompleteIds == true &&
                oldIndex.illustrationsKnown && JsonFiles.readObject(marker)?.has("chapters_sha256") == true &&
                try {
                    ZipFile(epub).use { false }
                } catch (_: java.util.zip.ZipException) {
                    true
                }
            if (rebuilding || !epub.exists() && text.isFile) {
                if (rebuilding) {
                    check(result?.missingCover != true && result?.missingImages == 0 &&
                        failures() == 0 && unavailable() == 0) { "原 EPUB 损坏，新版不完整，已保留原文件" }
                    check(JsonFiles.readObject(marker)?.optBoolean("has_cover") != true ||
                        ZipFile(newEpub).use { z -> z.entries().asSequence().any { EpubChapters.isCover(it.name) } }) {
                        "原 EPUB 损坏，新版缺少封面，已保留原文件"
                    }
                }
                // Older TXT indexes have no illustration list. The retained
                // directory must still be accounted for if all URLs disappear.
                val before = oldIndex?.illustrations.orEmpty()
                val retained = nextChapters?.illustrations.orEmpty()
                val missingImages = (result?.missingImages ?: 0) > 0 ||
                    "illustrations" in nextChapters?.missingImages.orEmpty()
                val cached = imageCount(images)
                check(retained.size >= cached && (!missingImages || before.size >= cached)) {
                    "新目录缺少原有插图，已保留原成品"
                }
                checkIllustrations(before, retained, missingImages)
            } else if (result != null) {
                checkImages(epub, newEpub, images, result.missingImages > 0, result.missingCover)
            }
            val failed = failures()
            val missing = unavailable()
            val previous = chapters.listFiles()
            val nextCount = checkNotNull(newChapters.list()) { "无法读取新分章，已保留原成品" }.size
            if (oldIndex != null && oldIndex.ids.isNotEmpty() && oldIndex.count > oldIndex.ids.size) {
                check(failed == 0 && missing == 0 && oldIndex.canDeduplicate(epub, newEpub, nextChapters)) {
                    "无法确认旧版重复章节的正文一致，已保留原成品"
                }
            } else {
                checkChapterCount(chapters, previous, nextCount)
                oldIndex?.checkReplacement(nextChapters)
                if (oldIndex?.hasCompleteIds == true && (oldIndex.pages?.needsPartCheck(nextChapters?.pages)
                    ?: (oldIndex.illustrations.isNotEmpty() || imageCount(images) > 0))) {
                    if (!text.exists() && epub.isFile) {
                        requireIntact(epub)
                        check(EpubChapters.retainsChapters(epub, newEpub, oldIndex.ids)) {
                            "无法确认旧版 EPUB 章节及插图均已保留，请备份原成品后再试"
                        }
                    } else {
                        checkPartPages(paths, stem, oldIndex, previous, nextChapters, newChapters)
                    }
                }
                if (oldIndex != null && oldIndex.ids.isEmpty()) {
                    val partsMatch = previous.orEmpty().all { old ->
                        val next = File(newChapters, old.name)
                        val original = FileTools.readCachedText(old) ?: return@all false
                        val updated = FileTools.readCachedText(next) ?: return@all false
                        original == updated || (online && epub.isFile &&
                            Parser.unescapeEntities(original, false) == updated)
                    }
                    check(partsMatch && (if (epub.exists()) oldIndex.coversLegacy(epub, newEpub, previous?.size == oldIndex.count)
                        else previous?.size == oldIndex.count)) {
                        "无法确认旧版成品的原有正文均已保留，请先备份并移走旧成品"
                    }
                }
            }
            if (failed > 0 || missing > 0) {
                val exists = text.exists() || epub.exists() ||
                    (chapters.exists() && previous?.isEmpty() != true) ||
                    (images.exists() && images.list()?.isEmpty() != true) ||
                    (imageMap.exists() && imageMap.readText().trim() != "{}")
                check(!exists || failed == 0) { "$failed 章处理失败，已保留原成品，请重试" }
                // Only real chapters have IDs in the body index. Matching every
                // previous ID permits corrections even if other chapters stay locked.
                // Legacy editions without a complete index need byte-for-byte evidence.
                val covered = oldIndex?.hasCompleteIds == true && nextChapters?.hasCompleteIds == true
                check(!exists || covered || (!previous.isNullOrEmpty() && previous.all { old ->
                    val next = File(newChapters, old.name)
                    old.isFile && next.isFile && old.length() == next.length() &&
                        old.readBytes().contentEquals(next.readBytes())
                })) {
                    "有 $missing 章正文不可用，无法确认已包含原有全部正文，已保留原成品"
                }
            }
            checkActive()
            if (cacheDigests.isNotEmpty()) {
                val entry = checkNotNull(nextChapters) { "无法核对新成品的章节" }
                check(entry.hasCompleteIds && entry.ids == cacheDigests.keys) { "正文版本与成品章号不一致" }
                ChapterRevisions.load(paths, checkNotNull(entry.bookId)).stage(stage, targets,
                    if (online) "online" else "local", cacheDigests, reusedIds)
            }
            deferredCache.keys.map { requireNotNull(it.parentFile) }.distinct().forEach(FileTools::ensureDirectory)
        }) { directory ->
            stage = directory
            fun staged(file: File) = File(directory, file.relativeTo(paths.root).path)
            newChapters = staged(chapters)
            val newImages = staged(images)
            FileTools.ensureDirectory(newChapters)
            FileTools.ensureDirectory(newImages)
            staged(imageMap).writeText("{}")
            newEpub = staged(epub)
            generate(staged(text), newEpub, newChapters, newImages)
            check(staged(text).length() > 0 && staged(epub).length() > 0) { "成品生成不完整" }
            // Pure illustration bodies become usable only after their images
            // have been embedded. Publish those cache changes in the same batch.
            for ((file, content) in deferredCache) {
                require(file == file.normalize() && file.startsWith(paths.root) &&
                    !FileTools.isSymbolicLink(file) &&
                    listOf(paths.textCache, paths.outputCache).any { cache ->
                        file.startsWith(cache) && file != cache && FileTools.isWithin(file, cache)
                    }) { "章节缓存路径无效" }
                val target = staged(file)
                FileTools.ensureDirectory(requireNotNull(target.parentFile))
                target.writeText(content, Charsets.UTF_8)
                targets += file
            }
            nextChapters = EpubChapters.read(newEpub)
            val inventory = JSONObject()
            for (part in checkNotNull(newChapters.listFiles()) { "无法核对新分章" }) {
                checkActive()
                val body = checkNotNull(FileTools.readCachedText(part)) { "分章文件为空或不可读" }
                inventory.put(part.name, FileTools.sha256(body))
            }
            val serialized = inventory.toString()
            staged(parts).writeText(serialized, Charsets.UTF_8)
            val products = JSONObject().put(text.name, fingerprint(staged(text)))
                .put(epub.name, fingerprint(newEpub))
            val chapterIndex = nextChapters?.let { entry ->
                // A damaged EPUB can be explicitly deleted without losing the
                // remaining TXT's book, chapter and illustration identities.
                val index = EpubChapters.index(paths.output, stem)
                targets += index
                val contents = entry.toJson()
                    .put("cache_kind", if (online) "online" else "local")
                    .put("cache_digests", JSONObject(cacheDigests))
                    .toString()
                staged(index).writeText(contents, Charsets.UTF_8)
                FileTools.sha256(contents)
            }
            JsonFiles.write(staged(marker), JSONObject()
                .put("products", products)
                .put("has_cover", nextChapters != null && ZipFile(newEpub).use { zip ->
                    zip.entries().asSequence().any { EpubChapters.isCover(it.name) }
                })
                .put("chapters_sha256", chapterIndex)
                .put("urlmap_sha256", FileTools.sha256(staged(imageMap).readText(Charsets.UTF_8)))
                .put("parts_sha256", FileTools.sha256(serialized))
                .put("generation", UUID.randomUUID().toString())
                .put("book_id", nextChapters?.bookId ?: JSONObject.NULL)
                .put("selection", selection))
        }
    }

    private fun checkPartPages(
        paths: RuntimePaths, stem: String, old: EpubChapters, parts: Array<File>?, next: EpubChapters?,
        newChapters: File,
    ) {
        val error = "无法确认旧版章节插图均已保留，请备份原成品后再试"
        val inventory = checkNotNull(expectedParts(paths.output, stem)) { error }
        check(parts != null && parts.size == old.count && inventory.length() == old.count) { error }
        val text = File(paths.output, "$stem.txt")
        requireIntact(text)
        val hashes = parts.associateWith { checkNotNull(inventory.opt(it.name) as? String) { error } }
        // Only successful downloads were put in the old URL map. The committed
        // digest must match before it can exclude a placeholder or a literal tag.
        val marker = JsonFiles.readObject(FileTools.publicationInfo(paths.output, stem))
        val map = FileTools.readCachedText(File(paths.imageCache, ".$stem.urlmap.json"))
        val embedded = if (map != null && FileTools.sha256(map) == marker?.opt("urlmap_sha256"))
            JSONObject(map).takeIf { it.length() == old.illustrations.size }?.keys()?.asSequence()?.toSet()
        else null
        check(next != null && "illustrations" !in next.missingImages) { error }
        val updated = checkNotNull(next.pages) { error }
        val unchanged = embedded != null && embedded.isNotEmpty() &&
            next.ids.take(old.ids.size) == old.ids.toList() &&
            next.illustrations.take(old.illustrations.size) == old.illustrations
        val before = checkNotNull(recoverPartPages(text, old.ids, hashes, embedded,
            newChapters.takeIf { unchanged }, old.illustrations.size)) { error }
        check(before.missingFrom(updated) == null) { error }
    }

    private fun checkIllustrations(before: List<String>, retained: List<String>, missing: Boolean) {
        val message = "插图不完整，已保留原成品，请稍后重试"
        check(retained.size >= before.size) { message }
        if (missing) {
            val counts = retained.groupingBy { it }.eachCount()
            check(before.groupingBy { it }.eachCount().all { (key, count) -> (counts[key] ?: 0) >= count }) { message }
        }
    }

    private fun checkImages(previous: File, staged: File, cache: File, illustrationsMissing: Boolean, coverMissing: Boolean) {
        val message = "封面或插图不完整，已保留原成品，请稍后重试"
        if (!previous.isFile) {
            check(!illustrationsMissing || !cache.exists() || cache.list()?.isEmpty() == true) { message }
            return
        }
        // Older ebooklib exports use EPUB/cover.* and arbitrary names under
        // EPUB/images/. Newer exports put the cover alongside the illustrations.
        fun hasCover(zip: ZipFile) = zip.entries().asSequence()
            .any { !it.isDirectory && EpubChapters.isCover(it.name) }
        ZipFile(previous).use { old ->
            // A response can omit URLs entirely, leaving no explicit request failure.
            ZipFile(staged).use { next ->
                check(!hasCover(old) || (!coverMissing && hasCover(next))) { message }
                checkIllustrations(EpubChapters.illustrationKeys(old), EpubChapters.illustrationKeys(next), illustrationsMissing)
            }
        }
    }
}

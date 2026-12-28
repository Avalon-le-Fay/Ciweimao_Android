package com.avalon.cwm.backend.server

import com.avalon.cwm.backend.core.FileTools
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.LinkedHashMap
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.Semaphore

internal data class ImageData(val mimeType: String, val bytes: ByteArray)

/** Budgets compressed payload bytes, rather than a fixed number of covers. */
internal class ImageMemoryCache(private val maxBytes: Long = ImageLimits.MEMORY_BYTES) {
    private val entries = LinkedHashMap<String, ImageData>(16, 0.75f, true)
    private var bytes = 0L

    init { require(maxBytes >= 0) }

    @Synchronized
    fun get(key: String): ImageData? = entries[key]

    @Synchronized
    fun put(key: String, image: ImageData) {
        entries.remove(key)?.let { bytes -= it.bytes.size }
        if (image.bytes.size > maxBytes) return
        entries[key] = image
        bytes += image.bytes.size
        val iterator = entries.entries.iterator()
        while (bytes > maxBytes && iterator.hasNext()) {
            bytes -= iterator.next().value.bytes.size
            iterator.remove()
        }
    }

    @Synchronized
    fun byteSize(): Long = bytes
}

/** One checksummed record per entry; rename publishes metadata and payload atomically. */
internal class ImageDiskCache(
    private val directory: File,
    private val maxBytes: Long = ImageLimits.DISK_BYTES,
) {
    private data class Entry(val file: File, val size: Long)
    private val entries = LinkedHashMap<String, Entry>(16, 0.75f, true)
    private var bytes = 0L
    private var lastAccess = 0L

    init {
        require(maxBytes >= 0)
        // The dedicated directory contains only this cache. Incomplete writes are never hits.
        runCatching {
            if (directory.isDirectory || directory.mkdirs()) {
                val files = directory.listFiles().orEmpty()
                files.filter { it.isFile && it.name.endsWith(".tmp") }.forEach { it.delete() }
                files.filter { it.isFile && FILE_NAME.matches(it.name) }
                    .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
                    .forEach { file ->
                        entries[file.name.removeSuffix(".img")] = Entry(file, file.length())
                        bytes += file.length()
                        lastAccess = maxOf(lastAccess, file.lastModified())
                    }
                trim()
            }
        }
    }

    @Synchronized
    fun get(key: String): ImageData? {
        if (!KEY.matches(key)) return null
        val entry = entries[key] ?: return null
        return try {
            require(entry.file.length() in 1..(ImageLimits.MAX_IMAGE_BYTES + 1024L))
            val image = DataInputStream(FileInputStream(entry.file)).use { input ->
                require(input.readInt() == MAGIC)
                val mime = input.readUTF()
                require(mime in MIME_TYPES)
                val length = input.readInt()
                require(length in 1..ImageLimits.MAX_IMAGE_BYTES)
                val digest = ByteArray(32).also { input.readFully(it) }
                val payload = ByteArray(length).also { input.readFully(it) }
                require(input.read() == -1)
                require(MessageDigest.isEqual(digest, checksum(mime, payload)))
                // Earlier releases labelled unrecognised 200 responses (including HTML) as JPEG.
                if (mime == "image/jpeg") require(FileTools.detectImage(payload).mime == mime)
                ImageData(mime, payload)
            }
            entry.file.setLastModified(nextAccess())
            image
        } catch (_: Exception) {
            remove(key, entry)
            null
        }
    }

    @Synchronized
    fun put(key: String, image: ImageData) {
        if (!KEY.matches(key) || image.mimeType !in MIME_TYPES || image.bytes.isEmpty() ||
            image.bytes.size > ImageLimits.MAX_IMAGE_BYTES
        ) return
        var temporary: File? = null
        try {
            if (!directory.isDirectory && !directory.mkdirs()) return
            temporary = File.createTempFile("$key-", ".tmp", directory)
            FileOutputStream(temporary).use { stream ->
                val output = DataOutputStream(stream)
                output.writeInt(MAGIC)
                output.writeUTF(image.mimeType)
                output.writeInt(image.bytes.size)
                output.write(checksum(image.mimeType, image.bytes))
                output.write(image.bytes)
                output.flush()
                stream.fd.sync()
            }
            val size = temporary.length()
            if (size > maxBytes) return
            val destination = File(directory, "$key.img")
            // Same-directory rename is atomic on Android's cache filesystem; never delete first.
            if (!temporary.renameTo(destination)) return
            entries.remove(key)?.let { bytes -= it.size }
            destination.setLastModified(nextAccess())
            entries[key] = Entry(destination, size)
            bytes += size
            trim()
        } catch (_: Exception) {
            // A full/unavailable cache must not prevent serving a successfully loaded image.
        } finally {
            temporary?.delete()
        }
    }

    @Synchronized
    fun byteSize(): Long = bytes

    private fun nextAccess(): Long {
        lastAccess = maxOf(System.currentTimeMillis(), lastAccess + 1)
        return lastAccess
    }

    private fun remove(key: String, entry: Entry) {
        if (!entry.file.exists() || entry.file.delete()) {
            entries.remove(key)
            bytes -= entry.size
        }
    }

    private fun trim() {
        val iterator = entries.entries.iterator()
        while (bytes > maxBytes && iterator.hasNext()) {
            val entry = iterator.next().value
            if (!entry.file.exists() || entry.file.delete()) {
                bytes -= entry.size
                iterator.remove()
            }
        }
    }

    companion object {
        private const val MAGIC = 0x43574933 // CWI3 invalidates images cached before frame and dimension validation.
        private val KEY = Regex("[0-9a-f]{64}")
        private val FILE_NAME = Regex("[0-9a-f]{64}\\.img")
        private val MIME_TYPES = setOf(
            "image/jpeg", "image/png", "image/gif", "image/webp", "image/bmp", "image/heic", "image/heif", "image/avif",
        )

        private fun checksum(mime: String, payload: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").run {
                update(mime.toByteArray(Charsets.UTF_8))
                update(0.toByte())
                digest(payload)
            }
    }
}

/** Completed/failed futures are always removed; failures never poison a key. */
internal class ImageLoadCoordinator<T>(maxConcurrentLoads: Int = ImageLimits.MAX_ORIGIN_LOADS) {
    private val inFlight = ConcurrentHashMap<String, FutureTask<T>>()
    private val permits = Semaphore(maxConcurrentLoads, true)

    init { require(maxConcurrentLoads > 0) }

    fun load(key: String, loader: () -> T): T {
        val candidate = FutureTask(Callable {
            permits.acquire()
            try { loader() } finally { permits.release() }
        })
        val running = inFlight.putIfAbsent(key, candidate)
        val task = running ?: candidate
        if (running == null) {
            try {
                task.run()
            } finally {
                inFlight.remove(key, task)
            }
        }
        return try {
            task.get()
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            throw error
        }
    }
}

/** Cache lookup is repeated inside the flight to cover callers racing with its removal. */
internal class ImageStore(
    directory: File,
    memoryBytes: Long = ImageLimits.MEMORY_BYTES,
    diskBytes: Long = ImageLimits.DISK_BYTES,
    maxConcurrentLoads: Int = ImageLimits.MAX_ORIGIN_LOADS,
) {
    private val memory = ImageMemoryCache(memoryBytes)
    private val disk = ImageDiskCache(directory, diskBytes)
    private val loads = ImageLoadCoordinator<ImageData>(maxConcurrentLoads)

    fun getOrLoad(key: String, loader: () -> ImageData): ImageData =
        memory.get(key) ?: loads.load(key) {
            memory.get(key) ?: disk.get(key)?.also { memory.put(key, it) } ?: loader().also {
                memory.put(key, it)
                disk.put(key, it)
            }
        }
}

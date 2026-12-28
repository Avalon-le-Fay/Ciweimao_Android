package com.avalon.cwm

import com.avalon.cwm.backend.core.FileTools
import com.avalon.cwm.backend.server.readImageBytes
import java.io.InputStream

/** Validate the actual response before opening a file in the chosen directory. */
internal object ImageSniffer {
    data class Cover(val type: FileTools.ImageType, val bytes: ByteArray)

    fun read(input: InputStream, contentLength: Long): Cover {
        val bytes = readImageBytes(input, contentLength)
        return Cover(FileTools.detectImage(bytes), bytes)
    }
}

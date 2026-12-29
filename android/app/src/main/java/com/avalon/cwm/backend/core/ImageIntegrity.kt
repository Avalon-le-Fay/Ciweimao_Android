package com.avalon.cwm.backend.core

import android.graphics.BitmapFactory
import android.os.Build
import java.util.zip.CRC32

/** Verify the container even on devices whose decoder accepts truncated images. */
internal class ImageIntegrity(private val data: ByteArray) {
    private val size = data.size
    private fun byte(at: Int) = data[at].toInt() and 255
    private fun be16(at: Int) = (byte(at) shl 8) + byte(at + 1)
    private fun le16(at: Int) = byte(at) + (byte(at + 1) shl 8)
    private fun be32(at: Int) = (be16(at).toLong() shl 16) + be16(at + 2)
    private fun le32(at: Int) = le16(at) + (le16(at + 2).toLong() shl 16)
    private fun tag(at: Int, name: String) =
        at <= size - name.length && name.indices.all { byte(at + it) == name[it].code }

    fun valid(extension: String): Boolean {
        val complete = when (extension) {
            "jpg" -> jpeg()
            "png" -> png()
            "gif" -> gif()
            "webp" -> webp()
            "bmp" -> size >= 27 && le32(2) == size.toLong() && le32(10) in 26L until size.toLong() &&
                (if (le32(14) == 12L) le16(18) > 0 && le16(20) > 0
                else size >= 54 && le32(14) >= 40L && le32(18) > 0L && le32(22) > 0L)
            else -> isoImage()
        }
        if (!complete) return false
        // Local JVM tests have no platform codec. On Android every format,
        // including AVIF and HEIF, must yield real pixels before replacing a book.
        if (Build.VERSION.SDK_INT == 0) return true
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        val options = BitmapFactory.Options().apply {
            inScaled = false
            inSampleSize = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > 256) inSampleSize *= 2
        }
        val preview = BitmapFactory.decodeByteArray(data, 0, size, options) ?: return false
        preview.recycle()
        return true
    }

    private fun jpeg(): Boolean {
        if (size < 24 || be16(size - 2) != 0xffd9) return false
        var frame = false
        var offset = 2
        while (offset < size - 4) {
            if (byte(offset++) != 0xff) return false
            while (offset < size - 3 && byte(offset) == 0xff) offset++
            val marker = byte(offset++)
            val length = be16(offset)
            if (length < 2 || length > size - offset - 2) return false
            when (marker) {
                in 0xc0..0xc3, in 0xc5..0xc7, in 0xc9..0xcb, in 0xcd..0xcf -> {
                    if (length < 11 || length != 8 + 3 * byte(offset + 7)) return false
                    frame = be16(offset + 3) > 0 && be16(offset + 5) > 0
                }
                0xda -> return frame && length >= 8 && length == 6 + 2 * byte(offset + 2) &&
                    offset + length < size - 2
            }
            offset += length
        }
        return false
    }

    private fun png(): Boolean {
        if (size < 57 || be32(8) != 13L || !tag(12, "IHDR") || be32(16) == 0L || be32(20) == 0L) return false
        var pixels = false
        var offset = 8
        val crc = CRC32()
        while (offset <= size - 12) {
            val length = be32(offset)
            if (length > size - offset - 12) return false
            crc.reset()
            crc.update(data, offset + 4, length.toInt() + 4)
            if (crc.value != be32(offset + 8 + length.toInt())) return false
            if (tag(offset + 4, "IDAT") && length != 0L) pixels = true
            if (tag(offset + 4, "IEND")) return pixels && length == 0L && offset == size - 12
            offset += length.toInt() + 12
        }
        return false
    }

    private fun gif(): Boolean {
        if (size < 26 || le16(6) == 0 || le16(8) == 0 || byte(size - 1) != 0x3b) return false
        fun paletteSize(flags: Int) = if ((flags and 128) == 0) 0 else 6 shl (flags and 7)
        var offset = 13 + paletteSize(byte(10))
        var frame = false
        while (offset < size - 1) {
            when (byte(offset++)) {
                0x21 -> offset++ // extension label
                0x2c -> {
                    if (offset > size - 9 || le16(offset + 4) == 0 || le16(offset + 6) == 0) return false
                    offset += 9 + paletteSize(byte(offset + 8))
                    if (offset >= size - 1 || byte(offset++) !in 2..8 || byte(offset) == 0) return false
                    frame = true
                }
                else -> return false
            }
            while (offset < size && byte(offset) != 0) offset += 1 + byte(offset)
            offset++
        }
        return frame && offset == size - 1
    }

    private fun webp(): Boolean {
        if (size < 26 || le32(4) + 8 != size.toLong()) return false
        var offset = 12
        var pixels = false
        while (offset <= size - 8) {
            val length = le32(offset + 4)
            if (length > size - offset - 8) return false
            when {
                tag(offset, "VP8 ") -> pixels = length > 10 && byte(offset + 11) == 0x9d &&
                    byte(offset + 12) == 1 && byte(offset + 13) == 0x2a &&
                    (le16(offset + 14) and 16383) > 0 && (le16(offset + 16) and 16383) > 0
                tag(offset, "VP8L") -> pixels = length > 5 && byte(offset + 8) == 0x2f
                tag(offset, "ANMF") -> pixels = length > 24
            }
            offset += 8 + length.toInt() + (length.toInt() and 1)
        }
        return pixels && offset == size
    }

    private fun isoImage(): Boolean {
        var offset = 0
        var metadata = false
        var pixels = false
        while (offset <= size - 8) {
            var length = be32(offset)
            var header = 8
            if (length == 0L) length = (size - offset).toLong()
            if (length == 1L) {
                if (offset > size - 16 || be32(offset + 8) != 0L) return false
                header = 16
                length = be32(offset + 12)
            }
            if (length < header || length > size - offset) return false
            if (offset == 0 && length < 16) return false
            val start = offset + header
            val end = offset + length.toInt()
            if (tag(offset + 4, "meta")) metadata = imageMetadata(start, end)
            if (tag(offset + 4, "mdat") && end - start >= 4 &&
                (start until end).any { byte(it) != 0 }) pixels = true
            offset += length.toInt()
        }
        return offset == size && metadata && pixels
    }

    // A meta box is a FullBox. Check its child boundaries and mandatory item
    // tables independently of the decoder (some decoders only inspect dimensions).
    private fun imageMetadata(start: Int, end: Int): Boolean {
        if (end - start < 4) return false
        var at = start + 4
        var primary = false
        var locations = false
        var items = false
        while (end - at >= 8) {
            val length = be32(at)
            if (length !in 8L..(end - at).toLong()) return false
            when {
                tag(at + 4, "pitm") -> primary = length >= 14
                tag(at + 4, "iloc") -> locations = length >= 16
                tag(at + 4, "iinf") -> items = length >= 22
            }
            at += length.toInt()
        }
        return at == end && primary && locations && items
    }
}

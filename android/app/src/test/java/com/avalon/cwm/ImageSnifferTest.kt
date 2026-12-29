package com.avalon.cwm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** 封面下载的图片类型判断：检查文件头和完整性，不信 Content-Type。 */
class ImageSnifferTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun sniff(bytes: ByteArray) = ImageSniffer.read(bytes.inputStream(), bytes.size.toLong()).type

    private fun ascii(text: String) = text.toByteArray(Charsets.US_ASCII)

    @Test
    fun detectsJpeg() {
        val type = sniff(validJpeg())
        assertEquals("jpg", type.extension)
        assertEquals("image/jpeg", type.mime)
    }

    @Test
    fun detectsPng() {
        val type = sniff(java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
        ))
        assertEquals("png", type.extension)
        assertEquals("image/png", type.mime)
    }

    @Test
    fun detectsWebp() {
        val header = validWebp()
        assertEquals("webp", sniff(header).extension)
        assertEquals("image/webp", sniff(header).mime)
    }

    @Test
    fun detectsGif() {
        assertEquals("gif", sniff(validGif()).extension)
    }

    @Test
    fun rejectsErrorPagesAndIncompleteHeadersInsteadOfSavingThemAsJpeg() {
        for (payload in listOf(ascii("<html>Error</html>"), ascii("GIFerr"), bytes(0xff, 0xd8, 0xff, 4), ascii("GIF89a......."))) {
            assertThrows(IllegalArgumentException::class.java) { sniff(payload) }
        }
    }

    @Test
    fun rejectsEmptyOrShortCoverBeforeSaving() {
        assertThrows(java.io.IOException::class.java) { sniff(ByteArray(0)) }
        assertThrows(java.io.IOException::class.java) { ImageSniffer.read(ascii("GIF89a").inputStream(), 42) }
    }

    @Test
    fun recognisesAvifAndHeifCovers() {
        val image = validAvif()
        assertEquals("image/avif", sniff(image).mime)
        // Keep the container intact while checking brand recognition.
        ascii("heic").copyInto(image, 8)
        assertEquals("heic", sniff(image).extension)
        ascii("mif1").copyInto(image, 8)
        assertEquals("heif", sniff(image).extension)
    }

    @Test
    fun avifMetadataAndSizeAloneDoNotProveThereArePixels() {
        val empty = validAvif()
        val dataStart = String(empty, Charsets.ISO_8859_1).indexOf("mdat") + 4
        empty.fill(0, dataStart)
        val invalidMeta = validAvif()
        val item = String(invalidMeta, Charsets.ISO_8859_1).indexOf("iloc")
        invalidMeta[item - 4] = 127
        val tiny = bytes(0,0,0,16) + ascii("ftypavif") + ByteArray(4) +
            bytes(0,0,0,24) + ascii("meta") + ByteArray(16) + bytes(0,0,0,9) + ascii("mdat") + bytes(1)
        for (payload in listOf(empty, tiny, invalidMeta)) {
            assertThrows(IllegalArgumentException::class.java) { sniff(payload) }
        }
    }

    @Test
    fun truncatedAndInternallyDamagedFramesAreRejected() {
        for (image in listOf(validGif(), validPng(), validJpeg(), validWebp(), validAvif())) {
            for (cut in listOf(1, image.size / 2)) {
                assertThrows(IllegalArgumentException::class.java) { sniff(image.copyOf(image.size - cut)) }
            }
        }
        val invalidSize = validJpeg()
        val frame = (1 until invalidSize.lastIndex).first {
            invalidSize[it - 1] == 0xff.toByte() && invalidSize[it] == 0xc0.toByte()
        }
        invalidSize[frame + 4] = 0
        invalidSize[frame + 5] = 0
        assertThrows(IllegalArgumentException::class.java) { sniff(invalidSize) }
    }

    @Test
    fun rejectsEmptyContainersAndImpossibleFrames() {
        val corruptPng = validPng().also { it[20] = 1 }
        val noScan = validJpeg().copyOf(16) + bytes(0xff, 0xd9)
        for (payload in listOf(
            bytes(0xff, 0xd8, 0xff, 0xd9), noScan, corruptPng,
            ascii("GIF89a.......;"),
            ascii("RIFF") + bytes(12, 0, 0, 0) + ascii("WEBPVP8 ") + ByteArray(4),
            bytes(0, 0, 0, 24) + ascii("ftypavif") + ByteArray(20),
            validAvif().dropLast(2).toByteArray(),
        )) assertThrows(IllegalArgumentException::class.java) { sniff(payload) }
    }
}

package com.avalon.cwm.backend.server

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.security.MessageDigest

class ImagePolicyTest {
    @Test
    fun onlyExactWidthsSelectThumbnailBuckets() {
        assertEquals(180, ImageRequestPolicy.widthBucket("180"))
        assertEquals(240, ImageRequestPolicy.widthBucket("240"))
        listOf(null, "", "0", "179", "181", "480", "0180", "180.0", " 180", "240 ", "-180", "180x").forEach {
            assertNull(ImageRequestPolicy.widthBucket(it))
        }
        val original = ImageRequestPolicy.plan("https://cover.example/a", null)
        assertNull(ImageRequestPolicy.widthParameter(null))
        assertNull(ImageRequestPolicy.widthParameter(emptyList()))
        assertNull(ImageRequestPolicy.widthParameter(listOf("180", "180")))
        assertNull(ImageRequestPolicy.widthParameter(listOf("180", "240")))
        assertEquals("180", ImageRequestPolicy.widthParameter(listOf("180")))
        assertEquals(original.cacheKey, ImageRequestPolicy.plan("https://cover.example/a", "480").cacheKey)
        assertNotEquals(original.cacheKey, ImageRequestPolicy.plan("https://cover.example/a", "180").cacheKey)
        assertNotEquals(
            ImageRequestPolicy.plan("https://cover.example/a", "180").cacheKey,
            ImageRequestPolicy.plan("https://cover.example/a", "240").cacheKey,
        )
    }

    @Test
    fun cacheKeyIsSha256OfUrlAndWidthAndContainsNoPathCharacters() {
        val url = "https://cover.example/a?token=fixture"
        val expected = MessageDigest.getInstance("SHA-256").digest("$url|180".toByteArray())
        val key = ImageRequestPolicy.cacheKey(url, 180)
        assertTrue(key.matches(Regex("[0-9a-f]{64}")))
        val decoded = key.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expected, decoded)
        assertNotEquals(key, ImageRequestPolicy.cacheKey("$url&b=1", 180))
    }

    @Test
    fun sizingSamplesBeforeScalingMaintainsAspectRatioAndNeverEnlarges() {
        assertEquals(ImageSizePlan(180, 270, 16), ImageSizing.plan(4000, 6000, 180))
        assertEquals(ImageSizePlan(240, 360, 16), ImageSizing.plan(4000, 6000, 240))
        assertEquals(ImageSizePlan(100, 150, 1), ImageSizing.plan(100, 150, 180))
        assertEquals(ImageSizePlan(180, 1, 1), ImageSizing.plan(1000, 1, 180))
        assertNull(ImageSizing.plan(0, 300, 180))
        assertNull(ImageSizing.plan(300, -1, 180))
        assertNull(ImageSizing.plan(300, 300, 181))
        assertNull(ImageSizing.plan(1, Int.MAX_VALUE, 180))
    }

    @Test
    fun initialLiteralAddressesCannotBypassDnsChecks() {
        listOf(
            "http://127.0.0.1/a", "http://127.1/a", "http://2130706433/a", "http://0.0.0.0/a",
            "http://10.0.0.1/a", "http://172.16.0.1/a", "http://192.168.1.1/a", "http://100.64.0.1/a",
            "http://169.254.169.254/a", "http://[::1]/a", "http://[::ffff:127.0.0.1]/a",
            "http://[fc00::1]/a", "http://[fe80::1]/a", "http://localhost./a", "http://a.localhost/a",
        ).forEach { url -> rejected { ImageRequestPolicy.plan(url, null) } }
        assertEquals("8.8.8.8", ImageRequestPolicy.plan("https://8.8.8.8/a", "180").url.host)
        assertEquals("2606:4700:4700::1111", ImageRequestPolicy.plan("https://[2606:4700:4700::1111]/a", null).url.host)
    }

    @Test
    fun everyRedirectIsValidatedIncludingSchemeRelativeAndMappedLiterals() {
        val initial = ImageRequestPolicy.plan("https://cover.example/a", null).url
        assertEquals("https://cover.example/b", ImageRequestPolicy.redirect(initial, "/b").toString())
        listOf(
            "http://127.0.0.1/", "//192.168.0.1/secret", "http://[::ffff:10.0.0.1]/",
            "https://[::1]/", "http://localhost/",
        ).forEach { location -> rejected { ImageRequestPolicy.redirect(initial, location) } }
        try {
            ImageRequestPolicy.redirect(initial, "file:///etc/passwd")
            fail("non-HTTP redirect accepted")
        } catch (_: IllegalArgumentException) {
            // HttpUrl rejects unsupported schemes before opening any connection.
        }
    }

    @Test
    fun dnsRejectsAnyPrivateAnswerNotJustFirstAndRechecksEachLookup() {
        val publicAddress = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val privateAddress = InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))
        assertEquals(listOf(publicAddress), ImageAddressPolicy.resolve("cover.example") { listOf(publicAddress) })
        rejected { ImageAddressPolicy.resolve("cover.example") { listOf(publicAddress, privateAddress) } }
        rejected { ImageAddressPolicy.resolve("cover.example") { listOf(privateAddress, publicAddress) } }
        rejected { ImageAddressPolicy.resolve("cover.example") { emptyList() } }
        rejected { ImageAddressPolicy.resolve("localhost") { error("must not resolve") } }
        // A later/rebound lookup is never trusted on the strength of an earlier public result.
        rejected { ImageAddressPolicy.resolve("cover.example") { listOf(privateAddress) } }
    }

    @Test
    fun reservedAndTransitionAddressesAreNotPublic() {
        listOf(
            "0.1.2.3", "100.127.255.255", "192.0.2.1", "198.18.0.1", "198.51.100.1", "203.0.113.1",
            "224.0.0.1", "255.255.255.255", "::", "::127.0.0.1", "64:ff9b::a00:1", "2002:a00:1::",
            "2001::1", "2001:db8::1", "ff02::1",
        ).forEach { assertFalse(it, ImageAddressPolicy.isPublic(InetAddress.getByName(it))) }
        assertTrue(ImageAddressPolicy.isPublic(InetAddress.getByName("8.8.8.8")))
        assertTrue(ImageAddressPolicy.isPublic(InetAddress.getByName("2001:4860:4860::8888")))
    }

    @Test
    fun streamLimitAppliesWithoutOrDespiteDeclaredLength() {
        val bytes = ByteArray(ImageLimits.MAX_IMAGE_BYTES) { 1 }
        assertEquals(bytes.size, readImageBytes(ByteArrayInputStream(bytes), -1).size)
        listOf(-1L, 1L).forEach { length ->
            try {
                readImageBytes(ByteArrayInputStream(ByteArray(ImageLimits.MAX_IMAGE_BYTES + 1)), length)
                fail("oversized stream accepted")
            } catch (_: IOException) {
                // Stream counting remains authoritative.
            }
        }
        try {
            readImageBytes(object : InputStream() { override fun read(): Int = error("must not read") },
                ImageLimits.MAX_IMAGE_BYTES + 1L)
            fail("oversized declared length accepted")
        } catch (_: IOException) {
            // Fail before consuming an oversized body.
        }
        try {
            readImageBytes(ByteArrayInputStream(byteArrayOf()), 0)
            fail("empty image accepted")
        } catch (_: IOException) {
            // Empty bodies cannot become cache entries.
        }
    }

    private fun rejected(action: () -> Unit) {
        try {
            action()
            fail("private destination accepted")
        } catch (_: SecurityException) {
            // No real DNS query, HTTP request, or Android static mock is needed.
        }
    }
}

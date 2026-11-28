package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.online.latest.LatestProtocol
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class OnlineTransportRoutingTest {
    private fun transport(readerId: String) = CiweimaoTransport(CiweimaoClientConfig(
        readerId = readerId,
        transportBackend = CIWEIMAO_TRANSPORT_OKHTTP,
        deviceProfile = mapOf("device_brand" to "fixture", "device_model" to "fixture",
            "sdk_int" to "35", "android_version" to "15"),
    ))

    @Test fun okhttpUsesEveryReaderIdRouteAndPreservesSignedBytesAndHeaders() {
        val body = LatestProtocol.buildSignedBody(mapOf("account" to "account-ending-in-1"), "0123456789ABCDEF")
        for (digit in '0'..'9') {
            val request = transport(" 100$digit ").buildLatestOkHttpRequest("/signup/login", body)
            assertEquals(if (digit in '1'..'5') "app1.happybooker.cn" else "app1.hbooker.com", request.url.host)
            assertEquals("https", request.url.scheme)
            assertEquals("/signup/login", request.url.encodedPath)
            assertEquals("POST", request.method)
            assertEquals("application/x-www-form-urlencoded", request.header("Content-Type"))
            assertEquals("utf-8", request.header("charsets"))
            assertEquals("Android  com.kuangxiangciweimao.novel.c  2.9.366, fixture, fixture, 35, 15", request.header("User-Agent"))
            val buffer = Buffer()
            requireNotNull(request.body).writeTo(buffer)
            assertArrayEquals(body, buffer.readByteArray())
        }
    }

    @Test fun missingReaderIdNeverRoutesFromAccount() {
        val body = LatestProtocol.buildSignedBody(mapOf("account" to "123451"), "0123456789ABCDEF")
        assertEquals("app1.hbooker.com", transport("").buildLatestOkHttpRequest("signup/login", body).url.host)
    }

    @Test fun requestBuilderRejectsAnyPathOutsideExistingWhitelist() {
        for (path in listOf("https://evil.invalid/signup/login", "//evil.invalid/login", "chapter/buy", "../signup/login")) {
            try {
                transport("1").buildLatestOkHttpRequest(path, byteArrayOf(1))
                fail("Unexpected path accepted")
            } catch (_: IllegalArgumentException) {
                // No network call is made by the request builder.
            }
        }
    }
}

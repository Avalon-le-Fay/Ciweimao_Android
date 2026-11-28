package com.avalon.cwm.backend.online.latest

import org.junit.Assert.*
import org.junit.Test

class LatestProtocolTest {
    @Test fun everyReaderIdLastDigitUsesItsFixedHost() {
        for (digit in '0'..'9') {
            val expected = if (digit in '1'..'5') 1 else 2
            val readerId = "9876543210$digit"
            assertEquals(readerId, expected, LatestProtocol.userType(readerId))
            assertEquals(
                if (expected == 1) "https://app1.happybooker.cn/" else "https://app1.hbooker.com/",
                LatestProtocol.baseUrlForReaderId(readerId),
            )
        }
    }

    @Test fun onlyTrimmedLastCharacterDeterminesUserType() {
        for (readerId in listOf("  abc1  ", "\t12345\n", "not-a-number3")) {
            assertEquals(1, LatestProtocol.userType(readerId))
        }
        for (readerId in listOf("", "  \t\n", "12345x", "1suffix", "1234０", "1234５", "other")) {
            assertEquals(readerId, 2, LatestProtocol.userType(readerId))
            assertEquals("https://app1.hbooker.com/", LatestProtocol.baseUrlForReaderId(readerId))
        }
    }

    @Test fun javaFormEncodingMatchesOfficialSpecialCharacters() {
        assertEquals("*", LatestProtocol.formEncode("*"))
        assertEquals("%7E", LatestProtocol.formEncode("~"))
        assertEquals("+", LatestProtocol.formEncode(" "))
        assertEquals("%2B", LatestProtocol.formEncode("+"))
        assertEquals("%E4%B8%AD%E6%96%87", LatestProtocol.formEncode("中文"))
        assertEquals("a-b_c.d*%7E+%2B%25%26%3D", LatestProtocol.formEncode("a-b_c.d*~ +%&="))
    }

    @Test fun bodyAndSignatureShareTheSameEncodingWithoutDoubleEscaping() {
        // Expected fixture independently generated using Python HMAC-SHA256 and Java form rules.
        val body = LatestProtocol.buildSignedBody(
            linkedMapOf("note" to "*~ +", "account" to "A*~ +中文"),
            "0123456789ABCDEF",
        ).toString(Charsets.US_ASCII)
        assertEquals(
            "account=A*%7E+%2B%E4%B8%AD%E6%96%87&app_version=2.9.366&note=*%7E+%2B" +
                "&rand_str=0123456789ABCDEF&p=6yMKBnczep6y6FrhjReOG77FE1KaLtx3gPIYUbW0oOo%3D",
            body,
        )
    }

    @Test fun originalApiWhitelistStillExcludesPurchaseAndArbitraryDestinations() {
        for (path in listOf("signup/login", "/reader/get_my_info", "chapter/download_cpt")) {
            assertTrue(LatestProtocol.isAllowedApiPath(path))
        }
        for (path in listOf("chapter/buy", "https://example.invalid/signup/login", "signup/login?x=1", "../signup/login")) {
            assertFalse(LatestProtocol.isAllowedApiPath(path))
        }
    }
}

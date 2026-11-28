package com.avalon.cwm.backend.online

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GeetestCallbackTest {
    private val challenge = "a".repeat(32)
    private val validate = "b".repeat(32)
    private val names = listOf("challenge", "validate", "seccode")
    private fun data() = JSONObject().put("geetest_challenge", challenge)
        .put("geetest_validate", validate).put("geetest_seccode", "$validate|jordan")
    private fun parsed(data: JSONObject) = GeetestCallback.parse(data.toString())

    @Test fun standardSliderProofIsUnchanged() {
        val result = parsed(data().put("geetest_challenge", challenge + "ab"))
        assertEquals("", result.error)
        assertEquals(challenge + "ab", result.proof!!.challenge)
        assertEquals(validate, result.proof.validate)
        assertEquals("$validate|jordan", result.proof.seccode)
    }

    @Test fun documentedNonHexSuffixIsAccepted() {
        for (suffix in listOf("k8", "8u")) {
            val result = parsed(data().put("geetest_challenge", challenge + suffix))
            assertEquals(challenge + suffix, result.proof!!.challenge)
            assertTrue(result.diagnostic.contains("stage=complete"))
        }
    }

    @Test fun everyFailureHasAStageAndAnEmptyObjectFailsImmediately() {
        val cases = listOf(
            "" to "empty",
            "x".repeat(GeetestCallback.MAX_CALLBACK_LENGTH + 1) to "oversize",
            "[]" to "json",
            "{}" to "proof",
            data().put("geetest_validate", "").toString() to "proof",
        )
        for ((raw, stage) in cases) {
            val result = GeetestCallback.parse(raw)
            assertNull(result.proof)
            assertTrue(result.error.isNotBlank())
            assertTrue(result.diagnostic, result.diagnostic.contains("stage=$stage"))
        }
    }

    @Test fun opaqueValuesAreForwardedWithoutTrimmingOrRebuilding() {
        val input = data().put("geetest_validate", " opaque_segment_fixture ")
            .put("geetest_seccode", "separate_seccode_fixture")
        assertEquals(input.getString("geetest_validate"), parsed(input).proof!!.validate)
        assertEquals(input.getString("geetest_seccode"), parsed(input).proof!!.seccode)
    }

    @Test fun eachMissingFieldNamesTheProblem() {
        for (name in names) {
            val input = data().also { it.remove("geetest_$name") }
            val result = parsed(input)
            assertNull(result.proof)
            assertTrue(result.error, result.error.contains("缺少 $name 字段"))
            assertTrue(result.diagnostic, result.diagnostic.contains("geetest_$name{present=false,type=missing}"))
        }
    }

    @Test fun explicitNullFieldsAreNotConvertedToText() {
        for (name in names) {
            val result = parsed(data().put("geetest_$name", JSONObject.NULL))
            assertNull(result.proof)
            assertTrue(result.error, result.error.contains("缺少 $name 字段"))
            assertTrue(result.diagnostic, result.diagnostic.contains("geetest_$name{present=true,type=null}"))
        }
    }

    @Test fun nonStringFieldsAreRejectedWithoutCoercion() {
        for (name in names) for (value in listOf(123, true, JSONObject(), JSONArray())) {
            val result = parsed(data().put("geetest_$name", value))
            assertNull(result.proof)
            assertTrue(result.error, result.error.contains("$name 必须为字符串"))
        }
    }

    @Test fun emptyAndWhitespaceOnlyFieldsAreRejected() {
        for (name in names) for (value in listOf("", "   ", "\u2003")) {
            val result = parsed(data().put("geetest_$name", value))
            assertNull(result.proof)
            assertTrue(result.error, result.error.contains("$name 为空"))
        }
    }

    @Test fun maximumLengthIsAcceptedForEveryField() {
        for (name in names) {
            assertNotNull(parsed(data().put("geetest_$name", "x".repeat(GeetestProof.MAX_FIELD_LENGTH))).proof)
        }
    }

    @Test fun overlongFieldsAreRejectedIndividually() {
        for (name in names) {
            val result = parsed(data().put("geetest_$name", "x".repeat(GeetestProof.MAX_FIELD_LENGTH + 1)))
            assertNull(result.proof)
            assertTrue(result.error, result.error.contains("$name 长度超限"))
        }
    }

    @Test fun controlsAndUnicodeLineSeparatorsAreRejectedInEveryField() {
        for (name in names) for (code in listOf(0, 9, 10, 13, 31, 127, 159, 0x2028, 0x2029)) {
            val result = parsed(data().put("geetest_$name", "fixture${code.toChar()}value"))
            assertNull(result.proof)
            assertTrue(result.error, result.error.contains("$name 包含控制字符或换行"))
            assertTrue(result.diagnostic.contains("control=true"))
        }
    }

    @Test fun emptyCallbackAndOversizedEnvelopeHaveSeparateReasons() {
        assertTrue(GeetestCallback.parse("").error.contains("数据为空"))
        val result = GeetestCallback.parse("private-fixture".repeat(GeetestCallback.MAX_CALLBACK_LENGTH))
        assertNull(result.proof)
        assertTrue(result.error.contains("数据长度超限"))
        assertFalse(result.diagnostic.contains("private-fixture"))
    }

    @Test fun malformedJsonDoesNotLeakParserInputOrMessages() {
        for (raw in listOf("{\"private_fixture_value\":", "[]", "false", "\"private_fixture_value\"")) {
            val result = GeetestCallback.parse(raw)
            assertNull(result.proof)
            assertTrue(result.error, result.error.contains("有效 JSON 对象"))
            assertFalse(result.error.contains("private_fixture_value"))
            assertFalse(result.diagnostic.contains("private_fixture_value"))
        }
    }

    @Test fun escapedFieldsMayExceedOldEnvelopeLimitWithoutBeingRejected() {
        val input = JSONObject()
        for (name in names) input.put("geetest_$name", "\"".repeat(GeetestProof.MAX_FIELD_LENGTH))
        assertTrue(input.toString().length > 1024)
        val result = parsed(input)
        assertNotNull(result.error, result.proof)
        assertEquals("\"".repeat(GeetestProof.MAX_FIELD_LENGTH), result.proof!!.validate)
    }

    @Test fun diagnosticsExposeOnlyFixedFieldShapes() {
        val input = data().put("geetest_validate", "PRIVATE_VALIDATE_FIXTURE")
            .put("geetest_seccode", "PRIVATE_SECCODE_FIXTURE")
            .put("PRIVATE_UNKNOWN_KEY_FIXTURE", "PRIVATE_UNKNOWN_VALUE_FIXTURE")
        val result = parsed(input)
        val output = result.error + result.diagnostic
        for (secret in listOf(challenge, "PRIVATE_VALIDATE_FIXTURE", "PRIVATE_SECCODE_FIXTURE",
            "PRIVATE_UNKNOWN_KEY_FIXTURE", "PRIVATE_UNKNOWN_VALUE_FIXTURE")) assertFalse(output.contains(secret))
        assertTrue(result.diagnostic.contains("geetest_validate{present=true,type=string,length=24,blank=false,non_hex=true,control=false}"))
        assertEquals(3, result.proof!!.fields().size)
    }
}

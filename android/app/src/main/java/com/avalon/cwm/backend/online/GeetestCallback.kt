package com.avalon.cwm.backend.online

import org.json.JSONException
import org.json.JSONObject

/** No raw callback, field contents, or parser exceptions may enter errors/logs. */
internal object GeetestCallback {
    // Three 256-character fields can exceed 1024 chars after JSON escaping.
    const val MAX_CALLBACK_LENGTH = 8192
    private val fieldNames = listOf("challenge", "validate", "seccode")

    data class Result(val proof: GeetestProof?, val error: String, val diagnostic: String)

    fun parse(raw: String): Result {
        val envelope = "raw_length=${raw.length}"
        if (raw.isEmpty()) return Result(null, "极验回调数据为空，请重新验证", "$envelope;stage=empty")
        if (raw.length > MAX_CALLBACK_LENGTH) {
            return Result(null, "极验回调数据长度超限，请重新验证", "$envelope;stage=oversize")
        }
        val data = try {
            JSONObject(raw)
        } catch (_: JSONException) {
            // JSONException.message can embed the entire credential-bearing input.
            return Result(null, "极验回调不是有效 JSON 对象，请重新验证", "$envelope;stage=json")
        }
        val diagnostic = "$envelope;${summarize(data)}"
        return try {
            Result(GeetestProof.fromJson(data), "", "$diagnostic;stage=complete")
        } catch (error: IllegalArgumentException) {
            // Only fromJson's local, fixed validation messages are exposed here.
            Result(null, "${error.message}，请重新验证", "$diagnostic;stage=proof")
        }
    }

    private fun summarize(data: JSONObject): String = fieldNames.joinToString(";") { name ->
        val key = "geetest_$name"
        val value = data.opt(key)
        val type = when (value) {
            null -> "missing"
            JSONObject.NULL -> "null"
            is String -> "string"
            is Number -> "number"
            is Boolean -> "boolean"
            is JSONObject -> "object"
            else -> "other"
        }
        val shape = if (value is String) {
            ",length=${value.length},blank=${value.isBlank()},non_hex=${value.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }},control=${GeetestProof.hasControlCharacters(value)}"
        } else ""
        "$key{present=${data.has(key)},type=$type$shape}"
    }
}

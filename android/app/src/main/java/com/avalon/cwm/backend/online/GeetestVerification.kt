package com.avalon.cwm.backend.online

import org.json.JSONObject
import java.security.SecureRandom
import java.security.MessageDigest

internal enum class LoginVerification { NONE, HUMAN, SECONDARY }

class NeedHumanVerificationException : CiweimaoException("请完成人机验证后继续登录")

/** Opaque GT3 credentials. Only upstream may decide whether a proof is valid. */
class GeetestProof(val challenge: String, val validate: String, val seccode: String) {
    init {
        checkField("challenge", challenge)
        checkField("validate", validate)
        checkField("seccode", seccode)
    }
    fun fields(): Map<String, String> = mapOf(
        "geetest_challenge" to challenge, "geetest_validate" to validate, "geetest_seccode" to seccode,
    )

    companion object {
        const val MAX_FIELD_LENGTH = 256

        internal fun hasControlCharacters(value: String): Boolean =
            value.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }

        private fun checkField(name: String, value: String) {
            require(value.isNotBlank()) { "极验 $name 为空" }
            require(value.length <= MAX_FIELD_LENGTH) { "极验 $name 长度超限（最多 $MAX_FIELD_LENGTH 字符）" }
            require(!hasControlCharacters(value)) { "极验 $name 包含控制字符或换行" }
        }

        internal fun fromJson(data: JSONObject): GeetestProof {
            fun field(name: String): String {
                val value = data.opt("geetest_$name")
                require(value != null && value !== JSONObject.NULL) { "极验回调缺少 $name 字段" }
                require(value is String) { "极验 $name 必须为字符串" }
                return value
            }
            return GeetestProof(field("challenge"), field("validate"), field("seccode"))
        }
    }
}

/** Keeps only expiring challenge metadata; never passwords, login tokens or proofs. */
internal class GeetestSessions(
    private val register: (String, CiweimaoClientConfig) -> JSONObject,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private class Pending(val binding: String, val challenge: String, val expires: Long)
    private val pending = linkedMapOf<String, Pending>()
    private val random = SecureRandom()

    fun begin(loginName: String, config: CiweimaoClientConfig): JSONObject {
        synchronized(pending) {
            pending.entries.removeAll { it.value.expires <= nowMillis() }
            require(pending.size < 16) { "待完成人机验证过多，请稍后再试" }
        }
        val registration = register(loginName, config)
        val gt = registration.optString("gt")
        val challenge = registration.optString("challenge")
        require(registration.optInt("success") == 1) { "极验服务初始化失败，请稍后重试" }
        require(Regex("[0-9a-fA-F]{32}").matches(gt)) { "极验初始化缺少有效 gt" }
        require(Regex("[0-9a-fA-F]{32}").matches(challenge)) { "极验初始化缺少有效 challenge" }
        val bytes = ByteArray(24).also(random::nextBytes)
        val id = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        synchronized(pending) {
            pending.entries.removeAll { it.value.expires <= nowMillis() }
            require(pending.size < 16) { "待完成人机验证过多，请稍后再试" }
            pending[id] = Pending(binding(loginName, config), challenge, nowMillis() + TTL_MILLIS)
        }
        return JSONObject().put("session_id", id).put("gt", gt).put("challenge", challenge)
            .put("success", 1).put("new_captcha", registration.optBoolean("new_captcha", true))
            .put("expires_in_seconds", TTL_MILLIS / 1000)
    }

    fun consume(loginName: String, config: CiweimaoClientConfig, result: JSONObject?): GeetestProof? {
        if (result == null) return null
        val id = result.optString("session_id")
        val proof = GeetestProof.fromJson(result)
        synchronized(pending) {
            val session = pending[id] ?: throw IllegalArgumentException("人机验证已失效，请重新登录")
            require(session.expires > nowMillis()) { "人机验证已过期，请重新登录" }
            require(session.binding == binding(loginName, config)) { "账号或协议已变化，请重新验证" }
            require(proof.challenge.take(32).equals(session.challenge, ignoreCase = true)) { "人机验证回调与当前会话不匹配" }
            pending.remove(id)
        }
        // Only the upstream login endpoint validates the actual human-verification result.
        return proof
    }

    fun clear() = synchronized(pending) { pending.clear() }

    private fun binding(name: String, config: CiweimaoClientConfig): String {
        val parts = listOf(name, config.loginRevision, config.appVersion, config.deviceToken, config.transportBackend) +
            config.deviceProfile.toSortedMap().flatMap { listOf(it.key, it.value) }
        val text = parts.joinToString("") { it.length.toString() + ":" + it }
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }

    companion object { const val TTL_MILLIS = 5L * 60L * 1000L }
}

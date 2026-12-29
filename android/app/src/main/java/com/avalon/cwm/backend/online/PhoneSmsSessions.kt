package com.avalon.cwm.backend.online

import java.security.MessageDigest
import java.security.SecureRandom
import org.json.JSONObject

internal class SmsSessionExpired : IllegalStateException("短信会话已过期，请重新获取验证码")

/** Independent, bounded SMS prelogin sessions. Tokens stay server-side in memory;
 * OTP values are not retained in the session or written to disk.
 * A successful login identity is cached until account activation succeeds, so a
 * local activation failure does not consume the same OTP a second time.
 */
internal class PhoneSmsSessions(
    private val prepare: (String, CiweimaoClientConfig) -> CiweimaoAuth.PhoneCodeSession =
        { phone, config -> CiweimaoAuth.preparePhoneCodeLogin(phone, config) },
    private val send: (CiweimaoAuth.PhoneCodeSession, CiweimaoClientConfig, GeetestProof?) -> Unit =
        { session, config, proof -> CiweimaoAuth.sendPhoneCode(session, config, proof) },
    private val authenticate: (CiweimaoAuth.PhoneCodeSession, String, CiweimaoClientConfig, GeetestProof?) -> JSONObject =
        { session, code, config, proof -> CiweimaoAuth.phoneCodeLogin(session, code, config, proof) },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val requireCurrent: (String) -> Unit = {},
) {
    private class Entry(val binding: String, val revision: String, val session: CiweimaoAuth.PhoneCodeSession, var expires: Long) {
        var nextSendAt = 0L
        var codeRequested = false
        var awaitingProof = false
        var receiptId = ""
        var uncertain = false
        var identity: JSONObject? = null
    }
    private val entries = linkedMapOf<String, Entry>()
    // Resend budget is bound to phone/config, not just the caller's session id.
    private val cooldowns = linkedMapOf<String, Long>()
    private val random = SecureRandom()

    /** Lookup never prepares an identity, consumes a proof, or dispatches a message. */
    @Synchronized
    fun sendStatus(phone: String, config: CiweimaoClientConfig, requestId: String): JSONObject {
        requireCurrent(config.loginRevision)
        require(REQUEST_ID.matches(requestId)) { "短信请求标识无效" }
        prune()
        val binding = binding(CiweimaoAuth.normalizeLatestPhoneNumber(phone), config)
        val match = entries.entries.firstOrNull { (_, entry) ->
            entry.identity == null && entry.revision == config.loginRevision &&
                entry.binding == binding && entry.receiptId == requestId
        } ?: return JSONObject().put("ok", false).put("error", "尚未确认短信发送结果，请稍后重试查询")
        val entry = match.value
        val remaining = waitSeconds(maxOf(entry.nextSendAt, cooldowns[binding] ?: 0L))
        return envelope(match.key).put("ok", !entry.uncertain).put("code_sent", !entry.uncertain)
            .put("retry_after_seconds", remaining).apply {
                if (entry.uncertain) put("send_uncertain", true).put("error", "短信发送未确认，若已收到可直接登录")
            }
    }

    @Synchronized
    fun sendCode(
        phone: String, config: CiweimaoClientConfig, sessionId: String = "",
        proof: GeetestProof? = null, restart: Boolean = false, requestId: String = "",
    ): JSONObject {
        requireCurrent(config.loginRevision)
        require(requestId.isEmpty() || REQUEST_ID.matches(requestId)) { "短信请求标识无效" }
        val normalized = CiweimaoAuth.normalizeLatestPhoneNumber(phone)
        require(config.isLatest) { "手机号短信登录仅支持 2.9.366 协议" }
        prune()
        val binding = binding(normalized, config)
        var existing = if (sessionId.isBlank()) entries.entries.firstOrNull {
            it.value.binding == binding && it.value.revision == config.loginRevision
        } else entries.entries.firstOrNull { it.key == sessionId }
        if (existing == null && (sessionId.isNotBlank() || restart)) throw SmsSessionExpired()
        if (existing != null) {
            val previous = existing.value
            require(previous.binding == binding && previous.revision == config.loginRevision) {
                "登录状态、手机号或协议已变化，请重新获取短信验证码"
            }
            if (requestId.isNotEmpty() && previous.receiptId == requestId && previous.identity == null) {
                return sendStatus(normalized, config, requestId)
            }
            if (restart) {
                require(proof == null && previous.identity != null) { "短信登录状态已变化，请重新获取验证码" }
            }
            if (previous.identity != null) {
                val wait = waitSeconds(maxOf(previous.nextSendAt, cooldowns[binding] ?: 0L))
                // Never return an already authenticated session id to a reloaded page.
                if (!restart || wait > 0) return JSONObject().put("ok", false)
                    .put("activation_pending", true).put("retry_after_seconds", wait)
                    .put("error", "短信已验证但未完成登录，可在原页面继续登录，或放弃后重新发码")
                entries.remove(existing.key)
                existing = null
            }
        }
        val entry: Entry
        val id: String
        if (existing != null) {
            id = existing.key
            entry = existing.value
        } else {
            require(proof == null) { "人机验证不属于当前短信会话" }
            require(entries.size < MAX_SESSIONS) { "待完成短信登录过多，请稍后再试" }
            val wait = waitSeconds(cooldowns[binding] ?: 0L)
            if (wait > 0) return JSONObject().put("ok", false).put("retry_after_seconds", wait)
                .put("error", "请等待短信发送冷却结束")
            entry = Entry(binding, config.loginRevision, prepare(normalized, config), nowMillis() + TTL_MILLIS)
            requireCurrent(config.loginRevision)
            id = ByteArray(24).also(random::nextBytes).joinToString("") { "%02x".format(it.toInt() and 255) }
            entries[id] = entry
        }
        val wait = waitSeconds(maxOf(entry.nextSendAt, cooldowns[binding] ?: 0L))
        if (wait > 0) return envelope(id).put("ok", false).put("retry_after_seconds", wait)
            .put("code_sent", false).put("error", "请等待短信发送冷却结束")
        if (entry.awaitingProof && proof == null) return challenge(id)
        // The prepare call can block while another window changes login or the server stops.
        requireCurrent(config.loginRevision)
        val deadline = nowMillis() + RESEND_MILLIS
        entry.nextSendAt = deadline
        cooldowns[binding] = deadline
        try {
            send(entry.session, config, proof)
            entry.codeRequested = true
            entry.receiptId = requestId
            entry.uncertain = false
            entry.awaitingProof = false
            entry.expires = nowMillis() + TTL_MILLIS
            return envelope(id).put("ok", true).put("code_sent", true)
                .put("retry_after_seconds", waitSeconds(deadline))
        } catch (_: NeedHumanVerificationException) {
            entry.awaitingProof = true
            entry.expires = nowMillis() + TTL_MILLIS
            entry.nextSendAt = 0L
            cooldowns.remove(binding) // explicit rejection: no SMS sent yet
            return challenge(id)
        } catch (error: Exception) {
            entry.awaitingProof = false
            if (error is CiweimaoApiException && error.explicitRejection) {
                return envelope(id).put("ok", false).put("code_sent", false)
                    .put("retry_after_seconds", waitSeconds(deadline))
                    .put("error", if (error.code == "220008") "操作太频繁，请稍后获取短信验证码"
                        else "服务器拒绝发送短信，请核对手机号或稍后重试")
            }
            // A lost response may still mean an SMS was delivered. Keep the
            // same session and cooldown and let the user enter a received code.
            entry.codeRequested = true
            entry.receiptId = requestId
            entry.uncertain = true
            entry.expires = nowMillis() + TTL_MILLIS
            return envelope(id).put("ok", false).put("code_sent", false)
                .put("send_uncertain", true).put("retry_after_seconds", waitSeconds(deadline))
                .put("error", "短信发送未确认；若已收到可直接登录，请勿重复点击发送")
        }
    }

    @Synchronized
    fun login(sessionId: String, phone: String, code: String, config: CiweimaoClientConfig, proof: GeetestProof? = null): JSONObject {
        require(config.isLatest) { "手机号短信登录仅支持 2.9.366 协议" }
        requireCurrent(config.loginRevision)
        require(Regex("[0-9]{4,8}").matches(code)) { "请输入 4–8 位短信验证码" }
        prune()
        val entry = entries[sessionId] ?: throw SmsSessionExpired()
        require(entry.revision == config.loginRevision &&
            entry.binding == binding(CiweimaoAuth.normalizeLatestPhoneNumber(phone), config)) {
            "登录状态、手机号或协议已变化，请重新获取短信验证码"
        }
        require(entry.codeRequested) { "请先获取短信验证码并完成人机验证" }
        entry.identity?.let { return JSONObject(it.toString()) }
        val identity = authenticate(entry.session, code, config, proof)
        // A successful verification may already have consumed the code. An incomplete
        // identity cannot be activated, so retire it without resetting the send budget.
        val readerId = identity.opt("reader_id")
        if ((identity.opt("account") as? String).isNullOrBlank() ||
            (identity.opt("login_token") as? String).isNullOrBlank() ||
            (readerId !is Number && (readerId !is String || readerId.isBlank()))) {
            entries.remove(sessionId)
            throw IllegalArgumentException("短信登录响应不完整，请重新获取验证码")
        }
        entry.identity = JSONObject(identity.toString())
        entry.expires = nowMillis() + TTL_MILLIS
        return JSONObject(identity.toString())
    }

    @Synchronized fun complete(sessionId: String) { entries.remove(sessionId) }
    @Synchronized fun clear() { entries.clear(); cooldowns.clear() }

    private fun challenge(id: String): JSONObject = envelope(id).put("ok", false)
        .put("need_geetest", true).put("code_sent", false)
    private fun envelope(id: String): JSONObject = JSONObject().put("sms_session_id", id)
        .put("expires_in_seconds", waitSeconds(entries.getValue(id).expires))
    private fun waitSeconds(deadline: Long): Long = ((deadline - nowMillis() + 999L) / 1000L).coerceAtLeast(0L)
    private fun prune() {
        val now = nowMillis()
        entries.entries.removeAll { it.value.expires <= now }
        cooldowns.entries.removeAll { it.value <= now }
    }
    private fun binding(phone: String, config: CiweimaoClientConfig): String {
        val parts = listOf(phone, config.appVersion, config.deviceToken, config.channel, config.transportBackend) +
            config.deviceProfile.toSortedMap().flatMap { listOf(it.key, it.value) }
        val text = parts.joinToString("") { "${it.length}:$it" }
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    companion object {
        private val REQUEST_ID = Regex("[A-Za-z0-9_-]{8,128}")
        const val TTL_MILLIS = 10L * 60L * 1000L
        const val RESEND_MILLIS = 60L * 1000L
        const val MAX_SESSIONS = 16
    }
}

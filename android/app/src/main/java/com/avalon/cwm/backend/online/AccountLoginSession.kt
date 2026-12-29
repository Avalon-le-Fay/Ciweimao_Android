package com.avalon.cwm.backend.online

import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/** Official account context retained in memory across password, Geetest and code steps. */
internal class AccountLoginSession {
    private var account = ""
    private var loginToken = ""
    private var toCode = ""
    private val uuid = "android" + UUID.randomUUID().toString()

    @Synchronized
    fun seed(identity: JSONObject) {
        if (account.isNotEmpty()) return
        val name = identity.text("account")
        val token = identity.text("login_token")
        if (name.isNotEmpty() && token.isNotEmpty()) {
            account = name
            loginToken = token
        }
    }

    @Synchronized
    fun common(config: CiweimaoClientConfig, request: (String, Map<String, Any?>) -> JSONObject): Map<String, String> {
        if (account.isEmpty()) {
            val parameters = config.baseParameters().apply {
                put("uuid", uuid)
                put("gender", "1")
                put("channel", config.channel)
                put("oauth_type", "")
                put("oauth_open_id", "")
                put("oauth_union_id", "")
            }
            seed(CiweimaoAuth.extractIdentity(request("signup/auto_reg_v2", parameters)))
            require(account.isNotEmpty() && loginToken.isNotEmpty()) { "预登录响应缺少有效会话" }
        }
        return mapOf("account" to account, "login_token" to loginToken)
    }

    @Synchronized
    fun rememberCode(response: JSONObject) {
        val target = response.optJSONObject("data")?.text("to_code").orEmpty()
        require(target.isNotEmpty() && target.length <= 256) { "验证码响应缺少有效 to_code" }
        toCode = target
    }

    @Synchronized
    fun codeTarget(): String = toCode.ifBlank { throw NeedCodeException("验证码会话不存在，请先获取验证码") }

    @Synchronized
    fun clear() { account = ""; loginToken = ""; toCode = "" }

    private fun JSONObject.text(key: String): String = opt(key).let {
        if (it == null || it == JSONObject.NULL) "" else it.toString().trim()
    }
}

internal fun verificationTarget(name: String, config: CiweimaoClientConfig): Triple<String, String, String> {
    val target = name.trim()
    val identity = if ('@' in target) target else try {
        CiweimaoAuth.normalizeLatestPhoneNumber(target)
    } catch (_: IllegalArgumentException) {
        // Keep incomplete form inputs distinct. Dispatch validates the number.
        target
    }
    return Triple(config.loginRevision, identity, config.appVersion)
}

/** Guard secondary sends across all windows and device profiles for the same login. */
internal class SecondaryCodeSends(private val clock: () -> Long = System::nanoTime) {
    private val sending = mutableSetOf<Triple<String, String, String>>()
    private val deadlines = mutableMapOf<Triple<String, String, String>, Long>()

    fun sendOnce(name: String, config: CiweimaoClientConfig, send: (dispatched: () -> Unit) -> Unit): JSONObject {
        val target = verificationTarget(name, config)
        synchronized(this) {
            val now = clock()
            deadlines.entries.removeAll { it.value - now <= 0 }
            deadlines[target]?.let { until ->
                return JSONObject().put("ok", false).put("error", "请等待验证码发送冷却结束")
                    .put("retry_after_seconds", 1 + (until - now - 1) / 1_000_000_000L)
            }
            require(sending.add(target)) { "验证码正在发送，请稍候" }
        }
        var dispatched = false
        try {
            send { dispatched = true }
            return JSONObject().put("ok", true).put("retry_after_seconds", 60)
        } catch (error: Exception) {
            if (!dispatched) throw error
            if (error is CiweimaoApiException && error.explicitRejection) {
                dispatched = false
                val tip = if (error.code == "220008") "操作太频繁，请等 1-2 分钟再获取验证码"
                    else error.tip.ifBlank { "验证码发送失败" }
                throw CiweimaoException(tip, error)
            }
            return JSONObject().put("ok", false).put("send_uncertain", true).put("retry_after_seconds", 60)
                .put("error", "验证码发送结果未确认，请先查收，稍后再试")
        } finally {
            synchronized(this) {
                if (dispatched) deadlines[target] = clock() + 60_000_000_000L
                sending.remove(target)
            }
        }
    }

    @Synchronized fun retire(revision: String) { deadlines.keys.removeAll { it.first == revision } }
    @Synchronized fun clear() { deadlines.clear() }
}

/** Bounded cache of pending auth sessions; no credentials are written to disk. */
internal object AccountLoginSessions {
    val secondaryCodes = SecondaryCodeSends()
    private class Entry(val session: AccountLoginSession, val revision: String, var used: Long)
    private val entries = linkedMapOf<String, Entry>()
    private const val TTL_MILLIS = 30L * 60L * 1000L

    @Synchronized
    fun get(loginName: String, config: CiweimaoClientConfig): AccountLoginSession {
        val now = System.currentTimeMillis()
        val stale = entries.filterValues { now - it.used > TTL_MILLIS }.keys
        stale.forEach { entries.remove(it)?.session?.clear() }
        val key = key(loginName, config)
        val existing = entries[key]
        if (existing != null) { existing.used = now; return existing.session }
        require(entries.size < 16) { "待完成的账号登录过多，请稍后再试" }
        return AccountLoginSession().also { entries[key] = Entry(it, config.loginRevision, now) }
    }

    // A new backend can overlap shutdown of the previous one. Only retire
    // entries created by the revision that has actually ended.
    @Synchronized
    fun retire(revision: String) {
        secondaryCodes.retire(revision)
        entries.entries.removeAll { it.value.revision == revision }
    }

    @Synchronized
    fun remove(loginName: String, config: CiweimaoClientConfig) {
        entries.remove(key(loginName, config))?.session?.clear()
    }

    @Synchronized
    fun clear() {
        entries.values.forEach { it.session.clear() }
        entries.clear()
        secondaryCodes.clear()
    }

    private fun key(name: String, config: CiweimaoClientConfig): String {
        val parts = listOf(name, config.loginRevision, config.appVersion, config.deviceToken, config.transportBackend) +
            config.deviceProfile.toSortedMap().flatMap { listOf(it.key, it.value) }
        val canonical = parts.joinToString("") { it.length.toString() + ":" + it }
        return MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

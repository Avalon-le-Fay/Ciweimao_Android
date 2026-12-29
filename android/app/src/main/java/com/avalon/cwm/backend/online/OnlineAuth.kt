package com.avalon.cwm.backend.online

import org.json.JSONObject
import java.util.UUID

/** Authentication flows shared by the legacy and exact 2.9.366 protocols. */
object CiweimaoAuth {
    internal data class PhoneCodeSession(
        val phoneNumber: String,
        val account: String,
        val loginToken: String,
        val uuid: String,
        val sentAtMillis: Long,
    ) {
        override fun toString(): String = "PhoneCodeSession(<redacted>)"
    }

    internal fun normalizeLatestPhoneNumber(value: String): String {
        val compact = value.trim().replace(Regex("""\s+"""), "")
        val pair = Regex("""^([1-9]\d{0,5})-(\d{4,15})$""").matchEntire(compact)
        if (pair != null) {
            val area = pair.groupValues[1]
            val number = pair.groupValues[2]
            require(area != "1" || Regex("""^1\d{10}$""").matches(number)) { "请输入大陆11位手机号" }
            return "$area-$number"
        }
        val national = when {
            Regex("""^1\d{10}$""").matches(compact) -> compact
            Regex("""^\+861\d{10}$""").matches(compact) -> compact.substring(3)
            Regex("""^861\d{10}$""").matches(compact) -> compact.substring(2)
            else -> throw IllegalArgumentException("请选择国家/地区并输入本地手机号")
        }
        return "1-$national"
    }

    fun guest(
        config: CiweimaoClientConfig = CiweimaoClientConfig(),
        uuid: String = if (config.isLatest) {
            "android${UUID.randomUUID()}"
        } else {
            "android${UUID.randomUUID().toString().replace("-", "")}"
        },
    ): JSONObject {
        val parameters = config.baseParameters().apply {
            put("oauth_union_id", "")
            put("gender", "1")
            put("oauth_open_id", "")
            put("channel", config.channel)
            put("oauth_type", "")
            put("uuid", uuid)
        }
        val response = CiweimaoTransport(config)
            .request("signup/auto_reg_v2", parameters, method = "POST")
        return extractIdentity(response).put("uuid", uuid)
    }

    fun needVerifyCode(
        loginName: String,
        config: CiweimaoClientConfig = CiweimaoClientConfig(),
    ): Boolean = accountLogin(config, loginName).needVerifyCode(loginName)

    /**
     * Official 366 ForgotPassActivity step 1 (GetSMSTask, request 78).
     *
     * GetSMSTask computes hashvalue = MD5(Base64(AES(account + timestamp))) over the
     * *session* account, never over the typed email/phone. Verified against the
     * official 2.9.366 capture: account=书客8366014, timestamp=1789338043283,
     * hashvalue=3c8a5ab56180ee9adb481fe26aecd934.
     *
     * The reset flow therefore starts from a transient pre-login identity
     * (signup/auto_reg_v2). The server resolves the typed email/phone to the bound
     * account itself and returns that account's identity on step 2.
     */
    fun sendPasswordResetCode(
        loginName: String,
        config: CiweimaoClientConfig,
        requireCurrent: (String) -> Unit,
    ): JSONObject {
        val name = loginName.trim()
        require(name.isNotBlank()) { "请填写手机号或邮箱" }
        require(config.isLatest) { "忘记密码仅支持 2.9.366 协议" }
        if (!name.contains("@")) normalizeLatestPhoneNumber(name)
        return PasswordResetSessions.sendOnce(name, config) {
            sendResetCode(name, config, requireCurrent)
        }
    }

    private fun sendResetCode(
        name: String, config: CiweimaoClientConfig, requireCurrent: (String) -> Unit,
    ): JSONObject {
        val session = passwordResetSession(name, config, requireCurrent)
        val timestamp = System.currentTimeMillis()
        val params = config.baseParameters().apply {
            put("account", session.account)
            put("login_token", session.loginToken)
            put("verify_type", "2")
            put("timestamp", timestamp.toString())
            put("hashvalue", LatestLoginCrypto.verificationHash(session.account, timestamp))
            if (name.contains("@")) put("email", name) else put("phone_num", normalizeLatestPhoneNumber(name))
        }
        requireCurrent(config.loginRevision)
        return PasswordResetSessions.dispatch(name, config) {
            postLatest("signup/send_verify_code", params, config).also { requireCurrent(config.loginRevision) }
        }
    }

    /** One transient pre-login identity shared by send-code and modify-password. */
    internal data class PasswordResetSession(
        val loginName: String,
        val account: String,
        val loginToken: String,
    ) {
        override fun toString(): String = "PasswordResetSession(<redacted>)"
    }

    private fun passwordResetSession(
        loginName: String,
        config: CiweimaoClientConfig,
        requireCurrent: (String) -> Unit,
    ): PasswordResetSession = PasswordResetSessions.get(loginName, config, requireCurrent) {
        val identity = guest(config.copy(retries = 1), "android" + UUID.randomUUID())
        PasswordResetSession(
            loginName = loginName,
            account = identity.getString("account").trim(),
            loginToken = identity.getString("login_token").trim(),
        )
    }

    private fun postLatest(
        path: String,
        parameters: Map<String, Any?>,
        config: CiweimaoClientConfig,
    ): JSONObject = CiweimaoTransport(config).request(path, parameters, method = "POST", retries = 1)

    /** The change can succeed even if the response cannot be used to log in. */
    internal fun modifyPassword(
        loginName: String, verifyCode: String, newPassword: String, config: CiweimaoClientConfig,
    ): PasswordChange {
        val name = loginName.trim()
        require(name.isNotBlank() && verifyCode.isNotBlank() && newPassword.isNotEmpty()) { "请填写完整的改密信息" }
        require(newPassword.length in 6..15) { "密码需为 6-15 位" }
        require(config.isLatest) { "忘记密码仅支持 2.9.366 协议" }
        // Official 366 carries account + login_token on signup/modify_passwd and no
        // verify_type/hashvalue. The identity must be the same one that sent the
        // code, otherwise the server rejects the pairing.
        // Reuse the exact identity that sent the code. Creating a fresh guest here
        // would silently desynchronise the account from the issued verify code.
        val params = config.baseParameters().apply {
            put("ver_code", verifyCode.trim())
            put("passwd", newPassword)
            if (name.contains("@")) put("email", name) else put("phone_num", normalizeLatestPhoneNumber(name))
        }
        return PasswordResetSessions.modify(name, config) { session ->
            params["account"] = session.account
            params["login_token"] = session.loginToken
            postLatest("signup/modify_passwd", params, config)
        }
    }

    /** Account/password secondary verification for both protocol versions. */
    fun sendCode(
        loginName: String,
        config: CiweimaoClientConfig,
        requireCurrent: (String) -> Unit,
    ) = accountLogin(config, loginName).sendCode(loginName, requireCurrent)

    internal fun seedAccountLogin(loginName: String, config: CiweimaoClientConfig, identity: JSONObject) {
        if (config.isLatest && identity.optString("app_version") == config.appVersion) {
            AccountLoginSessions.get(loginName, config).seed(identity)
        }
    }

    private fun accountLogin(config: CiweimaoClientConfig, loginName: String): AccountPasswordLogin {
        val transport = CiweimaoTransport(config)
        return AccountPasswordLogin(config, { path, parameters ->
            transport.request(path, parameters, method = "POST", retries = 1)
        }, session = if (config.isLatest) AccountLoginSessions.get(loginName, config) else AccountLoginSession())
    }

    internal fun preparePhoneCodeLogin(
        loginName: String,
        config: CiweimaoClientConfig,
    ): PhoneCodeSession {
        require(config.isLatest) { "手机号短信登录仅支持 2.9.366 协议" }
        val phoneNumber = normalizeLatestPhoneNumber(loginName)
        val uuid = "android${UUID.randomUUID()}"
        // This transient identity never replaces the saved/active account.
        val identity = guest(config.copy(retries = 1), uuid)
        return PhoneCodeSession(phoneNumber, identity.getString("account"),
            identity.getString("login_token"), uuid, 0L)
    }

    internal fun sendPhoneCode(
        session: PhoneCodeSession,
        config: CiweimaoClientConfig,
        proof: GeetestProof? = null,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        require(config.isLatest) { "手机号短信登录仅支持 2.9.366 协议" }
        // GetSMSTask: MD5(trim(AndroidBase64(AES(account + timestamp)))).
        // A random hex string is not an equivalent verification hash.
        val parameters = buildPhoneCodeSendParameters(session, config,
            LatestLoginCrypto.verificationHash(session.account, nowMillis), nowMillis)
        proof?.let { parameters.putAll(it.fields()) }
        requestVerificationCode(parameters, config)
    }

    internal fun buildPhoneCodeSendParameters(
        session: PhoneCodeSession,
        config: CiweimaoClientConfig,
        hashValue: String,
        nowMillis: Long,
    ): LinkedHashMap<String, Any?> = linkedMapOf(
        "account" to session.account,
        "app_version" to config.appVersion,
        "device_token" to config.deviceToken,
        "hashvalue" to hashValue,
        "login_name" to session.phoneNumber,
        "login_token" to session.loginToken,
        "phone_num" to "",
        "timestamp" to nowMillis.toString(),
        "verify_type" to "6",
    )

    private fun requestVerificationCode(
        parameters: Map<String, Any?>,
        config: CiweimaoClientConfig,
    ) {
        try {
            CiweimaoTransport(config).request(
                "signup/send_verify_code",
                parameters,
                method = "POST",
                retries = 1,
            )
        } catch (error: CiweimaoApiException) {
            if (error.code == "310017") throw NeedHumanVerificationException()
            // Preserve explicit business rejection versus delivery uncertainty.
            // PhoneSmsSessions handles rate limiting without replaying the SMS.
            throw error
        }
    }

    fun passwordLogin(
        loginName: String,
        password: String,
        verifyCode: String = "",
        config: CiweimaoClientConfig = CiweimaoClientConfig(),
        proof: GeetestProof? = null,
    ): JSONObject = accountLogin(config, loginName).login(loginName, password, verifyCode, proof)

    /** Exact official 2.9.366 SMS login_v2 shape using the send-code session. */
    internal fun phoneCodeLogin(
        session: PhoneCodeSession,
        verifyCode: String,
        config: CiweimaoClientConfig,
        proof: GeetestProof? = null,
    ): JSONObject {
        require(config.isLatest) { "phoneCodeLogin 仅支持 2.9.366" }
        require(Regex("[0-9]{4,8}").matches(verifyCode)) { "请输入 4–8 位短信验证码" }
        return try {
            extractIdentity(
                CiweimaoTransport(config).request(
                    "signup/login_v2",
                    buildPhoneCodeLoginParameters(session, verifyCode, config).apply {
                        proof?.let { putAll(it.fields()) }
                    },
                    method = "POST",
                    retries = 1,
                ),
            )
        } catch (error: CiweimaoApiException) {
            if (error.code == "310017") throw NeedHumanVerificationException()
            throw error
        }
    }

    internal fun buildPhoneCodeLoginParameters(
        session: PhoneCodeSession,
        verifyCode: String,
        config: CiweimaoClientConfig,
    ): LinkedHashMap<String, Any?> = linkedMapOf(
        "account" to session.account,
        "app_version" to config.appVersion,
        "channel" to config.channel,
        "device_token" to config.deviceToken,
        "login_token" to session.loginToken,
        "phone_num" to session.phoneNumber,
        "uuid" to session.uuid,
        "ver_code" to verifyCode,
    )

    fun codeLogin(
        loginName: String,
        verifyCode: String,
        password: String = "",
        config: CiweimaoClientConfig = CiweimaoClientConfig(),
        proof: GeetestProof? = null,
    ): JSONObject {
        return accountLogin(config, loginName).loginWithCode(loginName, password, verifyCode, proof)
    }

    internal fun extractIdentity(response: JSONObject): JSONObject {
        val data = response.getJSONObject("data")
        val reader = data.optJSONObject("reader_info")
            ?: response.optJSONObject("reader_info")
            ?: throw IllegalArgumentException("改密响应缺少 reader_info")
        val account = reader.optString("account").trim()
            .ifBlank { reader.optString("user_code").trim() }
            .ifBlank { data.optString("user_code").trim() }
            .ifBlank { throw IllegalArgumentException("改密响应缺少账号标识") }
        val token = data.optString("login_token").trim()
            .ifBlank { response.optString("login_token").trim() }
            .ifBlank { throw IllegalArgumentException("改密响应缺少 login_token") }
        return JSONObject()
            .put("account", account)
            .put("login_token", token)
            .put("reader_name", reader.optString("reader_name"))
            .put("reader_id", reader.opt("reader_id") ?: JSONObject.NULL)
            .put("shelf_id", reader.opt("shelf_id") ?: JSONObject.NULL)
    }
}


internal sealed class PasswordChange {
    object Unconfirmed : PasswordChange()
    class Changed(val identity: JSONObject?) : PasswordChange()
}

internal class ResetSendUnconfirmed(cause: Exception) :
    CiweimaoException("发送结果未确认，请先检查验证码，稍后再试", cause)

/** One reset per login revision, name and app version. Never rotate the pre-login
 * account just because a device-profile field changed between the two steps. */
internal object PasswordResetSessions {
    private class Entry(val session: CiweimaoAuth.PasswordResetSession, var used: Long, var submitting: Boolean = false)

    private val entries = linkedMapOf<Triple<String, String, String>, Entry>()
    private const val TTL_MILLIS = 30L * 60L * 1000L
    private val sending = mutableSetOf<Triple<String, String, String>>()
    private const val MAX_ENTRIES = 16
    private val nextSend = mutableMapOf<Triple<String, String, String>, Long>()

    // Only a dispatched request can start the cooldown. Transport and device
    // settings do not change the target or create a new reset session.
    fun dispatch(name: String, config: CiweimaoClientConfig, send: () -> Unit): JSONObject {
        val id = key(name, config)
        val failure = try {
            send()
            null
        } catch (error: Exception) {
            if (error is CiweimaoApiException && error.explicitRejection) throw error
            error
        }
        synchronized(this) { nextSend[id] = System.nanoTime() + 60_000_000_000L }
        if (failure != null) throw ResetSendUnconfirmed(failure)
        return JSONObject().put("ok", true)
    }

    fun sendOnce(name: String, config: CiweimaoClientConfig, send: () -> JSONObject): JSONObject {
        val id = key(name, config)
        synchronized(this) {
            require(entries[id]?.submitting != true) { "正在提交密码修改，请稍候" }
            val now = System.nanoTime()
            nextSend.entries.removeAll { it.value - now <= 0 }
            nextSend[id]?.let { until ->
                return JSONObject().put("ok", false).put("error", "请等待验证码发送冷却结束")
                    .put("retry_after_seconds", 1 + (until - now - 1) / 1_000_000_000L)
            }
            require(sending.add(id)) { "验证码正在发送，请稍候" }
        }
        return try {
            send()
        } finally {
            synchronized(this) { sending.remove(id) }
        }
    }

    private fun key(name: String, config: CiweimaoClientConfig): Triple<String, String, String> {
        val target = name.trim()
        val identity = if ('@' in target) target else try {
            CiweimaoAuth.normalizeLatestPhoneNumber(target)
        } catch (_: IllegalArgumentException) {
            // Keep incomplete form inputs distinct. Dispatch validates the number.
            target
        }
        return Triple(config.loginRevision, identity, config.appVersion)
    }

    @Synchronized
    fun get(
        loginName: String,
        config: CiweimaoClientConfig,
        requireCurrent: (String) -> Unit,
        create: () -> CiweimaoAuth.PasswordResetSession,
    ): CiweimaoAuth.PasswordResetSession {
        // Only an authoritative current revision can retire old forms. A late request
        // must never evict a newer form or erase an outstanding change receipt.
        requireCurrent(config.loginRevision)
        val now = System.currentTimeMillis()
        entries.entries.removeAll { (id, entry) ->
            !entry.submitting && (id.first != config.loginRevision || now - entry.used > TTL_MILLIS)
        }
        val key = key(loginName, config)
        entries[key]?.let {
            check(!it.submitting) { "正在提交密码修改，请稍候" }
            it.used = now
            return it.session
        }
        require(entries.size < MAX_ENTRIES) { "待完成的密码重置过多，请稍后再试" }
        val session = create()
        requireCurrent(config.loginRevision)
        require(session.account.isNotBlank() && session.loginToken.isNotBlank()) {
            "预登录响应缺少有效会话，请稍后重试"
        }
        entries[key] = Entry(session, System.currentTimeMillis())
        return session
    }

    fun modify(
        name: String, config: CiweimaoClientConfig,
        dispatch: (CiweimaoAuth.PasswordResetSession) -> JSONObject,
    ): PasswordChange {
        val key = key(name, config)
        val entry = synchronized(this) {
            require(key !in sending) { "验证码正在发送，请稍候再提交" }
            val current = entries[key]
            require(current != null && System.currentTimeMillis() - current.used <= TTL_MILLIS) {
                "验证码会话已过期，请重新获取验证码"
            }
            require(!current.submitting) { "正在提交密码修改，请勿重复操作" }
            current.submitting = true
            current
        }
        var rejected = false
        try {
            val response = try {
                dispatch(entry.session)
            } catch (error: CiweimaoApiException) {
                // The transport also uses this exception for a missing business code.
                if (!error.explicitRejection) return PasswordChange.Unconfirmed
                rejected = true
                throw error
            } catch (_: Exception) {
                return PasswordChange.Unconfirmed
            }
            if (response.optString("code") != CIWEIMAO_OK_CODE) return PasswordChange.Unconfirmed
            // Missing login metadata cannot undo a confirmed password change.
            val identity = try { CiweimaoAuth.extractIdentity(response) } catch (_: Exception) { null }
            return PasswordChange.Changed(identity)
        } finally {
            synchronized(this) {
                if (rejected) entry.submitting = false
                else if (entries[key] === entry) entries.remove(key)
            }
        }
    }

    @Synchronized fun clear() { entries.clear(); nextSend.clear() }
}

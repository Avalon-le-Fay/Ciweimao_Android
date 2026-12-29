package com.avalon.cwm.backend.server

import com.avalon.cwm.backend.BackendRuntime
import com.avalon.cwm.backend.core.ChapterSelection
import com.avalon.cwm.backend.online.CIWEIMAO_APP_VERSION
import com.avalon.cwm.backend.online.CIWEIMAO_LATEST_VERSION
import com.avalon.cwm.backend.online.CIWEIMAO_TRANSPORT_OFFICIAL_NATIVE
import com.avalon.cwm.backend.online.CIWEIMAO_TRANSPORT_OKHTTP
import com.avalon.cwm.backend.online.AccountLoginSessions
import com.avalon.cwm.backend.online.PhoneSmsSessions
import com.avalon.cwm.backend.online.PasswordChange
import com.avalon.cwm.backend.online.ResetSendUnconfirmed
import com.avalon.cwm.backend.online.CiweimaoAuth
import com.avalon.cwm.backend.online.CiweimaoClient
import com.avalon.cwm.backend.online.getToc
import com.avalon.cwm.backend.online.CiweimaoClientConfig
import com.avalon.cwm.backend.online.CiweimaoAuthException
import com.avalon.cwm.backend.online.NeedHumanVerificationException
import com.avalon.cwm.backend.online.GeetestRegistration
import com.avalon.cwm.backend.online.GeetestSessions
import com.avalon.cwm.backend.online.NeedCodeException
import com.avalon.cwm.backend.online.OnlineAccountRepository
import com.avalon.cwm.backend.online.OnlineDownloadRequest
import com.avalon.cwm.backend.online.applyChapterPermissions
import com.avalon.cwm.backend.online.latest.OfficialNativeEnvironment
import com.avalon.cwm.backend.online.stableOnlineError
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject

internal class OnlineRoutes(
    private val runtime: BackendRuntime,
) : RouteModule {
    private val geetestSessions = GeetestSessions(GeetestRegistration::load)
    private val phoneSmsSessions = PhoneSmsSessions(requireCurrent = runtime.accounts::requireCurrent)
    private val phoneGeetestSessions = GeetestSessions(register = { binding, config ->
        GeetestRegistration.load(binding.substringAfterLast('|'), config)
    })

    override fun handle(
        session: NanoHTTPD.IHTTPSession,
        path: String,
    ): NanoHTTPD.Response = when (path) {
        "/api/online/status" -> status()
        "/api/online/guest" -> guest(session)
        "/api/online/password_login" -> passwordLogin(session)
        "/api/online/send_code" -> sendCode(session)
        "/api/online/password_reset/send_code" -> passwordResetSendCode(session)
        "/api/online/password_reset/modify" -> passwordResetModify(session)
        "/api/online/code_login" -> codeLogin(session) // legacy password secondary-code route
        "/api/online/phone/areas" -> phoneAreas(session)
        "/api/online/phone/send_code" -> sendPhoneCode(session)
        "/api/online/phone/send_status" -> sendPhoneCode(session, lookupOnly = true)
        "/api/online/phone/login" -> phoneCodeLogin(session)
        "/api/online/login" -> tokenLogin(session)
        "/api/online/logout" -> logout(session)
        "/api/online/shelf" -> shelf()
        "/api/online/chapter_selection" -> chapterSelection(session)
        "/api/online/download" -> download(session)
        "/api/online/download/verify" -> submitDownloadVerification(session)
        "/api/online/progress" -> HttpSupport.json(runtime.onlineTasks.progressSnapshot())
        "/api/online/tasks" -> HttpSupport.json(runtime.onlineTasks.tasksSnapshot())
        "/api/online/tasks/clear" -> clearTasks(session)
        else -> HttpSupport.error("接口不存在", NanoHTTPD.Response.Status.NOT_FOUND)
    }

    private fun status(): NanoHTTPD.Response {
        val (revision, account) = runtime.accounts.snapshot()
        val name = account.optString("account")
        val token = account.optString("login_token")
        val appVersion = account.optString("app_version").ifBlank { CIWEIMAO_APP_VERSION }
        val device = runtime.accounts.accountDeviceContext(account)
        var loggedIn = name.isNotBlank() && token.isNotBlank()
        var info: Any = JSONObject.NULL
        var statusClient: CiweimaoClient? = null
        if (loggedIn && appVersion != CIWEIMAO_LATEST_VERSION) {
            // Legacy settings must not strand the user on a retry-only screen.
            loggedIn = false
            info = JSONObject().put("error", "保存的协议版本已不受支持，请重新登录")
        } else if (loggedIn) {
            try {
                statusClient = authClient(name, token, account, device.profile)
                info = statusClient.checkLogin()
                if (!matchesSavedReader(account.optionalString("reader_id"), info.optionalString("reader_id"))) {
                    loggedIn = false
                    info = JSONObject().put("error", "账号信息与已保存的登录不一致，请重新登录")
                }
            } catch (error: Throwable) {
                loggedIn = false
                info = JSONObject()
                    .put("error", stableOnlineError(error))
                    .put(
                        "temporary",
                        error !is CiweimaoAuthException,
                    )
            }
        }
        val requestedTransport = account.optString("transport_backend")
            .ifBlank { OnlineAccountRepository.defaultTransport(appVersion) }
        // Report the actual status request, including failures during native initialization.
        val actual = statusClient?.lastTransport
        val fallbackNote = if (
            requestedTransport == CIWEIMAO_TRANSPORT_OFFICIAL_NATIVE &&
            appVersion == CIWEIMAO_LATEST_VERSION
        ) {
            OfficialNativeEnvironment.unavailableReason()
                ?: "原生传输加载或初始化失败，已使用 OkHttp".takeIf { actual == CIWEIMAO_TRANSPORT_OKHTTP }
        } else {
            null
        }
        runtime.accounts.requireCurrent(revision)
        return HttpSupport.json(
            JSONObject()
                .put("login_revision", revision)
                .put("logged_in", loggedIn)
                .put("account", name)
                .put("app_version", appVersion)
                .put("device_mode", device.mode)
                .put("device_label", device.label)
                .put("transport_preference", requestedTransport)
                .put("transport_backend", actual ?: if (fallbackNote != null) CIWEIMAO_TRANSPORT_OKHTTP else requestedTransport)
                .put("transport_note", fallbackNote.orEmpty())
                .put("info", info),
        )
    }

    private fun loginPayload(session: NanoHTTPD.IHTTPSession): JSONObject {
        require(session.method == NanoHTTPD.Method.POST) { "请使用 POST" }
        val payload = HttpSupport.requestJson(session)
        runtime.accounts.requireCurrent(payload.optString("login_revision"))
        return payload
    }

    private fun guest(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val payload = loginPayload(session)
        val attempt = runtime.accounts.beginLogin(payload.getString("login_revision"))
        val version = appVersion(payload)
        return authResponse {
            val device = runtime.accounts.normaliseDeviceContext(payload)
            val identity = CiweimaoAuth.guest(authConfig(payload, version, device))
            activate(attempt, identity, version, device, payload)
        }
    }

    private fun passwordLogin(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val payload = loginPayload(session)
        val attempt = runtime.accounts.beginLogin(payload.getString("login_revision"))
        val loginName = payload.optString("login_name").trim()
        val password = payload.optString("password")
        val verifyCode = payload.optString("ver_code").trim()
        if (loginName.isEmpty() || password.isEmpty()) {
            return HttpSupport.error("账号和密码不能为空")
        }
        val version = appVersion(payload)
        return try {
            val device = runtime.accounts.normaliseDeviceContext(payload)
            val loginConfig = authConfig(payload, version, device)
            CiweimaoAuth.seedAccountLogin(loginName, loginConfig, runtime.accounts.load())
            val identity = CiweimaoAuth.passwordLogin(
                loginName = loginName,
                password = password,
                verifyCode = verifyCode,
                config = loginConfig,
                proof = geetestSessions.consume(loginName, loginConfig, payload.optJSONObject("geetest")),
            )
            val result = activate(attempt, identity, version, device, payload)
            AccountLoginSessions.remove(loginName, loginConfig)
            HttpSupport.json(result)
        } catch (_: NeedHumanVerificationException) {
            humanVerification(payload, loginName)
        } catch (error: NeedCodeException) {
            HttpSupport.json(
                JSONObject()
                    .put("ok", false)
                    .put("need_code", true)
                    .put("code_sent", error.codeSent)
                    .put("error", error.message),
            )
        } catch (error: Throwable) {
            HttpSupport.error(stableOnlineError(error))
        }
    }

    private fun passwordResetSendCode(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response = authResponse {
        val payload = loginPayload(session)
        val loginName = payload.optString("login_name").trim()
        val device = runtime.accounts.normaliseDeviceContext(payload)
        CiweimaoAuth.sendPasswordResetCode(
            loginName, authConfig(payload, appVersion(payload), device), runtime.accounts::requireCurrent,
        )
    }

    private fun passwordResetModify(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response = authResponse {
        val payload = loginPayload(session)
        val attempt = runtime.accounts.beginLogin(payload.getString("login_revision"))
        val loginName = payload.optString("login_name").trim()
        val code = payload.optString("ver_code").trim()
        val password = payload.optString("new_password")
        require(password == payload.optString("confirm_password")) { "两次输入密码不一致" }
        val version = appVersion(payload)
        val device = runtime.accounts.normaliseDeviceContext(payload)
        val result = CiweimaoAuth.modifyPassword(
            loginName, code, password, authConfig(payload, version, device),
        )
        passwordChangeResponse(result) { identity -> activate(attempt, identity, version, device, payload) }
    }

    private fun sendCode(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val payload = loginPayload(session)
        val loginName = payload.optString("login_name").trim()
        if (loginName.isEmpty()) return HttpSupport.error("请填写手机号/邮箱")
        val version = appVersion(payload)
        return accountAuthResponse(payload, loginName) {
            val device = runtime.accounts.normaliseDeviceContext(payload)
            val loginConfig = authConfig(payload, version, device)
            CiweimaoAuth.seedAccountLogin(loginName, loginConfig, runtime.accounts.load())
            CiweimaoAuth.sendCode(loginName, loginConfig, runtime.accounts::requireCurrent)
            JSONObject().put("ok", true)
        }
    }

    private fun codeLogin(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val payload = loginPayload(session)
        val attempt = runtime.accounts.beginLogin(payload.getString("login_revision"))
        val loginName = payload.optString("login_name").trim()
        val verifyCode = payload.optString("ver_code").trim()
        val password = payload.optString("password")
        if (loginName.isEmpty() || verifyCode.isEmpty()) {
            return HttpSupport.error("请填写账号和验证码")
        }
        val version = appVersion(payload)
        if (version == CIWEIMAO_LATEST_VERSION && password.isEmpty()) {
            return HttpSupport.error("请填写密码，验证码页与密码页使用同一账号认证流程")
        }
        return accountAuthResponse(payload, loginName) {
            val device = runtime.accounts.normaliseDeviceContext(payload)
            val loginConfig = authConfig(payload, version, device)
            CiweimaoAuth.seedAccountLogin(loginName, loginConfig, runtime.accounts.load())
            val identity = CiweimaoAuth.codeLogin(
                loginName = loginName,
                verifyCode = verifyCode,
                password = password,
                config = loginConfig,
                proof = geetestSessions.consume(loginName, loginConfig, payload.optJSONObject("geetest")),
            )
            val result = activate(attempt, identity, version, device, payload)
            AccountLoginSessions.remove(loginName, loginConfig)
            result
        }
    }

    private fun phoneAreas(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response = authResponse {
        require(session.method == NanoHTTPD.Method.POST) { "请使用 POST" }
        val payload = HttpSupport.requestJson(session)
        val device = runtime.accounts.normaliseDeviceContext(payload)
        val config = authConfig(payload, appVersion(payload), device)
        require(config.isLatest) { "区号列表需要 2.9.366 协议" }
        val client = CiweimaoClient(com.avalon.cwm.backend.online.latest.LatestProtocol.DEFAULT_ACCOUNT, "", config)
        val response = client.call("setting/get_mobile_area", method = "POST")
        val data = response.optJSONObject("data") ?: response
        val list = data.optJSONArray("mobile_area_list") ?: throw IllegalStateException("区号列表响应缺少 mobile_area_list")
        JSONObject().put("ok", true).put("areas", list)
    }

    private fun phoneBinding(action: String, id: String, phone: String): String =
        "sms|$action|$id|${CiweimaoAuth.normalizeLatestPhoneNumber(phone)}"

    private fun sendPhoneCode(session: NanoHTTPD.IHTTPSession, lookupOnly: Boolean = false): NanoHTTPD.Response = authResponse {
        val payload = loginPayload(session)
        require(payload.optBoolean("consent", false)) { "请先确认手机号登录协议" }
        val phone = CiweimaoAuth.normalizeLatestPhoneNumber(payload.optString("phone_number"))
        val version = appVersion(payload)
        val device = runtime.accounts.normaliseDeviceContext(payload)
        val config = authConfig(payload, version, device)
        val id = payload.optString("sms_session_id")
        val requestId = payload.optString("sms_request_id")
        if (lookupOnly) return@authResponse phoneSmsSessions.sendStatus(phone, config, requestId)
        val proof = phoneGeetestSessions.consume(phoneBinding("send", id, phone), config, payload.optJSONObject("geetest"))
        val result = phoneSmsSessions.sendCode(
            phone, config, id, proof, restart = payload.opt("restart_sms") == true, requestId = requestId,
        )
        if (result.optBoolean("need_geetest")) {
            val pendingId = result.getString("sms_session_id")
            result.put("geetest", phoneGeetestSessions.begin(phoneBinding("send", pendingId, phone), config))
                .put("error", "请完成人机验证后发送短信")
        }
        result
    }

    private fun phoneCodeLogin(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response = authResponse {
        val payload = loginPayload(session)
        val attempt = runtime.accounts.beginLogin(payload.getString("login_revision"))
        require(payload.optBoolean("consent", false)) { "请先确认手机号登录协议" }
        val phone = CiweimaoAuth.normalizeLatestPhoneNumber(payload.optString("phone_number"))
        val version = appVersion(payload)
        val device = runtime.accounts.normaliseDeviceContext(payload)
        val config = authConfig(payload, version, device)
        val id = payload.optString("sms_session_id").trim()
        require(id.isNotEmpty()) { "请先获取短信验证码" }
        try {
            val proof = phoneGeetestSessions.consume(phoneBinding("login", id, phone), config, payload.optJSONObject("geetest"))
            val identity = phoneSmsSessions.login(id, phone, payload.optString("ver_code").trim(), config, proof)
            val result = activate(attempt, identity, version, device, payload)
            phoneSmsSessions.complete(id) // only after vault activation succeeds
            result
        } catch (_: NeedHumanVerificationException) {
            JSONObject().put("ok", false).put("need_geetest", true).put("sms_session_id", id)
                .put("geetest", phoneGeetestSessions.begin(phoneBinding("login", id, phone), config))
                .put("error", "请完成人机验证后短信登录")
        }
    }

    private fun tokenLogin(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val payload = loginPayload(session)
        val attempt = runtime.accounts.beginLogin(payload.getString("login_revision"))
        val account = payload.optString("account").trim()
        val token = payload.optString("login_token").trim()
        if (account.isEmpty() || token.isEmpty()) {
            return HttpSupport.error("account 和 login_token 不能为空")
        }
        val version = appVersion(payload)
        return authResponse {
            val device = runtime.accounts.normaliseDeviceContext(payload)
            val client = authClient(account, token, payload, device.profile)
            val info = client.checkLogin()
            val identity = JSONObject()
                .put("account", account)
                .put("login_token", token)
                .put("reader_id", payload.optString("reader_id"))
                .put("shelf_id", payload.optString("shelf_id"))
            activate(attempt, identity, version, device, payload, info)
        }
    }

    private fun activate(
        attempt: OnlineAccountRepository.Attempt,
        identity: JSONObject,
        version: String,
        device: OnlineAccountRepository.DeviceContext,
        payload: JSONObject,
        checkedInfo: JSONObject? = null,
    ): JSONObject {
        val account = identity.requiredString("account")
        val token = identity.requiredString("login_token")
        val readerId = checkedInfo?.optionalString("reader_id").orEmpty()
            .ifBlank { identity.optionalString("reader_id") }
        if (version == CIWEIMAO_LATEST_VERSION && readerId.isBlank()) {
            throw IllegalArgumentException("2.9.366 登录响应缺少 reader_id")
        }
        val transport = payload.optString("transport_backend")
            .ifBlank { OnlineAccountRepository.defaultTransport(version) }
        val deviceToken = payload.optString("device_token")
            .ifBlank { com.avalon.cwm.backend.online.CIWEIMAO_DEVICE_TOKEN }
        val transient = CiweimaoClient(
            account,
            token,
            runtime.accounts.authConfig(
                appVersion = version,
                profile = device.profile,
                readerId = readerId,
                shelfId = identity.optionalString("shelf_id"),
                deviceToken = deviceToken,
                transportBackend = transport,
            ),
        )
        val info = checkedInfo ?: transient.checkLogin()
        val verifiedReader = info.optionalString("reader_id")
        require(verifiedReader.isNotBlank() && readerId == verifiedReader) { "账号信息与登录结果不一致，请重新登录" }
        var shelfId = identity.optionalString("shelf_id")
        if (version == CIWEIMAO_LATEST_VERSION && shelfId.isBlank()) {
            val shelves = transient.getShelfList()
            shelfId = (0 until shelves.length())
                .asSequence()
                .mapNotNull { index ->
                    shelves.optJSONObject(index)?.optionalString("shelf_id")
                }
                .firstOrNull(String::isNotBlank)
                .orEmpty()
            if (shelfId.isBlank()) {
                throw IllegalArgumentException("登录成功，但未能取得 shelf_id")
            }
        }
        val revision = runtime.accounts.save(
            attempt = attempt,
            account = account,
            loginToken = token,
            appVersion = version,
            deviceContext = device,
            readerId = readerId,
            shelfId = shelfId,
            deviceToken = deviceToken,
            transportBackend = transport,
        )
        runtime.onlineTasks.loginChanged()
        return JSONObject().put("ok", true).put("login_revision", revision).put("info", info)
    }

    private fun logout(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        require(session.method == NanoHTTPD.Method.POST) { "请使用 POST" }
        val revision = runtime.accounts.logout(HttpSupport.requestJson(session).optString("login_revision"))
        runtime.onlineTasks.loginChanged()
        geetestSessions.clear()
        phoneGeetestSessions.clear()
        phoneSmsSessions.clear()
        return HttpSupport.json(JSONObject().put("ok", true).put("login_revision", revision))
    }

    private fun chapterSelection(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response = try {
        require(session.method == NanoHTTPD.Method.POST) { "请使用 POST" }
        val payload = HttpSupport.requestJson(session)
        val bookId = OnlineDownloadRequest.parseBookId(payload.optString("book_id"))
        val revision = payload.optString("login_revision")
        val client = runtime.accounts.client(revision)
        val wallet = client.checkLogin()
        val divisions = client.getToc(bookId)
        applyChapterPermissions(divisions, client.getChapterPermissionList(bookId))
        runtime.accounts.requireCurrent(revision)
        var total = 0
        var owned = 0
        var free = 0
        var unreviewed = 0
        var pendingCost = java.math.BigDecimal.ZERO
        for (divisionIndex in 0 until divisions.length()) {
            val division = divisions.optJSONObject(divisionIndex) ?: continue
            val chapters = division.optJSONArray("chapters") ?: continue
            for (chapterIndex in 0 until chapters.length()) {
                val chapter = chapters.optJSONObject(chapterIndex) ?: continue
                val amount = chapter.optString("unit_hlb").toBigDecimalOrNull()
                if (chapter.getBoolean("pending")) unreviewed++
                else if (chapter.getBoolean("owned")) owned++
                else if (chapter.getBoolean("readable")) free++
                else if (amount != null && amount.signum() > 0) pendingCost = pendingCost.add(amount)
                total++
            }
        }
        HttpSupport.json(JSONObject().put("ok", true).put("book_id", bookId)
            .put("login_revision", revision).put("divisions", divisions).put("total", total).put("owned", owned)
            .put("free", free).put("unreviewed", unreviewed)
            .put("pending", total - owned - free - unreviewed)
            .put("pending_cost", pendingCost.toPlainString())
            .put("balance", wallet.opt("effective_hlb") ?: JSONObject.NULL))
    } catch (error: Throwable) {
        HttpSupport.error(stableOnlineError(error))
    }

    private fun shelf(): NanoHTTPD.Response = authResponse {
        val revision = runtime.accounts.revision
        val warnings = org.json.JSONArray()
        val books = runtime.accounts.client(revision).getAllShelfBooks { warnings.put(it) }
        runtime.accounts.requireCurrent(revision)
        JSONObject().put("ok", true).put("books", books).put("warnings", warnings)
            .put("login_revision", revision)
    }

    private fun download(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        require(session.method == NanoHTTPD.Method.POST) { "请使用 POST" }
        val payload = HttpSupport.requestJson(session)
        val revision = payload.optString("login_revision")
        val request = OnlineDownloadRequest(
            bookId = OnlineDownloadRequest.parseBookId(payload.optString("book_id")),
            displayName = payload.optString("name").trim(),
            resume = payload.optBoolean("resume", true),
            selection = ChapterSelection.parse(payload.opt("chapters"), payload.opt("chapter_ids")),
            requestId = OnlineDownloadRequest.parseRequestId(payload),
            loginRevision = revision,
        )
        return HttpSupport.json(runtime.onlineTasks.enqueue(request) {
            runtime.accounts.client(revision)
            request.copy(loginActive = { runtime.accounts.isCurrent(revision) })
        })
    }

    private fun submitDownloadVerification(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response = try {
        require(session.method == NanoHTTPD.Method.POST) { "请使用 POST" }
        HttpSupport.json(runtime.onlineTasks.submitVerification(HttpSupport.requestJson(session)))
    } catch (error: IllegalArgumentException) {
        HttpSupport.error(error.message ?: "下载验证参数无效")
    } catch (error: IllegalStateException) {
        HttpSupport.error(error.message ?: "下载验证已失效")
    }

    private fun clearTasks(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        require(session.method == NanoHTTPD.Method.POST) { "请使用 POST" }
        val ids = requireNotNull(HttpSupport.requestJson(session).optJSONArray("task_ids")) {
            "请刷新任务列表后重试"
        }
        runtime.onlineTasks.clearFinished((0 until ids.length()).mapTo(mutableSetOf()) { ids.getString(it) })
        return HttpSupport.json(JSONObject().put("ok", true))
    }

    private fun appVersion(payload: JSONObject): String =
        payload.optString("app_version").trim().ifBlank { CIWEIMAO_APP_VERSION }

    private fun authConfig(
        payload: JSONObject,
        version: String,
        device: OnlineAccountRepository.DeviceContext,
    ) = runtime.accounts.authConfig(
        appVersion = version,
        profile = device.profile,
        readerId = payload.optString("reader_id"),
        shelfId = payload.optString("shelf_id"),
        deviceToken = payload.optString("device_token")
            .ifBlank { com.avalon.cwm.backend.online.CIWEIMAO_DEVICE_TOKEN },
        transportBackend = payload.optString("transport_backend")
            .ifBlank { OnlineAccountRepository.defaultTransport(version) },
    ).copy(loginRevision = payload.optString("login_revision"))

    private fun authClient(
        account: String,
        token: String,
        payload: JSONObject,
        profile: Map<String, String>,
    ): CiweimaoClient = CiweimaoClient(
        account,
        token,
        runtime.accounts.authConfig(
            appVersion = appVersion(payload),
            profile = profile,
            readerId = payload.optString("reader_id"),
            shelfId = payload.optString("shelf_id"),
            deviceToken = payload.optString("device_token")
                .ifBlank { com.avalon.cwm.backend.online.CIWEIMAO_DEVICE_TOKEN },
            transportBackend = payload.optString("transport_backend")
                .ifBlank { OnlineAccountRepository.defaultTransport(appVersion(payload)) },
        ),
    )

    private fun JSONObject.optionalString(key: String): String {
        val value = opt(key)
        return if (value == null || value == JSONObject.NULL) "" else value.toString().trim()
    }

    private fun JSONObject.requiredString(key: String): String =
        optionalString(key).ifBlank { throw IllegalArgumentException("登录响应缺少 $key") }

    private fun humanVerification(payload: JSONObject, loginName: String): NanoHTTPD.Response = try {
        val device = runtime.accounts.normaliseDeviceContext(payload)
        val registration = geetestSessions.begin(loginName, authConfig(payload, appVersion(payload), device))
        HttpSupport.json(JSONObject().put("ok", false).put("need_geetest", true)
            .put("geetest", registration).put("error", "请完成人机验证"))
    } catch (error: Throwable) { HttpSupport.error(stableOnlineError(error)) }

    private fun accountAuthResponse(payload: JSONObject, loginName: String, block: () -> JSONObject): NanoHTTPD.Response = try {
        HttpSupport.json(block())
    } catch (_: NeedHumanVerificationException) {
        humanVerification(payload, loginName)
    } catch (error: NeedCodeException) {
        HttpSupport.json(JSONObject().put("ok", false).put("need_code", true)
            .put("code_sent", error.codeSent).put("error", error.message))
    } catch (error: Throwable) { HttpSupport.error(stableOnlineError(error)) }

    private fun authResponse(block: () -> JSONObject): NanoHTTPD.Response = try {
        HttpSupport.json(block())
    } catch (error: ResetSendUnconfirmed) {
        HttpSupport.error(stableOnlineError(error), extra = JSONObject().put("send_uncertain", true))
    } catch (error: Throwable) {
        HttpSupport.error(stableOnlineError(error))
    }
}

// A blank saved ID is possible for older accounts. An incomplete refresh
// remains retryable and must not be presented as a different signed-in user.
internal fun matchesSavedReader(saved: String, verified: String): Boolean {
    require(verified.isNotBlank()) { "登录状态响应不完整，请重试" }
    return saved.isBlank() || saved == verified
}

internal fun passwordChangeResponse(result: PasswordChange, activate: (JSONObject) -> JSONObject): JSONObject {
    if (result !is PasswordChange.Changed) {
        return JSONObject().put("ok", false).put("change_uncertain", true)
            .put("error", "密码修改结果未确认，请先尝试用新密码登录，勿重复提交")
    }
    val identity = result.identity
    if (identity != null) {
        try {
            return activate(identity).put("password_changed", true).put("auto_login", true)
                .put("message", "密码修改成功，已自动登录")
        } catch (_: Exception) {
            // Authentication may fail after a confirmed change. The code is consumed.
        }
    }
    return JSONObject().put("ok", true).put("password_changed", true).put("auto_login", false)
        .put("message", "密码修改成功，但自动登录失败，请用新密码登录")
}

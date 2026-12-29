package com.avalon.cwm.backend.online

import android.content.Context
import com.avalon.cwm.backend.core.RuntimePublication
import java.io.File
import java.util.UUID
import com.avalon.cwm.backend.core.JsonFiles
import com.avalon.cwm.backend.core.RuntimePaths
import com.avalon.cwm.backend.online.latest.LatestProtocol
import com.avalon.cwm.backend.online.latest.OfficialNativeEnvironment
import org.json.JSONObject

class OnlineAccountRepository internal constructor(
    private val accountFile: File,
    private val applicationContext: Context?,
    private val clock: () -> Long = System::nanoTime,
) {
    constructor(paths: RuntimePaths, context: Context) :
        this(paths.stateFile(".online_account.json"), context.applicationContext)

    data class DeviceContext(
        val mode: String,
        val profile: Map<String, String>,
    ) {
        val label: String
            get() = if (mode != "real") {
                "兼容占位"
            } else {
                val model = profile["device_model"].orEmpty().ifBlank { "本机" }
                val version = profile["android_version"].orEmpty()
                if (version.isBlank()) model else "$model · Android $version"
            }
    }

    // The attempt orders login requests. A failed new login supersedes earlier
    // responses but leaves the currently committed account and queue untouched.
    internal class Attempt(val started: Long, val revision: String)
    private var latest: Attempt? = null
    @Volatile private var stopped = false
    @Volatile internal var revision: String = UUID.randomUUID().toString()
        private set
    private var cachedClient: CiweimaoClient? = null

    @Synchronized fun load(): JSONObject = JsonFiles.readObject(accountFile) ?: JSONObject()
    @Synchronized internal fun snapshot() = revision to load()

    @Synchronized internal fun beginLogin(expected: String): Attempt {
        check(!stopped) { "服务已停止" }
        requireCurrent(expected)
        return Attempt(clock(), expected).also { latest = it }
    }

    internal fun isCurrent(expected: String) = !stopped && revision == expected

    internal fun requireCurrent(expected: String) {
        require(isCurrent(expected)) { "登录已变化，请刷新后重试" }
    }

    internal fun save(
        attempt: Attempt,
        account: String,
        loginToken: String,
        appVersion: String,
        deviceContext: DeviceContext,
        readerId: String = "",
        shelfId: String = "",
        deviceToken: String = CIWEIMAO_DEVICE_TOKEN,
        transportBackend: String = defaultTransport(appVersion),
    ): String {
        val version = appVersion.ifBlank { CIWEIMAO_APP_VERSION }
        val payload = JSONObject()
            .put("account", account)
            .put("login_token", loginToken)
            .put("app_version", version)
            .put("device_mode", deviceContext.mode)
            .put("device_profile", JSONObject(deviceContext.profile))
        if (LatestProtocol.isLatestVersion(version)) {
            payload.put("reader_id", readerId.trim())
                .put("shelf_id", shelfId.trim())
                .put("device_token", deviceToken.trim().ifBlank { CIWEIMAO_DEVICE_TOKEN })
                .put("transport_backend", transportBackend.trim().ifBlank { defaultTransport(version) })
        }
        val next = createClient(
            account = account,
            token = loginToken,
            accountPayload = payload,
        )
        // Join the same commit lock as final publication and cache writes.
        return synchronized(RuntimePublication) {
            synchronized(this) {
                require(isCurrent(attempt.revision) && latest === attempt) { "已发起其他登录或退出操作，原登录结果已失效" }
                require(clock() - attempt.started < 85_000_000_000L) { "登录已超时，请刷新登录状态后重试" }
                JsonFiles.write(accountFile, payload)
                latest = null
                cachedClient = next
                AccountLoginSessions.retire(revision)
                revision = UUID.randomUUID().toString()
                revision
            }
        }
    }

    internal fun logout(expected: String): String = synchronized(RuntimePublication) {
        synchronized(this) {
            requireCurrent(expected)
            latest = null
            check(!accountFile.exists() || accountFile.delete()) { "清除登录信息失败，请重试" }
            cachedClient = null
            AccountLoginSessions.retire(revision)
            revision = UUID.randomUUID().toString()
            revision
        }
    }

    @Synchronized internal fun stop() {
        latest = null
        stopped = true
        AccountLoginSessions.retire(revision)
        cachedClient = null
    }

    @Synchronized internal fun client(expected: String): CiweimaoClient {
        requireCurrent(expected)
        cachedClient?.let { return it }
        val account = load()
        val name = account.optString("account").trim()
        val token = account.optString("login_token").trim()
        require(name.isNotEmpty() && token.isNotEmpty()) { "未登录在线账号" }
        return createClient(name, token, account).also { cachedClient = it }
    }

    fun accountDeviceContext(account: JSONObject = load()): DeviceContext =
        runCatching { normaliseDeviceContext(account) }
            .getOrElse { DeviceContext("compat", emptyMap()) }

    fun normaliseDeviceContext(payload: JSONObject): DeviceContext {
        val requested = payload.optString("device_mode", "compat").trim().lowercase()
        val mode = if (requested == "real") "real" else "compat"
        if (mode != "real") return DeviceContext("compat", emptyMap())

        val source = payload.optJSONObject("device_profile")
            ?: throw IllegalArgumentException("本机参数不可用，请切换为兼容占位模式")
        val profile = linkedMapOf<String, String>()
        DEVICE_PROFILE_FIELDS.forEach { key ->
            val value = source.opt(key)
            if (value == null || value == JSONObject.NULL || value is Boolean) return@forEach
            val clean = value.toString()
                .filter { character -> character.code > 0x1f && character.code != 0x7f }
                .trim()
                .take(MAX_DEVICE_PROFILE_VALUE_LENGTH)
            if (clean.isNotEmpty()) profile[key] = clean
        }
        if (!REQUIRED_DEVICE_FIELDS.all(profile::containsKey)) {
            throw IllegalArgumentException("本机参数不完整，请切换为兼容占位模式")
        }
        return DeviceContext("real", profile)
    }

    fun authConfig(
        appVersion: String,
        profile: Map<String, String>,
        readerId: String = "",
        shelfId: String = "",
        deviceToken: String = CIWEIMAO_DEVICE_TOKEN,
        transportBackend: String = defaultTransport(appVersion),
    ): CiweimaoClientConfig = clientConfig(
        appVersion = appVersion,
        profile = profile,
        authRequest = true,
        readerId = readerId,
        shelfId = shelfId,
        deviceToken = deviceToken,
        transportBackend = transportBackend,
    )

    private fun createClient(
        account: String,
        token: String,
        accountPayload: JSONObject,
    ): CiweimaoClient {
        val version = accountPayload.optString("app_version")
            .ifBlank { CIWEIMAO_APP_VERSION }
        val device = accountDeviceContext(accountPayload)
        return CiweimaoClient(
            account,
            token,
            clientConfig(
                appVersion = version,
                profile = device.profile,
                authRequest = false,
                readerId = accountPayload.optString("reader_id"),
                shelfId = accountPayload.optString("shelf_id"),
                deviceToken = accountPayload.optString("device_token")
                    .ifBlank { CIWEIMAO_DEVICE_TOKEN },
                transportBackend = accountPayload.optString("transport_backend")
                    .ifBlank { defaultTransport(version) },
            ),
        )
    }

    private fun clientConfig(
        appVersion: String,
        profile: Map<String, String>,
        authRequest: Boolean,
        readerId: String,
        shelfId: String,
        deviceToken: String,
        transportBackend: String,
    ): CiweimaoClientConfig = CiweimaoClientConfig(
        appVersion = appVersion.ifBlank { CIWEIMAO_APP_VERSION },
        // 每个请求有独立超时，整次登录另有保存期限。
        timeoutSeconds = if (authRequest) 20 else 25,
        retries = if (authRequest) 1 else 3,
        deviceProfile = profile,
        readerId = readerId.trim(),
        shelfId = shelfId.trim(),
        deviceToken = deviceToken.trim().ifBlank { CIWEIMAO_DEVICE_TOKEN },
        transportBackend = transportBackend.trim().ifBlank {
            defaultTransport(appVersion)
        },
        nativeContext = applicationContext,
    )

    companion object {
        private const val MAX_DEVICE_PROFILE_VALUE_LENGTH = 160
        private val REQUIRED_DEVICE_FIELDS = setOf(
            "device_manufacturer",
            "device_model",
            "android_version",
            "sdk_int",
        )
        private val DEVICE_PROFILE_FIELDS = listOf(
            "device_manufacturer",
            "device_brand",
            "device_model",
            "device_device",
            "device_product",
            "device_hardware",
            "device_board",
            "android_version",
            "sdk_int",
            "build_id",
            "supported_abis",
        )

        /**
         * The official native transport is only selected when this environment
         * can actually execute the bundled ARM closure. PC emulators and other
         * x86 translation hosts automatically stay on OkHttp (see
         * [OfficialNativeEnvironment]); the signed request bytes are identical
         * for both transports.
         */
        fun defaultTransport(appVersion: String): String =
            if (LatestProtocol.isLatestVersion(appVersion) &&
                OfficialNativeEnvironment.unavailableReason() == null
            ) {
                CIWEIMAO_TRANSPORT_OFFICIAL_NATIVE
            } else {
                CIWEIMAO_TRANSPORT_OKHTTP
            }
    }
}

fun stableOnlineError(error: Throwable): String = when (error) {
    is SmsSessionExpired -> error.message.orEmpty()
    is CiweimaoHttpException -> when (error.kind) {
        "timeout" -> error.message.orEmpty().ifBlank { "接口连接超时" }
        "network" -> error.message.orEmpty().ifBlank { "接口连接失败" }
        else -> error.message.orEmpty().ifBlank { "请求失败，请稍后重试" }
    }
    is CiweimaoDecryptException -> "服务器响应异常，请稍后重试"
    is CiweimaoApiException -> error.message.orEmpty().ifBlank { "请求失败，请稍后重试" }
    is IllegalArgumentException -> error.message.orEmpty().ifBlank { "请求参数无效" }
    is CiweimaoException -> error.message.orEmpty().ifBlank { "请求失败，请稍后重试" }
    else -> "请求失败，请稍后重试"
}

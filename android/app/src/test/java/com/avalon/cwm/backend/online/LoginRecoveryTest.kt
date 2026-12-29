package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.server.matchesSavedReader
import com.avalon.cwm.backend.server.passwordChangeResponse
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class LoginRecoveryTest {
    private val config = CiweimaoClientConfig(transportBackend = CIWEIMAO_TRANSPORT_OKHTTP, loginRevision = "A")
    private val phone = "2-123456"
    private val login = "fixture@example.invalid"
    private var time = 0L
    private var sends = 0
    private var checked = 0
    private var loseResponse = false
    private var rejectedWith: String? = null
    private val sms = PhoneSmsSessions(
        prepare = { number, _ -> CiweimaoAuth.PhoneCodeSession(number, "account", "dummy", "device", time) },
        send = { _, _, _ ->
            sends++
            rejectedWith?.let { throw CiweimaoApiException(it, "fixture") }
            if (loseResponse) throw IOException("lost response")
        },
        authenticate = { _, _, _, _ ->
            checked++
            JSONObject().put("account", "account").put("login_token", "dummy").put("reader_id", 100)
        },
        nowMillis = { time },
    )

    @After fun clear() { PasswordResetSessions.clear() }

    @Test fun loginChangeDuringPreparationPreventsSmsAndCooldown() {
        var revision = "A"
        val sessions = PhoneSmsSessions(
            requireCurrent = { require(revision == it) },
            prepare = { number, _ ->
                revision = "B"
                CiweimaoAuth.PhoneCodeSession(number, "account", "dummy", "device", time)
            },
            send = { _, _, _ -> sends++ },
        )
        assertThrows(IllegalArgumentException::class.java) { sessions.sendCode(phone, config) }
        assertEquals(0, sends)
        sessions.sendCode(phone, config.copy(loginRevision = revision))
        assertEquals(1, sends)
    }

    @Test fun lookupRecoversOnlyTheBoundSendAndNeverAnAuthenticatedIdentity() {
        val request = "message-1"
        fun lookup() = sms.sendStatus(phone, config, request)
        assertFalse(lookup().has("sms_session_id"))
        assertEquals(0, sends)
        val id = sms.sendCode(phone, config, requestId = request).getString("sms_session_id")
        assertTrue(lookup().getBoolean("code_sent"))
        assertEquals(id, lookup().getString("sms_session_id"))
        assertFalse(sms.sendStatus("2-123457", config, request).has("sms_session_id"))
        assertFalse(sms.sendStatus(phone, config.copy(loginRevision = "B"), request).has("sms_session_id"))
        assertFalse(sms.sendStatus(phone, config, "message-2").has("sms_session_id"))
        time += PhoneSmsSessions.RESEND_MILLIS
        assertEquals(0L, lookup().getLong("retry_after_seconds"))
        assertEquals(id, sms.sendCode(phone, config, requestId = request).getString("sms_session_id"))
        sms.login(id, phone, "123456", config)
        assertFalse(lookup().has("sms_session_id"))
        assertEquals(1, sends)
    }

    @Test fun lookupKeepsUncertaintyAndExpiresWithTheSession() {
        loseResponse = true
        sms.sendCode(phone, config, requestId = "message-1")
        val receipt = sms.sendStatus(phone, config, "message-1")
        assertFalse(receipt.getBoolean("code_sent"))
        assertTrue(receipt.getBoolean("send_uncertain"))
        assertTrue(receipt.has("sms_session_id"))
        time += PhoneSmsSessions.TTL_MILLIS
        assertFalse(sms.sendStatus(phone, config, "message-1").has("sms_session_id"))
        assertEquals(1, sends)
    }

    @Test fun uncertainResendRenewsTheWindowAndActiveCooldownReportsRemainingTime() {
        val first = sms.sendCode(phone, config).getString("sms_session_id")
        time = 20_000
        val limited = sms.sendCode(phone, config)
        assertEquals(580L, limited.getLong("expires_in_seconds"))
        assertEquals(40L, limited.getLong("retry_after_seconds"))
        time = PhoneSmsSessions.TTL_MILLIS - 1
        loseResponse = true
        val receipt = sms.sendCode(phone, config)
        assertTrue(receipt.getBoolean("send_uncertain"))
        assertEquals(first, receipt.getString("sms_session_id"))
        assertEquals(600L, receipt.getLong("expires_in_seconds"))
        time += 2
        sms.login(first, phone, "123456", config)
        assertEquals(1, checked)
        assertEquals(2, sends)
    }

    @Test fun anInvalidSmsReplyCannotBeTreatedAsAConfirmedRejection() {
        rejectedWith = "220008"
        val rejected = sms.sendCode(phone, config)
        assertFalse(rejected.optBoolean("send_uncertain"))
        assertFalse(rejected.getBoolean("code_sent"))
        time += PhoneSmsSessions.RESEND_MILLIS
        rejectedWith = ""
        val uncertain = sms.sendCode(phone, config)
        assertTrue(uncertain.getBoolean("send_uncertain"))
        assertEquals(rejected.getString("sms_session_id"), uncertain.getString("sms_session_id"))
        sms.login(uncertain.getString("sms_session_id"), phone, "123456", config)
        assertEquals(1, checked)
    }

    @Test fun incompleteSmsIdentityRequiresFreshCodeAndKeepsCooldown() {
        for (invalid in listOf<Any?>(null, JSONObject.NULL, " ", JSONObject(), false)) {
            var attempts = 0
            var dispatched = 0
            val sessions = PhoneSmsSessions(
                prepare = { number, _ -> CiweimaoAuth.PhoneCodeSession(number, "offline", "fixture", "device", time) },
                send = { _, _, _ -> dispatched++ },
                authenticate = { _, _, _, _ ->
                    val reader = JSONObject().put("account", "offline")
                        .put("reader_id", if (++attempts == 1) invalid else "123")
                    CiweimaoAuth.extractIdentity(JSONObject().put("data", JSONObject()
                        .put("reader_info", reader).put("login_token", "fixture")))
                },
                nowMillis = { time },
            )
            val first = sessions.sendCode(phone, config).getString("sms_session_id")
            val failure = assertThrows(IllegalArgumentException::class.java) {
                sessions.login(first, phone, "123456", config)
            }
            assertTrue(stableOnlineError(failure).contains("重新获取"))
            assertThrows(SmsSessionExpired::class.java) { sessions.login(first, phone, "123456", config) }
            val wait = sessions.sendCode(phone, config)
            assertFalse(wait.optBoolean("activation_pending"))
            assertEquals(60, wait.getInt("retry_after_seconds"))
            assertEquals(1, dispatched)
            assertEquals(1, attempts)
            time += PhoneSmsSessions.RESEND_MILLIS
            val fresh = sessions.sendCode(phone, config).getString("sms_session_id")
            assertNotEquals(first, fresh)
            assertEquals("123", sessions.login(fresh, phone, "123456", config).getString("reader_id"))
            assertEquals(2, dispatched)
        }
    }

    @Test fun lostActivationCanContinueOrBeExplicitlyAbandonedAfterCooldown() {
        val first = sms.sendCode(phone, config).getString("sms_session_id")
        sms.login(first, phone, "123456", config)
        val pending = sms.sendCode(phone, config)
        assertTrue(pending.getBoolean("activation_pending"))
        assertFalse(pending.has("sms_session_id"))
        assertFalse(sms.sendCode(phone, config, restart = true).getBoolean("ok"))
        sms.login(first, phone, "123456", config)
        assertEquals(1, checked)
        assertEquals(1, sends)
        time += PhoneSmsSessions.RESEND_MILLIS
        val second = sms.sendCode(phone, config, restart = true).getString("sms_session_id")
        assertNotEquals(first, second)
        assertThrows(IllegalStateException::class.java) { sms.login(first, phone, "123456", config) }
        assertEquals(2, sends)
        assertThrows(IllegalArgumentException::class.java) { sms.sendCode(phone, config, restart = true) }
    }

    @Test fun anotherLoginInvalidatesTheFlowEvenWithAnIdenticalDevice() {
        val first = sms.sendCode(phone, config).getString("sms_session_id")
        val other = config.copy(loginRevision = "B")
        assertThrows(IllegalArgumentException::class.java) { sms.login(first, phone, "123456", other) }
        assertThrows(IllegalArgumentException::class.java) { sms.sendCode(phone, other, first) }
        assertEquals(0, checked)
        assertEquals(1, sends)
    }

    @Test fun passwordResetDispatchExcludesBothResendAndSubmissionUntilReply() {
        prepareReset()
        assertThrows(IOException::class.java) {
            PasswordResetSessions.sendOnce(login, config) {
                assertThrows(IllegalArgumentException::class.java) {
                    PasswordResetSessions.sendOnce(login, config) { error("second send") }
                }
                assertThrows(IllegalArgumentException::class.java) {
                    PasswordResetSessions.modify(login, config) { error("racing submission") }
                }
                throw IOException("uncertain")
            }
        }
        PasswordResetSessions.sendOnce(login, config) { JSONObject() }
        PasswordResetSessions.modify(login, config) {
            assertThrows(IllegalArgumentException::class.java) {
                PasswordResetSessions.sendOnce(login, config) { error("send during submission") }
            }
            JSONObject().put("code", CIWEIMAO_OK_CODE)
        }
    }

    @Test fun stoppingAnOldBackendOnlyReleasesItsOwnPendingLoginForms() {
        val dir = java.nio.file.Files.createTempDirectory("login-forms").toFile()
        try {
            val live = AccountLoginSessions.get(login, config)
            repeat(20) {
                val old = OnlineAccountRepository(dir.resolve("offline"), null)
                AccountLoginSessions.get(login, config.copy(loginRevision = old.revision))
                old.stop()
            }
            assertSame(live, AccountLoginSessions.get(login, config))
        } finally {
            AccountLoginSessions.clear()
            dir.deleteRecursively()
        }
    }

    @Test fun resetPhoneFormattingPreservesFormAndCooldownButNotOtherTargets() {
        val compact = "2-123456"
        val formatted = " 2-123 456 "
        val original = CiweimaoAuth.PasswordResetSession(compact, "offline", "fixture")
        PasswordResetSessions.get(compact, config, {}) { original }
        PasswordResetSessions.dispatch(compact, config) {}
        val again = PasswordResetSessions.sendOnce(formatted, config) { error("duplicate send") }
        assertFalse(again.getBoolean("ok"))
        for (different in listOf("2-123457", "3-123456", login)) {
            assertThrows(IllegalArgumentException::class.java) {
                PasswordResetSessions.modify(different, config) { error("wrong form") }
            }
        }
        assertTrue(PasswordResetSessions.modify(formatted, config) {
            assertSame(original, it)
            JSONObject().put("code", CIWEIMAO_OK_CODE)
        } is PasswordChange.Changed)
    }

    private fun prepareReset() {
        PasswordResetSessions.get(login, config, { require(it == config.loginRevision) }) { CiweimaoAuth.PasswordResetSession(login, "fixture", "dummy") }
    }

    @Test fun lostPasswordReplyAndMissingBusinessCodeCannotBeRetriedWithTheSameCode() {
        for (failure in listOf(IOException("timeout"), CiweimaoApiException("", "no result"), CiweimaoDecryptException("bad"))) {
            prepareReset()
            var attempts = 0
            val result = PasswordResetSessions.modify(login, config) {
                attempts++
                throw failure
            }
            val response = passwordChangeResponse(result) { error("must not activate") }
            assertFalse(response.getBoolean("ok"))
            assertTrue(response.getBoolean("change_uncertain"))
            assertThrows(IllegalArgumentException::class.java) {
                PasswordResetSessions.modify(login, config) { attempts++; JSONObject() }
            }
            assertEquals(1, attempts)
        }
    }

    @Test fun passwordChangeIsConfirmedEvenWhenIdentityOrActivationIsMissing() {
        prepareReset()
        val result = PasswordResetSessions.modify(login, config) { JSONObject().put("code", CIWEIMAO_OK_CODE) }
        for (change in listOf(result, PasswordChange.Changed(JSONObject()))) {
            val response = passwordChangeResponse(change) { throw IOException("activation failed") }
            assertTrue(response.getBoolean("password_changed"))
            assertFalse(response.getBoolean("auto_login"))
        }
        val activated = passwordChangeResponse(PasswordChange.Changed(JSONObject())) { JSONObject().put("ok", true) }
        assertTrue(activated.getBoolean("auto_login"))
    }

    @Test fun resetIsBoundToTheLoginAndAllowsCorrectionOnlyAfterExplicitRejection() {
        prepareReset()
        assertThrows(IllegalArgumentException::class.java) {
            PasswordResetSessions.modify(login, config.copy(loginRevision = "B")) { error("wrong revision") }
        }
        assertThrows(CiweimaoApiException::class.java) {
            PasswordResetSessions.modify(login, config) {
                assertThrows(IllegalArgumentException::class.java) {
                    PasswordResetSessions.modify(login, config) { error("concurrent submit") }
                }
                throw CiweimaoApiException("200001", "rejected")
            }
        }
        assertTrue(PasswordResetSessions.modify(login, config) {
            JSONObject().put("code", CIWEIMAO_OK_CODE)
        } is PasswordChange.Changed)
    }

    @Test fun loginChangeDuringPreparationCancelsBothVerificationFlows() {
        val session = AccountLoginSession()
        session.seed(JSONObject().put("account", "offline").put("login_token", "fixture"))
        var revision = "A"
        fun checkCurrent(id: String) = require(id == revision)
        val calls = mutableListOf<String>()
        val loginFlow = AccountPasswordLogin(config, { path, _ ->
            calls += path
            revision = "B"
            JSONObject().put("data", JSONObject().put("need_use_geetest", "2"))
        }, session = session)
        assertThrows(IllegalArgumentException::class.java) { loginFlow.sendCode(login, ::checkCurrent) }
        assertEquals(listOf("signup/use_geetest"), calls)
        revision = "A"
        assertThrows(IllegalArgumentException::class.java) {
            PasswordResetSessions.get(login, config, ::checkCurrent) {
                revision = "C"
                CiweimaoAuth.PasswordResetSession(login, "offline", "fixture")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            PasswordResetSessions.modify(login, config) { fail("stale form retained"); JSONObject() }
        }
    }

    @Test fun secondaryTimeoutAndSuccessBlockManualRetriesAcrossWindows() {
        val session = AccountLoginSession()
        session.seed(JSONObject().put("account", "offline").put("login_token", "fixture"))
        val sends = SecondaryCodeSends { time * 1_000_000L }
        var sent = 0
        val secondary = AccountPasswordLogin(config, { path, _ ->
            when (path) {
                "signup/use_geetest" -> JSONObject().put("data", JSONObject().put("need_use_geetest", "2"))
                "signup/send_verify_code" -> {
                    sent++
                    val competing = AccountPasswordLogin(config, { _, _ -> error("overlapping request") },
                        secondaryCodes = sends)
                    val busy = assertThrows(IllegalArgumentException::class.java) { competing.sendCode(login) {} }
                    assertTrue(busy.message.orEmpty().contains("正在发送"))
                    if (sent == 1) throw IOException("missing response")
                    JSONObject().put("data", JSONObject().put("to_code", "target-$sent"))
                }
                else -> error("unexpected request")
            }
        }, session = session, secondaryCodes = sends)
        val uncertain = secondary.sendCode(login) {}
        assertTrue(uncertain.getBoolean("send_uncertain"))
        assertFalse(uncertain.getBoolean("ok"))
        val other = AccountPasswordLogin(config.copy(deviceToken = "other"), { _, _ -> error("unexpected request") },
            secondaryCodes = sends)
        assertEquals(60, other.sendCode(login) {}.getInt("retry_after_seconds"))
        time += 59_999
        assertEquals(1, secondary.sendCode(login) {}.getInt("retry_after_seconds"))
        time++
        assertTrue(secondary.sendCode(login) {}.getBoolean("ok"))
        assertEquals("target-2", session.codeTarget())
        assertFalse(other.sendCode(login) {}.getBoolean("ok"))
        assertEquals(2, sent)
    }

    @Test fun secondaryCodesOnlyCoolDownWhenDispatchMayHaveSucceeded() {
        val sends = SecondaryCodeSends { 0L }
        assertThrows(IllegalArgumentException::class.java) {
            sends.sendOnce(phone, config) { throw IllegalArgumentException("preflight") }
        }
        assertThrows(CiweimaoException::class.java) {
            sends.sendOnce(phone, config) { dispatch -> dispatch(); throw CiweimaoApiException("220008", "rejected") }
        }
        val unknown = sends.sendOnce(phone, config) { dispatch -> dispatch(); throw CiweimaoApiException("", "") }
        assertTrue(unknown.getBoolean("send_uncertain"))
        assertEquals(60, sends.sendOnce("2-123 456", config) { error("duplicate") }.getInt("retry_after_seconds"))
        assertTrue(sends.sendOnce(phone, config.copy(loginRevision = "B")) { it() }.getBoolean("ok"))
        assertTrue(sends.sendOnce(login, config) { it() }.getBoolean("ok"))
    }

    @Test fun obsoleteResetFormsReleaseTheirSlotsButCannotEvictCurrentOrInFlightForms() {
        var current = "A"
        fun prepare(name: String, revision: String = current) =
            PasswordResetSessions.get(name, config.copy(loginRevision = revision), { require(it == current) }) {
                CiweimaoAuth.PasswordResetSession(name, "offline", "fixture")
            }
        val original = prepare(login)
        repeat(15) { prepare(it.toString()) }
        assertThrows(IllegalArgumentException::class.java) { prepare("overflow") }
        val result = PasswordResetSessions.modify(login, config) { session ->
            assertSame(original, session)
            current = "B"
            val next = prepare(login)
            assertNotSame(original, next)
            assertThrows(IllegalArgumentException::class.java) { prepare("late", "A") }
            assertSame(next, prepare(login))
            repeat(14) { prepare(it.toString()) }
            assertThrows(IllegalArgumentException::class.java) { prepare("overflow") }
            JSONObject().put("code", CIWEIMAO_OK_CODE)
        }
        assertTrue(result is PasswordChange.Changed)
        prepare("released")
        assertThrows(IllegalArgumentException::class.java) { prepare("overflow") }
    }

    @Test fun resetCooldownSurvivesTransportChangesAndUncertainDispatches() {
        val other = config.copy(transportBackend = CIWEIMAO_TRANSPORT_OFFICIAL_NATIVE)
        for (uncertain in listOf(false, true)) {
            PasswordResetSessions.clear()
            val result = runCatching {
                PasswordResetSessions.sendOnce(login, config) {
                    PasswordResetSessions.dispatch(login, config) {
                        if (uncertain) throw IOException("lost")
                        JSONObject().put("code", CIWEIMAO_OK_CODE)
                    }
                }
            }
            if (uncertain) assertTrue(result.exceptionOrNull() is ResetSendUnconfirmed)
            else assertTrue(result.getOrThrow().getBoolean("ok"))
            val reply = PasswordResetSessions.sendOnce(login, other) { error("second send") }
            assertFalse(reply.getBoolean("ok"))
            assertTrue(reply.getInt("retry_after_seconds") in 1..60)
            PasswordResetSessions.sendOnce("other@example.invalid", other) { JSONObject() }
        }
    }

    @Test fun explicitRejectionAndPreflightFailureDoNotClaimAResetCodeWasSent() {
        assertThrows(IllegalArgumentException::class.java) {
            PasswordResetSessions.sendOnce(login, config) { throw IllegalArgumentException("bad input") }
        }
        assertThrows(CiweimaoApiException::class.java) {
            PasswordResetSessions.sendOnce(login, config) {
                PasswordResetSessions.dispatch(login, config) { throw CiweimaoApiException("200000", "拒绝") }
            }
        }
        val reply = PasswordResetSessions.sendOnce(login, config) {
            PasswordResetSessions.dispatch(login, config) { JSONObject().put("code", CIWEIMAO_OK_CODE) }
        }
        assertTrue(reply.getBoolean("ok"))
    }

    @Test fun expiredSmsReportsTheRecoveryActionWithoutResendingOrExposingOtherFailures() {
        val session = sms.sendCode(phone, config).getString("sms_session_id")
        time += PhoneSmsSessions.TTL_MILLIS
        for (failure in listOf(
            assertThrows(SmsSessionExpired::class.java) { sms.login(session, phone, "123456", config) },
            assertThrows(SmsSessionExpired::class.java) { sms.sendCode(phone, config, session) },
            assertThrows(SmsSessionExpired::class.java) { sms.sendCode(phone, config, restart = true) },
        )) assertEquals("短信会话已过期，请重新获取验证码", stableOnlineError(failure))
        assertEquals("请求失败，请稍后重试", stableOnlineError(IllegalStateException("internal detail")))
        assertEquals(0, checked)
        assertEquals(1, sends)
        assertNotEquals(session, sms.sendCode(phone, config).getString("sms_session_id"))
        assertEquals(2, sends)
    }

    @Test fun loginStatusCannotShowADifferentReaderOrAnIncompleteResponse() {
        assertTrue(matchesSavedReader("", "123"))
        assertTrue(matchesSavedReader("123", "123"))
        assertFalse(matchesSavedReader("123", "456"))
        assertThrows(IllegalArgumentException::class.java) { matchesSavedReader("123", "") }
    }
}

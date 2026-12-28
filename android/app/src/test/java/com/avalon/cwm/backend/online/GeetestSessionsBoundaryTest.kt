package com.avalon.cwm.backend.online

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class GeetestSessionsBoundaryTest {
    private val config = CiweimaoClientConfig(transportBackend = CIWEIMAO_TRANSPORT_OKHTTP)
    private val challenge = "a".repeat(32)
    private var now = 1_000L
    private fun store() = GeetestSessions({ _, _ -> JSONObject().put("success", 1)
        .put("gt", "b".repeat(32)).put("challenge", challenge) }, { now })
    private fun proof(id: String, value: String = challenge + "k8") = JSONObject()
        .put("session_id", id).put("geetest_challenge", value)
        .put("geetest_validate", "opaque_validate").put("geetest_seccode", "independent_seccode")

    @Test fun nonHexSuffixAndOpaqueFieldsSurviveTheSessionBoundary() {
        for (suffix in listOf("k8", "8u")) {
            val sessions = store()
            val id = sessions.begin("fixture", config).getString("session_id")
            val accepted = sessions.consume("fixture", config, proof(id, challenge + suffix))!!
            assertEquals(challenge + suffix, accepted.challenge)
            assertEquals("opaque_validate", accepted.validate)
            assertEquals("independent_seccode", accepted.seccode)
            assertThrows(IllegalArgumentException::class.java) {
                sessions.consume("fixture", config, proof(id))
            }
        }
    }

    @Test fun sessionChallengeAndAccountBindingsRemainEnforced() {
        val sessions = store()
        val id = sessions.begin("fixture", config).getString("session_id")
        assertThrows(IllegalArgumentException::class.java) {
            sessions.consume("different", config, proof(id))
        }
        assertThrows(IllegalArgumentException::class.java) {
            sessions.consume("fixture", config, proof(id, "c".repeat(32) + "k8"))
        }
        assertNotNull(sessions.consume("fixture", config, proof(id)))
    }

    @Test fun malformedFieldsDoNotConsumeThePendingSession() {
        val sessions = store()
        val id = sessions.begin("fixture", config).getString("session_id")
        assertThrows(IllegalArgumentException::class.java) {
            sessions.consume("fixture", config, proof(id).put("geetest_validate", 123))
        }
        assertNotNull(sessions.consume("fixture", config, proof(id)))
    }

    @Test fun oldChallengeCannotResumeUnderADifferentLoginRevision() {
        val sessions = store()
        val original = config.copy(loginRevision = "original")
        val id = sessions.begin("fixture", original).getString("session_id")
        assertThrows(IllegalArgumentException::class.java) {
            sessions.consume("fixture", config.copy(loginRevision = "later"), proof(id))
        }
        assertNotNull(sessions.consume("fixture", original, proof(id)))
    }

    @Test fun expiryStillRejectsAnOtherwiseWellFormedProof() {
        val sessions = store()
        val id = sessions.begin("fixture", config).getString("session_id")
        now += GeetestSessions.TTL_MILLIS
        assertThrows(IllegalArgumentException::class.java) {
            sessions.consume("fixture", config, proof(id))
        }
    }
}

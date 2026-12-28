package com.avalon.cwm.backend.online

import com.avalon.cwm.backend.core.ChapterAccess
import com.avalon.cwm.backend.core.ChapterSelection
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SingleLoginTest {
    @get:Rule val temp = TemporaryFolder()
    private var time = 0L
    private val file get() = temp.root.resolve("login.json")
    private val repo by lazy { OnlineAccountRepository(file, null) { time } }
    private fun login(attempt: OnlineAccountRepository.Attempt, name: String = "A") =
        repo.save(attempt, name, "test", CIWEIMAO_LATEST_VERSION,
            OnlineAccountRepository.DeviceContext("compat", emptyMap()),
            readerId = "123", shelfId = "456", transportBackend = CIWEIMAO_TRANSPORT_OKHTTP)

    @Test fun oldChallengeCannotOpenANewAttemptOrDisplaceTheCurrentOne() {
        val page = repo.revision
        repo.beginLogin(page)
        val active = login(repo.beginLogin(page), "B")
        val current = repo.beginLogin(active)
        for (stale in listOf("", page)) {
            assertThrows(IllegalArgumentException::class.java) { repo.beginLogin(stale) }
        }
        assertEquals("B", repo.load().getString("account"))
        assertTrue(repo.isCurrent(login(current, "C")))
    }

    @Test fun lateLoginCannotReplaceNewerLoginOrSurviveLogout() {
        val older = repo.beginLogin(repo.revision)
        val newer = login(repo.beginLogin(repo.revision), "B")
        val client = repo.client(newer)
        assertThrows(IllegalArgumentException::class.java) { login(older) }
        assertEquals("B", repo.snapshot().second.getString("account"))
        assertSame(client, repo.client(newer))
        val pending = repo.beginLogin(repo.revision)
        val loggedOut = repo.logout(newer)
        assertThrows(IllegalArgumentException::class.java) { login(pending) }
        assertFalse(file.exists())
        assertThrows(IllegalArgumentException::class.java) { repo.client(loggedOut) }
        assertThrows(IllegalArgumentException::class.java) { repo.client(newer) }
    }

    @Test fun sameAccountReloginInvalidatesAnOldTaskAndOldLogout() {
        val revision = login(repo.beginLogin(repo.revision))
        val task = OnlineDownloadRequest("1", "book", true, null, loginRevision = revision,
            loginActive = { repo.isCurrent(revision) })
        task.checkActive()
        val newer = login(repo.beginLogin(repo.revision))
        assertNotEquals(newer, revision)
        assertThrows(CiweimaoException::class.java) { task.checkActive() }
        assertThrows(IllegalArgumentException::class.java) { repo.logout(revision) }
        assertNotNull(repo.client(newer))
    }

    @Test fun timeoutOrShutdownLeavesTheLastSavedLoginIntact() {
        val revision = login(repo.beginLogin(repo.revision))
        val expired = repo.beginLogin(repo.revision)
        time += 85_000_000_000L
        assertThrows(IllegalArgumentException::class.java) { login(expired, "B") }
        assertTrue(repo.isCurrent(revision))
        val pending = repo.beginLogin(repo.revision)
        repo.stop()
        assertThrows(IllegalArgumentException::class.java) { login(pending, "B") }
        assertFalse(repo.isCurrent(revision))
        assertEquals("A", repo.load().getString("account"))
    }

    @Test fun directoryCannotBeMistakenForADeletedLogin() {
        val current = login(repo.beginLogin(repo.revision))
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        file.resolve("keep").writeText("x")
        assertThrows(IllegalStateException::class.java) { repo.logout(current) }
        assertTrue(repo.isCurrent(current))
    }

    @Test fun fullOrRepeatedPagesKeepTheInitialResultsAndReportTruncation() {
        val warnings = mutableListOf<String>()
        fun page(n: Int) = JSONArray((1..100).map { JSONObject().put("book_id", n * 100 + it) })
        assertEquals(2000, collectShelfPages({ warnings += it }) { n, _ -> page(n) }.length())
        assertEquals(1, warnings.size)
        assertEquals(100, collectShelfPages({ warnings += it }) { _, _ -> page(1) }.length())
        assertEquals(2, warnings.size)
        assertEquals(100, collectShelfPages({ warnings += it }) { n, _ ->
            if (n == 0) page(1) else error("interrupted")
        }.length())
        assertEquals(3, warnings.size)
        assertEquals(1900, collectShelfPages({ fail(it) }) { n, _ ->
            if (n == 19) JSONArray() else page(n)
        }.length())
    }

    @Test fun missingOrContradictoryPricesAndPermissionsAreNeverAssumedFree() {
        val rows = JSONArray((1..5).map { JSONObject().put("chapter_id", it) })
        rows.getJSONObject(1).put("is_paid", 1).put("auth_access", 1)
        rows.getJSONObject(4).put("is_paid", 0)
        val permissions = JSONArray("""[{"chapter_id":2,"auth_access":0,"unit_hlb":20},
            {"chapter_id":3,"auth_access":1,"unit_hlb":20},
            {"chapter_id":4,"auth_access":1,"unit_hlb":0}]""")
        applyChapterPermissions(JSONArray().put(JSONObject().put("chapters", rows)), permissions)
        assertTrue(rows.getJSONObject(0).getBoolean("price_unknown"))
        assertEquals(listOf("locked","locked","owned","free","free"),
            (0 until rows.length()).map { rows.getJSONObject(it).getString("access") })
    }

    @Test fun explicitMissingSelectionsNeverExpandToTheFullBook() {
        for (invalid in listOf(JSONArray(), JSONArray().put(""), "bad", JSONObject.NULL)) {
            assertThrows(IllegalArgumentException::class.java) { ChapterSelection.parse(null, invalid) }
        }
        assertThrows(IllegalArgumentException::class.java) { ChapterSelection.parse("1-2147483647") }
        val selected = OnlineDownloadRequest("1", "book", true, ChapterSelection.parse("1,3"))
        val chapter = OrderedOnlineChapter(1, "", "1", "", ChapterAccess.FREE)
        assertThrows(CiweimaoException::class.java) { selected.selectChapters(listOf(chapter)) }
    }

    @Test fun resumeNeverTakesPriorityOverCurrentPermissionAndPendingFlags() {
        val rows = listOf(
            OrderedOnlineChapter(1, "", "1", "", ChapterAccess.LOCKED),
            OrderedOnlineChapter(2, "", "2", "", ChapterAccess.FREE, pending = true),
            OrderedOnlineChapter(3, "", "3", "", ChapterAccess.OWNED),
        )
        val results = ChapterBatchDownloader().downloadWithFetcher(
            rows, skipIds = setOf("1", "2", "3"), onDone = {},
        ) { _, _ -> error("no remote call expected") }
        assertEquals(listOf("locked", "pending", "skip"), rows.map { results.getValue(it.chapterId).status })
    }

    @Test fun unsupportedVersionsAndInvalidReferencePricesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            CiweimaoClientConfig(appVersion = "2.9.365", transportBackend = CIWEIMAO_TRANSPORT_OKHTTP)
        }
        val chapter = JSONObject().put("chapter_id", "5").put("unit_hlb", "1E20")
        applyChapterPermissions(JSONArray().put(JSONObject().put("chapters", JSONArray().put(chapter))), JSONArray())
        assertTrue(chapter.getBoolean("price_unknown"))
        assertFalse(chapter.getBoolean("readable"))
    }

    @Test fun inclusiveTotalAndGiftAreNotAddedOrInvented() {
        val wallet = ChapterWallet.fromRaw("35", "12").writeTo(JSONObject())
        assertEquals("23", wallet.getString("ordinary_hlb"))
        assertEquals("12", wallet.getString("gift_hlb"))
        assertEquals("35", wallet.getString("effective_hlb"))
        assertNull(ChapterWallet.fromRaw(null, "10").ordinaryHlb)
        assertNull(ChapterWallet.fromRaw("5", "10").effectiveHlb)
    }

    @Test fun verificationFailureStopsAssemblyInsteadOfLosingOneBatch() {
        val chapter = OrderedOnlineChapter(1, "", "1", "", ChapterAccess.FREE)
        val failed = DownloadVerificationFailed(CiweimaoException("已取消验证"))
        assertThrows(DownloadVerificationFailed::class.java) {
            ChapterBatchDownloader().downloadWithFetcher(listOf(chapter), onDone = { fail() }) { _, _ ->
                throw failed
            }
        }
    }
}

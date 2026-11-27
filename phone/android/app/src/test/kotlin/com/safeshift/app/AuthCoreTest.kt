package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 세션의 주인([AuthCore])을 검사한다. Flutter 화면과 네이티브 서비스가 동시에 갱신해도 refresh 토큰이
 * 한 번만 쓰이는지가 핵심이다. 두 번 쓰이면 늦은 쪽이 거절되어 작업자가 로그아웃된다.
 */
class AuthCoreTest {
    private class MemoryStore : SessionStore {
        var session: Session? = null

        // true면 Keystore 일시 오류처럼 읽기만 실패한다. 저장값은 그대로다.
        var unavailable = false
        override fun load(): Session? {
            if (unavailable) throw SessionUnavailableException(RuntimeException("keystore busy"))
            return session
        }
        override fun save(session: Session) {
            this.session = session
        }
        override fun clear() {
            session = null
        }
        override var lastLoginId: String? = null
        override var baseUrl: String? = "http://server"
    }

    private class FakeServer : AuthServer {
        val refreshes = AtomicInteger()
        val logouts = AtomicInteger()
        var refreshAnswer: (String) -> AuthResponse = { token -> AuthResponse.Tokens(session("$token+")) }
        var loginAnswer: AuthResponse = AuthResponse.Tokens(session("a1"))

        // 설정하면 갱신 요청이 이 신호를 받을 때까지 서버 응답을 기다린다.
        var refreshGate: CountDownLatch? = null
        val refreshStarted = CountDownLatch(1)

        override fun login(baseUrl: String, loginId: String, password: String) = loginAnswer
        override fun refresh(baseUrl: String, refreshToken: String): AuthResponse {
            refreshes.incrementAndGet()
            refreshStarted.countDown()
            refreshGate?.await(5, TimeUnit.SECONDS)
            // 실제 서버처럼 시간이 걸려야 동시 호출이 겹친다.
            Thread.sleep(50)
            return refreshAnswer(refreshToken.removePrefix("r-"))
        }
        override fun logout(baseUrl: String, accessToken: String) {
            logouts.incrementAndGet()
        }
    }

    private val store = MemoryStore()
    private val server = FakeServer()
    private val core = AuthCore(store, server)

    @Test
    fun loginSavesSessionAndLastLoginId() {
        val result = core.login("http://server", "worker01", "pw")

        assertEquals("a1", result.session?.accessToken)
        assertEquals("a1", store.session?.accessToken)
        // 마지막 아이디는 입력값이 아니라 서버가 돌려준 값이다.
        assertEquals("tester", store.lastLoginId)
    }

    @Test
    fun loginFailureMessages() {
        server.loginAnswer = AuthResponse.Rejected("아이디 또는 비밀번호가 올바르지 않습니다")
        assertEquals("아이디 또는 비밀번호가 올바르지 않습니다", core.login("u", "id", "pw").message)
        server.loginAnswer = AuthResponse.Rejected(null)
        assertEquals("로그인에 실패했습니다", core.login("u", "id", "pw").message)
        server.loginAnswer = AuthResponse.Unreachable
        assertEquals("서버에 연결할 수 없습니다", core.login("u", "id", "pw").message)
        assertNull(store.session)
    }

    @Test
    fun refreshRotatesTokens() {
        store.session = session("a1")

        assertEquals(RefreshOutcome.REFRESHED, core.refresh("a1"))
        assertEquals("a1+", store.session?.accessToken)
    }

    @Test
    fun refreshSkipsServerWhenAnotherCallerAlreadyRefreshed() {
        store.session = session("a2")

        assertEquals(RefreshOutcome.REFRESHED, core.refresh("a1"))
        assertEquals(0, server.refreshes.get())
        assertEquals("a2", store.session?.accessToken)
    }

    @Test
    fun concurrentCallersWithSameStaleTokenUseRefreshTokenOnce() {
        store.session = session("a1")
        val pool = Executors.newFixedThreadPool(4)
        val start = CountDownLatch(1)
        // 화면 2곳과 서비스 2곳이 같은 401을 동시에 받은 상황.
        val results = (1..4).map { pool.submit<RefreshOutcome> { start.await(); core.refresh("a1") } }
        start.countDown()
        val outcomes = results.map { it.get(5, TimeUnit.SECONDS) }
        pool.shutdown()

        assertEquals(1, server.refreshes.get())
        assertEquals(List(4) { RefreshOutcome.REFRESHED }, outcomes)
        assertEquals("a1+", store.session?.accessToken)
    }

    @Test
    fun rejectedRefreshClearsSessionButKeepsLastLoginId() {
        store.session = session("a1")
        store.lastLoginId = "worker01"
        server.refreshAnswer = { AuthResponse.Rejected("다시 로그인해 주세요") }

        assertEquals(RefreshOutcome.REJECTED, core.refresh("a1"))
        assertNull(store.session)
        assertEquals("worker01", store.lastLoginId)
    }

    @Test
    fun rejectedRefreshTellsAppSoItCanAskToLogInAgain() {
        // C-4: 서버가 갱신을 거절해 세션이 지워질 때만 알린다. 닿지 못했거나 다른 쪽이 먼저 갱신했으면 알리지 않는다.
        val revoked = mutableListOf<Session>()
        val noticing = AuthCore(store, server) { revoked += it }
        store.session = session("a1")
        server.refreshAnswer = { AuthResponse.Unreachable }
        assertEquals(RefreshOutcome.UNREACHABLE, noticing.refresh("a1"))
        assertEquals(RefreshOutcome.REFRESHED, noticing.refresh("old"))
        assertEquals(0, revoked.size)

        server.refreshAnswer = { AuthResponse.Rejected(null) }
        assertEquals(RefreshOutcome.REJECTED, noticing.refresh("a1"))
        assertEquals(listOf("a1"), revoked.map { it.accessToken })
        // 이미 지워진 뒤의 갱신은 서버에 보내지 않고 다시 알리지도 않는다.
        assertEquals(RefreshOutcome.REJECTED, noticing.refresh("a1"))
        assertEquals(1, revoked.size)
    }

    @Test
    fun failingRevokeCallbackStillReturnsRejected() {
        // 알림을 띄우다 예외가 나도 부른 쪽은 REJECTED를 받아 로그인 화면으로 간다.
        val failing = AuthCore(store, server) { error("알림 실패") }
        store.session = session("a1")
        server.refreshAnswer = { AuthResponse.Rejected(null) }
        assertEquals(RefreshOutcome.REJECTED, failing.refresh("a1"))
        assertNull(store.session)
    }

    @Test
    fun unreachableRefreshKeepsSession() {
        store.session = session("a1")
        server.refreshAnswer = { AuthResponse.Unreachable }

        assertEquals(RefreshOutcome.UNREACHABLE, core.refresh("a1"))
        assertEquals("a1", store.session?.accessToken)
    }

    @Test
    fun refreshWithoutSessionIsRejectedAndWithoutServerAddressIsUnreachable() {
        assertEquals(RefreshOutcome.REJECTED, core.refresh(null))
        store.session = session("a1")
        store.baseUrl = null
        assertEquals(RefreshOutcome.UNREACHABLE, core.refresh(null))
        assertEquals(0, server.refreshes.get())
    }

    @Test
    fun logoutCallsServerAndClears() {
        store.session = session("a1")

        core.logout()

        assertEquals(1, server.logouts.get())
        assertNull(store.session)
    }

    @Test
    fun importLegacyDoesNotOverwriteExistingSession() {
        store.session = session("current")

        core.importLegacy(session("old"), "worker01")

        assertEquals("current", store.session?.accessToken)
        assertEquals("tester", store.lastLoginId)
    }

    @Test
    fun importLegacyWithOnlyLoginId() {
        core.importLegacy(null, "worker01")

        assertNull(store.session)
        assertEquals("worker01", store.lastLoginId)
    }

    @Test
    fun readsDoNotWaitForARefreshThatIsWaitingOnTheServer() {
        store.session = session("a1")
        store.lastLoginId = "tester"
        val gate = CountDownLatch(1)
        server.refreshGate = gate
        val pool = Executors.newFixedThreadPool(2)
        // 네이티브 서비스가 갱신하며 서버를 기다리는 중.
        val refreshing = pool.submit<RefreshOutcome> { core.refresh("a1") }
        assertTrue(server.refreshStarted.await(5, TimeUnit.SECONDS))

        // 그사이 앱을 켜 저장값을 읽는다. 갱신이 끝나기 전에 답해야 한다.
        val read = pool.submit<Pair<Session?, String?>> { core.current() to core.lastLoginId() }
        val (current, loginId) = read.get(1, TimeUnit.SECONDS)
        gate.countDown()

        assertEquals("a1", current?.accessToken)
        assertEquals("tester", loginId)
        assertEquals(RefreshOutcome.REFRESHED, refreshing.get(5, TimeUnit.SECONDS))
        pool.shutdown()
    }

    @Test
    fun temporarilyUnreadableStoreKeepsTheSession() {
        store.session = session("a1")
        store.unavailable = true

        // REJECTED로 답하면 Flutter가 로그아웃해 저장값을 지우므로 UNREACHABLE이어야 한다.
        assertEquals(RefreshOutcome.UNREACHABLE, core.refresh("a1"))
        assertNull(core.current())
        assertEquals(0, server.refreshes.get())
        assertThrows(SessionUnavailableException::class.java) { core.importLegacy(session("old"), "old") }

        store.unavailable = false
        assertEquals("a1", store.session?.accessToken)
        assertEquals("a1", core.current()?.accessToken)
    }

    @Test
    fun logoutClearsEvenWhenTheStoreIsTemporarilyUnreadable() {
        store.session = session("a1")
        store.unavailable = true

        core.logout()

        // 서버에 보낼 토큰을 읽지 못했으므로 서버 호출은 건너뛴다.
        assertEquals(0, server.logouts.get())
        store.unavailable = false
        assertNull(store.session)
    }

    private companion object {
        fun session(access: String) = Session(access, "r-$access", 1, "tester", "시험", "WORKER")
    }
}

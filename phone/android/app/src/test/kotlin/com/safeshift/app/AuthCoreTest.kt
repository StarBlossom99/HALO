package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
        override fun load() = session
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

        override fun login(baseUrl: String, loginId: String, password: String) = loginAnswer
        override fun refresh(baseUrl: String, refreshToken: String): AuthResponse {
            refreshes.incrementAndGet()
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

    private companion object {
        fun session(access: String) = Session(access, "r-$access", 1, "tester", "시험", "WORKER")
    }
}

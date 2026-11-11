package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/**
 * 상태 보고 전송 결과 판정과 401 뒤 토큰 갱신을 검사한다(6단계, [ApiSender]). 판정이 틀리면 outbox가 보고를 잃거나
 * 영원히 막힌다.
 */
class ApiSenderTest {
    private val worker = Session("old-access", "refresh", 7, "worker07", "작업자", "WORKER")

    /** 메모리에 두는 세션 저장소. */
    private class MemoryStore(var session: Session?) : SessionStore {
        override fun load(): Session? = session
        override fun save(session: Session) {
            this.session = session
        }
        override fun clear() {
            session = null
        }
        override var lastLoginId: String? = null
        override var baseUrl: String? = "http://server"
    }

    /** 갱신에 [refreshResponse]를 돌려주는 가짜 서버. */
    private class FakeAuthServer(val refreshResponse: AuthResponse) : AuthServer {
        var refreshCalls = 0
        override fun login(baseUrl: String, loginId: String, password: String) = AuthResponse.Unreachable
        override fun refresh(baseUrl: String, refreshToken: String): AuthResponse {
            refreshCalls++
            return refreshResponse
        }
        override fun logout(baseUrl: String, accessToken: String) {}
    }

    /** 미리 정한 상태 코드를 차례로 돌려주고 받은 토큰을 기록한다. null이면 통신 실패다. 본문은 [responseBody]다. */
    private class FakeTransport(vararg statuses: Int?, private val responseBody: String? = null) : HttpTransport {
        private val queue = ArrayDeque(statuses.toList())
        val tokens = mutableListOf<String>()
        override fun send(method: String, url: String, body: String?, bearer: String): HttpResponse {
            tokens += bearer
            val status = queue.removeFirst() ?: throw IOException("network down")
            return HttpResponse(status, responseBody)
        }
    }

    private fun sender(
        transport: HttpTransport,
        session: Session? = worker,
        refresh: AuthResponse = AuthResponse.Tokens(worker.copy(accessToken = "new-access")),
    ) = ApiSender(AuthCore(MemoryStore(session), FakeAuthServer(refresh)), transport)

    @Test
    fun successIsSent() {
        assertEquals(SendResult.SENT, sender(FakeTransport(200)).send(7, "PUT", "/api/worker/status", "{}"))
    }

    @Test
    fun networkFailureAndServerErrorAreRetried() {
        assertEquals(SendResult.RETRY, sender(FakeTransport(null)).send(7, "PUT", "/x", "{}"))
        assertEquals(SendResult.RETRY, sender(FakeTransport(503)).send(7, "PUT", "/x", "{}"))
    }

    @Test
    fun badRequestIsDroppedSoLaterReportsAreNotBlocked() {
        assertEquals(SendResult.DROPPED, sender(FakeTransport(400)).send(7, "PUT", "/x", "{}"))
        assertEquals(SendResult.DROPPED, sender(FakeTransport(403)).send(7, "PUT", "/x", "{}"))
    }

    @Test
    fun unauthorizedRefreshesOnceAndResendsWithTheNewToken() {
        val transport = FakeTransport(401, 200)
        assertEquals(SendResult.SENT, sender(transport).send(7, "PUT", "/x", "{}"))
        assertEquals(listOf("old-access", "new-access"), transport.tokens)
    }

    @Test
    fun rejectedRefreshStopsSending() {
        val result = sender(FakeTransport(401), refresh = AuthResponse.Rejected(null)).send(7, "PUT", "/x", "{}")
        assertEquals(SendResult.NO_SESSION, result)
    }

    @Test
    fun unreachableRefreshIsRetried() {
        val result = sender(FakeTransport(401), refresh = AuthResponse.Unreachable).send(7, "PUT", "/x", "{}")
        assertEquals(SendResult.RETRY, result)
    }

    @Test
    fun noSessionOrAnotherAccountIsNotSent() {
        val transport = FakeTransport()
        assertEquals(SendResult.NO_SESSION, sender(transport, session = null).send(7, "PUT", "/x", "{}"))
        // 앞 계정의 보고를 새 계정 토큰으로 보내지 않고, 지우지도 않는다(PR #37 리뷰). 그 계정이 다시 로그인하면 보낸다.
        assertEquals(SendResult.NO_SESSION, sender(transport).send(8, "PUT", "/x", "{}"))
        assertEquals(emptyList<String>(), transport.tokens)
    }

    @Test
    fun replyCarriesServerCodeAndData() {
        // 근무 시작 403에 서버가 넣는 구분 코드(7단계, docs/guide.md "다시 동의 전의 틈").
        val forbidden = """{"success":false,"message":"수집 동의 후 근무를 시작할 수 있습니다","data":{"code":"CONSENT_REQUIRED"}}"""
        val reply = sender(FakeTransport(403, responseBody = forbidden)).call(7, "PUT", "/api/worker/phase", "{}")
        assertEquals(SendResult.DROPPED, reply.result)
        assertEquals("CONSENT_REQUIRED", reply.code())

        // 하트비트 응답의 consentAgreed.
        val ok = """{"success":true,"message":"OK","data":{"consentAgreed":false}}"""
        val heartbeat = sender(FakeTransport(200, responseBody = ok)).call(7, "POST", "/api/worker/heartbeat", "{}")
        assertEquals(false, heartbeat.data()?.getBoolean("consentAgreed"))

        // 코드가 없는 403이나 JSON이 아닌 본문은 코드가 없다.
        assertEquals(null, sender(FakeTransport(403, responseBody = "<html>")).call(7, "PUT", "/x", "{}").code())
        assertEquals(null, sender(FakeTransport(403)).call(7, "PUT", "/x", "{}").code())
    }
}

package com.safeshift.app

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import kotlin.concurrent.thread

/**
 * 서버 응답 판정을 검사한다. 2단계까지 Flutter `AuthService`가 하던 판정과 같아야 한다.
 * 세션을 끝내는 것(Rejected)은 서버가 토큰을 거절했을 때뿐이고, 서버 오류와 통신 실패는 Unreachable이다.
 */
class HttpAuthServerTest {
    // Android 단위 테스트에서는 JDK의 com.sun.net.httpserver를 쓸 수 없어, 요청 하나씩 답하는 작은 서버를 둔다.
    private lateinit var socket: ServerSocket
    @Volatile private var status = 200
    @Volatile private var body = ""
    @Volatile private var lastPath = ""
    @Volatile private var lastAuthorization: String? = null
    @Volatile private var lastRequestBody = ""
    private val api = HttpAuthServer(timeoutMs = 2_000)
    private val baseUrl get() = "http://127.0.0.1:${socket.localPort}"

    @Before
    fun start() {
        socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (true) {
                val client = try {
                    socket.accept()
                } catch (e: SocketException) {
                    return@thread
                }
                client.use { serve(it) }
            }
        }
    }

    /** 요청 줄, 헤더, Content-Length만큼의 본문을 읽고 정해 둔 응답을 보낸다. */
    private fun serve(client: java.net.Socket) {
        val input = BufferedInputStream(client.getInputStream())
        fun readLine(): String {
            val line = StringBuilder()
            while (true) {
                val c = input.read()
                if (c == -1 || c == '\n'.code) break
                if (c != '\r'.code) line.append(c.toChar())
            }
            return line.toString()
        }
        lastPath = readLine().split(' ').getOrElse(1) { "" }
        var length = 0
        var authorization: String? = null
        while (true) {
            val header = readLine()
            if (header.isEmpty()) break
            val (name, value) = header.split(':', limit = 2).map { it.trim() }
            if (name.equals("Content-Length", ignoreCase = true)) length = value.toInt()
            if (name.equals("Authorization", ignoreCase = true)) authorization = value
        }
        lastAuthorization = authorization
        lastRequestBody = ByteArray(length).also { input.readNBytes(it, 0, length) }.toString(Charsets.UTF_8)
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status X\r\nContent-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        client.getOutputStream().apply {
            write(head.toByteArray(Charsets.UTF_8))
            write(bytes)
            flush()
        }
    }

    @After
    fun stop() = socket.close()

    private fun reply(status: Int, body: String) {
        this.status = status
        this.body = body
    }

    private val tokens =
        """{"success":true,"message":"OK","data":{"accessToken":"a2","refreshToken":"r2","userId":3,""" +
            """"loginId":"worker02","name":"시험 작업자 2","role":"WORKER"}}"""

    @Test
    fun loginSuccessParsesSession() {
        reply(200, tokens)

        val response = api.login(baseUrl, "worker02", "pw") as AuthResponse.Tokens

        assertEquals("/api/auth/login", lastPath)
        assertTrue(lastRequestBody.contains("\"loginId\":\"worker02\""))
        assertEquals(Session("a2", "r2", 3, "worker02", "시험 작업자 2", "WORKER"), response.session)
    }

    @Test
    fun loginRejectedKeepsKoreanServerMessage() {
        reply(401, """{"success":false,"message":"아이디 또는 비밀번호가 올바르지 않습니다"}""")

        assertEquals(AuthResponse.Rejected("아이디 또는 비밀번호가 올바르지 않습니다"), api.login(baseUrl, "x", "y"))
    }

    @Test
    fun loginNonJsonIsUnreachable() {
        reply(502, "<html>Bad Gateway</html>")

        assertEquals(AuthResponse.Unreachable, api.login(baseUrl, "x", "y"))
    }

    @Test
    fun refreshSuccess() {
        reply(200, tokens)

        val response = api.refresh(baseUrl, "r1")

        assertEquals("/api/auth/refresh", lastPath)
        assertTrue(lastRequestBody.contains("\"refreshToken\":\"r1\""))
        assertEquals("a2", (response as AuthResponse.Tokens).session.accessToken)
    }

    @Test
    fun refreshRejectedByServer() {
        reply(401, """{"success":false,"message":"다시 로그인해 주세요"}""")

        assertEquals(AuthResponse.Rejected("다시 로그인해 주세요"), api.refresh(baseUrl, "r1"))
    }

    @Test
    fun refreshServerErrorIsUnreachable() {
        reply(500, """{"success":false,"message":"오류"}""")

        assertEquals(AuthResponse.Unreachable, api.refresh(baseUrl, "r1"))
    }

    @Test
    fun refreshNonJsonDependsOnStatus() {
        reply(401, "Unauthorized")
        assertEquals(AuthResponse.Rejected(null), api.refresh(baseUrl, "r1"))
        reply(403, "")
        assertEquals(AuthResponse.Rejected(null), api.refresh(baseUrl, "r1"))
        reply(404, "<html>Not Found</html>")
        assertEquals(AuthResponse.Unreachable, api.refresh(baseUrl, "r1"))
    }

    @Test
    fun noServerIsUnreachable() {
        // 열려 있지 않은 포트.
        val closedPort = ServerSocket(0).use { it.localPort }
        val nowhere = "http://127.0.0.1:$closedPort"

        assertEquals(AuthResponse.Unreachable, api.login(nowhere, "x", "y"))
        assertEquals(AuthResponse.Unreachable, api.refresh(nowhere, "r1"))
    }

    @Test
    fun logoutSendsBearerToken() {
        reply(200, """{"success":true,"message":"OK","data":null}""")

        api.logout(baseUrl, "a1")

        assertEquals("/api/auth/logout", lastPath)
        assertEquals("Bearer a1", lastAuthorization)
    }
}

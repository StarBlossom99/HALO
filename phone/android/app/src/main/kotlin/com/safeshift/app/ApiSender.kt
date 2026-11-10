package com.safeshift.app

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** 서버 호출 한 번의 결과. outbox가 행을 지울지, 다시 보낼지, 멈출지 정한다. */
enum class SendResult {
    /** 서버가 받았다(2xx). 서버가 오래된 보고라 버렸어도 여기에 든다. */
    SENT,

    /** 다시 보내도 받지 않을 요청(400·403·404 등)이다. 지운다. */
    DROPPED,

    /** 통신 실패, 서버 오류, 갱신 실패. 간격을 늘려 다시 보낸다. */
    RETRY,

    /**
     * 로그인 세션이 없거나(서버가 refresh 토큰을 거절해 지워짐) 지금 세션이 보고한 계정이 아니다. 행을 지우지 않고
     * 그 계정이 다시 로그인할 때까지 보내지 않는다.
     */
    NO_SESSION,
}

/** HTTP 요청 하나를 보내고 상태 코드를 돌려주는 부분. 테스트에서 가짜로 바꾼다. 통신이 실패하면 [IOException]. */
fun interface HttpTransport {
    fun send(method: String, url: String, body: String?, bearer: String): Int
}

/**
 * 로그인 토큰을 붙여 작업자 API를 부른다(6단계). 토큰은 [AuthCore]에서만 읽고, 401이면 `refresh(받은 토큰)`을 한 번
 * 부른 뒤 다시 보낸다(2026-11-09, phone/README.md "로그인"). Android API를 쓰지 않아 JVM 단위 테스트로 검사한다.
 * 메인 스레드에서 부르지 않는다.
 */
class ApiSender(private val auth: AuthCore, private val transport: HttpTransport = UrlConnectionTransport()) {

    /** [userId] 계정의 보고를 보낸다. 지금 로그인한 계정이 다르면 그 계정 토큰으로 보내지 않고 [SendResult.NO_SESSION]이다. */
    fun send(userId: Long, method: String, path: String, body: String?): SendResult {
        val session = auth.current() ?: return SendResult.NO_SESSION
        if (session.userId != userId) return SendResult.NO_SESSION
        val baseUrl = auth.baseUrl() ?: return SendResult.RETRY
        var token = session.accessToken
        for (attempt in 0..1) {
            val status = try {
                transport.send(method, baseUrl + path, body, token)
            } catch (e: IOException) {
                return SendResult.RETRY
            }
            when {
                status in 200..299 -> return SendResult.SENT
                status == 401 && attempt == 0 -> when (auth.refresh(token)) {
                    RefreshOutcome.REFRESHED -> token = auth.current()?.accessToken ?: return SendResult.NO_SESSION
                    RefreshOutcome.REJECTED -> return SendResult.NO_SESSION
                    RefreshOutcome.UNREACHABLE -> return SendResult.RETRY
                }
                status == 401 || status == 408 || status == 429 || status >= 500 -> return SendResult.RETRY
                else -> return SendResult.DROPPED
            }
        }
        return SendResult.RETRY
    }
}

/** [HttpURLConnection]으로 JSON 요청을 보낸다. 응답 본문은 읽어 버린다(연결을 다시 쓰게 하기 위해서). */
class UrlConnectionTransport(private val timeoutMs: Int = 10_000) : HttpTransport {
    override fun send(method: String, url: String, body: String?, bearer: String): Int {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Authorization", "Bearer $bearer")
            if (body != null) {
                connection.doOutput = true
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            (if (status >= 400) connection.errorStream else connection.inputStream)?.use { it.readBytes() }
            return status
        } finally {
            connection.disconnect()
        }
    }
}

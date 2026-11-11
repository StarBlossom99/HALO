package com.safeshift.app

import org.json.JSONObject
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

/** HTTP 응답 하나. 본문을 읽지 못했으면 [body]가 null이다. */
data class HttpResponse(val status: Int, val body: String?)

/**
 * 서버 호출 결과와 마지막 응답. 응답을 받지 못했으면(통신 실패, 세션 없음) [status]가 0이고 [body]가 null이다.
 * 7단계부터 하트비트 응답의 `consentAgreed`와 근무 시작 403의 `data.code`를 읽으려고 본문도 돌려준다.
 */
data class SendReply(val result: SendResult, val status: Int = 0, val body: String? = null) {
    /** `{success, message, data}` 응답의 `data`. 없거나 JSON이 아니면 null이다. */
    fun data(): JSONObject? = try {
        body?.let { JSONObject(it).optJSONObject("data") }
    } catch (e: Exception) {
        null
    }

    /** 서버 구분 코드(`data.code`, 예: CONSENT_REQUIRED). 없으면 null이다. */
    fun code(): String? = data()?.optString("code")?.takeIf { it.isNotEmpty() }
}

/** HTTP 요청 하나를 보내고 상태 코드와 본문을 돌려주는 부분. 테스트에서 가짜로 바꾼다. 통신이 실패하면 [IOException]. */
fun interface HttpTransport {
    fun send(method: String, url: String, body: String?, bearer: String): HttpResponse
}

/**
 * 로그인 토큰을 붙여 작업자 API를 부른다(6단계). 토큰은 [AuthCore]에서만 읽고, 401이면 `refresh(받은 토큰)`을 한 번
 * 부른 뒤 다시 보낸다(2026-11-09, phone/README.md "로그인"). Android API를 쓰지 않아 JVM 단위 테스트로 검사한다.
 * 메인 스레드에서 부르지 않는다.
 */
class ApiSender(private val auth: AuthCore, private val transport: HttpTransport = UrlConnectionTransport()) {

    /** [userId] 계정의 보고를 보낸다. 지금 로그인한 계정이 다르면 그 계정 토큰으로 보내지 않고 [SendResult.NO_SESSION]이다. */
    fun send(userId: Long, method: String, path: String, body: String?): SendResult = call(userId, method, path, body).result

    /** [send]와 같고, 응답 상태 코드와 본문도 함께 돌려준다. */
    fun call(userId: Long, method: String, path: String, body: String?): SendReply {
        val session = auth.current() ?: return SendReply(SendResult.NO_SESSION)
        if (session.userId != userId) return SendReply(SendResult.NO_SESSION)
        val baseUrl = auth.baseUrl() ?: return SendReply(SendResult.RETRY)
        var token = session.accessToken
        for (attempt in 0..1) {
            val response = try {
                transport.send(method, baseUrl + path, body, token)
            } catch (e: IOException) {
                return SendReply(SendResult.RETRY)
            }
            val status = response.status
            when {
                status in 200..299 -> return SendReply(SendResult.SENT, status, response.body)
                status == 401 && attempt == 0 -> when (auth.refresh(token)) {
                    RefreshOutcome.REFRESHED -> token = auth.current()?.accessToken ?: return SendReply(SendResult.NO_SESSION)
                    RefreshOutcome.REJECTED -> return SendReply(SendResult.NO_SESSION)
                    RefreshOutcome.UNREACHABLE -> return SendReply(SendResult.RETRY)
                }
                status == 401 || status == 408 || status == 429 || status >= 500 ->
                    return SendReply(SendResult.RETRY, status, response.body)
                else -> return SendReply(SendResult.DROPPED, status, response.body)
            }
        }
        return SendReply(SendResult.RETRY)
    }
}

/** [HttpURLConnection]으로 JSON 요청을 보내고 응답 본문을 UTF-8 글로 읽는다. */
class UrlConnectionTransport(private val timeoutMs: Int = 10_000) : HttpTransport {
    override fun send(method: String, url: String, body: String?, bearer: String): HttpResponse {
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
            val text = (if (status >= 400) connection.errorStream else connection.inputStream)
                ?.use { it.readBytes().toString(Charsets.UTF_8) }
            return HttpResponse(status, text)
        } finally {
            connection.disconnect()
        }
    }
}

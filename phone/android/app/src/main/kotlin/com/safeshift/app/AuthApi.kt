package com.safeshift.app

import org.json.JSONException
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** 로그인 세션. 서버의 로그인·갱신 응답(`data`)과 같은 값이다. */
data class Session(
    val accessToken: String,
    val refreshToken: String,
    val userId: Long,
    val loginId: String,
    val name: String,
    val role: String,
) {
    /** Flutter로 넘길 값. 키 이름은 lib/common/auth/auth_service.dart와 같아야 한다. */
    fun toMap(): Map<String, Any> = mapOf(
        "accessToken" to accessToken,
        "refreshToken" to refreshToken,
        "userId" to userId,
        "loginId" to loginId,
        "name" to name,
        "role" to role,
    )

    /** 저장용 JSON. */
    fun toJson(): String = JSONObject(toMap()).toString()

    companion object {
        /** 서버 응답의 `data`나 저장한 JSON을 읽는다. 값이 빠져 있으면 [JSONException]을 던진다. */
        fun fromJson(json: JSONObject) = Session(
            accessToken = json.getString("accessToken"),
            refreshToken = json.getString("refreshToken"),
            userId = json.getLong("userId"),
            loginId = json.getString("loginId"),
            name = json.getString("name"),
            role = json.getString("role"),
        )

        /** Flutter가 넘긴 Map을 읽는다. 값이 빠져 있으면 null이다. */
        fun fromMap(map: Map<*, *>): Session? {
            return Session(
                accessToken = map["accessToken"] as? String ?: return null,
                refreshToken = map["refreshToken"] as? String ?: return null,
                userId = (map["userId"] as? Number)?.toLong() ?: return null,
                loginId = map["loginId"] as? String ?: return null,
                name = map["name"] as? String ?: return null,
                role = map["role"] as? String ?: return null,
            )
        }
    }
}

/** 서버 인증 API의 응답을 세션 판단에 필요한 세 가지로 줄인 결과. */
sealed interface AuthResponse {
    /** 새 토큰을 받았다. */
    data class Tokens(val session: Session) : AuthResponse

    /** 서버가 거절했다. 로그인이면 [message]를 화면에 보여 준다. */
    data class Rejected(val message: String?) : AuthResponse

    /** 서버에 닿지 못했다. 토큰이 틀렸다는 뜻이 아니다. */
    data object Unreachable : AuthResponse
}

/** 서버 인증 API. [AuthCore] 테스트에서 가짜로 바꿀 수 있게 인터페이스로 둔다. */
interface AuthServer {
    fun login(baseUrl: String, loginId: String, password: String): AuthResponse
    fun refresh(baseUrl: String, refreshToken: String): AuthResponse

    /** 서버의 refresh 토큰을 지운다. 실패해도 폰 세션은 지우므로 결과를 돌려주지 않는다. */
    fun logout(baseUrl: String, accessToken: String)
}

/**
 * 서버의 로그인·갱신·로그아웃 API(`/api/auth/login` 등)를 부르는 HTTP 구현. Android API를 쓰지 않아 JVM 단위 테스트로 검사한다.
 * 메인 스레드에서 부르지 않는다(최대 [timeoutMs]씩 기다린다).
 *
 * 응답 판정은 Flutter에 있던 기존 규칙(2단계)과 같다. 세션을 끝내는 판정은 서버가 토큰을 거절했을 때뿐이다.
 */
class HttpAuthServer(private val timeoutMs: Int = 10_000) : AuthServer {

    override fun login(baseUrl: String, loginId: String, password: String): AuthResponse {
        return try {
            val body = JSONObject().put("loginId", loginId).put("password", password).toString()
            val (_, text) = post("$baseUrl/api/auth/login", body, bearer = null)
            val json = JSONObject(text)
            if (!json.optBoolean("success", false)) {
                AuthResponse.Rejected(json.stringOrNull("message"))
            } else {
                AuthResponse.Tokens(Session.fromJson(json.getJSONObject("data")))
            }
        } catch (e: Exception) {
            // 통신 실패와 해석할 수 없는 응답은 모두 "서버에 연결할 수 없음"으로 보여 준다.
            AuthResponse.Unreachable
        }
    }

    override fun refresh(baseUrl: String, refreshToken: String): AuthResponse {
        val (status, text) = try {
            post("$baseUrl/api/auth/refresh", JSONObject().put("refreshToken", refreshToken).toString(), bearer = null)
        } catch (e: Exception) {
            return AuthResponse.Unreachable
        }
        if (status >= 500) return AuthResponse.Unreachable
        return try {
            val json = JSONObject(text)
            if (!json.optBoolean("success", false)) {
                AuthResponse.Rejected(json.stringOrNull("message"))
            } else {
                AuthResponse.Tokens(Session.fromJson(json.getJSONObject("data")))
            }
        } catch (e: JSONException) {
            // JSON이 아닌 본문(프록시 오류 화면 등)은 토큰에 대한 판정이 아니다.
            if (status == 401 || status == 403) AuthResponse.Rejected(null) else AuthResponse.Unreachable
        }
    }

    override fun logout(baseUrl: String, accessToken: String) {
        try {
            post("$baseUrl/api/auth/logout", body = null, bearer = accessToken)
        } catch (e: Exception) {
            // 폰 세션은 호출한 쪽이 어차피 지운다.
        }
    }

    /** POST를 보내고 (상태 코드, 본문)을 돌려준다. 통신이 실패하면 예외를 던진다. */
    private fun post(url: String, body: String?, bearer: String?): Pair<Int, String> {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = timeoutMs
            connection.readTimeout = timeoutMs
            connection.setRequestProperty("Content-Type", "application/json")
            if (bearer != null) connection.setRequestProperty("Authorization", "Bearer $bearer")
            connection.doOutput = true
            connection.outputStream.use { it.write((body ?: "").toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val text = stream?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return status to text
        } finally {
            connection.disconnect()
        }
    }

    /** 값이 없거나 null이면 null을 돌려준다. `optString`은 이때 빈 문자열이나 "null"을 돌려주기 때문이다. */
    private fun JSONObject.stringOrNull(key: String): String? = if (has(key) && !isNull(key)) getString(key) else null
}

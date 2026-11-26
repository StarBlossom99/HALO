package com.safeshift.app

/** 토큰 갱신 결과. Flutter의 `RefreshOutcome`과 이름이 같아야 한다. */
enum class RefreshOutcome { REFRESHED, REJECTED, UNREACHABLE }

/** 로그인 결과. 실패하면 [message]를 화면에 보여 준다. */
data class LoginResult(val session: Session?, val message: String?)

/** 저장된 세션을 지금은 읽을 수 없지만 지우면 안 되는 경우(Keystore 일시 오류 등). */
class SessionUnavailableException(cause: Throwable) : Exception(cause)

/**
 * 세션 저장소. 실제로는 [AuthStore], 테스트에서는 메모리 구현을 쓴다. 여러 스레드에서 동시에 읽어도 된다.
 */
interface SessionStore {
    /**
     * 저장된 세션. 없거나 다시는 풀 수 없으면(백업 복원, 키 분실, 손상) null이다. 지금만 읽을 수 없으면
     * [SessionUnavailableException]을 던지고 저장값은 남긴다.
     */
    fun load(): Session?
    fun save(session: Session)

    /** 세션을 지운다. 로그인 화면의 아이디 칸을 채우도록 마지막 아이디는 남긴다. */
    fun clear()

    /** 마지막으로 로그인한 아이디. 로그아웃해도 남는다. */
    var lastLoginId: String?

    /** 서버 주소. Flutter가 앱을 켤 때와 로그인할 때 알려 주고, 화면 없이 도는 서비스도 이 값을 쓴다. */
    var baseUrl: String?
}

/**
 * 로그인 세션의 주인. 토큰을 읽고 바꾸는 곳은 앱 전체에서 여기 하나다(2026-11-09).
 *
 * refresh 토큰은 갱신에 쓰면 서버가 유예 시간(30분) 뒤에 무효로 만든다. Flutter 화면과 네이티브 서비스
 * (6단계 상태 전송·하트비트)가 토큰을 각자 들고 갱신하면, 옛 토큰을 들고 있던 쪽이 유예가 지난 뒤 거절되어
 * 멀쩡한 세션이 끝난다. 그래서 모든 갱신이 이 객체를 거치고, 세션을
 * 바꾸는 함수(로그인·갱신·로그아웃·이전)는 잠금을 걸어 한 번에 하나씩 처리한다. 메인 스레드에서 부르지
 * 않는다(서버 응답을 최대 10초 기다린다).
 *
 * 읽기([current], [lastLoginId])와 [configure]는 잠금을 걸지 않는다. 갱신이 서버를 기다리는 동안 앱 시작이
 * 막히지 않게 하기 위해서다(PR #23 리뷰). 갱신 중에 읽으면 옛 토큰이 나올 수 있지만, 그 토큰으로 401을 받아
 * [refresh]를 부르면 이미 바뀐 것을 보고 서버에 다시 보내지 않는다.
 */
class AuthCore(
    private val store: SessionStore,
    private val server: AuthServer,
    // 서버가 갱신을 거절해 세션을 지웠을 때 부른다(C-4, 2026-11-26 팀 결정). 작업자가 모르는 채 로그아웃되지 않게
    // 앱이 "다시 로그인해 주세요" 알림을 띄운다. 지워진 세션을 넘긴다. 잠금 안에서 부르므로 오래 걸리는 일을 하지 않는다.
    private val onRevoked: (Session) -> Unit = {},
) {

    /** 저장된 세션. 없거나 지금 읽을 수 없으면 null이다. 읽을 수 없을 때도 저장값은 지우지 않는다. */
    fun current(): Session? = try {
        store.load()
    } catch (e: SessionUnavailableException) {
        null
    }

    /** 마지막으로 로그인한 아이디. */
    fun lastLoginId(): String? = store.lastLoginId

    /** 기억한 서버 주소. 화면 없이 도는 서비스(6단계 상태 전송)가 서버를 부를 때 쓴다. 없으면 null이다. */
    fun baseUrl(): String? = store.baseUrl

    /** 서버 주소를 기억한다. */
    fun configure(baseUrl: String) {
        store.baseUrl = baseUrl
    }

    /** 아이디와 비밀번호로 로그인하고 세션을 저장한다. 어느 쪽이 틀렸는지는 서버 메시지를 그대로 쓴다. */
    @Synchronized
    fun login(baseUrl: String, loginId: String, password: String): LoginResult {
        store.baseUrl = baseUrl
        return when (val response = server.login(baseUrl, loginId, password)) {
            is AuthResponse.Tokens -> {
                store.save(response.session)
                store.lastLoginId = response.session.loginId
                LoginResult(response.session, null)
            }
            is AuthResponse.Rejected -> LoginResult(null, response.message ?: "로그인에 실패했습니다")
            AuthResponse.Unreachable -> LoginResult(null, "서버에 연결할 수 없습니다")
        }
    }

    /**
     * access 토큰을 갱신한다. [staleAccessToken]은 부른 쪽이 들고 있던(401을 받은) access 토큰이다.
     *
     * 저장된 토큰이 이미 그것과 다르면 다른 쪽이 먼저 갱신한 것이므로 서버에 보내지 않고 REFRESHED를
     * 돌려준다. 부른 쪽은 [current]로 새 토큰을 읽는다. 서버가 거절하면 세션을 지우고 [onRevoked]를 부른다. 그 refresh
     * 토큰은 다시 쓸 수 없기 때문이다(30분 넘게 끊겼다 돌아온 경우 등). 서버에 닿지 못하거나 저장값을 지금 읽을 수 없으면
     * 세션을 그대로 둔다.
     */
    @Synchronized
    fun refresh(staleAccessToken: String?): RefreshOutcome {
        val session = try {
            store.load()
        } catch (e: SessionUnavailableException) {
            // REJECTED로 답하면 부른 쪽이 로그아웃하며 저장값을 지운다.
            return RefreshOutcome.UNREACHABLE
        } ?: return RefreshOutcome.REJECTED
        if (staleAccessToken != null && session.accessToken != staleAccessToken) return RefreshOutcome.REFRESHED
        val baseUrl = store.baseUrl ?: return RefreshOutcome.UNREACHABLE
        return when (val response = server.refresh(baseUrl, session.refreshToken)) {
            is AuthResponse.Tokens -> {
                store.save(response.session)
                RefreshOutcome.REFRESHED
            }
            is AuthResponse.Rejected -> {
                store.clear()
                // 알림을 띄우다 실패해도 갱신 결과(REJECTED)는 그대로 돌려준다.
                runCatching { onRevoked(session) }
                RefreshOutcome.REJECTED
            }
            AuthResponse.Unreachable -> RefreshOutcome.UNREACHABLE
        }
    }

    /** 서버의 refresh 토큰을 지우고 폰 세션도 지운다. 서버 호출이 실패해도 폰 세션은 지운다. */
    @Synchronized
    fun logout() {
        // 로그아웃은 사용자가 고른 것이므로 저장값을 읽지 못해도 지운다. 서버 호출만 건너뛴다.
        val session = current()
        val baseUrl = store.baseUrl
        if (session != null && baseUrl != null) server.logout(baseUrl, session.accessToken)
        store.clear()
    }

    /**
     * 예전 앱(Flutter가 토큰을 저장하던 버전)의 세션을 한 번 옮겨 온다. 이미 세션이 있으면 덮어쓰지 않는다.
     * 옮길 세션이 없어도 마지막 아이디는 옮긴다.
     */
    @Synchronized
    fun importLegacy(session: Session?, loginId: String?) {
        // 지금 세션을 읽을 수 없으면 load()가 던진 예외로 멈추고 덮어쓰지 않는다. Flutter는 예전 값을 지우지
        // 않으므로 다음 시작 때 다시 시도한다.
        if (session != null && store.load() == null) store.save(session)
        if (store.lastLoginId == null) store.lastLoginId = session?.loginId ?: loginId
    }
}

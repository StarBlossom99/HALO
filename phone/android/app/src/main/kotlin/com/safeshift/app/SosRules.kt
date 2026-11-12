package com.safeshift.app

import org.json.JSONObject

/**
 * 작업자 폰이 보는 SOS 진행 단계(9단계). 화면(lib/common/watch/watch_link.dart `SosStage`)과 이름이 같아야 한다.
 *
 * 보내는 중 → 서버 접수 → 관리자 확인 → (대응 완료 | 작업자 취소) 순서로만 나아간다. 닫힌 단계(대응 완료·취소)는 다음 SOS를
 * 누를 때까지 마지막 결과로 화면에 남는다.
 */
enum class SosStage {
    // SOS를 열어 outbox에 넣었고 서버가 아직 받지 않았다(통신이 끊겼으면 여기서 계속 재시도).
    SENDING,

    // 서버가 SOS 보고를 받았다(알림을 만들고 관리자 푸시를 보냄).
    RECEIVED,

    // 관리자가 확인했다(SOS_ACKNOWLEDGED 푸시나 하트비트 응답).
    ACKNOWLEDGED,

    // 관리자가 대응 완료했다. 폰이 SOS 사유를 닫았다.
    RESOLVED,

    // 작업자가 취소했다. 폰이 SOS 사유를 닫고 취소 표시를 실어 보냈다.
    CANCELLED;

    /** SOS가 끝났는지(사유가 닫힘). */
    val closed: Boolean get() = this == RESOLVED || this == CANCELLED
}

/**
 * 위치를 어디까지 보냈는지(9단계). 위치는 SOS를 붙잡지 않고 따로 보낸다(docs/step-plan.md 9단계 설계).
 */
enum class SosLocation {
    // 위치를 찾는 중.
    LOCATING,

    // 위치를 찾아 outbox에 넣었다(서버에 가는 것은 outbox가 SOS 보고 뒤에 보낸다).
    QUEUED,

    // 권한이 없거나 위치 서비스가 꺼져 있거나 시간 안에 찾지 못했다. 서버 알림에 위치가 비어 있다.
    UNAVAILABLE,
}

/**
 * 계정 하나의 마지막 SOS(폰 내부 DB `status.db`의 `sos_state`, 계정마다 한 행).
 *
 * @param clientEventId SOS를 연 상태 보고의 번호. 서버 알림은 이 번호로 만들어지므로 푸시·하트비트와 맞춰 볼 때 쓴다.
 * @param openedAt SOS를 누른 폰 시각(ms)
 * @param changedAt 마지막으로 단계가 바뀐 폰 시각(ms)
 */
data class SosRecord(
    val clientEventId: String,
    val openedAt: Long,
    val stage: SosStage,
    val location: SosLocation,
    val changedAt: Long,
)

/** 서버 쪽 SOS 상태(푸시나 하트비트)를 받고 폰이 할 일. */
enum class SosServerAction {
    // 할 일 없음(다른 SOS, 이미 반영함, 이미 닫힘).
    NONE,

    // 서버 접수로 표시한다.
    MARK_RECEIVED,

    // 관리자 확인으로 표시한다.
    MARK_ACKNOWLEDGED,

    // 관리자 대응 완료: SOS 사유를 닫아 보고한다.
    CLOSE_RESOLVED,
}

/** SOS 처리 규칙(9단계). Android API를 쓰지 않아 JVM 단위 테스트로 검사한다. */
object SosRules {
    // 서버 `alerts.alert_status` 값(서버 Alert.AlertStatus와 같음).
    const val SERVER_OPEN = "OPEN"
    const val SERVER_ACKNOWLEDGED = "ACKNOWLEDGED"
    const val SERVER_RESOLVED = "RESOLVED"

    /**
     * 폰의 마지막 SOS [record]에 서버 상태 [serverStatus]가 왔을 때 할 일. [clientEventId]가 다르면 다른 SOS(앞 SOS의 늦은 푸시,
     * 다시 설치하기 전의 SOS)이므로 아무것도 하지 않는다. 이미 닫힌 SOS도 그대로 둔다(먼저 닫은 쪽이 남음: 취소한 뒤 온 해제는 무시).
     * 단계는 앞으로만 간다. 확인 푸시가 하트비트보다 늦게 와도 '관리자 확인'이 '서버 접수'로 돌아가지 않는다.
     */
    fun onServer(record: SosRecord?, clientEventId: String?, serverStatus: String?): SosServerAction {
        if (record == null || clientEventId == null || record.clientEventId != clientEventId) return SosServerAction.NONE
        if (record.stage.closed) return SosServerAction.NONE
        return when (serverStatus) {
            SERVER_OPEN -> if (record.stage == SosStage.SENDING) SosServerAction.MARK_RECEIVED else SosServerAction.NONE
            SERVER_ACKNOWLEDGED -> if (record.stage == SosStage.ACKNOWLEDGED) SosServerAction.NONE else SosServerAction.MARK_ACKNOWLEDGED
            SERVER_RESOLVED -> SosServerAction.CLOSE_RESOLVED
            // CANCELLED는 이 폰이 취소한 것이라 이미 닫혀 있고, 모르는 값은 건드리지 않는다.
            else -> SosServerAction.NONE
        }
    }

    /**
     * 서버가 받은 상태 보고 [body]가 [record]의 SOS를 연 보고면 true다. outbox가 그 보고를 보내는 데 성공했을 때 '서버 접수'로
     * 바꾸려고 쓴다.
     */
    fun opensRecord(body: String, record: SosRecord?): Boolean {
        if (record == null || record.stage != SosStage.SENDING) return false
        return eventIdOf(body) == record.clientEventId
    }

    /** 보고 본문의 `clientEventId`. 없거나 읽을 수 없으면 null이다. */
    fun eventIdOf(body: String): String? = try {
        JSONObject(body).optString("clientEventId").ifEmpty { null }
    } catch (e: Exception) {
        null
    }

    /** SOS 위치 보고 본문(`PUT /api/worker/sos/location`). 서버가 소수 6자리로 반올림한다. */
    fun locationBody(clientEventId: String, latitude: Double, longitude: Double): String =
        JSONObject()
            .put("clientEventId", clientEventId)
            .put("latitude", latitude)
            .put("longitude", longitude)
            .toString()

    /** 위도·경도가 서버가 받는 범위 안인지(서버도 400으로 거절한다). NaN도 거른다. */
    fun validLocation(latitude: Double, longitude: Double): Boolean =
        latitude in -90.0..90.0 && longitude in -180.0..180.0
}

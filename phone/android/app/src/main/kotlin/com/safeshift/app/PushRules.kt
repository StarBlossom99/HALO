package com.safeshift.app

/**
 * 서버가 보낸 알림 푸시 하나(8단계). 키는 서버 `push/AlertPushService.payload`와 같아야 한다.
 * 생체 신호는 없고, 알림을 띄우고 상세로 가는 데 필요한 값만 있다.
 */
data class AlertPush(
    val alertId: Long,
    val userId: Long?,
    val workerName: String,
    val reasonCode: String,
    val message: String,
    // 긴급(SOS·낙상)이면 긴급 채널(다른 진동)로 띄운다.
    val urgent: Boolean,
    // 서버가 받은 시각과 보낸 시각(ISO-8601, 서버 시계). 지연 기록용이다.
    val receivedAt: String?,
    val sentAt: String?,
)

/**
 * 푸시 처리 규칙(8단계). Android API를 쓰지 않아 JVM 단위 테스트로 검사한다.
 * 실제 수신·알림·보고는 [SafeShiftMessagingService]와 [AlertNotifier]가 한다.
 */
object PushRules {
    /** 알림 푸시의 종류 값. 서버 `AlertPushService.TYPE_ALERT`와 같다. */
    const val TYPE_ALERT = "ALERT"

    // 같은 알림을 두 번 울리지 않으려고 기억하는 최근 알림 번호 수. 알림 하나는 5분 재알림 억제가 있어 넉넉하다.
    const val RECENT_LIMIT = 100

    // 일반 알림 진동: 0.4초 두 번. 긴급(SOS·낙상): 0.8초 다섯 번으로 길고 많게 해 손에 쥐지 않아도 구분되게 한다.
    // 첫 값은 시작 전 대기(ms)이고 이후 켜짐·꺼짐이 번갈아 온다(Android VibrationEffect 형식).
    val VIBRATE_NORMAL = longArrayOf(0, 400, 200, 400)
    val VIBRATE_URGENT = longArrayOf(0, 800, 300, 800, 300, 800, 300, 800, 300, 800)

    /** 데이터 메시지 [data]를 알림 푸시로 읽는다. 종류가 다르거나 알림 번호·사유가 없으면 null이다(다른 종류는 9단계). */
    fun parse(data: Map<String, String>): AlertPush? {
        if (data["type"] != TYPE_ALERT) return null
        val alertId = data["alertId"]?.toLongOrNull() ?: return null
        val reason = data["reasonCode"]?.takeIf { it.isNotBlank() } ?: return null
        return AlertPush(
            alertId = alertId,
            userId = data["userId"]?.toLongOrNull(),
            workerName = data["workerName"].orEmpty(),
            reasonCode = reason,
            message = data["message"].orEmpty().ifBlank { reason },
            urgent = data["urgent"] == "true",
            receivedAt = data["receivedAt"],
            sentAt = data["sentAt"],
        )
    }

    /**
     * 최근에 울린 알림 번호 [recent](오래된 것부터)에 [alertId]를 더한 목록을 준다. 이미 있으면 null이라 다시 울리지 않는다
     * (FCM이 같은 메시지를 다시 보내거나, 서버가 재시도한 경우. 8단계 완료 기준 "같은 알림이 두 번 울리지 않는다").
     * [RECENT_LIMIT]을 넘으면 오래된 것부터 버린다.
     */
    fun remember(recent: List<Long>, alertId: Long): List<Long>? {
        if (alertId in recent) return null
        return (recent + alertId).takeLast(RECENT_LIMIT)
    }

    /** 알림 제목. 예: "작업자1 · 워치 미착용". 이름이 없으면 사유 문구만 쓴다. */
    fun title(push: AlertPush): String =
        if (push.workerName.isBlank()) push.message else "${push.workerName} · ${push.message}"

    /** 알림 번호로 Android 알림 id를 정한다. 같은 알림은 같은 id라 다시 와도 한 줄만 남는다. 다른 알림(2001 등)과 겹치지 않게 띄운다. */
    fun notificationId(alertId: Long): Int = (100_000 + (alertId % 1_000_000_000L)).toInt()
}

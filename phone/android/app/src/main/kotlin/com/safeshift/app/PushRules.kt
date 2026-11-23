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
    // 긴급(SOS)이면 긴급 채널(다른 진동)로 띄운다.
    val urgent: Boolean,
    // 서버가 받은 시각과 보낸 시각(ISO-8601, 서버 시계). 지연 기록용이다.
    val receivedAt: String?,
    val sentAt: String?,
    // 미확인 재알림 회차(14단계, 1~3). 첫 알림은 0이다. 서버 `AlertPushService.payload`의 `repeat` 키.
    val repeat: Int = 0,
)

/**
 * 작업자 폰으로 오는 SOS 처리 푸시(9단계). 키는 서버 `push/SosPushService.workerPayload`와 같다.
 * 폰은 [clientEventId]로 자기가 연 SOS인지 맞춰 본다(같은 작업자가 SOS를 다시 눌렀을 때 앞 SOS의 해제가 새 SOS를 닫지 않게).
 *
 * @param resolved 참이면 대응 완료(SOS_RESOLVED), 거짓이면 관리자 확인(SOS_ACKNOWLEDGED)
 */
data class SosPush(val alertId: Long, val clientEventId: String, val resolved: Boolean)

/**
 * 푸시 처리 규칙(8단계). Android API를 쓰지 않아 JVM 단위 테스트로 검사한다.
 * 실제 수신·알림·보고는 [SafeShiftMessagingService]와 [AlertNotifier]가 한다.
 */
object PushRules {
    /** 알림 푸시의 종류 값. 서버 `AlertPushService.TYPE_ALERT`와 같다. */
    const val TYPE_ALERT = "ALERT"

    /** SOS 처리 푸시의 종류 값(9단계). 서버 `SosPushService.TYPE_*`와 같다. */
    const val TYPE_SOS_ACKNOWLEDGED = "SOS_ACKNOWLEDGED"
    const val TYPE_SOS_RESOLVED = "SOS_RESOLVED"
    const val TYPE_SOS_CANCELLED = "SOS_CANCELLED"

    /** 관리자 폰으로 오는 'SOS를 누가 확인·대응 완료함' 푸시(SOS 2차). 서버 `SosPushService.TYPE_HANDLED`와 같다. */
    const val TYPE_SOS_HANDLED = "SOS_HANDLED"

    /** 생체 이상 대응 완료 푸시의 종류 값(11단계). 서버 `SosPushService.TYPE_VITAL_RESOLVED`와 같다. */
    const val TYPE_VITAL_RESOLVED = "VITAL_RESOLVED"

    // 같은 알림을 두 번 울리지 않으려고 기억하는 최근 알림 번호 수. 알림 하나는 5분 재알림 억제가 있어 넉넉하다.
    const val RECENT_LIMIT = 100

    // 일반 알림 진동: 0.4초 두 번. 긴급(SOS): 0.8초 다섯 번으로 길고 많게 해 손에 쥐지 않아도 구분되게 한다.
    // 첫 값은 시작 전 대기(ms)이고 이후 켜짐·꺼짐이 번갈아 온다(Android VibrationEffect 형식).
    val VIBRATE_NORMAL = longArrayOf(0, 400, 200, 400)
    val VIBRATE_URGENT = longArrayOf(0, 800, 300, 800, 300, 800, 300, 800, 300, 800)

    /** 데이터 메시지 [data]를 알림 푸시로 읽는다. 종류가 다르거나 알림 번호·사유가 없으면 null이다(SOS 처리는 [parseSos]). */
    fun parse(data: Map<String, String>): AlertPush? {
        if (data["type"] != TYPE_ALERT) return null
        return alertFields(data)
    }

    /**
     * 관리자 폰으로 오는 '작업자가 SOS를 취소함' 푸시(9단계)를 읽는다. 키가 일반 알림과 같아 같은 모양으로 읽는다.
     * 긴급이 아니다(서버가 urgent=false로 보냄). 종류가 다르거나 알림 번호가 없으면 null이다.
     */
    fun parseCancelled(data: Map<String, String>): AlertPush? {
        if (data["type"] != TYPE_SOS_CANCELLED) return null
        return alertFields(data)?.copy(urgent = false)
    }

    /**
     * 관리자 폰으로 오는 'SOS를 누가 확인·대응 완료함' 푸시(SOS 2차)를 읽어 알림 번호를 돌려준다. 이 관리자든 다른 관리자든
     * 처리됐으니 이 폰의 SOS 알람과 관리자 워치를 멈춘다. 종류가 다르거나 알림 번호가 없으면 null이다.
     */
    fun parseHandled(data: Map<String, String>): Long? {
        if (data["type"] != TYPE_SOS_HANDLED) return null
        return data["alertId"]?.toLongOrNull()
    }

    /** 작업자 폰으로 오는 SOS 확인·해제 푸시를 읽는다. 종류가 다르거나 알림 번호·보고 번호가 없으면 null이다. */
    fun parseSos(data: Map<String, String>): SosPush? {
        val resolved = when (data["type"]) {
            TYPE_SOS_RESOLVED -> true
            TYPE_SOS_ACKNOWLEDGED -> false
            else -> return null
        }
        val alertId = data["alertId"]?.toLongOrNull() ?: return null
        val eventId = data["clientEventId"]?.takeIf { it.isNotBlank() } ?: return null
        return SosPush(alertId, eventId, resolved)
    }

    /**
     * 작업자 폰으로 오는 생체 이상 대응 완료 푸시(11단계)를 읽는다. 보고 번호(`clientEventId`)만 돌려준다. 폰이 보낸 알림 번호와
     * 같다. 종류가 다르거나 보고 번호가 없으면 null이다.
     */
    fun parseVitalResolved(data: Map<String, String>): String? {
        if (data["type"] != TYPE_VITAL_RESOLVED) return null
        return data["clientEventId"]?.takeIf { it.isNotBlank() }
    }

    /** 일반 알림과 취소 푸시가 같이 쓰는 키를 읽는다. 알림 번호·사유가 없으면 null이다. */
    private fun alertFields(data: Map<String, String>): AlertPush? {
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
            repeat = data["repeat"]?.toIntOrNull()?.coerceIn(0, MAX_REPEAT_KEY) ?: 0,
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

    // 재알림 회차를 알림 번호와 한 숫자로 묶을 때 쓰는 자리 수(회차는 서버가 최대 3번 보냄, 한 자리면 충분).
    private const val MAX_REPEAT_KEY = 9

    /**
     * 같은 알림의 같은 재알림 회차를 한 번만 울리기 위한 기억 값(14단계). 알림 번호 × 10 + 회차다. 첫 알림(회차 0)은 기존처럼
     * 알림 번호 목록으로 막고, 재알림은 이 값으로 막아 같은 알림이라도 회차마다 한 번씩 울린다.
     */
    fun repeatKey(alertId: Long, repeat: Int): Long = alertId * (MAX_REPEAT_KEY + 1) + repeat

    /** 알림 제목. 예: "작업자1 · 워치 미착용". 이름이 없으면 사유 문구만 쓴다. */
    fun title(push: AlertPush): String =
        if (push.workerName.isBlank()) push.message else "${push.workerName} · ${push.message}"

    /** 알림 번호로 Android 알림 id를 정한다. 같은 알림은 같은 id라 다시 와도 한 줄만 남는다. 다른 알림(2001 등)과 겹치지 않게 띄운다. */
    fun notificationId(alertId: Long): Int = (100_000 + (alertId % 1_000_000_000L)).toInt()}

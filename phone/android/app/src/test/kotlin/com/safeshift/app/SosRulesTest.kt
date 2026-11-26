package com.safeshift.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 작업자 폰의 SOS 규칙(9단계, [SosRules])과 SOS 푸시 해석([PushRules.parseSos]·[PushRules.parseCancelled])을 검사한다.
 * 다른 SOS의 해제를 받아들이면 새 SOS가 닫혀 관리자에게 가지 않은 것처럼 되고, 단계가 뒤로 가면 작업자가 관리자 확인을 놓친다.
 */
class SosRulesTest {

    private val eventId = "00000000-0000-0000-0000-000000000009"

    private fun record(stage: SosStage) = SosRecord(eventId, 1_000L, stage, SosLocation.LOCATING, 1_000L)

    @Test
    fun sosOpensOnlyOnDuty() {
        // 2026-11-26: 근무 중(휴게·점심은 BREAK)에만 새 SOS를 연다. 근무 전·근무 종료 뒤에는 막는다.
        assertTrue(SosRules.canOpen(WorkPhase.WORKING))
        assertTrue(SosRules.canOpen(WorkPhase.BREAK))
        assertFalse(SosRules.canOpen(WorkPhase.BEFORE_WORK))
        assertFalse(SosRules.canOpen(WorkPhase.OFF_WORK))
        // 워치는 문구가 아니라 코드로 근무 밖 거절을 알아본다(PR #192 리뷰 1). 다른 거절에는 코드가 없다.
        assertEquals("OFF_DUTY", SosRefusal.OFF_DUTY.code)
        assertEquals(SosRules.TEXT_OFF_DUTY, SosRefusal.OFF_DUTY.text)
        assertNull(SosRefusal("작업자로 로그인되어 있지 않습니다").code)
    }

    @Test
    fun serverStateMovesTheStageOnlyForward() {
        assertEquals(SosServerAction.MARK_RECEIVED, SosRules.onServer(record(SosStage.SENDING), eventId, "OPEN"))
        // 이미 접수·확인이면 OPEN 하트비트로 되돌리지 않는다.
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.RECEIVED), eventId, "OPEN"))
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.ACKNOWLEDGED), eventId, "OPEN"))
        // 접수 표시 전에 관리자 확인 푸시가 먼저 와도 바로 확인으로 간다.
        assertEquals(SosServerAction.MARK_ACKNOWLEDGED, SosRules.onServer(record(SosStage.SENDING), eventId, "ACKNOWLEDGED"))
        // 푸시와 하트비트가 겹쳐도 확인 알림은 한 번만.
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.ACKNOWLEDGED), eventId, "ACKNOWLEDGED"))
        assertEquals(SosServerAction.CLOSE_RESOLVED, SosRules.onServer(record(SosStage.ACKNOWLEDGED), eventId, "RESOLVED"))
    }

    @Test
    fun otherOrClosedSosIsLeftAlone() {
        // 앞 SOS의 늦은 해제가 새 SOS를 닫지 않는다.
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.RECEIVED), "other", "RESOLVED"))
        assertEquals(SosServerAction.NONE, SosRules.onServer(null, eventId, "RESOLVED"))
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.RECEIVED), null, "RESOLVED"))
        // 이미 대응 완료로 닫힌 SOS는 다시 닫지 않는다(푸시와 하트비트가 겹쳐도 해제 알림은 한 번).
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.RESOLVED), eventId, "RESOLVED"))
        // 서버 CANCELLED는 이 폰이 취소한 것이고, 모르는 값은 건드리지 않는다.
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.RECEIVED), eventId, "CANCELLED"))
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.RECEIVED), eventId, "SOMETHING"))
    }

    @Test
    fun cancelThatLostToResolveIsCorrectedToResolved() {
        // PR #66 리뷰 1: 관리자가 먼저 대응 완료한 뒤 작업자가 취소를 누르면, 폰은 '취소함'으로 적지만 서버는 취소를 받지 않는다.
        // 뒤에 온 해제 푸시나 하트비트 RESOLVED로 '대응 완료'로 바로잡아야 화면과 서버 기록이 같아진다.
        assertEquals(SosServerAction.CLOSE_RESOLVED, SosRules.onServer(record(SosStage.CANCELLED), eventId, "RESOLVED"))
        // 서버가 취소를 받았으면(CANCELLED) 그대로 둔다.
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.CANCELLED), eventId, "CANCELLED"))
        // 다른 SOS의 해제로는 바꾸지 않는다.
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.CANCELLED), "other", "RESOLVED"))
    }

    @Test
    fun locatingStuckAfterTheTimeoutIsUnavailable() {
        // PR #66 리뷰 2: 찾는 사이 앱이 죽으면 '찾는 중'이 남는다. 제한 시간 + 여유가 지나면 '위치 없음'으로 보아 다시 찾게 한다.
        val locating = SosRecord(eventId, 1_000L, SosStage.RECEIVED, SosLocation.LOCATING, 1_000L)
        assertEquals(SosLocation.LOCATING, SosRules.effectiveLocation(locating, 1_000L + SosRules.LOCATING_STALE_MS))
        assertEquals(SosLocation.UNAVAILABLE, SosRules.effectiveLocation(locating, 1_001L + SosRules.LOCATING_STALE_MS))
        // 아직 찾고 있을 수 있는 동안(제한 시간 30초 안)은 그대로 둔다.
        assertEquals(SosLocation.LOCATING, SosRules.effectiveLocation(locating, 1_000L + SosRules.LOCATE_TIMEOUT_MS))
        // 이미 보냈거나 없음으로 끝난 위치는 시간이 지나도 그대로다.
        val queued = locating.copy(location = SosLocation.QUEUED)
        assertEquals(SosLocation.QUEUED, SosRules.effectiveLocation(queued, 10_000_000L))
    }

    @Test
    fun receivedOnlyWhenTheOpeningReportIsSent() {
        val opening = JSONObject().put("status", "WARNING").put("clientEventId", eventId).toString()
        val other = JSONObject().put("status", "WARNING").put("clientEventId", "other").toString()
        assertTrue(SosRules.opensRecord(opening, record(SosStage.SENDING)))
        assertFalse(SosRules.opensRecord(other, record(SosStage.SENDING)))
        // 이미 확인된 SOS를 '서버 접수'로 되돌리지 않는다.
        assertFalse(SosRules.opensRecord(opening, record(SosStage.ACKNOWLEDGED)))
        assertFalse(SosRules.opensRecord("not json", record(SosStage.SENDING)))
        assertNull(SosRules.eventIdOf("{}"))
    }

    @Test
    fun locationBodyAndRange() {
        val body = JSONObject(SosRules.locationBody(eventId, 35.1595012, 126.8526))
        assertEquals(eventId, body.getString("clientEventId"))
        assertEquals(35.1595012, body.getDouble("latitude"), 1e-9)
        assertEquals(126.8526, body.getDouble("longitude"), 1e-9)
        assertTrue(SosRules.validLocation(-90.0, 180.0))
        assertFalse(SosRules.validLocation(90.1, 0.0))
        assertFalse(SosRules.validLocation(0.0, -180.1))
        assertFalse(SosRules.validLocation(Double.NaN, 0.0))
    }

    @Test
    fun parsesSosPushes() {
        // 서버 SosPushService.workerPayload와 같은 모양.
        val resolved = PushRules.parseSos(
            mapOf("type" to "SOS_RESOLVED", "alertId" to "40", "clientEventId" to eventId, "sentAt" to "2026-11-12T05:00:00Z"),
        )!!
        assertEquals(40L, resolved.alertId)
        assertEquals(eventId, resolved.clientEventId)
        assertTrue(resolved.resolved)
        assertFalse(PushRules.parseSos(mapOf("type" to "SOS_ACKNOWLEDGED", "alertId" to "40", "clientEventId" to eventId))!!.resolved)
        // 보고 번호가 없으면 어느 SOS인지 알 수 없어 버린다.
        assertNull(PushRules.parseSos(mapOf("type" to "SOS_RESOLVED", "alertId" to "40")))
        assertNull(PushRules.parseSos(mapOf("type" to "ALERT", "alertId" to "40", "clientEventId" to eventId)))
        // 알림 푸시로 읽지 않는다(관리자 폰이 긴급으로 울리지 않게).
        assertNull(PushRules.parse(mapOf("type" to "SOS_CANCELLED", "alertId" to "40", "reasonCode" to "SOS")))
    }

    @Test
    fun parsesCancelledPushAsNonUrgent() {
        // 서버 SosPushService.cancelledPayload와 같은 모양.
        val push = PushRules.parseCancelled(
            mapOf(
                "type" to "SOS_CANCELLED", "alertId" to "40", "userId" to "7", "workerName" to "작업자7",
                "reasonCode" to "SOS", "message" to "작업자가 SOS를 취소함", "urgent" to "true",
                "receivedAt" to "2026-11-12T04:59:00Z", "cancelledAt" to "2026-11-12T05:00:00Z", "sentAt" to "2026-11-12T05:00:00Z",
            ),
        )!!
        assertEquals(40L, push.alertId)
        // 서버가 실수로 urgent=true를 보내도 긴급 채널로 울리지 않는다.
        assertFalse(push.urgent)
        assertEquals("작업자7 · 작업자가 SOS를 취소함", PushRules.title(push))
        assertNull(PushRules.parseCancelled(mapOf("type" to "ALERT", "alertId" to "40", "reasonCode" to "SOS")))
    }
}

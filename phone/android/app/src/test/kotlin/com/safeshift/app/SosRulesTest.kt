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
        // 먼저 닫은 쪽이 남는다: 취소한 뒤 온 해제는 무시한다.
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.CANCELLED), eventId, "RESOLVED"))
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.RESOLVED), eventId, "RESOLVED"))
        // 서버 CANCELLED는 이 폰이 취소한 것이고, 모르는 값은 건드리지 않는다.
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.RECEIVED), eventId, "CANCELLED"))
        assertEquals(SosServerAction.NONE, SosRules.onServer(record(SosStage.RECEIVED), eventId, "SOMETHING"))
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

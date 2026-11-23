package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 관리자 푸시 규칙(8단계, [PushRules]): 서버 메시지 해석, 같은 알림 두 번 울리지 않기, 알림 제목·번호를 검사한다.
 * 해석을 잘못하면 알림이 안 뜨고, 중복 판정을 잘못하면 같은 알림이 두 번 울린다(8단계 완료 기준).
 */
class PushRulesTest {

    // 서버 AlertPushService.payload와 같은 모양의 메시지.
    private val data = mapOf(
        "type" to "ALERT",
        "alertId" to "31",
        "userId" to "7",
        "workerName" to "작업자7",
        "reasonCode" to "OFF_WRIST",
        "message" to "워치 미착용",
        "urgent" to "false",
        "receivedAt" to "2026-11-11T09:00:00Z",
        "sentAt" to "2026-11-11T09:00:00.100Z",
    )

    @Test
    fun parsesServerAlertMessage() {
        val push = PushRules.parse(data)!!
        assertEquals(31L, push.alertId)
        assertEquals("OFF_WRIST", push.reasonCode)
        assertFalse(push.urgent)
        assertEquals("작업자7 · 워치 미착용", PushRules.title(push))
        assertTrue(PushRules.parse(data + ("urgent" to "true"))!!.urgent)
    }

    @Test
    fun otherTypesOrBrokenMessagesAreIgnored() {
        // 9단계 SOS 해제 같은 다른 종류, 알림 번호나 사유가 없는 메시지는 알림으로 띄우지 않는다.
        assertNull(PushRules.parse(data + ("type" to "SOS_CLEARED")))
        assertNull(PushRules.parse(data - "alertId"))
        assertNull(PushRules.parse(data + ("alertId" to "abc")))
        assertNull(PushRules.parse(data - "reasonCode"))
        // 이름이 없으면 제목은 사유 문구만.
        assertEquals("워치 미착용", PushRules.title(PushRules.parse(data - "workerName")!!))
    }

    @Test
    fun sameAlertIsRememberedOnce() {
        val first = PushRules.remember(emptyList(), 31L)
        assertEquals(listOf(31L), first)
        // 같은 알림이 다시 오면 울리지 않는다.
        assertNull(PushRules.remember(first!!, 31L))
        // 기억은 최근 RECENT_LIMIT개까지라 오래된 것부터 버린다.
        val full = (1L..PushRules.RECENT_LIMIT.toLong()).toList()
        val next = PushRules.remember(full, 1000L)!!
        assertEquals(PushRules.RECENT_LIMIT, next.size)
        assertEquals(2L, next.first())
        assertEquals(1000L, next.last())
    }

    @Test
    fun notificationIdIsStablePerAlertAndAvoidsOtherNotices() {
        assertEquals(PushRules.notificationId(31L), PushRules.notificationId(31L))
        assertNotEquals(PushRules.notificationId(31L), PushRules.notificationId(32L))
        // 다시 동의 알림(2001)과 겹치지 않는다.
        assertTrue(PushRules.notificationId(1L) > 2001)
        // 긴급 진동이 일반보다 길다.
        assertTrue(PushRules.VIBRATE_URGENT.sum() > PushRules.VIBRATE_NORMAL.sum())
    }

    // SOS 2차(PR #139 리뷰): 다른 관리자가 SOS를 확인·대응 완료하면 서버가 모든 관리자 폰에 SOS_HANDLED를 보낸다.
    @Test
    fun handledPushGivesAlertId() {
        assertEquals(144L, PushRules.parseHandled(mapOf("type" to "SOS_HANDLED", "alertId" to "144", "alertStatus" to "RESOLVED")))
        // 알림 번호가 없거나 다른 종류면 읽지 않는다(SOS_HANDLED는 다른 parse에 걸리지 않는다).
        assertEquals(null, PushRules.parseHandled(mapOf("type" to "SOS_HANDLED")))
        assertEquals(null, PushRules.parseHandled(mapOf("type" to "SOS_RESOLVED", "alertId" to "144")))
        assertEquals(null, PushRules.parse(mapOf("type" to "SOS_HANDLED", "alertId" to "144", "reasonCode" to "SOS")))
        assertEquals(null, PushRules.parseSos(mapOf("type" to "SOS_HANDLED", "alertId" to "144", "clientEventId" to "e")))
    }

    @Test
    fun vitalResolvedPushGivesClientEventId() {
        // 11단계: 서버 SosPushService.workerPayload의 VITAL_RESOLVED와 키가 같아야 한다.
        val data = mapOf("type" to "VITAL_RESOLVED", "alertId" to "42", "clientEventId" to "abc", "sentAt" to "2026-11-17T01:00:00Z")
        org.junit.Assert.assertEquals("abc", PushRules.parseVitalResolved(data))
        org.junit.Assert.assertNull(PushRules.parseVitalResolved(data + ("clientEventId" to "")))
        org.junit.Assert.assertNull(PushRules.parseVitalResolved(data + ("type" to "SOS_RESOLVED")))
        // SOS 푸시 읽기는 VITAL_RESOLVED를 SOS로 읽지 않는다.
        org.junit.Assert.assertNull(PushRules.parseSos(data))
    }

    @Test
    fun repeatPushIsReadAndKeyedPerRound() {
        // 14단계: 서버 AlertPushService.payload의 repeat 키. 첫 알림에는 없다.
        val base = mapOf("type" to "ALERT", "alertId" to "31", "reasonCode" to "SOS", "message" to "SOS 요청", "urgent" to "true")
        org.junit.Assert.assertEquals(0, PushRules.parse(base)!!.repeat)
        org.junit.Assert.assertEquals(2, PushRules.parse(base + ("repeat" to "2"))!!.repeat)
        org.junit.Assert.assertEquals(0, PushRules.parse(base + ("repeat" to "x"))!!.repeat)
        // 회차마다 기억 값이 달라 같은 알림이라도 회차마다 한 번씩 울리고, 같은 회차는 한 번만 울린다.
        val k1 = PushRules.repeatKey(31, 1)
        val k2 = PushRules.repeatKey(31, 2)
        org.junit.Assert.assertNotEquals(k1, k2)
        val once = PushRules.remember(emptyList(), k1)!!
        org.junit.Assert.assertNull(PushRules.remember(once, k1))
        org.junit.Assert.assertNotNull(PushRules.remember(once, k2))
    }
}

package com.safeshift.app

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 하루 시간표(10단계 10-6, [DayPlan]): 휴식 창 시각, 점심, 점심을 넘는 휴식 건너뛰기, 계획 끝을 검사한다.
 * 시각이 틀리면 워치가 휴식 창(T−2 ~ T+7)의 연속 측정과 원시 PPG를 놓쳐 13단계 회복 판정이 빠진다.
 */
class DayPlanTest {

    private val start = 1_000_000_000_000L

    /** 근무 시작 기준 분으로 바꾼 (분, 구간 이름) 목록. */
    private fun minutes(params: DayPlan.Params): List<Pair<Long, String>> =
        DayPlan.segments(start, params).map { (it.at - start) / 60_000 to it.name }

    /** 휴식 창이 시작하는 분 목록(휴식 예정 시각 T − 2). */
    private fun windows(params: DayPlan.Params): List<Long> =
        minutes(params).filter { it.second == "restWindow" }.map { it.first }

    @Test
    fun defaultFiftyTenHasEightRestsAroundLunch() {
        // 기본값 50/10: 휴식 0:50·1:50·2:50·3:50, 점심 4:00~5:00, 5:50·6:50·7:50·8:50 …(12시간까지)
        val p = DayPlan.Params(50, 10)
        val w = windows(p)
        assertEquals(listOf(48L, 108L, 168L, 228L, 348L, 408L, 468L, 528L), w.take(8))
        val m = minutes(p)
        assertTrue(240L to "lunch" in m)
        assertTrue(300L to "work" in m)
        // 3:50 휴식은 휴식 창 끝(3:57)이 점심 전이라 들어가고, 휴식 뒤 바로 점심이다.
        assertTrue(237L to "restLate" in m)
        assertTrue(240L !in m.filter { it.second == "work" }.map { it.first })
    }

    @Test
    fun siteScheduleHundredTwentyHasFourRestsInNineHours() {
        // 이 과제의 현장 시간표 1시간 40분 / 20분이면 9시간 안 휴식은 1:40·3:40·6:40·8:40의 4번이다(창은 T − 2분부터).
        // 3:40 휴식은 창 끝(3:47)이 점심 시작(4:00) 전이라 들어간다.
        val w = windows(DayPlan.Params(100, 20)).filter { it < 9 * 60 }
        assertEquals(listOf(98L, 218L, 398L, 518L), w)
    }

    @Test
    fun restCrossingLunchIsSkipped() {
        // 60/10: 휴식 1:00·2:10·3:20, 다음 휴식 4:30 예정 → 창 끝 4:37이 점심 시작(4:00)을 넘어 건너뛰고 점심으로 간다.
        // 점심 뒤(5:00)부터 주기를 새로 시작해 다음 휴식은 6:00이다.
        val p = DayPlan.Params(60, 10)
        assertEquals(listOf(58L, 128L, 198L, 358L), windows(p).take(4))
        val m = minutes(p)
        assertTrue(240L to "lunch" in m)
        // 3:30부터 점심까지는 작업이 이어진다(사이에 휴식 창 없음).
        assertTrue(m.none { it.first in 211L until 240L && it.second == "restWindow" })
    }

    @Test
    fun startsWithBaselineAndEndsIdleAtTwelveHours() {
        val segs = DayPlan.segments(start, DayPlan.Params(50, 10))
        assertEquals("baseline", segs.first().name)
        assertTrue(segs.first().rawPpg)
        assertEquals("end", segs.last().name)
        assertEquals(start + 12 * 3_600_000L, segs.last().at)
        // 시각 순서이고, 원시 PPG는 기준선과 휴식 창에서만 켠다.
        assertEquals(segs.sortedBy { it.at }, segs)
        assertTrue(segs.filter { it.rawPpg }.all { it.name == "baseline" || it.name == "restWindow" })
    }

    @Test
    fun spo2SegmentStartsAtRestPlusSevenForFortyFiveSeconds() {
        // 10-5: 휴식 T + 7분에 SpO2 45초, 그 뒤 휴식 후반. 50/10의 첫 휴식 T = 0:50 → SpO2 0:57:00, 휴식 후반 0:57:45.
        val segs = DayPlan.segments(start, DayPlan.Params(50, 10))
        val spo2 = segs.first { it.name == "spo2" }
        val late = segs.first { it.name == "restLate" }
        assertEquals(start + 57 * 60_000L, spo2.at)
        assertEquals(spo2.at + 45_000L, late.at)
        assertEquals("spo2", spo2.mode)
    }

    @Test
    fun jsonHasModesAndSameIdForSameShift() {
        val p = DayPlan.Params(60, 15)
        val json = JSONObject(DayPlan.json(start, p))
        assertEquals(DayPlan.id(start, p), json.getString("id"))
        assertTrue(json.getJSONObject("modes").has("oper"))
        assertEquals("baseline", json.getJSONArray("segments").getJSONObject(0).getString("name"))
        assertEquals(DayPlan.json(start, p), DayPlan.json(start, p))
    }

    /** 휴식·점심을 근무 시작 기준 분 (시작, 끝, 점심인지)으로 바꾼 목록. */
    private fun breakMinutes(params: DayPlan.Params): List<Triple<Long, Long, Boolean>> =
        DayPlan.breaks(start, params).map { Triple((it.startMs - start) / 60_000, (it.endMs - start) / 60_000, it.lunch) }

    @Test
    fun breaksFollowTheSiteSchedule() {
        // 1시간 40분 / 20분: 휴식 1:40~2:00, 3:40~4:00(바로 점심), 점심 4:00~5:00, 휴식 6:40~7:00, 8:40~9:00.
        // 12시간 끝에서 작업이 끊기므로 그 뒤는 10:40~11:00 휴식까지다.
        assertEquals(
            listOf(
                Triple(100L, 120L, false), Triple(220L, 240L, false), Triple(240L, 300L, true),
                Triple(400L, 420L, false), Triple(520L, 540L, false), Triple(640L, 660L, false),
            ),
            breakMinutes(DayPlan.Params(100, 20)),
        )
    }

    @Test
    fun skippedRestIsNotABreakAndRestNextToLunchIsCut() {
        // 60/10: 4:30 휴식은 건너뛰므로 3:30부터 점심(4:00)까지 휴식이 없다.
        assertTrue(breakMinutes(DayPlan.Params(60, 10)).none { it.first in 211L until 240L })
        // 110/30: 1:50 휴식 뒤 2:20부터 작업, 다음 휴식 4:10은 점심을 넘어 건너뛴다.
        assertEquals(listOf(Triple(110L, 140L, false), Triple(240L, 300L, true)), breakMinutes(DayPlan.Params(110, 30)).take(2))
        // 100/30: 3:50 휴식은 4:20까지지만 점심 시작(4:00)에서 끊고 점심으로 잇는다.
        assertEquals(
            listOf(Triple(100L, 130L, false), Triple(230L, 240L, false), Triple(240L, 300L, true)),
            breakMinutes(DayPlan.Params(100, 30)).take(3),
        )
    }

    @Test
    fun breaksNeverOverlapForAnyAllowedSchedule() {
        // 관리자가 넣을 수 있는 모든 값(작업 30~110, 휴식 10~30)에서 시각 순서이고 겹치지 않으며 점심이 하루 한 번이다.
        for (n in 30..110 step 10) for (m in 10..30 step 5) {
            val p = DayPlan.Params(n, m)
            val list = DayPlan.breaks(start, p)
            assertTrue("$n/$m", list.all { it.startMs < it.endMs && it.endMs <= start + 12 * 3_600_000L })
            assertTrue("$n/$m", list.zipWithNext().all { (a, b) -> a.endMs <= b.startMs })
            assertEquals("$n/$m", 1, list.count { it.lunch })
            // 휴식 수는 워치가 도는 휴식 창 수와 같다(12시간 끝에 걸쳐 T가 끝을 넘는 창은 뺀다).
            assertEquals("$n/$m", windows(p).count { it + 2 < 12 * 60 }, list.count { !it.lunch })
        }
    }

    @Test
    fun lunchGraceCoversLunchAndFiveMinutesAfter() {
        val p = DayPlan.Params(100, 20)
        fun grace(minute: Long, plusMs: Long = 0) = DayPlan.inLunchGrace(start, p, start + minute * 60_000 + plusMs)
        assertEquals(false, grace(240, -1))
        assertEquals(true, grace(240))
        assertEquals(true, grace(300))
        assertEquals(true, grace(305, -1))
        assertEquals(false, grace(305))
        // 휴식은 점심이 아니다. 휴식 중에는 미착용·연결 끊김을 그대로 낸다.
        assertEquals(false, grace(110))
    }

    @Test
    fun idChangesOnlyWhenTheScheduleOrANonDefaultLunchChanges() {
        val p = DayPlan.Params(100, 20)
        // 점심이 기본값이면 예전 형식 그대로다(앱을 업데이트해도 워치가 같은 시간표로 본다).
        assertEquals("$start-100-20", DayPlan.id(start, p))
        // PR #171 리뷰: 점심만 바뀌어도 다른 시간표로 보아 워치가 새로 받는다.
        val ids = listOf(p, p.copy(lunchStartMinutes = 3), p.copy(lunchMinutes = 3), p.copy(lunchStartMinutes = 3, lunchMinutes = 3))
            .map { DayPlan.id(start, it) }
        assertEquals(ids.size, ids.toSet().size)
    }
}

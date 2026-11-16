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
}

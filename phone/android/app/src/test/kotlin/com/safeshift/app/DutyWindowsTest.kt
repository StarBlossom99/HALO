package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 근무 종료 뒤 측정값 거르기([DutyWindows])를 검사한다(2026-11-18, PR #89에서 찾은 문제, PR #92 리뷰 반영).
 * 워치가 재부팅 뒤 옛 하루 시간표로 근무 종료 뒤에 잰 값은 저장하지 않고, 근무 중에 쟀지만 늦게 온 값과
 * 근무 전(BEFORE_WORK) 회복탄력성 수집 값은 저장해야 한다.
 */
class DutyWindowsTest {
    private val minute = 60_000L
    private val start = 1_000_000_000L
    private val end = start + 8 * 60 * minute

    private fun row(type: String, at: Long) = VitalsStore.Row(at, type, v1 = 1.0)

    @Test
    fun `근무 종료부터 다음 근무 시작까지가 버리는 구간이다`() {
        val next = end + 16 * 60 * minute
        val windows = DutyWindows.offWindows(
            listOf(
                WorkEventType.WORK_START to start,
                WorkEventType.BREAK_START to start + 50 * minute,
                WorkEventType.BREAK_END to start + 60 * minute,
                WorkEventType.WORK_END to end,
                WorkEventType.WORK_START to next,
            ),
        )
        assertEquals(listOf(DutyWindows.Window(end, next)), windows)
        // 휴게 중과 다음 근무 중은 버리지 않는다.
        assertFalse(DutyWindows.offDuty(windows, start + 55 * minute))
        assertFalse(DutyWindows.offDuty(windows, next + minute * 5))
    }

    @Test
    fun `근무 종료 뒤에 잰 값은 버린다 - PR 89 재현`() {
        val windows = DutyWindows.offWindows(listOf(WorkEventType.WORK_START to start, WorkEventType.WORK_END to end))
        assertEquals(listOf(DutyWindows.Window(end, null)), windows)
        // 근무 종료 뒤 워치가 옛 시간표로 다시 잰 값(예: 종료 30분 뒤).
        assertTrue(DutyWindows.offDuty(windows, end + 30 * minute))
    }

    @Test
    fun `근무 중에 쟀으면 늦게 도착해도 저장한다`() {
        // 받은 시각이 아니라 잰 시각으로 판단하므로, 종료 직전에 잰 값은 언제 와도 저장한다.
        val windows = DutyWindows.offWindows(listOf(WorkEventType.WORK_START to start, WorkEventType.WORK_END to end))
        assertFalse(DutyWindows.offDuty(windows, end - minute))
    }

    @Test
    fun `시계 차이 여유 1분 안은 저장하고 그 밖은 버린다`() {
        val next = end + 60 * minute
        val windows = DutyWindows.offWindows(
            listOf(WorkEventType.WORK_START to start, WorkEventType.WORK_END to end, WorkEventType.WORK_START to next),
        )
        assertFalse(DutyWindows.offDuty(windows, end + DutyWindows.CLOCK_SLACK_MS))
        assertTrue(DutyWindows.offDuty(windows, end + DutyWindows.CLOCK_SLACK_MS + 1))
        assertTrue(DutyWindows.offDuty(windows, next - DutyWindows.CLOCK_SLACK_MS - 1))
        assertFalse(DutyWindows.offDuty(windows, next - DutyWindows.CLOCK_SLACK_MS))
    }

    @Test
    fun `근무 기록이 없으면 근무 전 수집이라 모두 저장한다 - PR 92 리뷰`() {
        // 근무 시작을 누르지 않고 운영 일정으로 세트를 재는 회복탄력성 수집 폰.
        val windows = DutyWindows.offWindows(emptyList())
        assertTrue(windows.isEmpty())
        val (kept, dropped) = DutyWindows.keep(listOf(row("hr_device", start), row("ppg_green", start)), windows)
        assertEquals(2, kept.size)
        assertEquals(0, dropped)
    }

    @Test
    fun `마지막 기록이 거절된 근무 시작이면 근무 전이라 저장한다 - PR 92 리뷰`() {
        val windows = DutyWindows.offWindows(
            listOf(WorkEventType.WORK_START to start, WorkEventType.WORK_START_REJECTED to start + minute),
        )
        assertTrue(windows.isEmpty())
        assertFalse(DutyWindows.offDuty(windows, start + 30 * minute))
    }

    @Test
    fun `근무 종료 뒤 거절된 근무 시작이 오면 그 뒤는 근무 전이라 저장한다`() {
        // 근무 종료 → 다음 날 근무 시작 → 서버 거절(동의 없음) → BEFORE_WORK(워치는 다시 운영 일정으로 잰다).
        val next = end + 16 * 60 * minute
        val windows = DutyWindows.offWindows(
            listOf(
                WorkEventType.WORK_START to start,
                WorkEventType.WORK_END to end,
                WorkEventType.WORK_START to next,
                WorkEventType.WORK_START_REJECTED to next + minute,
            ),
        )
        assertEquals(listOf(DutyWindows.Window(end, next)), windows)
        assertTrue(DutyWindows.offDuty(windows, end + 60 * minute))
        assertFalse(DutyWindows.offDuty(windows, next + 30 * minute))
    }

    @Test
    fun `근무 종료 뒤에도 배터리와 착용은 남기고 생체 신호만 버린다`() {
        val windows = DutyWindows.offWindows(listOf(WorkEventType.WORK_START to start, WorkEventType.WORK_END to end))
        val after = end + 30 * minute
        val rows = listOf(
            row("hr_device", after), row("ibi", after), row("temperature", after), row("spo2", after),
            row("ppg_green", after), row("acc", after), row("battery", after), row("wear", after),
            row("hr_device", start + minute),
        )
        val (kept, dropped) = DutyWindows.keep(rows, windows)
        assertEquals(6, dropped)
        assertEquals(listOf("battery", "wear", "hr_device"), kept.map { it.type })
    }
}

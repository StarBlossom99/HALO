package com.safeshift.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 근무 밖 측정값 거르기([DutyWindows])를 검사한다(2026-11-18, PR #89에서 찾은 문제).
 * 워치가 재부팅 뒤 옛 하루 시간표로 근무 밖에 잰 값은 저장하지 않고, 근무 중에 쟀지만 늦게 온 값은 저장해야 한다.
 */
class DutyWindowsTest {
    private val minute = 60_000L
    private val start = 1_000_000_000L
    private val end = start + 8 * 60 * minute

    private fun row(type: String, at: Long) = VitalsStore.Row(at, type, v1 = 1.0)

    @Test
    fun `근무 시작과 종료가 구간 하나가 되고 휴게는 근무 안이다`() {
        val windows = DutyWindows.windows(
            listOf(
                WorkEventType.WORK_START to start,
                WorkEventType.BREAK_START to start + 50 * minute,
                WorkEventType.BREAK_END to start + 60 * minute,
                WorkEventType.WORK_END to end,
            ),
        )
        assertEquals(listOf(DutyWindows.Window(start, end)), windows)
        assertTrue(DutyWindows.onDuty(windows, start + 55 * minute))
    }

    @Test
    fun `아직 근무 중이면 끝이 열린 구간이다`() {
        val windows = DutyWindows.windows(listOf(WorkEventType.WORK_START to start))
        assertEquals(listOf(DutyWindows.Window(start, null)), windows)
        assertTrue(DutyWindows.onDuty(windows, start + 20 * 60 * minute))
    }

    @Test
    fun `근무 종료 뒤에 잰 값은 근무 밖이다 - PR 89 재현`() {
        val windows = DutyWindows.windows(listOf(WorkEventType.WORK_START to start, WorkEventType.WORK_END to end))
        // 근무 종료 뒤 워치가 옛 시간표로 다시 잰 값(예: 종료 30분 뒤).
        assertFalse(DutyWindows.onDuty(windows, end + 30 * minute))
    }

    @Test
    fun `근무 중에 쟀으면 늦게 도착해도 근무 안이다`() {
        // 받은 시각이 아니라 잰 시각으로 판단하므로, 종료 직전에 잰 값은 언제 와도 저장한다.
        val windows = DutyWindows.windows(listOf(WorkEventType.WORK_START to start, WorkEventType.WORK_END to end))
        assertTrue(DutyWindows.onDuty(windows, end - minute))
    }

    @Test
    fun `시계 차이 여유 1분 안은 근무 안이고 밖은 근무 밖이다`() {
        val windows = DutyWindows.windows(listOf(WorkEventType.WORK_START to start, WorkEventType.WORK_END to end))
        assertTrue(DutyWindows.onDuty(windows, start - DutyWindows.CLOCK_SLACK_MS))
        assertFalse(DutyWindows.onDuty(windows, start - DutyWindows.CLOCK_SLACK_MS - 1))
        assertTrue(DutyWindows.onDuty(windows, end + DutyWindows.CLOCK_SLACK_MS))
        assertFalse(DutyWindows.onDuty(windows, end + DutyWindows.CLOCK_SLACK_MS + 1))
    }

    @Test
    fun `거절된 근무 시작은 근무로 보지 않는다`() {
        val windows = DutyWindows.windows(
            listOf(WorkEventType.WORK_START to start, WorkEventType.WORK_START_REJECTED to start + minute),
        )
        assertTrue(windows.isEmpty())
        assertFalse(DutyWindows.onDuty(windows, start + 30 * 1000))
    }

    @Test
    fun `종료 기록 없이 다시 시작하면 앞 구간을 새 시작에 닫는다`() {
        val next = end + 60 * minute
        val windows = DutyWindows.windows(listOf(WorkEventType.WORK_START to start, WorkEventType.WORK_START to next))
        assertEquals(listOf(DutyWindows.Window(start, next), DutyWindows.Window(next, null)), windows)
    }

    @Test
    fun `근무 기록이 없으면 생체 신호를 하나도 저장하지 않는다`() {
        val (kept, dropped) = DutyWindows.keep(listOf(row("hr_device", start), row("ppg_green", start)), emptyList())
        assertTrue(kept.isEmpty())
        assertEquals(2, dropped)
    }

    @Test
    fun `근무 밖이어도 배터리와 착용은 남기고 생체 신호만 버린다`() {
        val windows = DutyWindows.windows(listOf(WorkEventType.WORK_START to start, WorkEventType.WORK_END to end))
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

package com.safeshift.app

/**
 * 워치에 어떤 일정을 보낼지 고르는 규칙(2026-11-25). Android API를 쓰지 않아 JVM 단위 테스트로 검사한다(`WatchScheduleTest`).
 * 실제로 보내는 일은 [WatchVitals]의 `sendSchedule`이 한다.
 */
object WatchSchedule {
    /** 고른 결과. */
    enum class Choice {
        /** 센서 없는 일정. 근무 중이 아닐 때. */
        IDLE,

        /** 근무 하루 시간표([DayPlan]). */
        DAY_PLAN,

        /** 옛 운영 일정(105초/15초 반복). 하루 시간표를 모르는 옛 워치이거나 시간표 없이 시작한 근무. */
        OPERATING,

        /** 아직 보내지 않는다. 워치 앱 정보(`watch_info`)를 먼저 물어본다. */
        WAIT_FOR_INFO,
    }

    /**
     * [collecting]은 지금 근무 중인지([WorkPhase.collecting]), [hasPlan]은 이 근무의 시간표가 있는지,
     * [infoReceived]는 폰 앱이 켜진 뒤 `watch_info`를 받았는지, [watchDayPlan]은 그 워치가 하루 시간표를 아는지다.
     *
     * 시간표가 있는데 워치 정보를 아직 모르면 기다린다. 모르는 채 운영 일정을 보내면 워치가 돌리던 하루 시간표를 지우기
     * 때문이다(근무 중 폰 앱이 다시 켜진 경우).
     */
    fun choose(collecting: Boolean, hasPlan: Boolean, infoReceived: Boolean, watchDayPlan: Boolean): Choice = when {
        !collecting -> Choice.IDLE
        !hasPlan -> Choice.OPERATING
        !infoReceived -> Choice.WAIT_FOR_INFO
        watchDayPlan -> Choice.DAY_PLAN
        else -> Choice.OPERATING
    }

    /**
     * 일정 전송을 한 번에 하나로 묶는 문(PR #155 리뷰 1). 전송은 비동기라 근무 시작 직전의 센서 없는 일정과 시작의 하루 시간표를
     * 나란히 보내면 뒤바뀌어 도착해 하루 시간표가 지워질 수 있다. 앞 전송이 끝난 뒤 그때의 근무 단계로 다시 골라 보내게 한다.
     * 한 스레드에서만 쓴다.
     */
    class Gate {
        private var current: Int? = null
        private var lastId = 0
        private var again = false

        /** 보내는 중인지. */
        val busy: Boolean get() = current != null

        /** 전송을 시작하고 그 번호를 준다. 보내는 중이 아닐 때만 부른다. */
        fun begin(): Int {
            check(!busy)
            lastId++
            current = lastId
            return lastId
        }

        /** 보내는 중이라 지금 보내지 못했다. 앞 전송이 끝나면 다시 고르게 남긴다. */
        fun queue() {
            again = true
        }

        /** 전송 [id]가 끝났다. 지금 보내는 것이 아니면(시간 제한으로 이미 끝낸 전송의 늦은 답) null, 아니면 다시 골라 보내야 하는지를 준다. */
        fun end(id: Int): Boolean? {
            if (current != id) return null
            current = null
            return again.also { again = false }
        }
    }
}

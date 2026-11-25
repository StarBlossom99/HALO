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

    /** 시간 제한으로 끝낸 전송에 늦은 답이 왔을 때 할 일. */
    enum class Late {
        /** 시간 제한으로 끝낸 전송이 아니다. 아무것도 하지 않는다. */
        NONE,

        /** 그 뒤에 보낸 일정이 없거나 같은 내용이다. 뒤바뀔 것이 없으므로 기록만 한다. */
        SAME,

        /** 그 뒤에 다른 일정을 보냈다. 늦게 닿은 옛 일정이 덮어썼을 수 있으므로 지금 일정을 다시 보낸다. */
        STALE,
    }

    /**
     * 일정 전송을 한 번에 하나로 묶는 문(PR #155 리뷰 1). 전송은 비동기라 근무 시작 직전의 센서 없는 일정과 시작의 하루 시간표를
     * 나란히 보내면 뒤바뀌어 도착해 하루 시간표가 지워질 수 있다. 앞 전송이 끝난 뒤 그때의 근무 단계로 다시 골라 보내게 한다.
     *
     * 답이 오지 않는 전송이 뒤의 일정을 영영 막지 않게 시간 제한([timeout])을 두는데, 제한을 넘긴 전송이 나중에 실제로 도착하면 순서가
     * 다시 뒤집힌다. 그래서 무엇을 보냈는지 기억해 두고, 늦은 답([late])이 왔을 때 그 뒤에 **다른** 일정을 보냈으면 지금 일정을 한 번
     * 더 보내게 한다(마지막에 도착하는 것이 항상 지금 일정). 같은 내용이면 다시 보내지 않아 느린 연결에서 끝없이 되풀이하지 않는다.
     * 한 스레드에서만 쓴다.
     */
    class Gate {
        private var current: Int? = null
        private var lastId = 0
        private var lastWhat = ""
        private var again = false

        // 시간 제한으로 끝낸 전송의 번호와 내용. 답이 영영 오지 않을 수 있어 최근 것만 둔다.
        private val timedOut = LinkedHashMap<Int, String>()

        /** 보내는 중인지. */
        val busy: Boolean get() = current != null

        /** 내용이 [what]인 전송을 시작하고 그 번호를 준다. 보내는 중이 아닐 때만 부른다. */
        fun begin(what: String): Int {
            check(!busy)
            lastId++
            lastWhat = what
            current = lastId
            return lastId
        }

        /** 보내는 중이라 지금 보내지 못했다. 앞 전송이 끝나면 다시 고르게 남긴다. */
        fun queue() {
            again = true
        }

        /** 전송 [id]의 답이 왔다. 지금 보내는 것이 아니면 null(늦은 답이면 [late]), 아니면 다시 골라 보내야 하는지를 준다. */
        fun end(id: Int): Boolean? {
            if (current != id) return null
            current = null
            return again.also { again = false }
        }

        /** 전송 [id]가 시간 제한을 넘겼다. 이미 끝난 전송이면 null, 아니면 문을 열고 다시 골라 보내야 하는지를 준다. */
        fun timeout(id: Int): Boolean? {
            val result = end(id) ?: return null
            timedOut[id] = lastWhat
            while (timedOut.size > MAX_TIMED_OUT) timedOut.remove(timedOut.keys.first())
            return result
        }

        /** 시간 제한으로 끝낸 전송 [id]가 늦게 성공했다. */
        fun late(id: Int): Late {
            val what = timedOut.remove(id) ?: return Late.NONE
            return if (what == lastWhat) Late.SAME else Late.STALE
        }

        private companion object {
            const val MAX_TIMED_OUT = 8
        }
    }
}

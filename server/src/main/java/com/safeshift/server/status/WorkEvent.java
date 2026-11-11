package com.safeshift.server.status;

/**
 * 근무 단계 보고에 폰이 함께 보내는 "누른 버튼"(7단계, 폰 work_events.type과 같은 값).
 * 근무 단계 값만으로는 근무 시작과 휴게 끝(둘 다 WORKING)을 가리지 못해 근무 이력에 쓴다
 * (docs/guide.md "근무 이력 규칙").
 */
public enum WorkEvent {
    WORK_START(WorkPhase.WORKING),
    BREAK_START(WorkPhase.BREAK),
    BREAK_END(WorkPhase.WORKING),
    WORK_END(WorkPhase.OFF_WORK);

    // 이 버튼을 누른 뒤의 근무 단계. 보고의 phase와 다르면 폰 버그라 400이다.
    private final WorkPhase resultPhase;

    WorkEvent(WorkPhase resultPhase) {
        this.resultPhase = resultPhase;
    }

    /** 이 버튼을 누른 뒤의 근무 단계. */
    public WorkPhase resultPhase() {
        return resultPhase;
    }

    /**
     * 버튼 값이 없는 7단계 이전 앱의 보고를 단계 전환으로 짐작한다. 짐작할 수 없는 전환(같은 단계, 근무 전 → 휴게 등)은
     * null이라 근무 이력을 바꾸지 않는다. 근무 종료 보고를 잃으면 다음 근무가 앞 근무에 합쳐지는 한계가 남는다.
     */
    public static WorkEvent infer(WorkPhase from, WorkPhase to) {
        if (to == WorkPhase.WORKING && (from == WorkPhase.BEFORE_WORK || from == WorkPhase.OFF_WORK)) {
            return WORK_START;
        }
        if (to == WorkPhase.WORKING && from == WorkPhase.BREAK) {
            return BREAK_END;
        }
        if (to == WorkPhase.BREAK && from == WorkPhase.WORKING) {
            return BREAK_START;
        }
        if (to == WorkPhase.OFF_WORK && from != WorkPhase.OFF_WORK) {
            return WORK_END;
        }
        return null;
    }
}

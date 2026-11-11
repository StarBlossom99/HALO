package com.safeshift.server.status;

/** 근무 단계. 폰의 근무 시작·종료, 휴게 시작·종료 버튼으로 바뀐다. */
public enum WorkPhase {
    BEFORE_WORK,
    WORKING,
    BREAK,
    OFF_WORK;

    /** 근무 중(휴게 포함)인지. 근무 시작부터 근무 종료까지는 휴게를 포함해 모두 근무 중이다(2026-11-05 결정). */
    public boolean isOnDuty() {
        return this == WORKING || this == BREAK;
    }
}

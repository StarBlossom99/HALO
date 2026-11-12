package com.safeshift.server.status;

/** 상태 사유 코드. 목록과 뜻은 docs/guide.md "상태 사유"와 같아야 한다. 낙상(FALL)은 범위에서 뺐다(2026-11-12). */
public enum ReasonCode {
    SOS("SOS 요청", true),
    VITAL_ANOMALY("생체 이상", false),
    LOW_BATTERY("워치 배터리 부족", false),
    OFF_WRIST("워치 미착용", false),
    WATCH_DISCONNECTED("워치 연결 끊김", false),
    PHONE_OFFLINE("폰 연결 끊김", false);

    private final String message;
    // 긴급 사유는 같은 사유 재알림 억제(5분)를 하지 않는다.
    private final boolean urgent;

    ReasonCode(String message, boolean urgent) {
        this.message = message;
        this.urgent = urgent;
    }

    /** 알림 기록에 남길 사유 문구. */
    public String message() {
        return message;
    }

    /** 긴급(SOS)이면 참이다. */
    public boolean urgent() {
        return urgent;
    }

    /** 폰이 보낼 수 있는 사유인지. PHONE_OFFLINE은 서버만 만든다. */
    public boolean fromPhone() {
        return this != PHONE_OFFLINE;
    }
}

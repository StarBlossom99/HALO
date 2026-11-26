package com.safeshift.server.status;

/** 상태 사유 코드. 목록과 뜻은 docs/guide.md "상태 사유"와 같아야 한다. 낙상(FALL)은 범위에서 뺐다(2026-11-12). */
public enum ReasonCode {
    SOS("SOS 요청", true),
    VITAL_ANOMALY("생체 이상", false),
    LOW_BATTERY("워치 배터리 부족", false),
    OFF_WRIST("워치 미착용", false),
    WATCH_DISCONNECTED("워치 연결 끊김", false),
    // 판정 휴식 3번 연속 품질 보류(13단계, 폰 분석기). 다음 판정 휴식 품질 통과·다시 착용 1분·근무 종료로 폰이 닫는다.
    MEASUREMENT_POOR("측정 불량", false),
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

    /**
     * 같은 사유 재알림 억제(5분)를 하는지. 긴급(SOS)은 하지 않는다. 생체 이상도 하지 않는다(PR #83 리뷰 1, 2026-11-17):
     * 관리자가 대응 완료해 닫힌 뒤 5분 안에 다시 생긴 이상도 관리자에게 가야 하고, 폰이 이미 중복을 막는다(한 번에 하나만
     * 대기, 열려 있으면 다시 보내지 않음, 취소 뒤 3분 쿨다운).
     */
    public boolean suppressesRealert() {
        return !urgent && this != VITAL_ANOMALY;
    }

    /**
     * 사유가 닫히면 아직 아무도 확인하지 않은(OPEN) 알림을 자동 해제(AUTO_CLEARED)하는지(2026-11-26 팀 결정). 기기 사유
     * (배터리·미착용·연결 끊김·측정 불량·폰 끊김)만 한다. SOS와 생체 이상은 관리자 대응 완료(또는 작업자 SOS 취소)로만 닫는다
     * (A-1, 9단계 결정).
     */
    public boolean autoClears() {
        return this != SOS && this != VITAL_ANOMALY;
    }

    /** 폰이 보낼 수 있는 사유인지. PHONE_OFFLINE은 서버만 만든다. */
    public boolean fromPhone() {
        return this != PHONE_OFFLINE;
    }
}

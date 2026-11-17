package com.safeshift.server.status;

/**
 * SOS 알림의 처리 상태가 바뀌었다는 이벤트(9단계). 바꾼 트랜잭션이 커밋된 뒤 push/SosPushService가 받아 FCM을 보낸다.
 * 관리자가 확인·대응 완료하면 작업자 폰에, 작업자가 취소하면 모든 관리자 폰에 보낸다(docs/step-plan.md 9단계 설계).
 * 11단계부터 생체 이상(VITAL_ANOMALY) 알림의 대응 완료(RESOLVED)도 이 이벤트로 작업자 폰에 알린다(PR #83 리뷰 1).
 *
 * @param alertId SOS 또는 생체 이상 알림 번호
 * @param kind 바뀐 내용
 */
public record SosEvent(Long alertId, Kind kind) {

    /** 바뀐 내용. */
    public enum Kind {
        // 관리자가 확인함 → 작업자 화면에 '관리자 확인'
        ACKNOWLEDGED,
        // 관리자가 대응 완료함 → 작업자 폰이 SOS 사유를 닫음
        RESOLVED,
        // 작업자가 취소함 → 관리자에게 '작업자가 취소함'
        CANCELLED
    }
}

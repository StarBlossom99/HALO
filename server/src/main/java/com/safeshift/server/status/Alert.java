package com.safeshift.server.status;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import org.hibernate.annotations.DynamicUpdate;

/**
 * 새로 열린 사유 하나의 알림 기록. 관리자 처리(확인·대응 완료·처리 결과·메모)는 7단계, 발송·수신 시각은 8단계(V7),
 * SOS 위치와 작업자 취소는 9단계(V8)다.
 *
 * 바뀐 열만 UPDATE한다([DynamicUpdate], 9단계). 알림 한 줄을 여러 요청이 거의 동시에 고치기 때문이다. 푸시 발송
 * (`AlertPushService`, 별도 스레드)이 알림을 읽고 FCM을 보내는 0.4초쯤 사이에 SOS 위치가 들어오면, 기본 설정(모든 열 UPDATE)에서는
 * 발송 시각을 저장하면서 읽어 둔 빈 위치로 덮어썼다(2026-11-12 실기기, 위치가 SOS 0.1초 뒤에 옴). 수신 시각(delivered_at)과 관리자
 * 확인도 같은 경합에 놓인다. 같은 열을 동시에 고치는 처리(확인·완료·취소)는 [AlertRepository.findForUpdate] 잠금으로 막는다.
 */
@Entity
@DynamicUpdate
@Table(name = "alerts")
public class Alert {

    /** 알림 처리 상태. */
    public enum AlertStatus {
        OPEN,
        ACKNOWLEDGED,
        RESOLVED,
        AUTO_CLEARED,
        // 작업자가 SOS를 직접 취소함(9단계, V8). SOS만 이 상태가 된다.
        CANCELLED
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "alert_id")
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "client_event_id", nullable = false, columnDefinition = "CHAR(36)")
    private String clientEventId;

    @Enumerated(EnumType.STRING)
    @Column(name = "reason_code", nullable = false)
    private ReasonCode reasonCode;

    @Column
    private String message;

    // 폰 기준 발생 시각.
    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    // 서버 수신 시각. 재알림 억제와 통보 지연 측정에 쓴다.
    @Column(name = "received_at", nullable = false)
    private Instant receivedAt;

    @Enumerated(EnumType.STRING)
    @Column(name = "alert_status", nullable = false)
    private AlertStatus alertStatus = AlertStatus.OPEN;

    @Column(name = "acknowledged_at")
    private Instant acknowledgedAt;

    @Column(name = "acknowledged_by")
    private Long acknowledgedBy;

    @Column(name = "resolved_at")
    private Instant resolvedAt;

    @Column(name = "resolved_by")
    private Long resolvedBy;

    // 대응 완료 때 관리자가 고르는 처리 결과(V6). 15단계 오알람률을 관리자 기록으로 나눠 볼 때 쓴다.
    @Enumerated(EnumType.STRING)
    @Column(name = "resolution_result")
    private ResolutionResult resolutionResult;

    // 관리자가 남기는 처리 메모(V6, 255자). 사유 문구(message)와 섞지 않는다.
    @Column(name = "resolution_note")
    private String resolutionNote;

    // FCM으로 관리자에게 보낸 시각(V7, 서버 시계). 관리자 토큰이 없으면 null이다.
    @Column(name = "sent_at")
    private Instant sentAt;

    // 관리자 폰 중 처음으로 받았다고 보고한 시각(V7, 서버 시계로 고친 값). 통보 지연 3초를 이 값으로 잰다.
    @Column(name = "delivered_at")
    private Instant deliveredAt;

    // SOS를 누른 때의 위치(V8, 위도·경도만, 2026-11-12 팀 결정). 폰이 SOS를 먼저 보내고 위치는 따로 보내므로 처음에는 null이다.
    @Column(precision = 9, scale = 6)
    private BigDecimal latitude;

    @Column(precision = 9, scale = 6)
    private BigDecimal longitude;

    // 작업자가 SOS를 취소한 시각(V8, 서버 시계).
    @Column(name = "cancelled_at")
    private Instant cancelledAt;

    // 미확인 재알림(14단계, V11): 다시 푸시한 횟수와 마지막으로 다시 보낸 시각(서버 시계). 첫 알림은 세지 않는다.
    @Column(name = "repush_count", nullable = false)
    private int repushCount;

    @Column(name = "last_pushed_at")
    private Instant lastPushedAt;

    /** 대응 완료 때 고르는 처리 결과. 값은 V6 CHECK 제약과 같아야 한다. */
    public enum ResolutionResult {
        // 휴식 후 상태 확인
        REST_CHECKED,
        // 추가 지원 인계
        HANDED_OVER,
        // 오작동·잘못된 요청
        FALSE_ALARM
    }

    /** JPA 전용 기본 생성자. */
    protected Alert() {
    }

    /** 다시 푸시했다고 남기고 이번 회차(1부터)를 돌려준다(14단계 미확인 재알림). 행을 잠근 뒤 부른다. */
    public int markRepushed(Instant at) {
        this.repushCount++;
        this.lastPushedAt = at;
        return repushCount;
    }

    public int getRepushCount() {
        return repushCount;
    }

    public Instant getLastPushedAt() {
        return lastPushedAt;
    }

    /** 관리자 [managerId]가 [at]에 확인했다고 남긴다. 처음 확인한 사람과 시각만 남긴다. */
    public void acknowledge(Long managerId, Instant at) {
        if (acknowledgedAt == null) {
            this.acknowledgedAt = at;
            this.acknowledgedBy = managerId;
        }
        if (alertStatus == AlertStatus.OPEN) {
            this.alertStatus = AlertStatus.ACKNOWLEDGED;
        }
    }

    /** 관리자 [managerId]가 [at]에 대응을 끝냈다고 남긴다. 확인을 건너뛰었으면 확인도 같은 사람·시각으로 채운다. */
    public void resolve(Long managerId, Instant at, ResolutionResult result) {
        acknowledge(managerId, at);
        this.alertStatus = AlertStatus.RESOLVED;
        this.resolvedAt = at;
        this.resolvedBy = managerId;
        this.resolutionResult = result;
    }

    /** 처리 메모를 바꾼다. null이면 앞 메모를 그대로 둔다. */
    public void note(String note) {
        if (note != null) {
            this.resolutionNote = note;
        }
    }

    /** 대응이 끝났거나 자동으로 닫혔거나 작업자가 취소해 더 처리할 수 없는지. */
    public boolean isClosed() {
        return alertStatus == AlertStatus.RESOLVED || alertStatus == AlertStatus.AUTO_CLEARED
                || alertStatus == AlertStatus.CANCELLED;
    }

    /**
     * 작업자가 [at]에 SOS를 취소했다고 남기고 남겼으면 참이다(9단계). 이미 닫힌 알림(관리자가 먼저 대응 완료함)은 바꾸지 않는다.
     * 먼저 닫은 쪽이 남는다(docs/step-plan.md 9단계 설계).
     */
    public boolean cancel(Instant at) {
        if (isClosed()) {
            return false;
        }
        this.alertStatus = AlertStatus.CANCELLED;
        this.cancelledAt = at;
        return true;
    }

    /** SOS 위치를 남기고 남겼으면 참이다(9단계). 처음 온 위치만 남긴다. */
    public boolean locate(BigDecimal latitude, BigDecimal longitude) {
        if (this.latitude != null) {
            return false;
        }
        this.latitude = latitude;
        this.longitude = longitude;
        return true;
    }

    public BigDecimal getLatitude() {
        return latitude;
    }

    public BigDecimal getLongitude() {
        return longitude;
    }

    public Instant getCancelledAt() {
        return cancelledAt;
    }

    public String getMessage() {
        return message;
    }

    public Instant getAcknowledgedAt() {
        return acknowledgedAt;
    }

    public Long getAcknowledgedBy() {
        return acknowledgedBy;
    }

    public Instant getResolvedAt() {
        return resolvedAt;
    }

    public Long getResolvedBy() {
        return resolvedBy;
    }

    public ResolutionResult getResolutionResult() {
        return resolutionResult;
    }

    /** FCM으로 보낸 시각을 남긴다. 처음 보낸 시각만 남긴다. */
    public void markSent(Instant at) {
        if (sentAt == null) {
            this.sentAt = at;
        }
    }

    /** 관리자 폰이 받은 시각을 남긴다. 처음 보고만 남기고, 남겼으면 참이다. */
    public boolean markDelivered(Instant at) {
        if (deliveredAt != null) {
            return false;
        }
        this.deliveredAt = at;
        return true;
    }

    public Instant getSentAt() {
        return sentAt;
    }

    public Instant getDeliveredAt() {
        return deliveredAt;
    }

    public String getResolutionNote() {
        return resolutionNote;
    }

    /** 새로 열린 사유의 알림. 문구는 사유 코드에서 정한다. */
    public Alert(Long userId, String clientEventId, ReasonCode reasonCode, Instant occurredAt, Instant receivedAt) {
        this.userId = userId;
        this.clientEventId = clientEventId;
        this.reasonCode = reasonCode;
        this.message = reasonCode.message();
        this.occurredAt = occurredAt;
        this.receivedAt = receivedAt;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public String getClientEventId() {
        return clientEventId;
    }

    public ReasonCode getReasonCode() {
        return reasonCode;
    }

    public Instant getOccurredAt() {
        return occurredAt;
    }

    public Instant getReceivedAt() {
        return receivedAt;
    }

    public AlertStatus getAlertStatus() {
        return alertStatus;
    }
}

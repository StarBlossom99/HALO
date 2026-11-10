package com.safeshift.server.status;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** 새로 열린 사유 하나의 알림 기록. 처리(확인·완료)는 7단계, 발송은 8단계에서 더한다. */
@Entity
@Table(name = "alerts")
public class Alert {

    /** 알림 처리 상태. */
    public enum AlertStatus {
        OPEN,
        ACKNOWLEDGED,
        RESOLVED,
        AUTO_CLEARED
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

    /** JPA 전용 기본 생성자. */
    protected Alert() {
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

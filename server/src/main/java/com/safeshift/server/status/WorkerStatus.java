package com.safeshift.server.status;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.stream.Collectors;

/** 작업자 한 명의 현재 상태, 열린 사유, 근무 단계, 마지막 하트비트. 이력은 두지 않는다. */
@Entity
@Table(name = "worker_status")
public class WorkerStatus {

    /** 상태 값. 열린 사유가 있으면 WARNING이다. */
    public enum Status {
        NORMAL,
        WARNING
    }

    @Id
    @Column(name = "user_id")
    private Long userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "worker_status", nullable = false)
    private Status status = Status.NORMAL;

    // 열린 사유 코드를 쉼표로 이은 값. 없으면 빈 문자열이다.
    @Column(nullable = false)
    private String reasons = "";

    @Column(name = "status_changed_at")
    private Instant statusChangedAt;

    @Column(name = "status_event_id", columnDefinition = "CHAR(36)")
    private String statusEventId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private WorkPhase phase = WorkPhase.BEFORE_WORK;

    @Column(name = "phase_changed_at")
    private Instant phaseChangedAt;

    @Column(name = "phase_event_id", columnDefinition = "CHAR(36)")
    private String phaseEventId;

    @Column(name = "last_heartbeat_at")
    private Instant lastHeartbeatAt;

    @Column(name = "watch_connected")
    private Boolean watchConnected;

    /** JPA 전용 기본 생성자. */
    protected WorkerStatus() {
    }

    /** [userId] 작업자의 첫 행. 근무 전·정상 상태로 시작한다. */
    public WorkerStatus(Long userId) {
        this.userId = userId;
    }

    /**
     * 상태 보고를 반영할지 정한다. 이미 반영한 보고(같은 [eventId])이거나 저장된 것보다 오래된 보고면 거짓이다.
     * 오프라인 대기열에서 늦게 온 보고가 최신 상태를 덮지 않게 한다.
     */
    public boolean acceptsStatus(Instant changedAt, String eventId) {
        if (eventId.equals(statusEventId)) {
            return false;
        }
        return statusChangedAt == null || !changedAt.isBefore(statusChangedAt);
    }

    /** 상태와 열린 사유를 바꾼다. 상태는 사유가 있는지로 정한다. */
    public void applyStatus(Set<ReasonCode> openReasons, Instant changedAt, String eventId) {
        this.status = openReasons.isEmpty() ? Status.NORMAL : Status.WARNING;
        this.reasons = openReasons.stream().map(Enum::name).collect(Collectors.joining(","));
        this.statusChangedAt = changedAt;
        this.statusEventId = eventId;
    }

    /** 근무 단계 보고를 반영할지 정한다. 규칙은 [acceptsStatus]와 같다. */
    public boolean acceptsPhase(Instant changedAt, String eventId) {
        if (eventId.equals(phaseEventId)) {
            return false;
        }
        return phaseChangedAt == null || !changedAt.isBefore(phaseChangedAt);
    }

    /** 근무 단계를 바꾼다. */
    public void applyPhase(WorkPhase phase, Instant changedAt, String eventId) {
        this.phase = phase;
        this.phaseChangedAt = changedAt;
        this.phaseEventId = eventId;
    }

    /** 하트비트를 서버 시각 [at]으로 남긴다. 워치 연결 여부를 모르면 null이다. */
    public void heartbeat(Instant at, Boolean watchConnected) {
        this.lastHeartbeatAt = at;
        this.watchConnected = watchConnected;
    }

    /** 저장된 열린 사유 목록. 저장 순서를 지킨다. */
    public Set<ReasonCode> openReasons() {
        if (reasons.isEmpty()) {
            return new LinkedHashSet<>();
        }
        return Arrays.stream(reasons.split(","))
                .map(ReasonCode::valueOf)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    public Long getUserId() {
        return userId;
    }

    public Status getStatus() {
        return status;
    }

    public Instant getStatusChangedAt() {
        return statusChangedAt;
    }

    public WorkPhase getPhase() {
        return phase;
    }

    public Instant getPhaseChangedAt() {
        return phaseChangedAt;
    }

    public Instant getLastHeartbeatAt() {
        return lastHeartbeatAt;
    }

    public Boolean getWatchConnected() {
        return watchConnected;
    }
}

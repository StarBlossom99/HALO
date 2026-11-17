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

/**
 * 작업자 한 명의 현재 상태, 열린 사유, 근무 단계, 마지막 하트비트, 워치 배터리. 상태 이력은 두지 않고,
 * 근무 이력은 work_shifts에 두며 진행 중인 근무만 [shiftId]로 가리킨다(7단계).
 */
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

    // 진행 중인 근무(work_shifts). 근무가 끝나면 null이다. "끝나지 않은 근무는 한 사람에 하나"를 이 열과 행 잠금으로 지킨다.
    @Column(name = "shift_id")
    private Long shiftId;

    // 워치 배터리 %(0~100)와 충전 여부, 폰이 그 값을 받은 시각(폰 기준, V6). 하트비트에 없으면 앞 값을 둔다.
    @Column(name = "watch_battery", columnDefinition = "TINYINT")
    private Integer watchBattery;

    @Column(name = "watch_charging")
    private Boolean watchCharging;

    @Column(name = "watch_battery_at")
    private Instant watchBatteryAt;

    // 폰이 워치 데이터를 마지막으로 받은 시각(폰 기준, V6). 관리자 화면의 "N시 N분부터 수신 없음"에 쓴다.
    @Column(name = "watch_last_received_at")
    private Instant watchLastReceivedAt;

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

    /**
     * 서버가 정하는 사유(14단계 PHONE_OFFLINE)를 연다. 폰 보고의 순서 판정 값(statusChangedAt·statusEventId)은 건드리지 않는다.
     * 바꾸면 폰이 끊긴 동안 쌓아 둔 보고(그 전 시각)가 다시 연결된 뒤 오래된 보고로 버려지기 때문이다. 이미 열려 있으면 거짓이다.
     */
    public boolean openServerReason(ReasonCode reason) {
        Set<ReasonCode> open = openReasons();
        if (!open.add(reason)) {
            return false;
        }
        setReasons(open);
        return true;
    }

    /** 서버가 정하는 사유를 닫는다(폰 하트비트가 다시 옴). 열려 있지 않았으면 거짓이다. 순서 판정 값은 건드리지 않는다. */
    public boolean closeServerReason(ReasonCode reason) {
        Set<ReasonCode> open = openReasons();
        if (!open.remove(reason)) {
            return false;
        }
        setReasons(open);
        return true;
    }

    /** 열린 사유 목록과 그에 맞는 상태를 저장한다. */
    private void setReasons(Set<ReasonCode> open) {
        this.status = open.isEmpty() ? Status.NORMAL : Status.WARNING;
        this.reasons = open.stream().map(Enum::name).collect(Collectors.joining(","));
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

    /**
     * 하트비트에 실려 온 워치 배터리를 남긴다(V6). 배터리 %가 없으면(옛 앱, 워치 값을 아직 못 받음, 범위 밖 값)
     * 배터리 세 값을 모두 그대로 두어, 값과 그 시각이 서로 다른 때의 것으로 섞이지 않게 한다. [at]은 null이 아니어야 한다
     * (폰이 시각을 빼면 서비스가 서버 시각으로 채운다, PR #46 리뷰 4).
     */
    public void watchBattery(Integer battery, Boolean charging, Instant at) {
        if (battery == null) {
            return;
        }
        this.watchBattery = battery;
        this.watchCharging = charging;
        this.watchBatteryAt = at;
    }

    /** 폰이 워치 데이터를 마지막으로 받은 시각을 남긴다. 없으면 앞 값을 둔다. */
    public void watchLastReceived(Instant at) {
        if (at != null) {
            this.watchLastReceivedAt = at;
        }
    }

    /** 진행 중인 근무를 [shiftId]로 바꾼다. 근무가 끝나면 null이다. */
    public void linkShift(Long shiftId) {
        this.shiftId = shiftId;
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

    public Long getShiftId() {
        return shiftId;
    }

    public Integer getWatchBattery() {
        return watchBattery;
    }

    public Boolean getWatchCharging() {
        return watchCharging;
    }

    public Instant getWatchBatteryAt() {
        return watchBatteryAt;
    }

    public Instant getWatchLastReceivedAt() {
        return watchLastReceivedAt;
    }
}

package com.safeshift.server.status;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Duration;
import java.time.Instant;

/** 근무 1회(V5 work_shifts). 근무 단계 보고로 서버가 만들고 닫는다(docs/guide.md "근무 이력 규칙"). */
@Entity
@Table(name = "work_shifts")
public class WorkShift {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "shift_id")
    private Long id;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    // 근무 시작 설문에서 고른 구역. 없거나 모르는 번호면 null이다.
    @Column(name = "zone_id")
    private Long zoneId;

    // 근무 시작 보고의 clientEventId. 같은 보고가 다시 와도 근무가 두 번 생기지 않게 한다.
    @Column(name = "start_event_id", nullable = false, columnDefinition = "CHAR(36)")
    private String startEventId;

    // 폰 기준 근무 시작·종료 시각. 종료가 null이면 진행 중이거나 종료 보고를 못 받은 근무다.
    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "ended_at")
    private Instant endedAt;

    // 이 근무에 쓴 근무 시간표(V9). 옛 앱·기본값·오프라인 근무 시작·모르는 번호는 null이다.
    @Column(name = "schedule_id")
    private Long scheduleId;

    // 휴게 합계(초).
    @Column(name = "break_seconds", nullable = false)
    private int breakSeconds;

    /** JPA 전용 기본 생성자. */
    protected WorkShift() {
    }

    /** 근무 시작 보고로 만드는 새 근무(시간표 없음). */
    public WorkShift(Long userId, Long zoneId, String startEventId, Instant startedAt) {
        this(userId, zoneId, null, startEventId, startedAt);
    }

    /** 근무 시작 보고로 만드는 새 근무. [scheduleId]는 폰이 근무 시작 때 받은 근무 시간표다(10단계, V9). */
    public WorkShift(Long userId, Long zoneId, Long scheduleId, String startEventId, Instant startedAt) {
        this.userId = userId;
        this.zoneId = zoneId;
        this.scheduleId = scheduleId;
        this.startEventId = startEventId;
        this.startedAt = startedAt;
    }

    /** 휴게 [from]~[to]의 길이를 휴게 합계에 더한다. 거꾸로 된 구간은 더하지 않는다. */
    public void addBreak(Instant from, Instant to) {
        if (from == null || to == null || to.isBefore(from)) {
            return;
        }
        this.breakSeconds += (int) Duration.between(from, to).getSeconds();
    }

    /** 근무를 [at] 시각으로 닫는다. */
    public void end(Instant at) {
        this.endedAt = at;
    }

    public Long getScheduleId() {
        return scheduleId;
    }

    public Long getId() {
        return id;
    }

    public Long getUserId() {
        return userId;
    }

    public Long getZoneId() {
        return zoneId;
    }

    public String getStartEventId() {
        return startEventId;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public Instant getEndedAt() {
        return endedAt;
    }

    public int getBreakSeconds() {
        return breakSeconds;
    }
}

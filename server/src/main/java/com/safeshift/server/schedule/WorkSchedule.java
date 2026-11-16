package com.safeshift.server.schedule;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;

/**
 * 관리자가 날짜·구역마다 입력한 근무 시간표 한 행(V9 work_schedules). 같은 날짜·구역을 다시 입력하면 새 행이 생기고
 * 가장 큰 번호가 그 값이다. 행은 고치거나 지우지 않는다.
 */
@Entity
@Table(name = "work_schedules")
public class WorkSchedule {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "schedule_id")
    private Long id;

    // 한국 날짜.
    @Column(name = "work_date", nullable = false)
    private LocalDate workDate;

    // 구역. null이면 전체 값이다.
    @Column(name = "zone_id")
    private Long zoneId;

    // 작업 n분과 휴식 m분.
    @Column(name = "work_minutes", nullable = false)
    private int workMinutes;

    @Column(name = "break_minutes", nullable = false)
    private int breakMinutes;

    // 입력한 관리자와 입력 시각.
    @Column(name = "created_by", nullable = false)
    private Long createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    /** JPA 전용 기본 생성자. */
    protected WorkSchedule() {
    }

    /** 관리자가 입력한 새 시간표. */
    public WorkSchedule(LocalDate workDate, Long zoneId, int workMinutes, int breakMinutes, Long createdBy,
            Instant createdAt) {
        this.workDate = workDate;
        this.zoneId = zoneId;
        this.workMinutes = workMinutes;
        this.breakMinutes = breakMinutes;
        this.createdBy = createdBy;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }

    public LocalDate getWorkDate() {
        return workDate;
    }

    public Long getZoneId() {
        return zoneId;
    }

    public int getWorkMinutes() {
        return workMinutes;
    }

    public int getBreakMinutes() {
        return breakMinutes;
    }

    public Long getCreatedBy() {
        return createdBy;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}

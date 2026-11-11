package com.safeshift.server.zone;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * 근무 구역(V5). 작업자가 근무 시작 설문에서 고르고, 관리자가 추가·이름 수정·사용 끄기를 한다.
 * 지난 근무 기록이 가리키므로 행을 지우지 않고 [active]로 끈다.
 */
@Entity
@Table(name = "zones")
public class Zone {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "zone_id")
    private Long id;

    @Column(name = "zone_name", nullable = false)
    private String name;

    // 꺼진 구역은 근무 시작 설문 블록에서만 숨기고 근무 기록에는 이름이 그대로 보인다.
    @Column(nullable = false)
    private boolean active = true;

    // 선택 블록 표시 순서. 작은 값이 먼저다.
    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    /** JPA 전용 기본 생성자. */
    protected Zone() {
    }

    /** 새 구역. 사용 중으로 만든다. */
    public Zone(String name, int sortOrder, Instant createdAt) {
        this.name = name;
        this.sortOrder = sortOrder;
        this.createdAt = createdAt;
    }

    /** 이름을 바꾼다. 지난 근무 기록도 이 행을 가리키므로 기록에 보이는 이름도 함께 바뀐다. */
    public void rename(String name) {
        this.name = name;
    }

    /** 선택 블록 표시 순서를 바꾼다. */
    public void reorder(int sortOrder) {
        this.sortOrder = sortOrder;
    }

    /** 사용 여부를 바꾼다. 끄면 근무 시작 설문 블록에서만 사라진다. */
    public void activate(boolean active) {
        this.active = active;
    }

    public Long getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public boolean isActive() {
        return active;
    }

    public int getSortOrder() {
        return sortOrder;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}

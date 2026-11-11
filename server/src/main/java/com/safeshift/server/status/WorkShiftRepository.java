package com.safeshift.server.status;

import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Slice;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** 근무 이력 저장소. */
public interface WorkShiftRepository extends JpaRepository<WorkShift, Long> {

    /** 이 근무 시작 보고로 이미 근무를 만들었는지. UNIQUE 위반 예외에 기대지 않고 먼저 조회한다. */
    boolean existsByStartEventId(String startEventId);

    /**
     * 관리자 근무 기록 목록. 최신 시작순이고 조건은 모두 생략할 수 있다. 기간은 근무 시작 시각 기준 [from] 이상 [to] 미만이다.
     * 전체 개수를 세지 않도록 Slice로 다음 페이지가 있는지만 본다.
     */
    @Query("""
            select s from WorkShift s
            where (:userId is null or s.userId = :userId)
              and (:zoneId is null or s.zoneId = :zoneId)
              and (:from is null or s.startedAt >= :from)
              and (:to is null or s.startedAt < :to)
            order by s.startedAt desc, s.id desc
            """)
    Slice<WorkShift> findPage(@Param("userId") Long userId, @Param("zoneId") Long zoneId,
            @Param("from") Instant from, @Param("to") Instant to, Pageable pageable);

    /** 진행 중인 근무 여러 개를 한 번에 읽는다. 작업자 목록의 현재 구역에 쓴다. */
    List<WorkShift> findByIdIn(List<Long> ids);
}

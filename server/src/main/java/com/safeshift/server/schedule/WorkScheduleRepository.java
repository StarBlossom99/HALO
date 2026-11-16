package com.safeshift.server.schedule;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

/** 근무 시간표 저장소. */
public interface WorkScheduleRepository extends JpaRepository<WorkSchedule, Long> {

    /** [zoneId] 구역 값 중 [date] 이전(그날 포함) 가장 최근 날짜의 최신 행. 작업자 시간표 고르기에 쓴다. */
    Optional<WorkSchedule> findFirstByZoneIdAndWorkDateLessThanEqualOrderByWorkDateDescIdDesc(Long zoneId,
            LocalDate date);

    /** 전체 값(구역 없음) 중 [date] 이전(그날 포함) 가장 최근 날짜의 최신 행. */
    Optional<WorkSchedule> findFirstByZoneIdIsNullAndWorkDateLessThanEqualOrderByWorkDateDescIdDesc(LocalDate date);

    /** [from]~[to] 날짜의 모든 행(이력 포함). 관리자 조회에서 날짜·구역별 최신 값을 고른다. */
    List<WorkSchedule> findByWorkDateBetweenOrderByWorkDateAscIdAsc(LocalDate from, LocalDate to);
}

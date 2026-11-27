package com.safeshift.server.status;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** 알림 기록 저장소. */
public interface AlertRepository extends JpaRepository<Alert, Long> {

    /** 같은 작업자·같은 사유의 알림이 [since] 뒤에 받은 것 중에 있는지. 재알림 억제에 쓴다. */
    boolean existsByUserIdAndReasonCodeAndReceivedAtAfter(Long userId, ReasonCode reasonCode, Instant since);

    /**
     * 관리자 알림 목록. 최신순(알림 번호 내림차순)이고 [cursor]보다 작은 번호부터 읽는다. 조건은 모두 생략할 수 있다.
     * 기간은 서버 수신 시각 기준 [from] 이상 [to] 미만이다(CSV 저장용). [pageable]로 개수만 자른다.
     */
    @Query("""
            select a from Alert a
            where (:cursor is null or a.id < :cursor)
              and (:userId is null or a.userId = :userId)
              and (:status is null or a.alertStatus = :status)
              and (:from is null or a.receivedAt >= :from)
              and (:to is null or a.receivedAt < :to)
            order by a.id desc
            """)
    List<Alert> findPage(@Param("cursor") Long cursor, @Param("userId") Long userId,
            @Param("status") Alert.AlertStatus status, @Param("from") Instant from, @Param("to") Instant to,
            Pageable pageable);

    /** 상태별 알림 수. 현황 화면의 '확인 필요'·'대응 중' 알림 수에 쓴다. */
    long countByAlertStatus(Alert.AlertStatus status);

    /**
     * [status] 상태 알림이 있는 작업자 번호(중복 없음). 현황 화면의 '확인 필요' 작업자 수를 셀 때 쓴다(시안 v6, 2026-11-11).
     * 한 작업자에게 확인 전 알림이 여러 건이어도 한 명으로 센다.
     */
    @Query("select distinct a.userId from Alert a where a.alertStatus = :status")
    List<Long> findUserIdsByAlertStatus(@Param("status") Alert.AlertStatus status);

    /**
     * 작업자 [userId]의 [reasonCode] 알림 중 가장 최근 것(9단계, SOS). 하트비트 응답의 SOS 상태와 작업자 취소에 쓴다.
     * 번호(alert_id)가 클수록 나중에 만든 알림이다.
     */
    Optional<Alert> findFirstByUserIdAndReasonCodeOrderByIdDesc(Long userId, ReasonCode reasonCode);

    /**
     * 작업자 [userId]가 보고 [clientEventId]로 연 [reasonCode] 알림을 잠그고 읽는다(9단계, SOS 위치). 한 보고는 사유마다
     * 알림을 하나만 만든다(uq_alerts_event_reason).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            select a from Alert a
            where a.userId = :userId and a.clientEventId = :clientEventId and a.reasonCode = :reasonCode
            """)
    Optional<Alert> findForUpdateByEvent(@Param("userId") Long userId, @Param("clientEventId") String clientEventId,
            @Param("reasonCode") ReasonCode reasonCode);

    /**
     * 미확인 재알림 후보(14단계): 아무도 확인하지 않았고(OPEN) [reasons] 사유이며, 한 번은 보냈고(sent_at), 다시 보낸 횟수가
     * [max]보다 적고, 마지막 발송(다시 보낸 적이 없으면 첫 발송)이 [before] 이전이고, 첫 발송이 [sentAfter] 뒤인 알림 번호.
     * 잠그지 않고 읽는다.
     */
    @Query("""
            select a.id from Alert a
            where a.alertStatus = com.safeshift.server.status.Alert.AlertStatus.OPEN
              and a.reasonCode in :reasons and a.sentAt is not null and a.repushCount < :max
              and coalesce(a.lastPushedAt, a.sentAt) <= :before and a.sentAt > :sentAfter
            order by a.id
            """)
    List<Long> findRepushCandidates(@Param("reasons") java.util.Collection<ReasonCode> reasons, @Param("max") int max,
            @Param("before") Instant before, @Param("sentAfter") Instant sentAfter);

    /** 알림을 잠그고 읽는다. 관리자 두 명이 동시에 처리해도 한 번씩만 반영되게 한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from Alert a where a.id = :id")
    Optional<Alert> findForUpdate(@Param("id") Long id);

    /**
     * 작업자 [userId]의 [reasonCode] 알림 중 상태가 [from]인 것을 모두 [to]로 바꾸고 바꾼 수를 돌려준다(2026-11-26 팀 결정,
     * 기기 사유 자동 해제). 조건을 UPDATE 안에 넣어, 같은 순간 관리자가 '확인'한 알림(ACKNOWLEDGED)은 덮어쓰지 않는다.
     * 바꾸기 전에 쌓인 변경(작업자 상태 행 등)을 먼저 DB에 보낸다.
     */
    @Modifying(flushAutomatically = true)
    @Query("""
            update Alert a set a.alertStatus = :to
            where a.userId = :userId and a.reasonCode = :reasonCode and a.alertStatus = :from
            """)
    int changeStatus(@Param("userId") Long userId, @Param("reasonCode") ReasonCode reasonCode,
            @Param("from") Alert.AlertStatus from, @Param("to") Alert.AlertStatus to);

    /** 알림 [id]의 상태가 [from]일 때만 [to]로 바꾸고 바꾼 수(0 또는 1)를 돌려준다. 자동 해제한 알림을 다시 열 때 쓴다. */
    @Modifying(flushAutomatically = true)
    @Query("update Alert a set a.alertStatus = :to where a.id = :id and a.alertStatus = :from")
    int changeStatus(@Param("id") Long id, @Param("from") Alert.AlertStatus from, @Param("to") Alert.AlertStatus to);
}

package com.safeshift.server.status;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** 작업자 상태 저장소. */
public interface WorkerStatusRepository extends JpaRepository<WorkerStatus, Long> {

    /** 행을 잠그고 읽는다. 같은 작업자의 보고가 겹쳐도 사유 비교와 알림 생성이 한 번씩만 일어나게 한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from WorkerStatus s where s.userId = :userId")
    Optional<WorkerStatus> findForUpdate(@Param("userId") Long userId);

    /**
     * 행이 없으면 근무 전·정상 상태(열 기본값)로 만든다. 이미 있으면 바꾸지 않는다. 첫 요청이 겹쳐도 데드락이 나지 않게
     * [findForUpdate]보다 먼저 부른다(이슈 #150). 없는 행을 `SELECT … FOR UPDATE`로 잠그면 두 요청이 모두 갭 잠금을 잡고 서로의
     * INSERT를 기다리지만, `ON DUPLICATE KEY UPDATE`는 겹친 쪽이 먼저 만든 행의 배타 잠금을 기다리므로 차례로 지나간다
     * (`INSERT IGNORE`는 공유 잠금을 잡아 셋 이상 겹치면 데드락이 날 수 있어 쓰지 않는다). 외래 키 검사로 계정 행에 공유 잠금이
     * 걸리므로 같은 트랜잭션에서 계정을 고치려면 계정 행을 먼저 잠근다. 계정이 없으면 외래 키 오류다.
     */
    @Modifying
    @Query(value = "INSERT INTO worker_status (user_id) VALUES (:userId) ON DUPLICATE KEY UPDATE user_id = user_id",
            nativeQuery = true)
    int insertIfAbsent(@Param("userId") Long userId);

    /**
     * 폰 끊김 후보(14단계): [phases](근무·휴게) 중이고 마지막 하트비트가 [after]와 [before] 사이이며 아직 PHONE_OFFLINE이 열리지
     * 않은 작업자 번호. 잠그지 않고 읽으며, 실제로 열지는 서비스가 행을 잠근 뒤 다시 본다(서버가 여러 대여도 한 번만). 이미 연 행은
     * 고르지 않아 끊긴 작업자를 30초마다 다시 잠그지 않는다(PR #84 리뷰 4).
     */
    @Query("""
            select s.userId from WorkerStatus s
            where s.phase in :phases and s.lastHeartbeatAt < :before and s.lastHeartbeatAt > :after
              and s.reasons not like '%PHONE_OFFLINE%'
            """)
    List<Long> findOfflineCandidates(@Param("phases") Collection<WorkPhase> phases, @Param("before") Instant before,
            @Param("after") Instant after);
}

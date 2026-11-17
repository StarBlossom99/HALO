package com.safeshift.server.status;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/** 작업자 상태 저장소. */
public interface WorkerStatusRepository extends JpaRepository<WorkerStatus, Long> {

    /** 행을 잠그고 읽는다. 같은 작업자의 보고가 겹쳐도 사유 비교와 알림 생성이 한 번씩만 일어나게 한다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from WorkerStatus s where s.userId = :userId")
    Optional<WorkerStatus> findForUpdate(@Param("userId") Long userId);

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

package com.safeshift.server.status;

import jakarta.persistence.LockModeType;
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
}

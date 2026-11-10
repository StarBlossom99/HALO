package com.safeshift.server.status;

import java.time.Instant;
import org.springframework.data.jpa.repository.JpaRepository;

/** 알림 기록 저장소. */
public interface AlertRepository extends JpaRepository<Alert, Long> {

    /** 같은 작업자·같은 사유의 알림이 [since] 뒤에 받은 것 중에 있는지. 재알림 억제에 쓴다. */
    boolean existsByUserIdAndReasonCodeAndReceivedAtAfter(Long userId, ReasonCode reasonCode, Instant since);
}

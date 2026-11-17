package com.safeshift.server.ops;

import com.safeshift.server.push.AlertRepushService;
import com.safeshift.server.status.WorkerStatusService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 서버 주기 작업(14단계 운영 안정성, 2026-11-17). 서버의 첫 스케줄러다.
 *
 * - 폰 끊김: 근무 중인데 하트비트가 3분 넘게 없는 작업자에게 PHONE_OFFLINE을 연다([WorkerStatusService.markPhoneOffline]).
 * - 미확인 재알림: 아무도 확인하지 않은 SOS·생체 이상 알림을 3분마다 최대 3번 다시 보낸다([AlertRepushService.repushIfDue]).
 *
 * 후보는 잠그지 않고 읽고, 한 건씩 그 서비스의 트랜잭션에서 행을 잠근 뒤 다시 확인한다. 공용 DB에 서버가 여러 대 붙어도
 * 알림과 재알림은 한 번만 나간다. 한 건이 실패해도 나머지는 계속한다. `safeshift.scheduler.enabled=false`면 끈다.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "safeshift.scheduler.enabled", havingValue = "true", matchIfMissing = true)
public class OpsScheduler {

    private static final Logger log = LoggerFactory.getLogger(OpsScheduler.class);

    private final WorkerStatusService statuses;
    private final AlertRepushService repush;

    public OpsScheduler(WorkerStatusService statuses, AlertRepushService repush) {
        this.statuses = statuses;
        this.repush = repush;
    }

    /** 30초마다 폰 끊김과 미확인 재알림을 본다. 앞 실행이 끝난 뒤 30초를 센다(겹치지 않음). */
    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void run() {
        for (Long userId : safe("phone offline candidates", statuses::phoneOfflineCandidates)) {
            try {
                statuses.markPhoneOffline(userId);
            } catch (RuntimeException e) {
                log.warn("작업자 {} 폰 끊김 처리 실패", userId, e);
            }
        }
        for (Long alertId : safe("repush candidates", repush::candidates)) {
            try {
                repush.repushIfDue(alertId);
            } catch (RuntimeException e) {
                log.warn("알림 {} 재알림 처리 실패", alertId, e);
            }
        }
    }

    /** 후보 읽기가 실패해도(DB 순간 끊김 등) 스케줄러가 멈추지 않게 빈 목록으로 넘긴다. */
    private static java.util.List<Long> safe(String what, java.util.function.Supplier<java.util.List<Long>> read) {
        try {
            return read.get();
        } catch (RuntimeException e) {
            log.warn("{} 읽기 실패", what, e);
            return java.util.List.of();
        }
    }
}

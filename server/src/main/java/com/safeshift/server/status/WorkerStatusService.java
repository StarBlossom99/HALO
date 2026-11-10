package com.safeshift.server.status;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.user.MeService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 폰이 보낸 상태·근무 단계·하트비트를 worker_status에 반영하고, 새로 열린 사유로 알림 기록을 만든다. */
@Service
public class WorkerStatusService {

    // 같은 작업자·같은 사유의 알림을 다시 만들지 않는 시간(docs/guide.md "같은 사유 재알림 억제").
    static final Duration REALERT_SUPPRESS = Duration.ofMinutes(5);

    private final WorkerStatusRepository statuses;
    private final AlertRepository alerts;
    private final MeService meService;
    private final Clock clock;

    @Autowired
    public WorkerStatusService(WorkerStatusRepository statuses, AlertRepository alerts, MeService meService) {
        this(statuses, alerts, meService, Clock.systemUTC());
    }

    /** 테스트에서 서버 시각을 고정할 때 쓴다. */
    WorkerStatusService(WorkerStatusRepository statuses, AlertRepository alerts, MeService meService, Clock clock) {
        this.statuses = statuses;
        this.alerts = alerts;
        this.meService = meService;
        this.clock = clock;
    }

    /** 상태 보고 결과. 버린 보고면 applied가 거짓이고, alerted는 이번에 알림 기록을 만든 사유다. */
    public record StatusResult(boolean applied, List<ReasonCode> alerted) {
    }

    /**
     * 상태 보고를 반영한다. 오래되었거나 이미 받은 보고는 버린다. 저장된 목록에 없던 사유마다 알림 기록을 만들되,
     * 긴급이 아닌 사유는 5분 안에 같은 사유 알림이 있으면 만들지 않는다. 상태가 이미 WARNING이어도 만든다.
     */
    @Transactional
    public StatusResult reportStatus(long userId, WorkerStatus.Status status, List<String> reasonNames,
            Instant changedAt, String clientEventId) {
        Set<ReasonCode> reasons = parseReasons(reasonNames);
        WorkerStatus.Status expected = reasons.isEmpty() ? WorkerStatus.Status.NORMAL : WorkerStatus.Status.WARNING;
        if (status != expected) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "상태와 사유 목록이 맞지 않습니다");
        }
        WorkerStatus row = lockOrCreate(userId);
        if (!row.acceptsStatus(changedAt, clientEventId)) {
            return new StatusResult(false, List.of());
        }
        Instant now = clock.instant();
        Set<ReasonCode> opened = new LinkedHashSet<>(reasons);
        opened.removeAll(row.openReasons());
        List<ReasonCode> alerted = new ArrayList<>();
        for (ReasonCode reason : opened) {
            if (!reason.urgent() && alerts.existsByUserIdAndReasonCodeAndReceivedAtAfter(
                    userId, reason, now.minus(REALERT_SUPPRESS))) {
                continue;
            }
            alerts.save(new Alert(userId, clientEventId, reason, changedAt, now));
            alerted.add(reason);
        }
        row.applyStatus(reasons, changedAt, clientEventId);
        return new StatusResult(true, alerted);
    }

    /**
     * 근무 단계 보고를 반영하고 반영했는지 돌려준다. 근무 시작(WORKING)은 수집 동의가 있어야 한다(2026-11-05 결정).
     * 동의는 철회 기능이 없어 휴게에서 돌아올 때도 같은 검사로 충분하다.
     */
    @Transactional
    public boolean reportPhase(long userId, WorkPhase phase, Instant changedAt, String clientEventId) {
        if (phase == WorkPhase.WORKING && !meService.find(userId).isConsentAgreed()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "수집 동의 후 근무를 시작할 수 있습니다");
        }
        WorkerStatus row = lockOrCreate(userId);
        if (!row.acceptsPhase(changedAt, clientEventId)) {
            return false;
        }
        row.applyPhase(phase, changedAt, clientEventId);
        return true;
    }

    /** 하트비트를 서버 시각으로 남긴다. 끊김 판정(PHONE_OFFLINE)은 14단계다. */
    @Transactional
    public void heartbeat(long userId, Boolean watchConnected) {
        lockOrCreate(userId).heartbeat(clock.instant(), watchConnected);
    }

    /** 작업자 행을 잠그고 읽는다. 없으면 근무 전·정상 상태로 만든다. */
    private WorkerStatus lockOrCreate(long userId) {
        return statuses.findForUpdate(userId).orElseGet(() -> {
            meService.find(userId);
            return statuses.saveAndFlush(new WorkerStatus(userId));
        });
    }

    /** 사유 이름을 코드로 바꾼다. 모르는 코드나 서버만 만드는 PHONE_OFFLINE이면 400이다. 중복은 하나로 친다. */
    private static Set<ReasonCode> parseReasons(List<String> names) {
        Set<ReasonCode> reasons = new LinkedHashSet<>();
        for (String name : names) {
            ReasonCode code;
            try {
                code = ReasonCode.valueOf(name);
            } catch (IllegalArgumentException e) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "알 수 없는 사유 코드입니다: " + name);
            }
            if (!code.fromPhone()) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "폰이 보낼 수 없는 사유입니다: " + name);
            }
            reasons.add(code);
        }
        return reasons;
    }
}

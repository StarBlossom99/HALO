package com.safeshift.server.status;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.user.MeService;
import com.safeshift.server.user.User;
import com.safeshift.server.zone.ZoneRepository;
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

/**
 * 폰이 보낸 상태·근무 단계·하트비트를 worker_status에 반영하고, 새로 열린 사유로 알림 기록을 만든다.
 * 7단계부터 근무 단계 보고로 근무 이력(work_shifts)을 만들고 닫으며, 하트비트로 워치 배터리를 받는다.
 */
@Service
public class WorkerStatusService {

    // 같은 작업자·같은 사유의 알림을 다시 만들지 않는 시간(docs/guide.md "같은 사유 재알림 억제").
    static final Duration REALERT_SUPPRESS = Duration.ofMinutes(5);

    // 동의가 없어 근무 시작을 거절할 때 응답 data.code. 폰은 이 값을 보고 근무 단계를 되돌린다(docs/guide.md "다시 동의 전의 틈").
    public static final String CONSENT_REQUIRED = "CONSENT_REQUIRED";

    private final WorkerStatusRepository statuses;
    private final AlertRepository alerts;
    private final WorkShiftRepository shifts;
    private final ZoneRepository zones;
    private final MeService meService;
    private final Clock clock;

    @Autowired
    public WorkerStatusService(WorkerStatusRepository statuses, AlertRepository alerts, WorkShiftRepository shifts,
            ZoneRepository zones, MeService meService) {
        this(statuses, alerts, shifts, zones, meService, Clock.systemUTC());
    }

    /** 테스트에서 서버 시각을 고정할 때 쓴다. */
    WorkerStatusService(WorkerStatusRepository statuses, AlertRepository alerts, WorkShiftRepository shifts,
            ZoneRepository zones, MeService meService, Clock clock) {
        this.statuses = statuses;
        this.alerts = alerts;
        this.shifts = shifts;
        this.zones = zones;
        this.meService = meService;
        this.clock = clock;
    }

    /** 하트비트로 받은 워치 값. 모두 생략할 수 있다. 시각은 폰 기준이다. */
    public record HeartbeatInput(Boolean watchConnected, Integer watchBattery, Boolean watchCharging,
            Instant watchBatteryAt, Instant watchLastReceivedAt) {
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
        WorkerStatus row = lockOrCreate(userId, null);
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
     * 근무 단계 보고를 반영하고 반영했는지 돌려준다. [workEvent]는 폰이 누른 버튼이고 7단계 이전 앱은 보내지 않는다.
     * [zoneId]는 근무 시작 설문의 구역이다.
     *
     * 근무 시작(WORKING, 또는 근무 밖에서 근무를 여는 보고)은 수집 동의가 있어야 하고(2026-11-05 결정), 없으면 403에
     * data.code = CONSENT_REQUIRED를 싣는다(7단계). 이 검사는 오래되었거나 이미 받은 보고를 버린 뒤에 한다(PR #46 리뷰 1):
     * 이미 반영한 근무 시작이 동의가 풀린 뒤 다시 와도 403이 아니라 applied=false로 버려야, 폰이 근무 단계를 되돌려
     * 서버(근무 중)와 어긋나지 않는다. 동의는 철회 기능이 없어 휴게에서 돌아올 때도 같은 검사로 충분하다.
     */
    @Transactional
    public boolean reportPhase(long userId, WorkPhase phase, WorkEvent workEvent, Long zoneId, Instant changedAt,
            String clientEventId) {
        if (workEvent != null && workEvent.resultPhase() != phase) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "근무 버튼과 근무 단계가 맞지 않습니다");
        }
        // 계정은 한 번만 읽어 행 만들기와 동의 확인에 함께 쓴다(PR #46 리뷰 9).
        User user = meService.find(userId);
        WorkerStatus row = lockOrCreate(userId, user);
        if (!row.acceptsPhase(changedAt, clientEventId)) {
            return false;
        }
        WorkEvent event = effectiveEvent(row.getPhase(), phase, workEvent);
        if ((phase == WorkPhase.WORKING || event == WorkEvent.WORK_START) && !user.isConsentAgreed()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "수집 동의 후 근무를 시작할 수 있습니다", CONSENT_REQUIRED);
        }
        if (event != null) {
            recordShift(row, event, zoneId, changedAt, clientEventId);
        }
        row.applyPhase(phase, changedAt, clientEventId);
        return true;
    }

    /**
     * 근무 이력에 쓸 버튼. 서버가 근무 밖(근무 전·근무 종료)인데 근무 중·휴게로 가는 보고면 버튼과 상관없이 근무 시작으로 본다
     * (PR #46 리뷰 3): 근무 시작 보고를 잃은 뒤(403으로 버림 등) 휴게 보고가 와도 근무 기록과 구역 없이 근무 중이 되지 않게
     * 새 근무를 연다. 그 밖에는 폰이 보낸 버튼을, 없으면(7단계 이전 앱) 단계 전환으로 짐작한 버튼을 쓴다.
     */
    static WorkEvent effectiveEvent(WorkPhase from, WorkPhase to, WorkEvent reported) {
        if (!from.isOnDuty() && to.isOnDuty()) {
            return WorkEvent.WORK_START;
        }
        return reported != null ? reported : WorkEvent.infer(from, to);
    }

    /**
     * 반영하기로 한 근무 단계 보고로 근무 이력을 바꾼다(docs/guide.md "근무 이력 규칙"). [row]는 아직 이전 단계와
     * 그 시각을 들고 있다. worker_status 행 잠금 안에서 불리므로 같은 작업자의 보고가 겹치지 않는다.
     */
    private void recordShift(WorkerStatus row, WorkEvent event, Long zoneId, Instant at, String clientEventId) {
        boolean wasOnBreak = row.getPhase() == WorkPhase.BREAK;
        WorkShift current = row.getShiftId() == null ? null : shifts.findById(row.getShiftId()).orElse(null);
        switch (event) {
            case WORK_START -> {
                // 폰 시계가 뒤로 가는 경우처럼 버리는 규칙을 빠져나온 재전송. 근무를 두 번 만들지 않는다.
                if (shifts.existsByStartEventId(clientEventId)) {
                    return;
                }
                // 앞 근무가 남아 있으면 종료 보고를 잃은 것으로 보고 이번 시각으로 닫는다.
                if (current != null) {
                    closeShift(current, wasOnBreak, row.getPhaseChangedAt(), at);
                }
                WorkShift created = shifts.save(new WorkShift(row.getUserId(), knownZone(zoneId), clientEventId, at));
                row.linkShift(created.getId());
            }
            case BREAK_START -> {
                // 휴게 시작 시각은 phase_changed_at에 남으므로 이력은 바꾸지 않는다.
            }
            case BREAK_END -> {
                // 휴게 시작 보고를 잃었으면(이전 단계가 BREAK가 아님) 길이를 알 수 없어 더하지 않는다.
                if (current != null && wasOnBreak) {
                    current.addBreak(row.getPhaseChangedAt(), at);
                }
            }
            case WORK_END -> {
                // 근무가 비어 있으면(V5 배포 때 이미 근무 중이던 작업자) 이력만 건너뛴다.
                if (current != null) {
                    closeShift(current, wasOnBreak, row.getPhaseChangedAt(), at);
                }
                row.linkShift(null);
            }
        }
    }

    /** 근무를 [at]으로 닫는다. 휴게 중이었으면 휴게 시작([breakFrom])부터의 길이도 더한다. */
    private static void closeShift(WorkShift shift, boolean wasOnBreak, Instant breakFrom, Instant at) {
        if (wasOnBreak) {
            shift.addBreak(breakFrom, at);
        }
        shift.end(at);
    }

    /**
     * 있는 구역 번호면 그대로, 없거나 모르는 번호면 null. 폰 outbox가 400 보고를 버려 근무 단계까지 잃으므로 거절하지 않는다.
     * 꺼진 구역도 받는다(폰 구역 캐시가 늦을 수 있다).
     */
    private Long knownZone(Long zoneId) {
        return zoneId != null && zones.existsById(zoneId) ? zoneId : null;
    }

    /**
     * 하트비트를 서버 시각으로 남기고 워치 배터리·마지막 워치 수신 시각을 반영한 뒤 그 계정의 동의 여부를 돌려준다.
     * 폰은 거짓을 받으면 앱을 열지 않아도 저장을 멈추고 다시 동의 알림을 띄운다(7단계). 끊김 판정(PHONE_OFFLINE)은 14단계다.
     */
    @Transactional
    public boolean heartbeat(long userId, HeartbeatInput input) {
        // 계정은 한 번만 읽어 행 만들기와 동의 응답에 함께 쓴다(PR #46 리뷰 9).
        User user = meService.find(userId);
        WorkerStatus row = lockOrCreate(userId, user);
        Instant now = clock.instant();
        row.heartbeat(now, input.watchConnected());
        // 범위를 벗어난 배터리 값은 400으로 하트비트 전체를 거절하지 않고 "배터리 없음"으로 본다(PR #46 리뷰 2).
        // 거절하면 마지막 하트비트 시각과 consentAgreed 응답까지 잃는다. 폰이 그 값을 받은 시각이 없으면 서버 시각을 쓴다(리뷰 4).
        Integer battery = input.watchBattery();
        if (battery != null && (battery < 0 || battery > 100)) {
            battery = null;
        }
        Instant batteryAt = input.watchBatteryAt() != null ? input.watchBatteryAt() : now;
        row.watchBattery(battery, input.watchCharging(), batteryAt);
        row.watchLastReceived(input.watchLastReceivedAt());
        return user.isConsentAgreed();
    }

    /**
     * 작업자 행을 잠그고 읽는다. 없으면 근무 전·정상 상태로 만든다. 만들기 전에 계정이 있는지 확인하는데, 이미 읽은 계정
     * [knownUser]가 있으면 다시 읽지 않는다.
     */
    private WorkerStatus lockOrCreate(long userId, User knownUser) {
        return statuses.findForUpdate(userId).orElseGet(() -> {
            if (knownUser == null) {
                meService.find(userId);
            }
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

package com.safeshift.server.status;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.schedule.WorkScheduleRepository;
import com.safeshift.server.user.MeService;
import com.safeshift.server.user.User;
import com.safeshift.server.zone.ZoneRepository;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 폰이 보낸 상태·근무 단계·하트비트를 worker_status에 반영하고, 새로 열린 사유로 알림 기록을 만든다.
 * 7단계부터 근무 단계 보고로 근무 이력(work_shifts)을 만들고 닫으며, 하트비트로 워치 배터리를 받는다.
 * 9단계부터 작업자의 SOS 취소와 SOS 위치를 받고, 하트비트 응답에 그 작업자의 마지막 SOS 처리 상태를 싣는다.
 */
@Service
public class WorkerStatusService {

    // 같은 작업자·같은 사유의 알림을 다시 만들지 않는 시간(docs/guide.md "같은 사유 재알림 억제").
    static final Duration REALERT_SUPPRESS = Duration.ofMinutes(5);

    private static final Logger log = LoggerFactory.getLogger(WorkerStatusService.class);

    // 폰 끊김(14단계, 2026-11-17 팀 결정): 근무 중인데 하트비트(1분 간격)가 이 시간 넘게 없으면 PHONE_OFFLINE을 연다.
    static final Duration PHONE_OFFLINE_AFTER = Duration.ofMinutes(3);

    // 이보다 오래 하트비트가 없는 근무 중 행은 근무 종료를 잊은 채 폰을 치운 것으로 보고 알리지 않는다. 서버를 새로 켜거나
    // 이 기능을 처음 배포한 순간 오래된 시험 계정마다 알림이 쏟아지지 않게 한다.
    static final Duration PHONE_OFFLINE_IGNORE_OLDER = Duration.ofHours(12);

    // 근무 중으로 보는 단계(휴게 포함, 2026-11-05 결정).
    private static final List<WorkPhase> ON_DUTY = List.of(WorkPhase.WORKING, WorkPhase.BREAK);

    // 동의가 없어 근무 시작을 거절할 때 응답 data.code. 폰은 이 값을 보고 근무 단계를 되돌린다(docs/guide.md "다시 동의 전의 틈").
    public static final String CONSENT_REQUIRED = "CONSENT_REQUIRED";

    /** MySQL 오류 1452: 외래 키가 가리키는 부모 행이 없음. */
    private static final int MYSQL_NO_REFERENCED_ROW = 1452;

    private final WorkerStatusRepository statuses;
    private final AlertRepository alerts;
    private final WorkShiftRepository shifts;
    private final ZoneRepository zones;
    private final WorkScheduleRepository schedules;
    private final MeService meService;
    // 새 알림을 알리는 이벤트. 커밋 뒤 push/AlertPushService가 받아 관리자에게 FCM을 보낸다(8단계).
    private final ApplicationEventPublisher events;
    private final Clock clock;

    // 이 서버가 켜진 시각(14단계, PR #84 리뷰 1). 켜진 뒤 PHONE_OFFLINE_AFTER(3분)가 지나야 폰 끊김을 판정한다. 서버가 꺼져 있던
    // 동안은 폰이 하트비트를 보낼 곳이 없었으므로 그 시간을 폰이 끊긴 시간으로 세면, 배포로 서버를 다시 켤 때마다 아직 첫 하트비트
    // (60초 주기)를 못 보낸 작업자들에게 폰 끊김 알림이 잘못 나간다. 테스트는 [serverStartedAt]으로 바꾼다.
    private Instant startedAt;

    @Autowired
    public WorkerStatusService(WorkerStatusRepository statuses, AlertRepository alerts, WorkShiftRepository shifts,
            ZoneRepository zones, WorkScheduleRepository schedules, MeService meService,
            ApplicationEventPublisher events) {
        this(statuses, alerts, shifts, zones, schedules, meService, events, Clock.systemUTC());
    }

    /** 테스트에서 서버 시각을 고정할 때 쓴다. */
    WorkerStatusService(WorkerStatusRepository statuses, AlertRepository alerts, WorkShiftRepository shifts,
            ZoneRepository zones, WorkScheduleRepository schedules, MeService meService,
            ApplicationEventPublisher events, Clock clock) {
        this.statuses = statuses;
        this.alerts = alerts;
        this.shifts = shifts;
        this.zones = zones;
        this.schedules = schedules;
        this.meService = meService;
        this.events = events;
        this.clock = clock;
        this.startedAt = clock.instant();
    }

    /** 서버가 켜진 시각을 바꾼다(테스트 전용). */
    void serverStartedAt(Instant at) {
        this.startedAt = at;
    }

    /** 서버가 켜진 뒤 [PHONE_OFFLINE_AFTER]가 아직 안 지났으면 참이다. 그동안은 폰 끊김을 판정하지 않는다. */
    private boolean justStarted(Instant now) {
        return startedAt.isAfter(now.minus(PHONE_OFFLINE_AFTER));
    }

    /**
     * 하트비트로 받은 워치 값. 모두 생략할 수 있다. 시각은 폰 기준이고, [sentAt]은 폰이 이 하트비트를 보낸 폰 시각이다
     * (PR #51 리뷰 8, 있으면 서버가 폰 시각을 서버 시계로 고쳐 저장한다).
     */
    public record HeartbeatInput(Boolean watchConnected, Integer watchBattery, Boolean watchCharging,
            Instant watchBatteryAt, Instant watchLastReceivedAt, Instant sentAt) {
    }

    /**
     * 상태 보고 결과. 버린 보고면 applied가 거짓이고, alerted는 이번에 알림 기록을 만든 사유다.
     * sosCancelled는 이 보고로 SOS 알림을 취소(CANCELLED)했는지다(9단계). 관리자가 먼저 대응 완료했으면 거짓이다.
     */
    public record StatusResult(boolean applied, List<ReasonCode> alerted, boolean sosCancelled) {
    }

    /**
     * 작업자의 마지막 SOS 알림 상태(9단계, 하트비트 응답). 폰은 [clientEventId]로 자기가 연 SOS인지 맞춰 보고, RESOLVED면
     * SOS 사유를 닫고 ACKNOWLEDGED면 '관리자 확인'을 보인다. FCM을 놓쳐도 1분 안에 따라잡게 하려는 것이다.
     */
    public record SosState(Long alertId, String clientEventId, Alert.AlertStatus alertStatus, Instant acknowledgedAt) {
    }

    /**
     * 작업자의 마지막 생체 이상 알림 상태(11단계, 하트비트 응답). 폰은 [clientEventId]로 자기가 보낸 알림인지 맞춰 보고,
     * RESOLVED(관리자 대응 완료)면 VITAL_ANOMALY 사유를 닫는다. FCM `VITAL_RESOLVED`를 놓쳐도 1분 안에 따라잡게 한다.
     */
    public record VitalState(Long alertId, String clientEventId, Alert.AlertStatus alertStatus) {
    }

    /** 취소 표시 없이 상태를 보고한다(9단계 전 앱, 테스트). */
    public StatusResult reportStatus(long userId, WorkerStatus.Status status, List<String> reasonNames,
            Instant changedAt, String clientEventId) {
        return reportStatus(userId, status, reasonNames, changedAt, clientEventId, false);
    }

    /**
     * 상태 보고를 반영한다. 오래되었거나 이미 받은 보고는 버린다. 저장된 목록에 없던 사유마다 알림 기록을 만들되,
     * 긴급이 아닌 사유는 5분 안에 같은 사유 알림이 있으면 만들지 않는다. 상태가 이미 WARNING이어도 만든다.
     *
     * [sosCancelled]가 참이면 작업자가 SOS를 직접 취소한 보고다(9단계, 2026-11-12 팀 결정). 저장된 목록에 있던 SOS가 이 보고로
     * 빠질 때만 그 작업자의 마지막 SOS 알림을 CANCELLED로 닫고 관리자에게 알린다. 표시 없이 SOS가 빠지면(관리자 대응 완료를
     * 받은 폰, 앱을 다시 깔아 사유 목록이 빈 폰) 사유 목록만 반영한다. "SOS가 빠졌다"만으로 취소로 짐작하지 않기 위해서다.
     */
    @Transactional
    public StatusResult reportStatus(long userId, WorkerStatus.Status status, List<String> reasonNames,
            Instant changedAt, String clientEventId, boolean sosCancelled) {
        Set<ReasonCode> reasons = parseReasons(reasonNames);
        WorkerStatus.Status expected = reasons.isEmpty() ? WorkerStatus.Status.NORMAL : WorkerStatus.Status.WARNING;
        if (status != expected) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "상태와 사유 목록이 맞지 않습니다");
        }
        if (sosCancelled && reasons.contains(ReasonCode.SOS)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "SOS를 취소하는 보고에 SOS 사유가 있습니다");
        }
        WorkerStatus row = lockOrCreate(userId);
        if (!row.acceptsStatus(changedAt, clientEventId)) {
            return new StatusResult(false, List.of(), false);
        }
        Instant now = clock.instant();
        boolean sosClosing = row.openReasons().contains(ReasonCode.SOS) && !reasons.contains(ReasonCode.SOS);
        boolean cancelled = sosCancelled && sosClosing && cancelLatestSos(userId, now);
        Set<ReasonCode> opened = new LinkedHashSet<>(reasons);
        opened.removeAll(row.openReasons());
        // 이 보고로 닫히는 사유. 폰이 보낼 수 없는 PHONE_OFFLINE도 폰 보고가 오면 여기서 닫힌다(폰이 살아 있다는 뜻).
        Set<ReasonCode> closed = new LinkedHashSet<>(row.openReasons());
        closed.removeAll(reasons);
        List<ReasonCode> alerted = new ArrayList<>();
        for (ReasonCode reason : opened) {
            if (reason.suppressesRealert() && alerts.existsByUserIdAndReasonCodeAndReceivedAtAfter(
                    userId, reason, now.minus(REALERT_SUPPRESS))) {
                // 새 알림은 만들지 않되, 방금 자동 해제한 알림이면 다시 열어 관리자 목록에 남긴다(푸시는 다시 보내지 않음).
                reopenAutoCleared(userId, reason, now.minus(REALERT_SUPPRESS));
                continue;
            }
            Alert alert = new Alert(userId, clientEventId, reason, changedAt, now);
            alerts.save(alert);
            // 새 알림마다 발송 이벤트를 낸다. 실제 발송은 이 보고가 커밋된 뒤라, 보고가 되돌려지면 보내지 않는다.
            events.publishEvent(new AlertCreatedEvent(alert.getId()));
            alerted.add(reason);
        }
        autoClear(userId, closed);
        row.applyStatus(reasons, changedAt, clientEventId);
        return new StatusResult(true, alerted, cancelled);
    }

    /**
     * 닫힌 사유 [closed] 중 기기 사유([ReasonCode.autoClears])의 확인 전(OPEN) 알림을 모두 자동 해제(AUTO_CLEARED)한다
     * (2026-11-26 팀 결정). 관리자가 이미 '확인'한 알림은 그대로 둬 관리자가 대응 완료로 닫는다. 자동 해제 시각은 남기지 않는다
     * (alerts에 칸이 없고, '대응 완료' 시각 칸에 넣으면 관리자 화면이 대응 완료로 보인다).
     */
    private void autoClear(long userId, Set<ReasonCode> closed) {
        for (ReasonCode reason : closed) {
            if (!reason.autoClears()) {
                continue;
            }
            int cleared = alerts.changeStatus(userId, reason, Alert.AlertStatus.OPEN, Alert.AlertStatus.AUTO_CLEARED);
            if (cleared > 0) {
                log.info("작업자 {} {} 닫힘: 확인 전 알림 {}건 자동 해제", userId, reason, cleared);
            }
        }
    }

    /**
     * [reason]이 다시 열렸는데 5분 재알림 억제로 새 알림을 만들지 않을 때, 그 사유의 가장 최근 알림이 [since] 뒤에 받은 것이고
     * 자동 해제됐으면 다시 연다(OPEN). 열지 않으면 작업자는 경고인데 관리자 알림 목록에는 열린 알림이 없게 된다.
     */
    private void reopenAutoCleared(long userId, ReasonCode reason, Instant since) {
        if (!reason.autoClears()) {
            return;
        }
        alerts.findFirstByUserIdAndReasonCodeOrderByIdDesc(userId, reason)
                .filter(a -> a.getAlertStatus() == Alert.AlertStatus.AUTO_CLEARED && a.getReceivedAt().isAfter(since))
                .ifPresent(a -> {
                    if (alerts.changeStatus(a.getId(), Alert.AlertStatus.AUTO_CLEARED, Alert.AlertStatus.OPEN) > 0) {
                        log.info("작업자 {} {} 다시 열림: 자동 해제한 알림 {} 다시 엶", userId, reason, a.getId());
                    }
                });
    }

    /**
     * 작업자 [userId]의 마지막 SOS 알림을 [now]에 취소하고 취소했으면 참이다. 관리자가 먼저 대응 완료했으면 그대로 둔다
     * (먼저 닫은 쪽이 남음). 관리자 처리와 겹치지 않게 알림 행을 잠근다.
     */
    private boolean cancelLatestSos(long userId, Instant now) {
        Long alertId = alerts.findFirstByUserIdAndReasonCodeOrderByIdDesc(userId, ReasonCode.SOS)
                .map(Alert::getId).orElse(null);
        if (alertId == null) {
            return false;
        }
        Alert alert = alerts.findForUpdate(alertId).orElse(null);
        if (alert == null || !alert.cancel(now)) {
            return false;
        }
        // 커밋 뒤 관리자에게 '작업자가 취소함'을 보낸다(push/SosPushService).
        events.publishEvent(new SosEvent(alert.getId(), SosEvent.Kind.CANCELLED));
        return true;
    }

    /**
     * SOS 위치를 남기고 남겼으면 참이다(9단계). [clientEventId]는 SOS를 연 상태 보고의 번호다. 폰은 위치를 잡을 때까지 SOS를
     * 붙잡지 않고 먼저 보낸 뒤 같은 outbox로 위치를 보내므로, 그 SOS 알림이 이미 있어야 한다(없으면 404, outbox는 버림).
     * 처음 온 위치만 남긴다. 소수 여섯째 자리(V8 DECIMAL(9,6))로 반올림한다.
     */
    @Transactional
    public boolean reportSosLocation(long userId, String clientEventId, BigDecimal latitude, BigDecimal longitude) {
        Alert alert = alerts.findForUpdateByEvent(userId, clientEventId, ReasonCode.SOS)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "SOS 알림을 찾을 수 없습니다"));
        return alert.locate(latitude.setScale(6, RoundingMode.HALF_UP), longitude.setScale(6, RoundingMode.HALF_UP));
    }

    /** 작업자 [userId]의 마지막 SOS 알림 상태. SOS를 한 번도 보내지 않았으면 null이다(9단계, 하트비트 응답). */
    @Transactional(readOnly = true)
    public SosState sosState(long userId) {
        return alerts.findFirstByUserIdAndReasonCodeOrderByIdDesc(userId, ReasonCode.SOS)
                .map(a -> new SosState(a.getId(), a.getClientEventId(), a.getAlertStatus(), a.getAcknowledgedAt()))
                .orElse(null);
    }

    /** 작업자 [userId]의 마지막 생체 이상 알림 상태. 한 번도 없으면 null이다(11단계, 하트비트 응답). */
    @Transactional(readOnly = true)
    public VitalState vitalState(long userId) {
        return alerts.findFirstByUserIdAndReasonCodeOrderByIdDesc(userId, ReasonCode.VITAL_ANOMALY)
                .map(a -> new VitalState(a.getId(), a.getClientEventId(), a.getAlertStatus()))
                .orElse(null);
    }

    /**
     * 근무 단계 보고를 반영하고 반영했는지 돌려준다. [workEvent]는 폰이 누른 버튼이고 7단계 이전 앱은 보내지 않는다.
     * [zoneId]는 근무 시작 설문의 구역이고, [scheduleId]는 폰이 근무 시작 때 받은 근무 시간표다(10단계, 둘 다 생략 가능).
     *
     * 근무를 여는 보고(실질 WORK_START: 근무 시작 버튼, 또는 근무 밖에서 근무 중·휴게로 가는 보고)는 수집 동의가 있어야 하고
     * (2026-11-05 결정), 없으면 403에 data.code = CONSENT_REQUIRED를 싣는다(7단계). 휴게 시작·끝과 근무 종료는 이미 연
     * 근무 안의 일이라 동의가 없어도 받는다(PR #51 리뷰 1): V6처럼 근무 중에 동의가 풀려도 근무가 서버에 끝나지 않은 채
     * 남거나 폰이 근무를 되돌리지 않게 한다. 동의가 없는 동안 폰은 워치 데이터를 저장하지 않으므로 측정은 멈춰 있다.
     * 이 검사는 오래되었거나 이미 받은 보고를 버린 뒤에 한다(PR #46 리뷰 1): 이미 반영한 근무 시작이 동의가 풀린 뒤 다시
     * 와도 403이 아니라 applied=false로 버린다.
     */
    @Transactional
    public boolean reportPhase(long userId, WorkPhase phase, WorkEvent workEvent, Long zoneId, Long scheduleId,
            Instant changedAt, String clientEventId) {
        if (workEvent != null && workEvent.resultPhase() != phase) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "근무 버튼과 근무 단계가 맞지 않습니다");
        }
        // 행을 먼저 잠근 뒤 계정을 읽는다(14단계 동의 철회). 철회도 같은 행을 잠그고 동의를 바꾸므로, 잠금을 기다리는 동안
        // 철회가 커밋되면 여기서 바뀐 동의 값을 읽어 근무 시작을 막는다. 계정을 잠금 전에 읽으면 옛 동의 값으로 근무가 열린다.
        WorkerStatus row = lockOrCreate(userId);
        User user = meService.find(userId);
        if (!row.acceptsPhase(changedAt, clientEventId)) {
            return false;
        }
        WorkEvent event = effectiveEvent(row.getPhase(), phase, workEvent);
        if (event == WorkEvent.WORK_START && !user.isConsentAgreed()) {
            throw new ApiException(HttpStatus.FORBIDDEN, "수집 동의 후 근무를 시작할 수 있습니다", CONSENT_REQUIRED);
        }
        if (event != null) {
            recordShift(row, event, zoneId, scheduleId, changedAt, clientEventId);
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
    private void recordShift(WorkerStatus row, WorkEvent event, Long zoneId, Long scheduleId, Instant at,
            String clientEventId) {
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
                WorkShift created = shifts.save(
                        new WorkShift(row.getUserId(), knownZone(zoneId), knownSchedule(scheduleId), clientEventId, at));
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
     * 근무 시작 보고의 시간표 번호. 모르는 번호는 근무 시작을 거절하지 않고(폰 outbox는 400이면 버림) 시간표 없이 남긴다.
     * 외래 키 위반으로 보고 트랜잭션 전체가 롤백되지 않게 먼저 확인한다.
     */
    private Long knownSchedule(Long scheduleId) {
        return scheduleId != null && schedules.existsById(scheduleId) ? scheduleId : null;
    }

    /**
     * 하트비트를 서버 시각으로 남기고 워치 배터리·마지막 워치 수신 시각을 반영한 뒤 그 계정의 동의 여부를 돌려준다.
     * 폰은 거짓을 받으면 앱을 열지 않아도 저장을 멈추고 다시 동의 알림을 띄운다(7단계). 끊김 판정(PHONE_OFFLINE)은 14단계다.
     */
    @Transactional
    public boolean heartbeat(long userId, HeartbeatInput input) {
        User user = meService.find(userId);
        WorkerStatus row = lockOrCreate(userId);
        Instant now = clock.instant();
        row.heartbeat(now, input.watchConnected());
        // 14단계: 폰이 다시 살아났으므로 서버가 연 폰 끊김을 닫는다. 폰이 보낸 상태(나머지 사유)는 그대로 둔다.
        if (row.closeServerReason(ReasonCode.PHONE_OFFLINE)) {
            log.info("작업자 {} 폰 끊김 해제(하트비트)", userId);
            autoClear(userId, Set.of(ReasonCode.PHONE_OFFLINE));
        }
        // 범위를 벗어난 배터리 값은 400으로 하트비트 전체를 거절하지 않고 "배터리 없음"으로 본다(PR #46 리뷰 2).
        // 거절하면 마지막 하트비트 시각과 consentAgreed 응답까지 잃는다. 폰이 그 값을 받은 시각이 없으면 서버 시각을 쓴다(리뷰 4).
        Integer battery = input.watchBattery();
        if (battery != null && (battery < 0 || battery > 100)) {
            battery = null;
        }
        // 폰 시각을 서버 시계로 고친다(PR #51 리뷰 8). 관리자 화면의 "N시 N분부터 수신 없음"은 이 값과 서버가 받은 하트비트
        // 시각을 비교하므로 두 시계가 섞이면 폰 시계가 느린 폰은 늘 수신 없음으로, 빠른 폰은 끊김을 놓친다.
        Instant batteryAt = input.watchBatteryAt() != null ? toServerClock(input.watchBatteryAt(), input.sentAt(), now) : now;
        row.watchBattery(battery, input.watchCharging(), batteryAt);
        Instant lastReceived = input.watchLastReceivedAt();
        row.watchLastReceived(lastReceived == null ? null : toServerClock(lastReceived, input.sentAt(), now));
        return user.isConsentAgreed();
    }

    /**
     * 폰 끊김 후보 작업자 번호(14단계). 근무 중이고 하트비트가 3분~12시간 없고 아직 폰 끊김이 열리지 않은 작업자다. 잠그지 않고
     * 읽는다. 서버가 켜진 지 3분이 안 됐으면 빈 목록이다(PR #84 리뷰 1).
     */
    @Transactional(readOnly = true)
    public List<Long> phoneOfflineCandidates() {
        Instant now = clock.instant();
        if (justStarted(now)) {
            return List.of();
        }
        return statuses.findOfflineCandidates(ON_DUTY, now.minus(PHONE_OFFLINE_AFTER), now.minus(PHONE_OFFLINE_IGNORE_OLDER));
    }

    /**
     * 작업자 [userId]의 폰이 끊겼으면 PHONE_OFFLINE을 열고 알림을 만든다(14단계). 행을 잠근 뒤 조건(서버가 켜진 지 3분 지남, 근무 중,
     * 하트비트 3분~12시간 없음, 아직 안 열림)을 다시 보므로 서버가 여러 대여도 한 번만 연다. 같은 사유 5분 재알림 억제는 폰 사유와 같게 적용한다.
     * 새로 만든 알림 번호를, 열지 않았거나 억제됐으면 null을 돌려준다. 폰이 다시 하트비트나 상태 보고를 보내면 닫힌다.
     *
     * 같은 끊김에는 알림을 한 번만 만든다(이슈 #170). 다시 연결될 때 쌓인 상태 보고가 하트비트보다 먼저 오면 폰 끊김은 닫히지만 마지막
     * 하트비트는 옛 시각이라, 하트비트가 오기 전(최대 60초)에 여기서 다시 열린다. 마지막 하트비트 뒤에 만든 폰 끊김 알림이 이미 있으면
     * 사유만 열고(그사이 폰이 또 끊겼을 수 있음) 알림은 만들지 않는다. 하트비트 시각을 상태 보고 때 앞당기지 않는 까닭은, 관리자 폰의
     * '수신 없음'이 하트비트 시각과 그 하트비트가 실어 온 워치 수신 시각을 비교하기 때문이다.
     */
    @Transactional
    public Long markPhoneOffline(long userId) {
        WorkerStatus row = statuses.findForUpdate(userId).orElse(null);
        if (row == null || !ON_DUTY.contains(row.getPhase()) || row.getLastHeartbeatAt() == null) {
            return null;
        }
        Instant now = clock.instant();
        Instant last = row.getLastHeartbeatAt();
        if (justStarted(now) || last.isAfter(now.minus(PHONE_OFFLINE_AFTER))
                || last.isBefore(now.minus(PHONE_OFFLINE_IGNORE_OLDER))) {
            return null;
        }
        if (!row.openServerReason(ReasonCode.PHONE_OFFLINE)) {
            return null;
        }
        log.info("작업자 {} 폰 끊김: 마지막 하트비트 {}", userId, last);
        // 5분 재알림 억제와 같은 끊김(마지막 하트비트 뒤) 중 더 이른 때부터 본다.
        Instant suppressFrom = now.minus(REALERT_SUPPRESS);
        Instant since = last.isBefore(suppressFrom) ? last : suppressFrom;
        if (alerts.existsByUserIdAndReasonCodeAndReceivedAtAfter(userId, ReasonCode.PHONE_OFFLINE, since)) {
            log.info("작업자 {} 폰 끊김: 같은 끊김이거나 5분 안이라 알리지 않음", userId);
            reopenAutoCleared(userId, ReasonCode.PHONE_OFFLINE, since);
            return null;
        }
        // 폰 보고가 아니므로 보고 번호는 서버가 새로 만든다. 발생 시각은 서버가 알아챈 시각이다.
        Alert alert = alerts.save(new Alert(userId, UUID.randomUUID().toString(), ReasonCode.PHONE_OFFLINE, now, now));
        events.publishEvent(new AlertCreatedEvent(alert.getId()));
        return alert.getId();
    }

    /**
     * 폰 시각 [phoneTime]을 서버 시계로 고친다. 폰이 보낸 시각 [sentAt]과 서버가 받은 시각 [now]의 차이를 시계 차이로 본다
     * (전송 시간이 그 안에 섞이지만 하트비트는 1분 주기라 판정에 영향이 없다). [sentAt]이 없으면(7단계 초기 앱) 그대로 둔다.
     * 폰 시각이 받은 시각보다 뒤로 가지 않게 [now]를 넘지 않는다.
     */
    public static Instant toServerClock(Instant phoneTime, Instant sentAt, Instant now) {
        if (sentAt == null) {
            return phoneTime;
        }
        Instant corrected = phoneTime.plus(Duration.between(sentAt, now));
        return corrected.isAfter(now) ? now : corrected;
    }

    /**
     * 작업자 행을 잠그고 읽는다. 없으면 근무 전·정상 상태로 만든다. 없는 행을 잠그지 않고 먼저 만든 뒤 잠근다(이슈 #150,
     * [WorkerStatusRepository#insertIfAbsent]). 있는지 잠그지 않고 먼저 읽지 않는다: 그 읽기가 잠금을 기다리기 전에 스냅숏을 만들어,
     * 기다리는 동안 커밋된 동의 철회를 [reportPhase]가 못 보게 된다. 계정이 없으면 외래 키로 실패하므로 401로 바꾼다. 다른 무결성
     * 오류(예: 기본값 없는 NOT NULL 열을 더함)는 원인을 가리지 않게 그대로 던진다(PR #182 리뷰).
     */
    private WorkerStatus lockOrCreate(long userId) {
        try {
            statuses.insertIfAbsent(userId);
        } catch (DataIntegrityViolationException e) {
            if (isForeignKeyMissing(e)) {
                throw new ApiException(HttpStatus.UNAUTHORIZED, "계정을 찾을 수 없습니다");
            }
            throw e;
        }
        return statuses.findForUpdate(userId).orElseThrow();
    }

    /** 원인 중에 MySQL 1452(참조하는 부모 행 없음)가 있는지. */
    private static boolean isForeignKeyMissing(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql && sql.getErrorCode() == MYSQL_NO_REFERENCED_ROW) {
                return true;
            }
        }
        return false;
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

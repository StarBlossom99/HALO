package com.safeshift.server.manager;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.schedule.ScheduleService;
import com.safeshift.server.status.Alert;
import com.safeshift.server.status.AlertRepository;
import com.safeshift.server.status.ReasonCode;
import com.safeshift.server.status.SosEvent;
import com.safeshift.server.status.WorkPhase;
import com.safeshift.server.status.WorkShift;
import com.safeshift.server.status.WorkShiftRepository;
import com.safeshift.server.status.WorkerStatus;
import com.safeshift.server.status.WorkerStatusRepository;
import com.safeshift.server.status.WorkerStatusService;
import com.safeshift.server.user.Role;
import com.safeshift.server.user.User;
import com.safeshift.server.user.UserRepository;
import com.safeshift.server.zone.Zone;
import com.safeshift.server.zone.ZoneRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Slice;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Transactional;

/**
 * 관리자 화면(7단계)의 조회와 알림 처리. 현황 숫자, 작업자 목록·상세, 알림 목록과 확인·대응 완료, 근무 기록을 만든다.
 * 서버에는 생체 수치가 없으므로 상태·사유·근무 단계·워치 연결·배터리·구역만 보인다. 모든 관리자가 모든 작업자와 알림을 본다.
 */
@Service
public class ManagerService {

    // 목록 한 번에 돌려주는 최대 개수. CSV 저장은 폰이 이 크기로 여러 번 나눠 받는다.
    static final int MAX_PAGE_SIZE = 200;
    static final int DEFAULT_PAGE_SIZE = 30;

    // 현황의 '기기 확인 필요'로 세는 사유. 생체 이상·SOS는 알림으로 따로 본다.
    private static final Set<ReasonCode> DEVICE_REASONS =
            Set.of(ReasonCode.WATCH_DISCONNECTED, ReasonCode.OFF_WRIST, ReasonCode.LOW_BATTERY);

    private final UserRepository users;
    private final WorkerStatusRepository statuses;
    private final WorkShiftRepository shifts;
    private final ZoneRepository zones;
    private final AlertRepository alerts;
    // SOS 처리 이벤트(9단계). 커밋 뒤 push/SosPushService가 받아 작업자 폰에 확인·해제를 보낸다.
    private final ApplicationEventPublisher events;
    private final Clock clock;

    @Autowired
    public ManagerService(UserRepository users, WorkerStatusRepository statuses, WorkShiftRepository shifts,
            ZoneRepository zones, AlertRepository alerts, ApplicationEventPublisher events) {
        this(users, statuses, shifts, zones, alerts, events, Clock.systemUTC());
    }

    /** 테스트에서 서버 시각을 고정할 때 쓴다. */
    ManagerService(UserRepository users, WorkerStatusRepository statuses, WorkShiftRepository shifts,
            ZoneRepository zones, AlertRepository alerts, ApplicationEventPublisher events, Clock clock) {
        this.users = users;
        this.statuses = statuses;
        this.shifts = shifts;
        this.zones = zones;
        this.alerts = alerts;
        this.events = events;
        this.clock = clock;
    }

    /**
     * 작업자 한 명의 현재 모습. 상태 행이 아직 없으면(로그인 뒤 보고 전) 근무 전·정상이다.
     * 구역은 진행 중인 근무의 구역이라 근무 중·휴게 중이 아니면 null이다. 시각은 마지막 하트비트(서버 시각)만 서버 기준이다.
     * [birthYear]는 관리자 화면의 나이 표시용 출생연도이며 없으면 null이다(2026-11-11, 나이는 폰이 계산).
     */
    public record WorkerView(Long userId, String name, String employeeNo, Integer birthYear, WorkerStatus.Status status,
            List<ReasonCode> reasons, Instant statusChangedAt, WorkPhase phase, Instant phaseChangedAt,
            Instant lastHeartbeatAt, Boolean watchConnected, Integer watchBattery, Boolean watchCharging,
            Instant watchBatteryAt, Instant watchLastReceivedAt, Long zoneId, String zoneName,
            Instant shiftStartedAt) {
    }

    /**
     * 현황 숫자. 작업자 수는 [zoneId] 범위 안에서 세고, 알림 수는 구역과 상관없이 센다(알림은 모든 관리자가 받는다).
     * 정상·경고와 기기 사유 수는 근무 중(휴게 포함)인 작업자만 센다. 근무 밖에서는 사유를 열지 않기 때문이다.
     * reviewNeededWorkers는 [zoneId] 범위의 작업자 중 확인 전(OPEN) 알림이 있는 사람 수다(중복 제외). 관리자 화면의
     * '확인 필요'가 이 값이다(시안 v6, 2026-11-11 팀 결정). 알림 건수(openAlerts)와 달리 지금 보는 구역 안에서만 센다.
     */
    public record DashboardView(Instant serverTime, int totalWorkers, Map<WorkPhase, Integer> phaseCounts,
            int onDuty, int normal, int warning, int deviceIssue, int watchDisconnected, int offWrist,
            int lowBattery, long openAlerts, long acknowledgedAlerts, int reviewNeededWorkers) {
    }

    /**
     * 알림 한 건. 처리자는 이름으로 보인다. urgent는 긴급(SOS) 여부다. latitude·longitude는 SOS를 누른 때의 위치이고
     * cancelledAt은 작업자가 SOS를 취소한 시각이다(9단계, V8). 다른 사유와 위치를 아직 받지 못한 SOS는 null이다.
     */
    public record AlertView(Long alertId, Long userId, String workerName, ReasonCode reasonCode, String message,
            boolean urgent, Instant occurredAt, Instant receivedAt, Alert.AlertStatus alertStatus,
            Instant acknowledgedAt, String acknowledgedByName, Instant resolvedAt, String resolvedByName,
            Alert.ResolutionResult resolutionResult, String resolutionNote, BigDecimal latitude, BigDecimal longitude,
            Instant cancelledAt) {
    }

    /**
     * 수신 보고 결과(8단계). first는 이 보고가 처음이라 delivered_at에 남았는지, deliveredAt은 저장된 값(서버 시계)이다.
     * receivedAt·sentAt은 지연을 나눠 볼 수 있게 함께 돌려준다.
     */
    public record DeliveredView(Long alertId, boolean first, Instant deliveredAt, Instant receivedAt,
            Instant sentAt) {
    }

    /** 알림 목록 한 쪽. nextCursor가 null이면 마지막 쪽이다. */
    public record AlertPage(List<AlertView> items, Long nextCursor) {
    }

    /** 근무 기록 한 줄. 구역이 꺼졌어도 이름은 그대로 보인다. 종료가 null이면 진행 중이거나 종료 보고를 못 받은 근무다. */
    public record ShiftView(Long shiftId, Long userId, String workerName, String employeeNo, Long zoneId,
            String zoneName, Instant startedAt, Instant endedAt, int breakSeconds) {
    }

    /** 근무 기록 한 쪽. */
    public record ShiftPage(List<ShiftView> items, int page, int size, boolean hasNext) {
    }

    /** 작업자 목록. [zoneId]가 있으면 그 구역에서 근무 중인 작업자만, 경고인 작업자가 먼저, 나머지는 사번순이다. */
    @Transactional(readOnly = true)
    public List<WorkerView> workers(Long zoneId) {
        List<User> workers = users.findByRoleOrderByEmployeeNoAsc(Role.WORKER);
        List<WorkerView> views = toViews(workers);
        return views.stream()
                .filter(view -> zoneId == null || zoneId.equals(view.zoneId()))
                .sorted(Comparator.comparing((WorkerView view) -> view.status() != WorkerStatus.Status.WARNING))
                .toList();
    }

    /** 작업자 상세. 없는 계정이거나 작업자가 아니면 404다. */
    @Transactional(readOnly = true)
    public WorkerView worker(long userId) {
        User user = users.findById(userId).filter(found -> found.getRole() == Role.WORKER)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "작업자를 찾을 수 없습니다"));
        return toViews(List.of(user)).getFirst();
    }

    /** 현황 숫자. [zoneId]가 있으면 그 구역에서 근무 중인 작업자만 센다. */
    @Transactional(readOnly = true)
    public DashboardView dashboard(Long zoneId) {
        List<WorkerView> views = workers(zoneId);
        Map<WorkPhase, Integer> phaseCounts = new EnumMap<>(WorkPhase.class);
        for (WorkPhase phase : WorkPhase.values()) {
            phaseCounts.put(phase, 0);
        }
        int onDuty = 0, warning = 0, deviceIssue = 0, disconnected = 0, offWrist = 0, lowBattery = 0;
        for (WorkerView view : views) {
            phaseCounts.merge(view.phase(), 1, Integer::sum);
            if (view.phase() != WorkPhase.WORKING && view.phase() != WorkPhase.BREAK) {
                continue;
            }
            onDuty++;
            if (view.status() == WorkerStatus.Status.WARNING) {
                warning++;
            }
            List<ReasonCode> reasons = view.reasons();
            if (reasons.stream().anyMatch(DEVICE_REASONS::contains)) {
                deviceIssue++;
            }
            disconnected += reasons.contains(ReasonCode.WATCH_DISCONNECTED) ? 1 : 0;
            offWrist += reasons.contains(ReasonCode.OFF_WRIST) ? 1 : 0;
            lowBattery += reasons.contains(ReasonCode.LOW_BATTERY) ? 1 : 0;
        }
        // 확인 필요 작업자: 보는 범위의 작업자 중 확인 전 알림이 있는 사람(중복 제외, 시안 v6).
        Set<Long> withOpenAlert = new HashSet<>(alerts.findUserIdsByAlertStatus(Alert.AlertStatus.OPEN));
        int reviewNeeded = (int) views.stream().filter(view -> withOpenAlert.contains(view.userId())).count();
        return new DashboardView(clock.instant(), views.size(), phaseCounts, onDuty, onDuty - warning, warning,
                deviceIssue, disconnected, offWrist, lowBattery,
                alerts.countByAlertStatus(Alert.AlertStatus.OPEN),
                alerts.countByAlertStatus(Alert.AlertStatus.ACKNOWLEDGED), reviewNeeded);
    }

    /**
     * 알림 목록. 최신순 커서 페이지이며 [cursor]는 앞 쪽의 nextCursor다. 조건(작업자, 처리 상태, 수신 기간)은 생략할 수 있다.
     */
    @Transactional(readOnly = true)
    public AlertPage alerts(Long cursor, Integer size, Long userId, Alert.AlertStatus status, Instant from,
            Instant to) {
        int limit = pageSize(size);
        // 하나 더 읽어 다음 쪽이 있는지 본다.
        List<Alert> rows = alerts.findPage(cursor, userId, status, from, to, PageRequest.of(0, limit + 1));
        boolean hasMore = rows.size() > limit;
        List<Alert> page = hasMore ? rows.subList(0, limit) : rows;
        Map<Long, User> names = usersById(page.stream().flatMap(a -> namedIds(a).stream()).toList());
        List<AlertView> items = page.stream().map(alert -> toView(alert, names)).toList();
        return new AlertPage(items, hasMore ? page.getLast().getId() : null);
    }

    /**
     * 관리자 [managerId]가 알림을 확인(ACKNOWLEDGED)하거나 대응 완료(RESOLVED)한다. 대응 완료는 처리 결과와 메모가 있어야 하고
     * (메모 필수는 시안 v6, 2026-11-11 팀 결정. 빈칸뿐인 메모도 없는 것으로 본다),
     * 확인에 처리 결과를 보내면 저장하지 않고 버리는 대신 400으로 알린다(PR #46 리뷰 5). 대응이 끝난 알림은 409다.
     * 이미 확인한 알림을 다시 확인하면 아무것도 바꾸지 않고 지금 상태를 돌려준다(먼저 확인한 사람이 남고, 메모도 바꾸지 않아
     * 메모를 쓴 사람이 확인자와 어긋나지 않게 함, 리뷰 5). 메모는 처음 확인할 때와 대응 완료할 때 남긴다.
     * 알림 행을 잠가 두 관리자의 동시 처리가 한 번씩만 반영되게 한다.
     * SOS면 처음 확인할 때와 대응 완료할 때 작업자 폰에 알린다(9단계). 작업자가 취소한 SOS는 409다(먼저 닫은 쪽이 남음).
     */
    @Transactional
    public AlertView updateAlert(long managerId, long alertId, Alert.AlertStatus target,
            Alert.ResolutionResult result, String note) {
        Alert alert = alerts.findForUpdate(alertId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "알림을 찾을 수 없습니다"));
        if (alert.getAlertStatus() == Alert.AlertStatus.CANCELLED) {
            throw new ApiException(HttpStatus.CONFLICT, "작업자가 취소한 SOS입니다");
        }
        // 기기 사유가 풀려 서버가 닫은 알림(2026-11-26)은 늦게 누른 관리자에게 그렇다고 알린다.
        if (alert.getAlertStatus() == Alert.AlertStatus.AUTO_CLEARED) {
            throw new ApiException(HttpStatus.CONFLICT, "원인이 풀려 자동 해제된 알림입니다");
        }
        if (alert.isClosed()) {
            throw new ApiException(HttpStatus.CONFLICT, "이미 대응을 마친 알림입니다");
        }
        if (target == Alert.AlertStatus.ACKNOWLEDGED && result != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "처리 결과는 대응 완료 때 고릅니다");
        }
        if (target == Alert.AlertStatus.ACKNOWLEDGED && alert.getAlertStatus() == Alert.AlertStatus.ACKNOWLEDGED) {
            return toView(alert, usersById(namedIds(alert)));
        }
        Instant now = clock.instant();
        switch (target) {
            case ACKNOWLEDGED -> alert.acknowledge(managerId, now);
            case RESOLVED -> {
                if (result == null) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "처리 결과를 골라 주세요");
                }
                if (note == null || note.isBlank()) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "대응 완료 메모를 남겨 주세요");
                }
                alert.resolve(managerId, now, result);
            }
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "확인 또는 대응 완료만 할 수 있습니다");
        }
        alert.note(note);
        if (alert.getReasonCode() == ReasonCode.SOS) {
            // 커밋 뒤 작업자 폰에 보낸다. 확인이면 '관리자 확인', 대응 완료면 폰이 SOS 사유를 닫는다.
            events.publishEvent(new SosEvent(alert.getId(),
                    target == Alert.AlertStatus.RESOLVED ? SosEvent.Kind.RESOLVED : SosEvent.Kind.ACKNOWLEDGED));
        } else if (alert.getReasonCode() == ReasonCode.VITAL_ANOMALY && target == Alert.AlertStatus.RESOLVED) {
            // 생체 이상(11단계, PR #83 리뷰 1): 대응 완료면 작업자 폰이 VITAL_ANOMALY 사유를 닫는다. 확인만으로는 닫지 않는다(SOS와 같음).
            events.publishEvent(new SosEvent(alert.getId(), SosEvent.Kind.RESOLVED));
        }
        // 확인한 사람과 완료한 사람이 다를 수 있어 둘 다 읽는다.
        Map<Long, User> names = usersById(namedIds(alert));
        return toView(alert, names);
    }

    /** 알림 한 건(8단계, 푸시 알림을 눌러 연 상세). 없으면 404다. */
    @Transactional(readOnly = true)
    public AlertView alert(long alertId) {
        Alert alert = alerts.findById(alertId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "알림을 찾을 수 없습니다"));
        return toView(alert, usersById(namedIds(alert)));
    }

    /**
     * 관리자 폰이 알림 [alertId] 푸시를 받았다고 보고한다(8단계). 폰 시각 [phoneReceivedAt]을 [phoneSentAt]과 서버 수신 시각의
     * 차이로 서버 시계로 고쳐 처음 보고만 `delivered_at`에 남긴다. 고친 값은 보고 전송 시간만큼 늦게 잡힐 수 있어 지연을
     * 조금 크게 잰다(보수적). 알림 행을 잠가 두 관리자의 동시 보고 중 하나만 남는다. 없는 알림은 404다.
     */
    @Transactional
    public DeliveredView markDelivered(long alertId, Instant phoneReceivedAt, Instant phoneSentAt) {
        Alert alert = alerts.findForUpdate(alertId)
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "알림을 찾을 수 없습니다"));
        Instant at = WorkerStatusService.toServerClock(phoneReceivedAt, phoneSentAt, clock.instant());
        boolean first = alert.markDelivered(at);
        return new DeliveredView(alert.getId(), first, alert.getDeliveredAt(), alert.getReceivedAt(),
                alert.getSentAt());
    }

    /** 근무 기록. 최신 시작순 페이지이며 조건(작업자, 구역, 시작 기간)은 생략할 수 있다. [page]는 0부터다. */
    @Transactional(readOnly = true)
    public ShiftPage shifts(Long userId, Long zoneId, Instant from, Instant to, Integer page, Integer size) {
        int limit = pageSize(size);
        int pageNo = page == null || page < 0 ? 0 : page;
        // 오프셋(page × size)이 int를 넘으면 JPA가 500을 낸다. 그 전에 400으로 거절한다(PR #46 리뷰 7).
        if ((long) pageNo * limit > Integer.MAX_VALUE) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "쪽 번호가 너무 큽니다");
        }
        Slice<WorkShift> slice = shifts.findPage(userId, zoneId, from, to, PageRequest.of(pageNo, limit));
        Map<Long, User> names = usersById(slice.getContent().stream().map(WorkShift::getUserId).toList());
        Map<Long, String> zoneNames = zoneNames();
        List<ShiftView> items = slice.getContent().stream().map(shift -> {
            User worker = names.get(shift.getUserId());
            return new ShiftView(shift.getId(), shift.getUserId(), worker == null ? null : worker.getName(),
                    worker == null ? null : worker.getEmployeeNo(), shift.getZoneId(),
                    shift.getZoneId() == null ? null : zoneNames.get(shift.getZoneId()), shift.getStartedAt(),
                    shift.getEndedAt(), shift.getBreakSeconds());
        }).toList();
        return new ShiftPage(items, pageNo, limit, slice.hasNext());
    }

    /** 작업자 계정들을 상태 행·진행 중인 근무·구역 이름과 묶어 화면용으로 바꾼다. 조회는 테이블마다 한 번씩만 한다. */
    private List<WorkerView> toViews(List<User> workers) {
        Map<Long, WorkerStatus> statusById = statuses.findAllById(workers.stream().map(User::getId).toList())
                .stream().collect(Collectors.toMap(WorkerStatus::getUserId, Function.identity()));
        List<Long> shiftIds = statusById.values().stream().map(WorkerStatus::getShiftId)
                .filter(Objects::nonNull).toList();
        Map<Long, WorkShift> shiftById = shiftIds.isEmpty() ? Map.of()
                : shifts.findByIdIn(shiftIds).stream().collect(Collectors.toMap(WorkShift::getId, Function.identity()));
        Map<Long, String> zoneNames = zoneNames();
        LocalDate today = LocalDate.now(clock.withZone(ScheduleService.KOREA));
        List<WorkerView> views = new ArrayList<>();
        for (User worker : workers) {
            WorkerStatus row = statusById.get(worker.getId());
            if (row == null) {
                views.add(new WorkerView(worker.getId(), worker.getName(), worker.getEmployeeNo(), worker.getBirthYear(),
                        WorkerStatus.Status.NORMAL, List.of(), null, WorkPhase.BEFORE_WORK, null, null, null, null,
                        null, null, null, null, null, null));
                continue;
            }
            // 어제 이전에 근무를 끝낸 작업자는 오늘 근무 전으로 보인다. 저장된 단계는 그대로 두고 화면 값만 바꾼다.
            boolean endedBeforeToday = endedBeforeToday(row.getPhase(), row.getPhaseChangedAt(),
                    today);
            WorkShift shift = endedBeforeToday || row.getShiftId() == null ? null : shiftById.get(row.getShiftId());
            Long zoneId = shift == null ? null : shift.getZoneId();
            WorkPhase phase = endedBeforeToday ? WorkPhase.BEFORE_WORK : row.getPhase();
            Instant phaseChangedAt = endedBeforeToday ? null : row.getPhaseChangedAt();
            views.add(new WorkerView(worker.getId(), worker.getName(), worker.getEmployeeNo(), worker.getBirthYear(),
                    row.getStatus(),
                    List.copyOf(row.openReasons()), row.getStatusChangedAt(), phase, phaseChangedAt,
                    row.getLastHeartbeatAt(), row.getWatchConnected(), row.getWatchBattery(), row.getWatchCharging(),
                    row.getWatchBatteryAt(), row.getWatchLastReceivedAt(), zoneId,
                    zoneId == null ? null : zoneNames.get(zoneId), shift == null ? null : shift.getStartedAt()));
        }
        return views;
    }

    /**
     * 근무 종료([WorkPhase.OFF_WORK])를 한국 날짜로 [today]보다 앞선 날에 했는지. 그렇다면 관리자 화면은 그 작업자를 근무 전으로
     * 보여 준다(2026-11-30). 기준은 종료 시각이라, 자정을 넘겨 끝난 근무는 끝난 날 하루 동안 종료로 보인다.
     */
    static boolean endedBeforeToday(WorkPhase phase, Instant phaseChangedAt, LocalDate today) {
        return phase == WorkPhase.OFF_WORK && phaseChangedAt != null
                && phaseChangedAt.atZone(ScheduleService.KOREA).toLocalDate().isBefore(today);
    }

    /** 알림 행을 화면용으로 바꾼다. */
    private static AlertView toView(Alert alert, Map<Long, User> names) {
        return new AlertView(alert.getId(), alert.getUserId(), nameOf(names, alert.getUserId()),
                alert.getReasonCode(), alert.getMessage(), alert.getReasonCode().urgent(), alert.getOccurredAt(),
                alert.getReceivedAt(), alert.getAlertStatus(), alert.getAcknowledgedAt(),
                nameOf(names, alert.getAcknowledgedBy()), alert.getResolvedAt(), nameOf(names, alert.getResolvedBy()),
                alert.getResolutionResult(), alert.getResolutionNote(), alert.getLatitude(), alert.getLongitude(),
                alert.getCancelledAt());
    }

    /** 알림 화면에 이름으로 보일 계정 번호: 작업자, 확인한 사람, 완료한 사람. 없는 값은 null로 두고 usersById가 건너뛴다. */
    private static List<Long> namedIds(Alert alert) {
        return java.util.Arrays.asList(alert.getUserId(), alert.getAcknowledgedBy(), alert.getResolvedBy());
    }

    /** 계정 번호들을 한 번에 읽는다. null은 건너뛴다. */
    private Map<Long, User> usersById(Collection<Long> ids) {
        Set<Long> wanted = new HashSet<>();
        ids.stream().filter(Objects::nonNull).forEach(wanted::add);
        if (wanted.isEmpty()) {
            return Map.of();
        }
        return users.findAllById(wanted).stream().collect(Collectors.toMap(User::getId, Function.identity()));
    }

    /** 계정 이름. 번호가 없거나 계정이 지워졌으면 null이다. */
    private static String nameOf(Map<Long, User> names, Long id) {
        User user = id == null ? null : names.get(id);
        return user == null ? null : user.getName();
    }

    /** 모든 구역의 이름(꺼진 구역 포함). 구역은 몇 개뿐이라 매번 모두 읽는다. */
    private Map<Long, String> zoneNames() {
        return zones.findAll().stream().collect(Collectors.toMap(Zone::getId, Zone::getName));
    }

    /** 요청한 쪽 크기를 1~200으로 맞춘다. 비우면 30이다. */
    private static int pageSize(Integer size) {
        if (size == null) {
            return DEFAULT_PAGE_SIZE;
        }
        return Math.max(1, Math.min(MAX_PAGE_SIZE, size));
    }
}

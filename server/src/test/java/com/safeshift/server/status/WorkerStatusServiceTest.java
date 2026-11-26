package com.safeshift.server.status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.schedule.WorkScheduleRepository;
import com.safeshift.server.status.WorkerStatus.Status;
import com.safeshift.server.user.MeService;
import com.safeshift.server.user.Role;
import com.safeshift.server.user.User;
import com.safeshift.server.zone.ZoneRepository;
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 상태 보고의 순서·중복 처리, 알림 생성과 재알림 억제, 근무 시작 동의 검사, 근무 이력(work_shifts) 규칙,
 * 하트비트의 워치 배터리·동의 응답, 9단계 SOS 취소·위치·상태를 저장소 없이 검사한다.
 */
class WorkerStatusServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-10T03:00:00Z");
    private static final Instant T1 = NOW.minusSeconds(60);
    private static final Instant T2 = NOW.minusSeconds(30);

    private final WorkerStatusRepository statuses = mock(WorkerStatusRepository.class);
    private final AlertRepository alerts = mock(AlertRepository.class);
    private final MeService meService = mock(MeService.class);
    private final WorkShiftRepository shifts = mock(WorkShiftRepository.class);
    private final ZoneRepository zones = mock(ZoneRepository.class);
    private final WorkScheduleRepository schedules = mock(WorkScheduleRepository.class);
    // 새 알림 발송 이벤트(8단계). 실제 발송은 push/AlertPushService가 커밋 뒤에 한다.
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    // 저장소 대신 근무 이력을 들고 있는 맵. save가 번호를 매기고 findById가 꺼낸다.
    private final Map<Long, WorkShift> savedShifts = new HashMap<>();
    private final User user = new User(7L, "E7", "시험", "tester", "hash", Role.WORKER);
    private WorkerStatus row;
    private WorkerStatusService service;

    @BeforeEach
    void setUp() {
        row = new WorkerStatus(7L);
        given(statuses.findForUpdate(7L)).willReturn(Optional.of(row));
        given(meService.find(7L)).willReturn(user);
        given(shifts.save(any(WorkShift.class))).willAnswer(call -> {
            WorkShift shift = call.getArgument(0);
            long id = savedShifts.size() + 1L;
            ReflectionTestUtils.setField(shift, "id", id);
            savedShifts.put(id, shift);
            return shift;
        });
        given(shifts.findById(any())).willAnswer(call -> Optional.ofNullable(savedShifts.get((Long) call.getArgument(0))));
        given(shifts.existsByStartEventId(any())).willAnswer(call -> savedShifts.values().stream()
                .anyMatch(s -> s.getStartEventId().equals(call.getArgument(0))));
        given(zones.existsById(1L)).willReturn(true);
        given(schedules.existsById(5L)).willReturn(true);
        service = new WorkerStatusService(statuses, alerts, shifts, zones, schedules, meService, events,
                Clock.fixed(NOW, ZoneOffset.UTC));
        // 14단계: 서버가 켜진 지 3분이 안 되면 폰 끊김을 판정하지 않으므로, 기본은 1시간 전에 켜진 서버로 둔다.
        service.serverStartedAt(NOW.minusSeconds(3600));
    }

    /** 무작위가 아닌 읽기 쉬운 UUID를 만든다. */
    private static String id(int n) {
        return String.format("00000000-0000-0000-0000-%012d", n);
    }

    /** [action]이 [status] ApiException으로 끝나는지 확인한다. */
    private static void assertFails(HttpStatus status, Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(status));
    }

    /** 버튼 값과 함께 근무 단계를 보고한다. [n]은 clientEventId 번호다. */
    private boolean phase(WorkPhase phase, WorkEvent event, Long zoneId, Instant at, int n) {
        return service.reportPhase(7L, phase, event, zoneId, null, at, id(n));
    }

    /** 10단계: 근무 시작 보고의 시간표 번호를 근무 기록에 남기고, 모르는 번호는 거절하지 않고 비운다. */
    @Test
    void workStartRecordsKnownScheduleOnly() {
        user.agreeConsent(T1);
        service.reportPhase(7L, WorkPhase.WORKING, WorkEvent.WORK_START, 1L, 5L, NOW.minusSeconds(7200), id(1));
        service.reportPhase(7L, WorkPhase.WORKING, WorkEvent.WORK_START, 1L, 99L, NOW, id(2));

        assertThat(savedShifts.get(1L).getScheduleId()).isEqualTo(5L);
        assertThat(savedShifts.get(2L).getScheduleId()).isNull();
    }

    @Test
    void newReasonBecomesWarningAndCreatesAnAlert() {
        var result = service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST"), T1, id(1));

        assertThat(result.applied()).isTrue();
        assertThat(result.alerted()).containsExactly(ReasonCode.OFF_WRIST);
        assertThat(row.getStatus()).isEqualTo(Status.WARNING);
        verify(alerts).save(any(Alert.class));
        // 새 알림마다 푸시 이벤트를 낸다(8단계).
        verify(events).publishEvent(any(AlertCreatedEvent.class));
    }

    /** 13단계 측정 불량: 폰이 보내는 일반 사유라 알림을 만들고, 5분 안에 다시 열리면 다시 알리지 않는다. */
    @Test
    void measurementPoorFromPhoneCreatesAnAlert() {
        var result = service.reportStatus(7L, Status.WARNING, List.of("MEASUREMENT_POOR"), T1, id(1));

        assertThat(result.applied()).isTrue();
        assertThat(result.alerted()).containsExactly(ReasonCode.MEASUREMENT_POOR);
        assertThat(ReasonCode.MEASUREMENT_POOR.message()).isEqualTo("측정 불량");
        assertThat(ReasonCode.MEASUREMENT_POOR.fromPhone()).isTrue();
        assertThat(ReasonCode.MEASUREMENT_POOR.urgent()).isFalse();
        assertThat(ReasonCode.MEASUREMENT_POOR.suppressesRealert()).isTrue();
    }

    @Test
    void secondReasonWhileWarningStillAlertsAndClosingOneKeepsWarning() {
        service.reportStatus(7L, Status.WARNING, List.of("LOW_BATTERY"), T1, id(1));
        var second = service.reportStatus(7L, Status.WARNING, List.of("LOW_BATTERY", "OFF_WRIST"), T2, id(2));
        var closed = service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST"), NOW, id(3));

        assertThat(second.alerted()).containsExactly(ReasonCode.OFF_WRIST);
        assertThat(closed.alerted()).isEmpty();
        assertThat(row.getStatus()).isEqualTo(Status.WARNING);
        assertThat(row.openReasons()).containsExactly(ReasonCode.OFF_WRIST);
    }

    @Test
    void olderOrRepeatedReportIsIgnored() {
        service.reportStatus(7L, Status.NORMAL, List.of(), T2, id(2));

        assertThat(service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST"), T1, id(1)).applied()).isFalse();
        assertThat(service.reportStatus(7L, Status.NORMAL, List.of(), T2, id(2)).applied()).isFalse();
        assertThat(row.getStatus()).isEqualTo(Status.NORMAL);
        verify(alerts, never()).save(any());
        verify(events, never()).publishEvent(any(Object.class));
    }

    @Test
    void sameReasonWithinFiveMinutesIsNotAlertedAgainExceptUrgent() {
        given(alerts.existsByUserIdAndReasonCodeAndReceivedAtAfter(eq(7L), any(), eq(NOW.minusSeconds(300))))
                .willReturn(true);

        var result = service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST", "SOS"), T1, id(1));

        assertThat(result.alerted()).containsExactly(ReasonCode.SOS);
        assertThat(row.openReasons()).containsExactly(ReasonCode.OFF_WRIST, ReasonCode.SOS);
    }

    // ---- 기기 사유 자동 해제(2026-11-26 팀 결정): 사유가 닫히면 확인 전 알림을 AUTO_CLEARED로 ----

    /** 작업자 7의 [reason] 알림 하나를 번호 [id], 상태 [status], 받은 시각 [receivedAt]으로 만든다. */
    private static Alert alertOf(long id, ReasonCode reason, Alert.AlertStatus status, Instant receivedAt) {
        Alert a = new Alert(7L, id(90), reason, receivedAt, receivedAt);
        ReflectionTestUtils.setField(a, "id", id);
        ReflectionTestUtils.setField(a, "alertStatus", status);
        return a;
    }

    @Test
    void closingDeviceReasonAutoClearsOpenAlertsButNotVitalOrSos() {
        service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST", "LOW_BATTERY", "VITAL_ANOMALY", "SOS"), T1, id(1));

        service.reportStatus(7L, Status.NORMAL, List.of(), T2, id(2));

        verify(alerts).changeStatus(7L, ReasonCode.OFF_WRIST, Alert.AlertStatus.OPEN, Alert.AlertStatus.AUTO_CLEARED);
        verify(alerts).changeStatus(7L, ReasonCode.LOW_BATTERY, Alert.AlertStatus.OPEN, Alert.AlertStatus.AUTO_CLEARED);
        // 생체 이상과 SOS는 관리자 대응 완료(또는 작업자 SOS 취소)로만 닫는다.
        verify(alerts, never()).changeStatus(eq(7L), eq(ReasonCode.VITAL_ANOMALY), any(), any());
        verify(alerts, never()).changeStatus(eq(7L), eq(ReasonCode.SOS), any(), any());
        assertThat(ReasonCode.MEASUREMENT_POOR.autoClears()).isTrue();
        assertThat(ReasonCode.PHONE_OFFLINE.autoClears()).isTrue();
    }

    @Test
    void reasonStillOpenIsNotAutoCleared() {
        service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST"), T1, id(1));

        service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST", "LOW_BATTERY"), T2, id(2));

        verify(alerts, never()).changeStatus(any(Long.class), any(ReasonCode.class), any(), any());
    }

    @Test
    void reopenWithinFiveMinutesReopensTheAutoClearedAlertWithoutNewPush() {
        // 벗음 → 다시 참(자동 해제) → 2분 뒤 또 벗음: 5분 억제로 새 알림은 없지만 관리자 목록에는 열린 알림이 있어야 한다.
        given(alerts.existsByUserIdAndReasonCodeAndReceivedAtAfter(eq(7L), eq(ReasonCode.OFF_WRIST), any())).willReturn(true);
        given(alerts.findFirstByUserIdAndReasonCodeOrderByIdDesc(7L, ReasonCode.OFF_WRIST))
                .willReturn(Optional.of(alertOf(50L, ReasonCode.OFF_WRIST, Alert.AlertStatus.AUTO_CLEARED, NOW.minusSeconds(120))));

        var result = service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST"), T1, id(1));

        assertThat(result.alerted()).isEmpty();
        verify(alerts).changeStatus(50L, Alert.AlertStatus.AUTO_CLEARED, Alert.AlertStatus.OPEN);
        verify(alerts, never()).save(any());
        verify(events, never()).publishEvent(any(Object.class));
    }

    @Test
    void reopenLeavesAcknowledgedOrOldAlertsAlone() {
        given(alerts.existsByUserIdAndReasonCodeAndReceivedAtAfter(eq(7L), any(), any())).willReturn(true);
        // 관리자가 이미 확인한 알림은 그대로 둔다.
        given(alerts.findFirstByUserIdAndReasonCodeOrderByIdDesc(7L, ReasonCode.OFF_WRIST))
                .willReturn(Optional.of(alertOf(50L, ReasonCode.OFF_WRIST, Alert.AlertStatus.ACKNOWLEDGED, NOW.minusSeconds(120))));
        // 5분 억제 창보다 앞에 받은 알림은 이번 열림과 상관없다(억제 조회는 다른 알림이 걸었다고 본다).
        // 실제로는 억제에 걸리면 창 안의 알림이 가장 최근 것이라 잘 안 생기는 조합이다. 여기서는 억제 조회를 '있음'으로 두고
        // 가장 최근 알림만 400초 전 것으로 흉내 내, 되돌리기가 받은 시각도 따로 확인하는지(창 밖이면 안 되돌림)를 본다.
        given(alerts.findFirstByUserIdAndReasonCodeOrderByIdDesc(7L, ReasonCode.LOW_BATTERY))
                .willReturn(Optional.of(alertOf(51L, ReasonCode.LOW_BATTERY, Alert.AlertStatus.AUTO_CLEARED, NOW.minusSeconds(400))));

        service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST", "LOW_BATTERY"), T1, id(1));

        verify(alerts, never()).changeStatus(any(Long.class), any(Alert.AlertStatus.class), any(Alert.AlertStatus.class));
    }

    @Test
    void badReportsAreRejected() {
        assertFails(HttpStatus.BAD_REQUEST,
                () -> service.reportStatus(7L, Status.NORMAL, List.of("OFF_WRIST"), T1, id(1)));
        assertFails(HttpStatus.BAD_REQUEST,
                () -> service.reportStatus(7L, Status.WARNING, List.of("NO_SUCH"), T1, id(1)));
        assertFails(HttpStatus.BAD_REQUEST,
                () -> service.reportStatus(7L, Status.WARNING, List.of("PHONE_OFFLINE"), T1, id(1)));
    }

    @Test
    void workStartNeedsConsentButOtherPhasesDoNot() {
        assertFails(HttpStatus.FORBIDDEN, () -> phase(WorkPhase.WORKING, null, null, T1, 1));
        assertThat(phase(WorkPhase.OFF_WORK, null, null, T1, 2)).isTrue();

        user.agreeConsent(T1);
        assertThat(phase(WorkPhase.WORKING, null, null, T2, 3)).isTrue();
        assertThat(row.getPhase()).isEqualTo(WorkPhase.WORKING);
        assertThat(phase(WorkPhase.BREAK, null, null, T1, 4)).isFalse();
    }

    @Test
    void workStartWithoutConsentCarriesConsentRequiredCode() {
        assertThatThrownBy(() -> phase(WorkPhase.WORKING, WorkEvent.WORK_START, 1L, T1, 1))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(WorkerStatusService.CONSENT_REQUIRED));
        assertThat(savedShifts).isEmpty();
    }

    @Test
    void buttonThatDoesNotMatchPhaseIsRejected() {
        user.agreeConsent(T1);
        assertFails(HttpStatus.BAD_REQUEST, () -> phase(WorkPhase.BREAK, WorkEvent.WORK_START, null, T1, 1));
    }

    @Test
    void shiftRecordsZoneStartEndAndBreakTotal() {
        user.agreeConsent(T1);
        Instant start = NOW.minusSeconds(3600);
        phase(WorkPhase.WORKING, WorkEvent.WORK_START, 1L, start, 1);
        phase(WorkPhase.BREAK, WorkEvent.BREAK_START, null, start.plusSeconds(600), 2);
        phase(WorkPhase.WORKING, WorkEvent.BREAK_END, null, start.plusSeconds(900), 3);
        phase(WorkPhase.BREAK, WorkEvent.BREAK_START, null, start.plusSeconds(1800), 4);
        // 휴게 중에 근무를 끝내면 WORK_END 하나만 오고, 그 휴게 길이도 더한다.
        phase(WorkPhase.OFF_WORK, WorkEvent.WORK_END, null, start.plusSeconds(1900), 5);

        assertThat(savedShifts).hasSize(1);
        WorkShift shift = savedShifts.get(1L);
        assertThat(shift.getZoneId()).isEqualTo(1L);
        assertThat(shift.getStartedAt()).isEqualTo(start);
        assertThat(shift.getEndedAt()).isEqualTo(start.plusSeconds(1900));
        assertThat(shift.getBreakSeconds()).isEqualTo(300 + 100);
        assertThat(row.getShiftId()).isNull();
    }

    @Test
    void lostWorkEndIsClosedByNextWorkStart() {
        user.agreeConsent(T1);
        Instant first = NOW.minusSeconds(7200);
        phase(WorkPhase.WORKING, WorkEvent.WORK_START, 1L, first, 1);
        // 근무 종료 보고를 잃은 채 다음 근무를 시작한다.
        phase(WorkPhase.WORKING, WorkEvent.WORK_START, 1L, NOW, 2);

        assertThat(savedShifts).hasSize(2);
        assertThat(savedShifts.get(1L).getEndedAt()).isEqualTo(NOW);
        assertThat(savedShifts.get(2L).getEndedAt()).isNull();
        assertThat(row.getShiftId()).isEqualTo(2L);
    }

    @Test
    void resentWorkStartDoesNotCreateSecondShift() {
        user.agreeConsent(T1);
        phase(WorkPhase.WORKING, WorkEvent.WORK_START, 1L, T1, 1);
        // 같은 보고가 다시 오면 버리는 규칙이 막는다.
        assertThat(phase(WorkPhase.WORKING, WorkEvent.WORK_START, 1L, T1, 1)).isFalse();
        // 버리는 규칙을 빠져나온 재전송(폰 시계가 뒤로 가는 경우 등)은 start_event_id 조회가 막는다.
        ReflectionTestUtils.setField(row, "phaseEventId", null);
        phase(WorkPhase.WORKING, WorkEvent.WORK_START, 1L, T2, 1);

        assertThat(savedShifts).hasSize(1);
    }

    @Test
    void unknownZoneIsRecordedWithoutZone() {
        user.agreeConsent(T1);

        assertThat(phase(WorkPhase.WORKING, WorkEvent.WORK_START, 99L, T1, 1)).isTrue();

        assertThat(savedShifts.get(1L).getZoneId()).isNull();
    }

    @Test
    void oldAppWithoutButtonIsInferredFromPhaseChange() {
        user.agreeConsent(T1);
        Instant start = NOW.minusSeconds(600);
        phase(WorkPhase.WORKING, null, null, start, 1);
        phase(WorkPhase.BREAK, null, null, start.plusSeconds(60), 2);
        phase(WorkPhase.WORKING, null, null, start.plusSeconds(180), 3);
        phase(WorkPhase.OFF_WORK, null, null, start.plusSeconds(300), 4);

        assertThat(savedShifts).hasSize(1);
        assertThat(savedShifts.get(1L).getBreakSeconds()).isEqualTo(120);
        assertThat(savedShifts.get(1L).getEndedAt()).isEqualTo(start.plusSeconds(300));
    }

    @Test
    void breakAndEndWithoutOpenShiftOnlyChangePhase() {
        user.agreeConsent(T1);
        // V5 배포 때 이미 근무 중이던 작업자: 진행 중인 근무 행이 없다.
        ReflectionTestUtils.setField(row, "phase", WorkPhase.WORKING);

        assertThat(phase(WorkPhase.BREAK, WorkEvent.BREAK_START, null, T1, 1)).isTrue();
        assertThat(phase(WorkPhase.OFF_WORK, WorkEvent.WORK_END, null, T2, 2)).isTrue();

        assertThat(savedShifts).isEmpty();
        assertThat(row.getPhase()).isEqualTo(WorkPhase.OFF_WORK);
    }

    @Test
    void rowIsCreatedBeforeLocking() {
        // 이슈 #150: 없는 행을 잠그면 첫 요청이 겹칠 때 데드락이 나므로, 있는지 묻지 않고 먼저 만든 뒤(있으면 그대로) 잠근다.
        service.heartbeat(7L, new WorkerStatusService.HeartbeatInput(true, null, null, null, null, null));

        InOrder order = inOrder(statuses);
        order.verify(statuses).insertIfAbsent(7L);
        order.verify(statuses).findForUpdate(7L);
        verify(statuses, never()).existsById(anyLong());
        verify(statuses, never()).saveAndFlush(any(WorkerStatus.class));
    }

    @Test
    void missingAccountIsUnauthorized() {
        given(statuses.insertIfAbsent(7L)).willThrow(new DataIntegrityViolationException("fk_worker_status_user",
                new SQLIntegrityConstraintViolationException("Cannot add or update a child row", "23000", 1452)));

        assertThatThrownBy(() -> phase(WorkPhase.WORKING, WorkEvent.WORK_START, null, T1, 1))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
    }

    @Test
    void otherIntegrityErrorIsNotHiddenAsMissingAccount() {
        // PR #182 리뷰: 외래 키 오류가 아닌 무결성 오류(예: 기본값 없는 NOT NULL 열)는 401로 가리지 않는다.
        DataIntegrityViolationException notNull = new DataIntegrityViolationException("not null",
                new SQLIntegrityConstraintViolationException("Field 'x' doesn't have a default value", "HY000", 1364));
        given(statuses.insertIfAbsent(7L)).willThrow(notNull);

        assertThatThrownBy(() -> phase(WorkPhase.WORKING, WorkEvent.WORK_START, null, T1, 1)).isSameAs(notNull);
    }

    @Test
    void heartbeatKeepsBatteryWhenMissingAndReturnsConsent() {
        boolean before = service.heartbeat(7L, new WorkerStatusService.HeartbeatInput(true, 55, false, T1, T2, null));
        user.agreeConsent(T1);
        boolean after = service.heartbeat(7L, new WorkerStatusService.HeartbeatInput(true, null, null, null, null, null));

        assertThat(before).isFalse();
        assertThat(after).isTrue();
        assertThat(row.getLastHeartbeatAt()).isEqualTo(NOW);
        assertThat(row.getWatchBattery()).isEqualTo(55);
        assertThat(row.getWatchCharging()).isFalse();
        assertThat(row.getWatchBatteryAt()).isEqualTo(T1);
        assertThat(row.getWatchLastReceivedAt()).isEqualTo(T2);
    }

    @Test
    void resentWorkStartAfterConsentRevokedIsIgnoredNotRejected() {
        // PR #46 리뷰 1: 근무 시작 반영 → 동의가 풀림(V6) → outbox가 같은 보고를 다시 보냄. 403이 아니라 버려야 한다.
        user.agreeConsent(T1);
        assertThat(phase(WorkPhase.WORKING, WorkEvent.WORK_START, 1L, T1, 1)).isTrue();
        ReflectionTestUtils.setField(user, "consentAgreed", false);

        assertThat(phase(WorkPhase.WORKING, WorkEvent.WORK_START, 1L, T1, 1)).isFalse();
        assertThat(row.getPhase()).isEqualTo(WorkPhase.WORKING);
        assertThat(row.getShiftId()).isEqualTo(1L);
    }

    @Test
    void breakReportWhileOffDutyOpensShift() {
        // PR #46 리뷰 3: 근무 시작 보고를 잃은 채 휴게 보고가 오면 근무 기록 없이 근무 중이 되지 않게 새 근무를 연다.
        user.agreeConsent(T1);
        ReflectionTestUtils.setField(row, "phase", WorkPhase.OFF_WORK);

        assertThat(phase(WorkPhase.BREAK, WorkEvent.BREAK_START, null, T1, 1)).isTrue();
        assertThat(phase(WorkPhase.WORKING, WorkEvent.BREAK_END, null, T2, 2)).isTrue();

        assertThat(savedShifts).hasSize(1);
        assertThat(row.getShiftId()).isEqualTo(1L);
        assertThat(savedShifts.get(1L).getBreakSeconds()).isEqualTo(30);
    }

    @Test
    void openingShiftThroughBreakStillNeedsConsent() {
        ReflectionTestUtils.setField(row, "phase", WorkPhase.OFF_WORK);

        assertThatThrownBy(() -> phase(WorkPhase.BREAK, WorkEvent.BREAK_START, null, T1, 1))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo(WorkerStatusService.CONSENT_REQUIRED));
        assertThat(savedShifts).isEmpty();
    }

    @Test
    void heartbeatIgnoresOutOfRangeBatteryAndFillsMissingTime() {
        // PR #46 리뷰 2: 범위 밖 배터리는 하트비트를 거절하지 않고 그 값만 버린다.
        service.heartbeat(7L, new WorkerStatusService.HeartbeatInput(true, 55, false, T1, null, null));
        boolean agreed = service.heartbeat(7L, new WorkerStatusService.HeartbeatInput(true, -1, true, T2, null, null));

        assertThat(agreed).isFalse();
        assertThat(row.getLastHeartbeatAt()).isEqualTo(NOW);
        assertThat(row.getWatchBattery()).isEqualTo(55);
        assertThat(row.getWatchBatteryAt()).isEqualTo(T1);

        // PR #46 리뷰 4: 배터리 시각이 없으면 서버 시각으로 채운다(null로 덮지 않음).
        service.heartbeat(7L, new WorkerStatusService.HeartbeatInput(true, 40, true, null, null, null));
        assertThat(row.getWatchBattery()).isEqualTo(40);
        assertThat(row.getWatchBatteryAt()).isEqualTo(NOW);
    }

    @Test
    void breakEndAndWorkEndAreAcceptedAfterConsentIsRevoked() {
        // PR #51 리뷰 1: 근무 중에 동의가 풀려도(V6) 휴게 끝·근무 종료는 받아 근무가 서버에 끝나지 않은 채 남지 않는다.
        user.agreeConsent(T1);
        Instant start = NOW.minusSeconds(600);
        phase(WorkPhase.WORKING, WorkEvent.WORK_START, 1L, start, 1);
        phase(WorkPhase.BREAK, WorkEvent.BREAK_START, null, start.plusSeconds(60), 2);
        ReflectionTestUtils.setField(user, "consentAgreed", false);

        assertThat(phase(WorkPhase.WORKING, WorkEvent.BREAK_END, null, start.plusSeconds(120), 3)).isTrue();
        assertThat(phase(WorkPhase.OFF_WORK, WorkEvent.WORK_END, null, start.plusSeconds(300), 4)).isTrue();

        assertThat(savedShifts.get(1L).getEndedAt()).isEqualTo(start.plusSeconds(300));
        assertThat(savedShifts.get(1L).getBreakSeconds()).isEqualTo(60);
        // 다음 근무를 여는 것은 여전히 막는다.
        assertFails(HttpStatus.FORBIDDEN, () -> phase(WorkPhase.WORKING, WorkEvent.WORK_START, 1L, NOW, 5));
    }

    @Test
    void heartbeatConvertsPhoneTimesToServerClock() {
        // PR #51 리뷰 8: 폰 시계가 서버보다 90초 느리면 폰 시각에 90초를 더해 서버 시계로 저장한다.
        Instant phoneNow = NOW.minusSeconds(90);
        service.heartbeat(7L, new WorkerStatusService.HeartbeatInput(true, 50, false,
                phoneNow.minusSeconds(10), phoneNow.minusSeconds(5), phoneNow));

        assertThat(row.getWatchLastReceivedAt()).isEqualTo(NOW.minusSeconds(5));
        assertThat(row.getWatchBatteryAt()).isEqualTo(NOW.minusSeconds(10));
    }

    @Test
    void phoneTimeAheadOfServerNeverPassesReceiveTime() {
        // 폰 시각이 보낸 시각보다 뒤(잘못된 값)여도 서버가 받은 시각을 넘지 않는다.
        assertThat(WorkerStatusService.toServerClock(NOW.plusSeconds(30), NOW, NOW)).isEqualTo(NOW);
        // sentAt이 없으면(7단계 초기 앱) 그대로 둔다.
        assertThat(WorkerStatusService.toServerClock(T1, null, NOW)).isEqualTo(T1);
    }

    // ---- 9단계 SOS: 작업자 취소, 위치, 하트비트용 SOS 상태 ----

    /** 저장소가 돌려줄 작업자 7의 SOS 알림(번호 [id], 보고 번호 id(n)). */
    private Alert sosAlert(long id, int n) {
        Alert sos = new Alert(7L, id(n), ReasonCode.SOS, T1, T1);
        ReflectionTestUtils.setField(sos, "id", id);
        given(alerts.findFirstByUserIdAndReasonCodeOrderByIdDesc(7L, ReasonCode.SOS)).willReturn(Optional.of(sos));
        given(alerts.findForUpdate(id)).willReturn(Optional.of(sos));
        given(alerts.findForUpdateByEvent(7L, id(n), ReasonCode.SOS)).willReturn(Optional.of(sos));
        return sos;
    }

    @Test
    void sosIsNeverSuppressedEvenWithinFiveMinutes() {
        // 긴급 사유는 5분 재알림 억제를 하지 않는다(취소한 뒤 다시 눌러도 바로 알림).
        given(alerts.existsByUserIdAndReasonCodeAndReceivedAtAfter(eq(7L), eq(ReasonCode.SOS), any())).willReturn(true);

        var result = service.reportStatus(7L, Status.WARNING, List.of("SOS"), T1, id(1));

        assertThat(result.alerted()).containsExactly(ReasonCode.SOS);
    }

    @Test
    void workerCancelClosesSosAlertAndTellsManagers() {
        service.reportStatus(7L, Status.WARNING, List.of("SOS", "LOW_BATTERY"), T1, id(1));
        Alert sos = sosAlert(40L, 1);

        var result = service.reportStatus(7L, Status.WARNING, List.of("LOW_BATTERY"), T2, id(2), true);

        assertThat(result.sosCancelled()).isTrue();
        assertThat(sos.getAlertStatus()).isEqualTo(Alert.AlertStatus.CANCELLED);
        assertThat(sos.getCancelledAt()).isEqualTo(NOW);
        // 다른 사유(배터리)가 남아 경고는 유지된다.
        assertThat(row.openReasons()).containsExactly(ReasonCode.LOW_BATTERY);
        verify(events).publishEvent(new SosEvent(40L, SosEvent.Kind.CANCELLED));
    }

    @Test
    void sosRemovedWithoutCancelFlagKeepsAlertForManager() {
        // 관리자 해제를 받은 폰이나 앱을 다시 깔아 사유가 빈 폰의 보고는 취소가 아니다(이름만 보고 짐작하지 않음).
        service.reportStatus(7L, Status.WARNING, List.of("SOS"), T1, id(1));
        Alert sos = sosAlert(40L, 1);

        var result = service.reportStatus(7L, Status.NORMAL, List.of(), T2, id(2));

        assertThat(result.sosCancelled()).isFalse();
        assertThat(sos.getAlertStatus()).isEqualTo(Alert.AlertStatus.OPEN);
        assertThat(row.getStatus()).isEqualTo(Status.NORMAL);
        verify(events, never()).publishEvent(any(SosEvent.class));
    }

    @Test
    void lateCancelAfterManagerResolvedIsNotApplied() {
        // 관리자가 먼저 대응 완료했으면 늦게 온 취소는 알림을 바꾸지 않는다(먼저 닫은 쪽이 남음).
        service.reportStatus(7L, Status.WARNING, List.of("SOS"), T1, id(1));
        Alert sos = sosAlert(40L, 1);
        sos.resolve(9L, T2, Alert.ResolutionResult.FALSE_ALARM);

        var result = service.reportStatus(7L, Status.NORMAL, List.of(), NOW, id(2), true);

        assertThat(result.applied()).isTrue();
        assertThat(result.sosCancelled()).isFalse();
        assertThat(sos.getAlertStatus()).isEqualTo(Alert.AlertStatus.RESOLVED);
        verify(events, never()).publishEvent(any(SosEvent.class));
    }

    @Test
    void cancelFlagWithoutOpenSosDoesNothingAndContradictionIs400() {
        // 서버에 SOS가 열려 있지 않으면(그 SOS 보고가 버려졌으면) 표시는 무시한다.
        var result = service.reportStatus(7L, Status.NORMAL, List.of(), T1, id(1), true);
        assertThat(result.applied()).isTrue();
        assertThat(result.sosCancelled()).isFalse();
        // 취소하면서 SOS를 여는 보고는 앞뒤가 맞지 않는다.
        assertFails(HttpStatus.BAD_REQUEST,
                () -> service.reportStatus(7L, Status.WARNING, List.of("SOS"), T2, id(2), true));
    }

    @Test
    void sosLocationKeepsFirstValueRoundedToSixDigits() {
        Alert sos = sosAlert(40L, 1);

        boolean first = service.reportSosLocation(7L, id(1), new java.math.BigDecimal("35.15950123"),
                new java.math.BigDecimal("126.85260987"));
        boolean second = service.reportSosLocation(7L, id(1), java.math.BigDecimal.ONE, java.math.BigDecimal.ONE);

        assertThat(first).isTrue();
        assertThat(second).isFalse();
        assertThat(sos.getLatitude()).isEqualByComparingTo("35.159501");
        assertThat(sos.getLongitude()).isEqualByComparingTo("126.852610");
        // 그 보고로 만든 SOS 알림이 없으면 404다(outbox는 버림).
        assertFails(HttpStatus.NOT_FOUND, () -> service.reportSosLocation(7L, id(9), java.math.BigDecimal.ONE,
                java.math.BigDecimal.ONE));
    }

    @Test
    void sosStateIsLatestSosOrNull() {
        assertThat(service.sosState(7L)).isNull();
        Alert sos = sosAlert(40L, 1);
        sos.acknowledge(9L, T2);

        var state = service.sosState(7L);

        assertThat(state.alertId()).isEqualTo(40L);
        assertThat(state.clientEventId()).isEqualTo(id(1));
        assertThat(state.alertStatus()).isEqualTo(Alert.AlertStatus.ACKNOWLEDGED);
        assertThat(state.acknowledgedAt()).isEqualTo(T2);
    }

    @Test
    void vitalAnomalyIsNotSuppressedWithinFiveMinutes() {
        // 11단계(PR #83 리뷰 1): 대응 완료로 닫힌 뒤 5분 안에 다시 생긴 생체 이상도 관리자에게 간다. 폰이 중복을 막는다.
        given(alerts.existsByUserIdAndReasonCodeAndReceivedAtAfter(eq(7L), any(), eq(NOW.minusSeconds(300))))
                .willReturn(true);

        var result = service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST", "VITAL_ANOMALY"), T1, id(1));

        assertThat(result.alerted()).containsExactly(ReasonCode.VITAL_ANOMALY);
    }

    @Test
    void vitalStateIsLatestVitalAnomalyOrNull() {
        assertThat(service.vitalState(7L)).isNull();
        Alert vital = new Alert(7L, id(2), ReasonCode.VITAL_ANOMALY, T1, NOW);
        org.springframework.test.util.ReflectionTestUtils.setField(vital, "id", 50L);
        vital.resolve(9L, T2, Alert.ResolutionResult.REST_CHECKED);
        given(alerts.findFirstByUserIdAndReasonCodeOrderByIdDesc(7L, ReasonCode.VITAL_ANOMALY)).willReturn(Optional.of(vital));

        var state = service.vitalState(7L);

        assertThat(state.alertId()).isEqualTo(50L);
        assertThat(state.clientEventId()).isEqualTo(id(2));
        assertThat(state.alertStatus()).isEqualTo(Alert.AlertStatus.RESOLVED);
    }

    // ---- 14단계 폰 끊김(PHONE_OFFLINE): 근무 중 하트비트 3분 없음 → 서버가 열고, 하트비트가 오면 닫는다 ----

    /** 작업자를 근무 중으로 두고 마지막 하트비트를 [ago] 전으로 둔다. */
    private void onDutyWithHeartbeat(Duration ago) {
        row.applyPhase(WorkPhase.WORKING, T1, id(90));
        row.heartbeat(NOW.minus(ago), true);
    }

    @Test
    void phoneOfflineOpensAfterThreeMinutesOnDutyOnlyOnce() {
        given(alerts.save(any(Alert.class))).willAnswer(call -> {
            Alert a = call.getArgument(0);
            ReflectionTestUtils.setField(a, "id", 60L);
            return a;
        });
        onDutyWithHeartbeat(Duration.ofMinutes(3).plusSeconds(1));

        assertThat(service.markPhoneOffline(7L)).isEqualTo(60L);
        assertThat(row.openReasons()).containsExactly(ReasonCode.PHONE_OFFLINE);
        assertThat(row.getStatus()).isEqualTo(Status.WARNING);
        verify(events).publishEvent(new AlertCreatedEvent(60L));
        // 이미 열려 있으면 다시 만들지 않는다(서버가 여러 대여도 한 번만).
        assertThat(service.markPhoneOffline(7L)).isNull();
        verify(alerts, times(1)).save(any(Alert.class));
    }

    @Test
    void phoneOfflineSkipsRecentAncientOrOffDuty() {
        // 3분이 안 됨.
        onDutyWithHeartbeat(Duration.ofMinutes(2));
        assertThat(service.markPhoneOffline(7L)).isNull();
        // 12시간 넘게 없음: 근무 종료를 잊은 행으로 보고 알리지 않는다.
        row.heartbeat(NOW.minus(Duration.ofHours(13)), true);
        assertThat(service.markPhoneOffline(7L)).isNull();
        // 근무 밖.
        row.applyPhase(WorkPhase.OFF_WORK, T2, id(91));
        row.heartbeat(NOW.minus(Duration.ofMinutes(10)), true);
        assertThat(service.markPhoneOffline(7L)).isNull();
        assertThat(row.openReasons()).isEmpty();
        verify(alerts, never()).save(any(Alert.class));
    }

    @Test
    void heartbeatClosesPhoneOfflineAndKeepsPhoneReasons() {
        given(alerts.save(any(Alert.class))).willAnswer(call -> call.getArgument(0));
        service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST"), T1, id(1));
        onDutyWithHeartbeat(Duration.ofMinutes(4));
        service.markPhoneOffline(7L);
        assertThat(row.openReasons()).containsExactly(ReasonCode.OFF_WRIST, ReasonCode.PHONE_OFFLINE);

        service.heartbeat(7L, new WorkerStatusService.HeartbeatInput(true, null, null, null, null, null));

        assertThat(row.openReasons()).containsExactly(ReasonCode.OFF_WRIST);
        assertThat(row.getStatus()).isEqualTo(Status.WARNING);
        // 하트비트로 닫힌 폰 끊김 알림은 자동 해제하고, 열린 채인 미착용은 그대로 둔다(2026-11-26).
        verify(alerts).changeStatus(7L, ReasonCode.PHONE_OFFLINE, Alert.AlertStatus.OPEN, Alert.AlertStatus.AUTO_CLEARED);
        verify(alerts, never()).changeStatus(eq(7L), eq(ReasonCode.OFF_WRIST), any(), any());
    }

    @Test
    void suppressedPhoneOfflineReopensItsAutoClearedAlert() {
        // 이슈 #170 경로: 쌓인 보고가 하트비트보다 먼저 와 폰 끊김을 닫고(자동 해제) 30초 점검이 다시 열면, 알림은 새로 만들지 않고
        // 자동 해제했던 그 알림을 다시 연다.
        onDutyWithHeartbeat(Duration.ofMinutes(4));
        given(alerts.existsByUserIdAndReasonCodeAndReceivedAtAfter(eq(7L), eq(ReasonCode.PHONE_OFFLINE), any())).willReturn(true);
        given(alerts.findFirstByUserIdAndReasonCodeOrderByIdDesc(7L, ReasonCode.PHONE_OFFLINE))
                .willReturn(Optional.of(alertOf(70L, ReasonCode.PHONE_OFFLINE, Alert.AlertStatus.AUTO_CLEARED, NOW.minusSeconds(30))));

        assertThat(service.markPhoneOffline(7L)).isNull();

        assertThat(row.openReasons()).containsExactly(ReasonCode.PHONE_OFFLINE);
        verify(alerts).changeStatus(70L, Alert.AlertStatus.AUTO_CLEARED, Alert.AlertStatus.OPEN);
        verify(alerts, never()).save(any(Alert.class));
    }

    @Test
    void reportQueuedWhileOfflineIsStillAcceptedAfterServerOpenedPhoneOffline() {
        // 서버가 연 폰 끊김은 보고 순서 판정 값을 바꾸지 않는다. 끊긴 동안 쌓인(그 전 시각) 보고가 버려지면 안 된다.
        given(alerts.save(any(Alert.class))).willAnswer(call -> call.getArgument(0));
        service.reportStatus(7L, Status.NORMAL, List.of(), T1, id(1));
        onDutyWithHeartbeat(Duration.ofMinutes(4));
        service.markPhoneOffline(7L);

        var result = service.reportStatus(7L, Status.WARNING, List.of("VITAL_ANOMALY"), T2, id(2));

        assertThat(result.applied()).isTrue();
        // 폰 보고가 사유 목록을 덮어써 폰 끊김도 함께 닫힌다(폰이 살아 있다는 뜻).
        assertThat(row.openReasons()).containsExactly(ReasonCode.VITAL_ANOMALY);
    }

    @Test
    void phoneOfflineIsNotJudgedWithinThreeMinutesOfServerStart() {
        // PR #84 리뷰 1: 배포로 서버가 꺼졌다 켜지면 서버가 꺼져 있던 시간을 폰 끊김으로 세지 않는다.
        onDutyWithHeartbeat(Duration.ofMinutes(5));
        service.serverStartedAt(NOW.minusSeconds(170));
        assertThat(service.phoneOfflineCandidates()).isEmpty();
        assertThat(service.markPhoneOffline(7L)).isNull();
        assertThat(row.openReasons()).isEmpty();
        verify(statuses, never()).findOfflineCandidates(any(), any(), any());
    }

    // 이슈 #170: 다시 연결될 때 같은 끊김을 두 번 알리지 않는다.

    /** 만든 알림을 [saved]에 모으고, 재알림 억제 조회가 그 목록을 보게 한다(실제 저장소처럼 사유와 수신 시각으로 찾음). */
    private void rememberAlerts(List<Alert> saved) {
        given(alerts.save(any(Alert.class))).willAnswer(call -> {
            Alert a = call.getArgument(0);
            ReflectionTestUtils.setField(a, "id", 60L + saved.size());
            saved.add(a);
            return a;
        });
        given(alerts.existsByUserIdAndReasonCodeAndReceivedAtAfter(any(), any(), any())).willAnswer(call -> saved.stream()
                .anyMatch(a -> a.getReasonCode() == call.getArgument(1)
                        && a.getReceivedAt().isAfter(call.getArgument(2))));
    }

    /** 서버 시계가 [now]인 서비스. 저장소와 행은 [service]와 함께 쓴다. 켜진 지 오래된 서버로 본다. */
    private WorkerStatusService serviceAt(Instant now) {
        WorkerStatusService at = new WorkerStatusService(statuses, alerts, shifts, zones, schedules, meService, events,
                Clock.fixed(now, ZoneOffset.UTC));
        at.serverStartedAt(now.minus(Duration.ofHours(1)));
        return at;
    }

    @Test
    void queuedReportBeforeTheHeartbeatDoesNotAlertTheSameOutageAgain() {
        // 2026-11-25 실기기: 15:01 마지막 하트비트 → 15:05 폰 끊김 알림 → 15:28 쌓인 상태 보고가 먼저 와 닫힘 → 하트비트 전에
        // 30초 점검이 다시 열며 두 번째 알림을 보냈다.
        List<Alert> saved = new ArrayList<>();
        rememberAlerts(saved);
        onDutyWithHeartbeat(Duration.ofSeconds(187));
        assertThat(serviceAt(NOW).markPhoneOffline(7L)).isNotNull();

        Instant back = NOW.plus(Duration.ofMinutes(23));
        serviceAt(back).reportStatus(7L, Status.WARNING, List.of("WATCH_DISCONNECTED"), back, id(1));
        assertThat(row.openReasons()).containsExactly(ReasonCode.WATCH_DISCONNECTED);

        // 하트비트가 아직 없으면 관리자 화면에는 다시 끊김으로 보이지만 알림은 만들지 않는다.
        assertThat(serviceAt(back.plusSeconds(1)).markPhoneOffline(7L)).isNull();
        assertThat(row.openReasons()).containsExactly(ReasonCode.WATCH_DISCONNECTED, ReasonCode.PHONE_OFFLINE);
        assertThat(saved).filteredOn(a -> a.getReasonCode() == ReasonCode.PHONE_OFFLINE).hasSize(1);
    }

    @Test
    void newOutageAfterAHeartbeatAlertsAgain() {
        // 하트비트가 한 번이라도 온 뒤의 끊김은 새 끊김이라 다시 알린다(앞 알림에서 5분이 지났으면).
        List<Alert> saved = new ArrayList<>();
        rememberAlerts(saved);
        onDutyWithHeartbeat(Duration.ofSeconds(187));
        serviceAt(NOW).markPhoneOffline(7L);

        Instant back = NOW.plus(Duration.ofMinutes(10));
        serviceAt(back).heartbeat(7L, new WorkerStatusService.HeartbeatInput(true, null, null, null, null, null));
        assertThat(row.openReasons()).isEmpty();

        assertThat(serviceAt(back.plusSeconds(181)).markPhoneOffline(7L)).isNotNull();
        assertThat(saved).hasSize(2);
    }

    @Test
    void shortReconnectStillUsesTheFiveMinuteSuppression() {
        // 다시 연결됐다가 곧 또 끊긴 경우는 예전과 같다: 앞 알림에서 5분 안이면 상태만 바꾸고 알리지 않는다.
        List<Alert> saved = new ArrayList<>();
        rememberAlerts(saved);
        onDutyWithHeartbeat(Duration.ofSeconds(187));
        serviceAt(NOW).markPhoneOffline(7L);
        Instant back = NOW.plusSeconds(60);
        serviceAt(back).heartbeat(7L, new WorkerStatusService.HeartbeatInput(true, null, null, null, null, null));

        assertThat(serviceAt(back.plusSeconds(181)).markPhoneOffline(7L)).isNull();
        assertThat(row.openReasons()).containsExactly(ReasonCode.PHONE_OFFLINE);
        assertThat(saved).hasSize(1);
    }
}

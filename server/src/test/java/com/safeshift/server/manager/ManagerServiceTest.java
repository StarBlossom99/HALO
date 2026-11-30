package com.safeshift.server.manager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.status.Alert;
import com.safeshift.server.status.AlertRepository;
import com.safeshift.server.status.ReasonCode;
import com.safeshift.server.status.SosEvent;
import com.safeshift.server.status.WorkPhase;
import com.safeshift.server.status.WorkShift;
import com.safeshift.server.status.WorkShiftRepository;
import com.safeshift.server.status.WorkerStatus;
import com.safeshift.server.status.WorkerStatusRepository;
import com.safeshift.server.user.Role;
import com.safeshift.server.user.User;
import com.safeshift.server.user.UserRepository;
import com.safeshift.server.zone.Zone;
import com.safeshift.server.zone.ZoneRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

/** 관리자 현황 숫자·구역 필터·작업자 정렬과 알림 확인·대응 완료 규칙을 저장소 없이 검사한다. */
class ManagerServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-11T03:00:00Z");

    private final UserRepository users = mock(UserRepository.class);
    private final WorkerStatusRepository statuses = mock(WorkerStatusRepository.class);
    private final WorkShiftRepository shifts = mock(WorkShiftRepository.class);
    private final ZoneRepository zones = mock(ZoneRepository.class);
    private final AlertRepository alerts = mock(AlertRepository.class);
    // SOS 처리 이벤트(9단계). 실제 발송은 push/SosPushService가 커밋 뒤에 한다.
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private ManagerService service;

    // 작업자 셋: w1은 A동에서 근무 중(미착용 경고), w2는 B동에서 휴게 중(정상), w3은 상태 행이 없음(근무 전).
    private final User w1 = new User(1L, "W0001", "작업자1", "worker01", "hash", Role.WORKER);
    private final User w2 = new User(2L, "W0002", "작업자2", "worker02", "hash", Role.WORKER);
    private final User w3 = new User(3L, "W0003", "작업자3", "worker03", "hash", Role.WORKER);
    private final User manager = new User(9L, "M0001", "관리자", "manager01", "hash", Role.MANAGER);

    @BeforeEach
    void setUp() {
        WorkerStatus s1 = new WorkerStatus(1L);
        s1.applyPhase(WorkPhase.WORKING, NOW, "e1");
        s1.applyStatus(new LinkedHashSet<>(List.of(ReasonCode.OFF_WRIST)), NOW, "s1");
        s1.linkShift(11L);
        WorkerStatus s2 = new WorkerStatus(2L);
        s2.applyPhase(WorkPhase.BREAK, NOW, "e2");
        s2.linkShift(12L);

        given(users.findByRoleOrderByEmployeeNoAsc(Role.WORKER)).willReturn(List.of(w1, w2, w3));
        given(statuses.findAllById(any())).willReturn(List.of(s1, s2));
        given(shifts.findByIdIn(anyList())).willReturn(List.of(shift(11L, 1L, 100L), shift(12L, 2L, 200L)));
        given(zones.findAll()).willReturn(List.of(zone(100L, "A동 상차"), zone(200L, "B동 분류")));
        given(users.findAllById(anyCollection())).willReturn(List.of(w1, w2, w3, manager));
        given(alerts.countByAlertStatus(Alert.AlertStatus.OPEN)).willReturn(4L);
        // 확인 전 알림이 있는 작업자는 w1과 w2(같은 사람의 여러 건은 저장소가 하나로 준다).
        given(alerts.findUserIdsByAlertStatus(Alert.AlertStatus.OPEN)).willReturn(List.of(1L, 2L));
        service = new ManagerService(users, statuses, shifts, zones, alerts, events, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** 번호가 매겨진 진행 중인 근무. */
    private static WorkShift shift(long id, long userId, long zoneId) {
        WorkShift shift = new WorkShift(userId, zoneId, "start-" + id, NOW.minusSeconds(3600));
        ReflectionTestUtils.setField(shift, "id", id);
        return shift;
    }

    /** 번호가 매겨진 구역. */
    private static Zone zone(long id, String name) {
        Zone zone = new Zone(name, (int) id, NOW);
        ReflectionTestUtils.setField(zone, "id", id);
        return zone;
    }

    /** 처리 전(OPEN) 알림. */
    private static Alert openAlert(long id) {
        Alert alert = new Alert(1L, "00000000-0000-0000-0000-000000000001", ReasonCode.OFF_WRIST, NOW, NOW);
        ReflectionTestUtils.setField(alert, "id", id);
        return alert;
    }

    /** [action]이 [status] ApiException으로 끝나는지 확인한다. */
    private static void assertFails(HttpStatus status, Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.status()).isEqualTo(status));
    }

    @Test
    void workersShowCurrentZoneAndWarningFirst() {
        var list = service.workers(null);

        assertThat(list).extracting(ManagerService.WorkerView::name).containsExactly("작업자1", "작업자2", "작업자3");
        assertThat(list.get(0).zoneName()).isEqualTo("A동 상차");
        assertThat(list.get(1).zoneName()).isEqualTo("B동 분류");
        assertThat(list.get(2).phase()).isEqualTo(WorkPhase.BEFORE_WORK);
        assertThat(list.get(2).zoneId()).isNull();
    }

    @Test
    void workerWhoEndedBeforeTodayShowsAsBeforeWork() {
        // NOW는 한국 시각 11-11 12:00이다. 11-10 23:59(한국)에 끝낸 작업자는 오늘 근무 전, 11-11 00:00에 끝낸 작업자는 종료다.
        WorkerStatus yesterday = new WorkerStatus(1L);
        yesterday.applyPhase(WorkPhase.OFF_WORK, Instant.parse("2026-11-10T14:59:00Z"), "e1");
        yesterday.linkShift(11L);
        WorkerStatus today = new WorkerStatus(2L);
        today.applyPhase(WorkPhase.OFF_WORK, Instant.parse("2026-11-10T15:00:00Z"), "e2");
        today.linkShift(12L);
        given(statuses.findAllById(any())).willReturn(List.of(yesterday, today));

        var list = service.workers(null);

        assertThat(list.get(0).phase()).isEqualTo(WorkPhase.BEFORE_WORK);
        assertThat(list.get(0).phaseChangedAt()).isNull();
        assertThat(list.get(0).zoneId()).isNull();
        assertThat(list.get(1).phase()).isEqualTo(WorkPhase.OFF_WORK);
        assertThat(list.get(1).zoneName()).isEqualTo("B동 분류");
        // 어제 끝낸 작업자는 어제 구역에 남지 않고, 현황 숫자에서도 근무 전으로 센다.
        assertThat(service.workers(100L)).isEmpty();
        assertThat(service.dashboard(null).phaseCounts()).containsEntry(WorkPhase.BEFORE_WORK, 2)
                .containsEntry(WorkPhase.OFF_WORK, 1);
    }

    @Test
    void workerViewCarriesBirthYearForAge() {
        // 관리자 화면 나이 표시(2026-11-11). 출생연도가 없으면 null이다.
        ReflectionTestUtils.setField(w1, "birthYear", 1995);

        var list = service.workers(null);

        assertThat(list.get(0).birthYear()).isEqualTo(1995);
        assertThat(list.get(1).birthYear()).isNull();
    }

    @Test
    void zoneFilterKeepsOnlyWorkersOnDutyInThatZone() {
        assertThat(service.workers(200L)).extracting(ManagerService.WorkerView::name).containsExactly("작업자2");
        assertThat(service.workers(999L)).isEmpty();
    }

    @Test
    void dashboardCountsOnDutyWorkersAndAllAlerts() {
        var all = service.dashboard(null);

        assertThat(all.totalWorkers()).isEqualTo(3);
        assertThat(all.onDuty()).isEqualTo(2);
        assertThat(all.warning()).isEqualTo(1);
        assertThat(all.normal()).isEqualTo(1);
        assertThat(all.deviceIssue()).isEqualTo(1);
        assertThat(all.offWrist()).isEqualTo(1);
        assertThat(all.phaseCounts()).containsEntry(WorkPhase.BREAK, 1).containsEntry(WorkPhase.BEFORE_WORK, 1);
        assertThat(all.openAlerts()).isEqualTo(4L);
        assertThat(all.reviewNeededWorkers()).isEqualTo(2);

        var zoneB = service.dashboard(200L);
        assertThat(zoneB.totalWorkers()).isEqualTo(1);
        assertThat(zoneB.warning()).isZero();
        // 알림 건수는 구역과 상관없이 세고, 확인 필요 작업자 수는 보는 구역 안에서만 센다(시안 v6).
        assertThat(zoneB.openAlerts()).isEqualTo(4L);
        assertThat(zoneB.reviewNeededWorkers()).isEqualTo(1);
        assertThat(service.dashboard(999L).reviewNeededWorkers()).isZero();
    }

    @Test
    void workerDetailIsOnlyForWorkers() {
        given(users.findById(1L)).willReturn(Optional.of(w1));
        given(users.findById(9L)).willReturn(Optional.of(manager));

        assertThat(service.worker(1L).reasons()).containsExactly(ReasonCode.OFF_WRIST);
        assertFails(HttpStatus.NOT_FOUND, () -> service.worker(9L));
    }

    @Test
    void acknowledgeThenResolveRecordsHandlerResultAndNote() {
        Alert alert = openAlert(5L);
        given(alerts.findForUpdate(5L)).willReturn(Optional.of(alert));

        var acked = service.updateAlert(9L, 5L, Alert.AlertStatus.ACKNOWLEDGED, null, null);
        var resolved = service.updateAlert(9L, 5L, Alert.AlertStatus.RESOLVED,
                Alert.ResolutionResult.REST_CHECKED, "휴게실에서 10분 휴식 후 정상");

        assertThat(acked.alertStatus()).isEqualTo(Alert.AlertStatus.ACKNOWLEDGED);
        assertThat(acked.acknowledgedByName()).isEqualTo("관리자");
        assertThat(resolved.alertStatus()).isEqualTo(Alert.AlertStatus.RESOLVED);
        assertThat(resolved.resolvedByName()).isEqualTo("관리자");
        assertThat(resolved.resolutionResult()).isEqualTo(Alert.ResolutionResult.REST_CHECKED);
        assertThat(resolved.resolutionNote()).isEqualTo("휴게실에서 10분 휴식 후 정상");
        assertThat(resolved.resolvedAt()).isEqualTo(NOW);
    }

    @Test
    void differentManagersForAcknowledgeAndResolveAreBothNamed() {
        User manager2 = new User(8L, "M0002", "관리자2", "manager02", "hash", Role.MANAGER);
        given(users.findAllById(anyCollection())).willReturn(List.of(w1, manager, manager2));
        Alert alert = openAlert(5L);
        given(alerts.findForUpdate(5L)).willReturn(Optional.of(alert));

        service.updateAlert(8L, 5L, Alert.AlertStatus.ACKNOWLEDGED, null, null);
        var resolved = service.updateAlert(9L, 5L, Alert.AlertStatus.RESOLVED, Alert.ResolutionResult.HANDED_OVER,
                "보건실로 인계");

        assertThat(resolved.acknowledgedByName()).isEqualTo("관리자2");
        assertThat(resolved.resolvedByName()).isEqualTo("관리자");
    }

    @Test
    void resolveNeedsResultAndClosedAlertCannotChange() {
        Alert alert = openAlert(5L);
        given(alerts.findForUpdate(5L)).willReturn(Optional.of(alert));

        assertFails(HttpStatus.BAD_REQUEST,
                () -> service.updateAlert(9L, 5L, Alert.AlertStatus.RESOLVED, null, "메모"));
        assertFails(HttpStatus.BAD_REQUEST, () -> service.updateAlert(9L, 5L, Alert.AlertStatus.OPEN, null, null));

        // 확인을 건너뛰고 바로 대응 완료하면 확인도 같은 사람·시각으로 채운다.
        var resolved = service.updateAlert(9L, 5L, Alert.AlertStatus.RESOLVED, Alert.ResolutionResult.FALSE_ALARM,
                "워치를 다시 차고 정상 수신 확인");
        assertThat(resolved.acknowledgedAt()).isEqualTo(NOW);

        assertFails(HttpStatus.CONFLICT,
                () -> service.updateAlert(9L, 5L, Alert.AlertStatus.ACKNOWLEDGED, null, null));
        assertFails(HttpStatus.NOT_FOUND,
                () -> service.updateAlert(9L, 6L, Alert.AlertStatus.ACKNOWLEDGED, null, null));
    }

    @Test
    void resolveNeedsNote() {
        // 대응 완료 메모는 필수다(시안 v6, 2026-11-11 팀 결정). 없거나 빈칸뿐이면 400이고 알림은 그대로다.
        Alert alert = openAlert(5L);
        given(alerts.findForUpdate(5L)).willReturn(Optional.of(alert));

        assertFails(HttpStatus.BAD_REQUEST, () -> service.updateAlert(9L, 5L, Alert.AlertStatus.RESOLVED,
                Alert.ResolutionResult.REST_CHECKED, null));
        assertFails(HttpStatus.BAD_REQUEST, () -> service.updateAlert(9L, 5L, Alert.AlertStatus.RESOLVED,
                Alert.ResolutionResult.REST_CHECKED, "   "));
        assertThat(alert.getAlertStatus()).isEqualTo(Alert.AlertStatus.OPEN);

        // 확인은 여전히 메모 없이 할 수 있다.
        var acked = service.updateAlert(9L, 5L, Alert.AlertStatus.ACKNOWLEDGED, null, null);
        assertThat(acked.alertStatus()).isEqualTo(Alert.AlertStatus.ACKNOWLEDGED);
    }

    @Test
    void firstDeliveryReportIsKeptInServerClock() {
        // 8단계: 관리자 폰 수신 보고. 폰 시계가 서버보다 2초 빠르면(폰이 보낸 시각이 NOW+2s) 받은 시각도 2초 당겨 저장한다.
        Alert alert = openAlert(5L);
        given(alerts.findForUpdate(5L)).willReturn(Optional.of(alert));
        Instant phoneReceived = NOW.plusMillis(1_500);
        Instant phoneSent = NOW.plusMillis(2_000);

        var first = service.markDelivered(5L, phoneReceived, phoneSent);
        var second = service.markDelivered(5L, NOW.plusSeconds(30), NOW.plusSeconds(30));

        assertThat(first.first()).isTrue();
        assertThat(first.deliveredAt()).isEqualTo(NOW.minusMillis(500));
        // 두 번째 관리자의 보고는 남기지 않는다(처음 받은 시각으로 지연을 잰다).
        assertThat(second.first()).isFalse();
        assertThat(alert.getDeliveredAt()).isEqualTo(NOW.minusMillis(500));
        assertFails(HttpStatus.NOT_FOUND, () -> service.markDelivered(6L, NOW, NOW));
    }

    @Test
    void singleAlertForPushTapOr404() {
        // 8단계: 푸시 알림을 눌러 연 상세. 작업자 이름이 함께 온다.
        given(alerts.findById(5L)).willReturn(Optional.of(openAlert(5L)));

        assertThat(service.alert(5L).workerName()).isEqualTo("작업자1");
        assertFails(HttpStatus.NOT_FOUND, () -> service.alert(6L));
    }

    @Test
    void acknowledgeWithResultIsRejected() {
        // PR #46 리뷰 5: 확인에 처리 결과를 보내면 저장하지 않고 버리는 대신 400으로 알린다.
        given(alerts.findForUpdate(5L)).willReturn(Optional.of(openAlert(5L)));

        assertFails(HttpStatus.BAD_REQUEST, () -> service.updateAlert(9L, 5L, Alert.AlertStatus.ACKNOWLEDGED,
                Alert.ResolutionResult.FALSE_ALARM, null));
    }

    @Test
    void secondAcknowledgeChangesNothing() {
        // PR #46 리뷰 5: 다른 관리자가 다시 확인해도 확인자와 메모가 바뀌지 않는다(메모 작성자가 확인자와 어긋나지 않게).
        User manager2 = new User(8L, "M0002", "관리자2", "manager02", "hash", Role.MANAGER);
        given(users.findAllById(anyCollection())).willReturn(List.of(w1, manager, manager2));
        Alert alert = openAlert(5L);
        given(alerts.findForUpdate(5L)).willReturn(Optional.of(alert));

        service.updateAlert(9L, 5L, Alert.AlertStatus.ACKNOWLEDGED, null, "현장으로 이동");
        var again = service.updateAlert(8L, 5L, Alert.AlertStatus.ACKNOWLEDGED, null, "다른 메모");

        assertThat(again.acknowledgedByName()).isEqualTo("관리자");
        assertThat(again.resolutionNote()).isEqualTo("현장으로 이동");
    }

    @Test
    void hugePageIsBadRequestNotServerError() {
        // PR #46 리뷰 7: 오프셋이 int를 넘는 쪽 번호는 400.
        assertFails(HttpStatus.BAD_REQUEST, () -> service.shifts(null, null, null, null, 20_000_000, 200));
    }

    // ---- 9단계 SOS: 관리자 처리 때 작업자 폰에 알림, 작업자가 취소한 SOS ----

    /** 처리 전(OPEN) SOS 알림. */
    private Alert openSos(long id) {
        Alert alert = new Alert(1L, "00000000-0000-0000-0000-000000000002", ReasonCode.SOS, NOW, NOW);
        ReflectionTestUtils.setField(alert, "id", id);
        given(alerts.findForUpdate(id)).willReturn(Optional.of(alert));
        return alert;
    }

    @Test
    void sosAcknowledgeAndResolveTellTheWorkerOnceEach() {
        openSos(6L);

        service.updateAlert(9L, 6L, Alert.AlertStatus.ACKNOWLEDGED, null, null);
        // 이미 확인한 알림을 다시 확인하면 아무것도 바꾸지 않으므로 다시 보내지 않는다.
        service.updateAlert(8L, 6L, Alert.AlertStatus.ACKNOWLEDGED, null, null);
        service.updateAlert(9L, 6L, Alert.AlertStatus.RESOLVED, Alert.ResolutionResult.FALSE_ALARM, "잘못 누름 확인");

        verify(events, times(1)).publishEvent(new SosEvent(6L, SosEvent.Kind.ACKNOWLEDGED));
        verify(events, times(1)).publishEvent(new SosEvent(6L, SosEvent.Kind.RESOLVED));
    }

    @Test
    void nonSosAlertSendsNothingToWorker() {
        Alert alert = openAlert(5L);
        given(alerts.findForUpdate(5L)).willReturn(Optional.of(alert));

        service.updateAlert(9L, 5L, Alert.AlertStatus.RESOLVED, Alert.ResolutionResult.REST_CHECKED, "휴식 후 정상");

        verify(events, never()).publishEvent(any(SosEvent.class));
    }

    @Test
    void cancelledSosCannotBeHandledAndShowsCancelTime() {
        Alert sos = openSos(6L);
        sos.locate(new BigDecimal("35.159501"), new BigDecimal("126.852610"));
        sos.cancel(NOW);
        given(alerts.findById(6L)).willReturn(Optional.of(sos));

        assertFails(HttpStatus.CONFLICT, () -> service.updateAlert(9L, 6L, Alert.AlertStatus.ACKNOWLEDGED, null, null));
        var view = service.alert(6L);

        assertThat(view.alertStatus()).isEqualTo(Alert.AlertStatus.CANCELLED);
        assertThat(view.cancelledAt()).isEqualTo(NOW);
        assertThat(view.latitude()).isEqualByComparingTo("35.159501");
        assertThat(view.longitude()).isEqualByComparingTo("126.852610");
        verify(events, never()).publishEvent(any(SosEvent.class));
    }

    // ---- 11단계 생체 이상: 대응 완료하면 작업자 폰이 사유를 닫도록 알림(PR #83 리뷰 1) ----

    @Test
    void vitalAnomalyResolveTellsTheWorkerButAcknowledgeDoesNot() {
        Alert alert = new Alert(1L, "00000000-0000-0000-0000-000000000003", ReasonCode.VITAL_ANOMALY, NOW, NOW);
        ReflectionTestUtils.setField(alert, "id", 7L);
        given(alerts.findForUpdate(7L)).willReturn(Optional.of(alert));

        // '확인'은 관리자가 보고 있다는 뜻이라 작업자 경고를 닫지 않는다(SOS와 같음).
        service.updateAlert(9L, 7L, Alert.AlertStatus.ACKNOWLEDGED, null, null);
        verify(events, never()).publishEvent(any(SosEvent.class));

        service.updateAlert(9L, 7L, Alert.AlertStatus.RESOLVED, Alert.ResolutionResult.REST_CHECKED, "휴식 후 정상");
        verify(events, times(1)).publishEvent(new SosEvent(7L, SosEvent.Kind.RESOLVED));
    }
}

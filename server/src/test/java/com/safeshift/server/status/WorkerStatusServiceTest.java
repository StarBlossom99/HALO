package com.safeshift.server.status;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.safeshift.server.common.ApiException;
import com.safeshift.server.status.WorkerStatus.Status;
import com.safeshift.server.user.MeService;
import com.safeshift.server.user.Role;
import com.safeshift.server.user.User;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/** 상태 보고의 순서·중복 처리, 알림 생성과 재알림 억제, 근무 시작 동의 검사를 저장소 없이 검사한다. */
class WorkerStatusServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-10T03:00:00Z");
    private static final Instant T1 = NOW.minusSeconds(60);
    private static final Instant T2 = NOW.minusSeconds(30);

    private final WorkerStatusRepository statuses = mock(WorkerStatusRepository.class);
    private final AlertRepository alerts = mock(AlertRepository.class);
    private final MeService meService = mock(MeService.class);
    private final User user = new User(7L, "E7", "시험", "tester", "hash", Role.WORKER);
    private WorkerStatus row;
    private WorkerStatusService service;

    @BeforeEach
    void setUp() {
        row = new WorkerStatus(7L);
        given(statuses.findForUpdate(7L)).willReturn(Optional.of(row));
        given(meService.find(7L)).willReturn(user);
        service = new WorkerStatusService(statuses, alerts, meService, Clock.fixed(NOW, ZoneOffset.UTC));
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

    @Test
    void newReasonBecomesWarningAndCreatesAnAlert() {
        var result = service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST"), T1, id(1));

        assertThat(result.applied()).isTrue();
        assertThat(result.alerted()).containsExactly(ReasonCode.OFF_WRIST);
        assertThat(row.getStatus()).isEqualTo(Status.WARNING);
        verify(alerts).save(any(Alert.class));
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
    }

    @Test
    void sameReasonWithinFiveMinutesIsNotAlertedAgainExceptUrgent() {
        given(alerts.existsByUserIdAndReasonCodeAndReceivedAtAfter(eq(7L), any(), eq(NOW.minusSeconds(300))))
                .willReturn(true);

        var result = service.reportStatus(7L, Status.WARNING, List.of("OFF_WRIST", "SOS"), T1, id(1));

        assertThat(result.alerted()).containsExactly(ReasonCode.SOS);
        assertThat(row.openReasons()).containsExactly(ReasonCode.OFF_WRIST, ReasonCode.SOS);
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
        assertFails(HttpStatus.FORBIDDEN, () -> service.reportPhase(7L, WorkPhase.WORKING, T1, id(1)));
        assertThat(service.reportPhase(7L, WorkPhase.OFF_WORK, T1, id(2))).isTrue();

        user.agreeConsent(T1);
        assertThat(service.reportPhase(7L, WorkPhase.WORKING, T2, id(3))).isTrue();
        assertThat(row.getPhase()).isEqualTo(WorkPhase.WORKING);
        assertThat(service.reportPhase(7L, WorkPhase.BREAK, T1, id(4))).isFalse();
    }

    @Test
    void missingRowIsCreatedAndHeartbeatUsesServerTime() {
        given(statuses.findForUpdate(7L)).willReturn(Optional.empty());
        given(statuses.saveAndFlush(any(WorkerStatus.class))).willAnswer(call -> call.getArgument(0));

        service.heartbeat(7L, true);

        verify(statuses).saveAndFlush(any(WorkerStatus.class));
    }
}

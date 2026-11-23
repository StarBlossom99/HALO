package com.safeshift.server.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.safeshift.server.status.Alert;
import com.safeshift.server.status.AlertRepository;
import com.safeshift.server.status.ReasonCode;
import com.safeshift.server.status.SosEvent;
import com.safeshift.server.user.Role;
import com.safeshift.server.user.User;
import com.safeshift.server.user.UserRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * SOS 처리 푸시(9단계)를 검사한다. 확인·해제는 그 작업자 폰에만, 취소는 모든 관리자에게 가야 한다.
 * 해제가 다른 폰으로 가면 SOS가 닫히지 않고, 취소가 관리자에게 안 가면 관리자가 잘못 누른 SOS에 출동한다.
 */
class SosPushServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-12T05:00:00Z");
    private static final String EVENT_ID = "00000000-0000-0000-0000-000000000001";

    private final AlertRepository alerts = mock(AlertRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final AlertPushServiceTest.FakeGateway gateway = new AlertPushServiceTest.FakeGateway();
    private final User worker = new User(7L, "W0007", "작업자7", "worker07", "h", Role.WORKER);
    private Alert sos;
    private SosPushService service;

    /** FCM 토큰이 있는 관리자. */
    private static User manager(long id, String token) {
        User user = new User(id, "M000" + id, "관리자" + id, "manager0" + id, "hash", Role.MANAGER);
        user.updateFcmToken(token);
        return user;
    }

    @BeforeEach
    void setUp() {
        sos = new Alert(7L, EVENT_ID, ReasonCode.SOS, NOW.minusSeconds(60), NOW.minusSeconds(60));
        ReflectionTestUtils.setField(sos, "id", 40L);
        given(alerts.findById(40L)).willReturn(Optional.of(sos));
        worker.updateFcmToken("tok-worker");
        given(users.findById(7L)).willReturn(Optional.of(worker));
        given(users.findByRoleAndFcmTokenIsNotNull(Role.MANAGER))
                .willReturn(List.of(manager(1L, "tok-a"), manager(2L, "tok-b")));
        service = new SosPushService(alerts, users, Optional.of(gateway), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void acknowledgeAndResolveGoToTheWorkerWithEventIdAndHandledToEveryManager() {
        service.push(new SosEvent(40L, SosEvent.Kind.ACKNOWLEDGED));
        assertThat(gateway.datas.get(0)).containsEntry("type", "SOS_ACKNOWLEDGED");

        int sent = service.push(new SosEvent(40L, SosEvent.Kind.RESOLVED));

        // 작업자 1 + 관리자 2.
        assertThat(sent).isEqualTo(3);
        assertThat(gateway.calls).containsExactly(
                List.of("tok-worker"), List.of("tok-a", "tok-b"), List.of("tok-worker"), List.of("tok-a", "tok-b"));
        // 폰은 clientEventId로 자기가 연 SOS인지 맞춰 보고 닫는다.
        assertThat(gateway.datas.get(2)).containsEntry("type", "SOS_RESOLVED").containsEntry("alertId", "40")
                .containsEntry("clientEventId", EVENT_ID).containsEntry("sentAt", NOW.toString());
        // SOS 2차: 관리자 폰은 이 SOS의 알람과 관리자 워치를 멈춘다(다른 관리자가 처리한 경우).
        assertThat(gateway.datas.get(1)).containsEntry("type", "SOS_HANDLED").containsEntry("alertId", "40")
                .containsEntry("alertStatus", "ACKNOWLEDGED");
        assertThat(gateway.datas.get(3)).containsEntry("type", "SOS_HANDLED").containsEntry("alertStatus", "RESOLVED")
                .containsEntry("sentAt", NOW.toString());
    }

    @Test
    void cancelGoesToEveryManagerAsNonUrgent() {
        sos.cancel(NOW);

        int sent = service.push(new SosEvent(40L, SosEvent.Kind.CANCELLED));

        assertThat(sent).isEqualTo(2);
        assertThat(gateway.calls).containsExactly(List.of("tok-a", "tok-b"));
        assertThat(gateway.lastData).containsEntry("type", "SOS_CANCELLED").containsEntry("alertId", "40")
                .containsEntry("workerName", "작업자7").containsEntry("reasonCode", "SOS")
                .containsEntry("urgent", "false").containsEntry("message", SosPushService.CANCELLED_MESSAGE)
                .containsEntry("cancelledAt", NOW.toString());
    }

    @Test
    void workerWithoutTokenStillTellsManagersAndNonSosAlertSendsNothing() {
        worker.updateFcmToken(null);
        // 작업자 폰에는 못 보내도 관리자 폰의 알람은 멈추게 한다.
        assertThat(service.push(new SosEvent(40L, SosEvent.Kind.RESOLVED))).isEqualTo(2);
        assertThat(gateway.calls).containsExactly(List.of("tok-a", "tok-b"));
        assertThat(gateway.lastData).containsEntry("type", "SOS_HANDLED");
        gateway.calls.clear();

        Alert battery = new Alert(7L, EVENT_ID, ReasonCode.LOW_BATTERY, NOW, NOW);
        ReflectionTestUtils.setField(battery, "id", 41L);
        given(alerts.findById(41L)).willReturn(Optional.of(battery));
        assertThat(service.push(new SosEvent(41L, SosEvent.Kind.ACKNOWLEDGED))).isZero();
        assertThat(gateway.calls).isEmpty();
    }

    @Test
    void unregisteredWorkerTokenIsCleared() {
        // 관리자가 없으면 작업자 푸시만 나간다.
        given(users.findByRoleAndFcmTokenIsNotNull(Role.MANAGER)).willReturn(List.of());
        gateway.results = List.of(new PushGateway.SendResult(false, true, "UNREGISTERED"));

        int sent = service.push(new SosEvent(40L, SosEvent.Kind.RESOLVED));

        assertThat(sent).isZero();
        verify(users).clearFcmTokens(List.of("tok-worker"));
    }

    @Test
    void vitalAnomalyResolveGoesToTheWorkerAsVitalResolved() {
        Alert vital = new Alert(7L, EVENT_ID, ReasonCode.VITAL_ANOMALY, NOW, NOW);
        ReflectionTestUtils.setField(vital, "id", 42L);
        given(alerts.findById(42L)).willReturn(Optional.of(vital));

        // 확인은 보내지 않는다(관리자 처리 이벤트도 대응 완료만 나오지만, 보내는 쪽에서도 한 번 더 막는다).
        assertThat(service.push(new SosEvent(42L, SosEvent.Kind.ACKNOWLEDGED))).isZero();
        int sent = service.push(new SosEvent(42L, SosEvent.Kind.RESOLVED));

        assertThat(sent).isEqualTo(1);
        assertThat(gateway.calls).containsExactly(List.of("tok-worker"));
        assertThat(gateway.lastData).containsEntry("type", "VITAL_RESOLVED").containsEntry("alertId", "42")
                .containsEntry("clientEventId", EVENT_ID);
    }
}

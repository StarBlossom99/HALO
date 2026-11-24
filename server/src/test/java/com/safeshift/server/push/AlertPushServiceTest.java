package com.safeshift.server.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.safeshift.server.status.Alert;
import com.safeshift.server.status.AlertRepository;
import com.safeshift.server.status.ReasonCode;
import com.safeshift.server.user.Role;
import com.safeshift.server.user.User;
import com.safeshift.server.user.UserRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 알림 푸시(8단계): 누구에게 보내는지, 발송 시각, 등록이 풀린 토큰 정리, 같은 알림 두 번 보내지 않기, 키가 없을 때를 검사한다.
 * 잘못 보내면 관리자가 위험을 늦게 알거나(안 보냄), 같은 알림이 두 번 울린다(완료 기준 "같은 알림이 두 번 울리지 않는다").
 */
class AlertPushServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-11T09:00:00Z");
    private static final Instant RECEIVED = NOW.minusMillis(150);

    private final AlertRepository alerts = mock(AlertRepository.class);
    private final UserRepository users = mock(UserRepository.class);
    private final FakeGateway gateway = new FakeGateway();
    private Alert alert;

    /** 보낸 내용을 기억하고, 정해 둔 결과를 돌려주는 가짜 통로. */
    static class FakeGateway implements PushGateway {
        final List<List<String>> calls = new ArrayList<>();
        // 호출마다 보낸 데이터(SOS 2차: 한 사건에 작업자·관리자 푸시가 따로 나가는 것을 보려고).
        final List<Map<String, String>> datas = new ArrayList<>();
        Map<String, String> lastData;
        List<SendResult> results;

        @Override
        public List<SendResult> send(List<String> tokens, Map<String, String> data) {
            calls.add(tokens);
            datas.add(data);
            lastData = data;
            return results != null ? results
                    : tokens.stream().map(t -> new SendResult(true, false, null)).toList();
        }
    }

    /** FCM 토큰이 있는 관리자. */
    private static User manager(long id, String token) {
        User user = new User(id, "M000" + id, "관리자" + id, "manager0" + id, "hash", Role.MANAGER);
        user.updateFcmToken(token);
        return user;
    }

    @BeforeEach
    void setUp() {
        alert = new Alert(7L, "00000000-0000-0000-0000-000000000001", ReasonCode.OFF_WRIST, RECEIVED, RECEIVED);
        ReflectionTestUtils.setField(alert, "id", 31L);
        given(alerts.findById(31L)).willReturn(Optional.of(alert));
        given(users.findById(7L)).willReturn(Optional.of(new User(7L, "W0007", "작업자7", "worker07", "h", Role.WORKER)));
        given(users.findByRoleAndFcmTokenIsNotNull(Role.MANAGER))
                .willReturn(List.of(manager(1L, "tok-a"), manager(2L, "tok-b")));
    }

    private AlertPushService service(Optional<PushGateway> withGateway) {
        return new AlertPushService(alerts, users, withGateway, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void sendsToEveryManagerTokenAndRecordsSentAt() {
        int sent = service(Optional.of(gateway)).push(31L);

        assertThat(sent).isEqualTo(2);
        assertThat(gateway.calls).containsExactly(List.of("tok-a", "tok-b"));
        assertThat(alert.getSentAt()).isEqualTo(NOW);
        // 폰이 알림을 띄우고 상세로 갈 수 있게 필요한 값만 담는다. 생체 신호는 없다.
        assertThat(gateway.lastData).containsEntry("type", "ALERT").containsEntry("alertId", "31")
                .containsEntry("reasonCode", "OFF_WRIST").containsEntry("urgent", "false")
                .containsEntry("workerName", "작업자7").containsEntry("sentAt", NOW.toString());
    }

    @Test
    void alreadySentAlertIsNotSentAgain() {
        // 같은 알림이 두 번 울리지 않게(8단계 완료 기준) 이미 보낸 알림은 건너뛴다.
        AlertPushService service = service(Optional.of(gateway));
        service.push(31L);
        int second = service.push(31L);

        assertThat(second).isZero();
        assertThat(gateway.calls).hasSize(1);
    }

    @Test
    void invalidTokensAreClearedButFailuresAreNot() {
        gateway.results = List.of(new PushGateway.SendResult(false, true, "UNREGISTERED"),
                new PushGateway.SendResult(false, false, "UNAVAILABLE"));

        int sent = service(Optional.of(gateway)).push(31L);

        assertThat(sent).isZero();
        // 등록이 풀린 토큰만 지운다. 일시적인 실패는 토큰을 남긴다.
        verify(users).clearFcmTokens(List.of("tok-a"));
        // 아무에게도 보내지 못했으면 sent_at을 비워 둔다(PR #61 리뷰 2).
        assertThat(alert.getSentAt()).isNull();
    }

    @Test
    void withoutKeyOrTokensNothingIsSent() {
        assertThat(service(Optional.empty()).push(31L)).isZero();
        assertThat(alert.getSentAt()).isNull();

        given(users.findByRoleAndFcmTokenIsNotNull(Role.MANAGER)).willReturn(List.of());
        assertThat(service(Optional.of(gateway)).push(31L)).isZero();
        assertThat(gateway.calls).isEmpty();
        assertThat(alert.getSentAt()).isNull();
        verify(users, never()).clearFcmTokens(anyCollection());
    }

    @Test
    void sosIsMarkedUrgent() {
        // 폰은 urgent로 긴급 채널(다른 진동)을 고른다. SOS만 긴급이다.
        Alert sos = new Alert(7L, "00000000-0000-0000-0000-000000000002", ReasonCode.SOS, RECEIVED, RECEIVED);
        ReflectionTestUtils.setField(sos, "id", 32L);
        given(alerts.findById(32L)).willReturn(Optional.of(sos));

        service(Optional.of(gateway)).push(32L);

        assertThat(gateway.lastData).containsEntry("urgent", "true").containsEntry("reasonCode", "SOS");
        verify(alerts, never()).save(any());
    }

    // ---- 14단계 미확인 재알림: 같은 알림에 repeat 회차를 실어 다시 보낸다 ----

    @Test
    void repushCarriesRepeatAndKeepsFirstSentAt() {
        AlertPushService service = new AlertPushService(alerts, users, Optional.of(gateway), Clock.fixed(NOW, ZoneOffset.UTC));
        service.push(31L);
        Instant firstSent = alert.getSentAt();
        assertThat(gateway.lastData).doesNotContainKey("repeat");

        int sent = service.send(31L, 2);

        assertThat(sent).isEqualTo(2);
        assertThat(gateway.lastData).containsEntry("repeat", "2").containsEntry("alertId", "31");
        assertThat(alert.getSentAt()).isEqualTo(firstSent);
    }

    @Test
    void repushIsDroppedIfAcknowledgedBeforeSending() {
        AlertPushService service = new AlertPushService(alerts, users, Optional.of(gateway), Clock.fixed(NOW, ZoneOffset.UTC));
        alert.acknowledge(9L, NOW);

        assertThat(service.send(31L, 1)).isZero();
        assertThat(gateway.calls).isEmpty();
    }
}

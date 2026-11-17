package com.safeshift.server.push;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.safeshift.server.status.Alert;
import com.safeshift.server.status.AlertRepository;
import com.safeshift.server.status.ReasonCode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 미확인 재알림(14단계, 2026-11-17 팀 결정)을 검사한다. 아무도 확인하지 않은 SOS·생체 이상만, 3분마다, 최대 3번이어야 한다.
 * 확인한 알림을 다시 울리거나 배터리·미착용까지 반복하면 관리자 폰이 너무 자주 울린다.
 */
class AlertRepushServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-17T03:00:00Z");

    private final AlertRepository alerts = mock(AlertRepository.class);
    private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
    private AlertRepushService service;
    private Alert vital;

    /** [reason] 알림을 [sentAgo] 전에 처음 보낸 상태로 만들고 잠금 읽기에 돌려준다. */
    private Alert sentAlert(long id, ReasonCode reason, Duration sentAgo) {
        Alert alert = new Alert(7L, "00000000-0000-0000-0000-00000000000" + id, reason, NOW.minusSeconds(900), NOW.minusSeconds(900));
        ReflectionTestUtils.setField(alert, "id", id);
        alert.markSent(NOW.minus(sentAgo));
        given(alerts.findForUpdate(id)).willReturn(Optional.of(alert));
        return alert;
    }

    @BeforeEach
    void setUp() {
        service = new AlertRepushService(alerts, events, Clock.fixed(NOW, ZoneOffset.UTC));
        vital = sentAlert(1L, ReasonCode.VITAL_ANOMALY, Duration.ofMinutes(3));
    }

    @Test
    void openVitalAnomalyIsRepushedEveryThreeMinutesUpToThreeTimes() {
        assertThat(service.repushIfDue(1L)).isEqualTo(1);
        verify(events).publishEvent(new AlertRepushEvent(1L, 1));
        // 방금 다시 보냈으므로 3분이 지나기 전에는 보내지 않는다.
        assertThat(service.repushIfDue(1L)).isZero();

        ReflectionTestUtils.setField(vital, "lastPushedAt", NOW.minus(Duration.ofMinutes(3)));
        assertThat(service.repushIfDue(1L)).isEqualTo(2);
        ReflectionTestUtils.setField(vital, "lastPushedAt", NOW.minus(Duration.ofMinutes(3)));
        assertThat(service.repushIfDue(1L)).isEqualTo(3);
        // 세 번 보냈으면 멈춘다.
        ReflectionTestUtils.setField(vital, "lastPushedAt", NOW.minus(Duration.ofMinutes(30)));
        assertThat(service.repushIfDue(1L)).isZero();
        assertThat(vital.getRepushCount()).isEqualTo(3);
    }

    @Test
    void alertsFirstSentOverFifteenMinutesAgoAreNotRepushed() {
        // 배포 순간 오래된 미확인 알림이 다시 울리지 않게(2026-11-17 로컬 시험에서 85분 전 알림이 울림).
        Alert old = sentAlert(5L, ReasonCode.SOS, Duration.ofMinutes(15));
        assertThat(service.repushIfDue(5L)).isZero();
        assertThat(old.getRepushCount()).isZero();
        sentAlert(6L, ReasonCode.SOS, Duration.ofMinutes(14));
        assertThat(service.repushIfDue(6L)).isEqualTo(1);
    }

    @Test
    void notYetThreeMinutesSinceFirstSendIsNotRepushed() {
        Alert recent = sentAlert(2L, ReasonCode.SOS, Duration.ofSeconds(179));
        assertThat(service.repushIfDue(2L)).isZero();
        assertThat(recent.getRepushCount()).isZero();
    }

    @Test
    void acknowledgedOrOtherReasonsOrNeverSentAreNotRepushed() {
        // 관리자가 확인했으면 멈춘다(대응 완료·작업자 취소도 OPEN이 아니라 같다).
        vital.acknowledge(9L, NOW);
        assertThat(service.repushIfDue(1L)).isZero();
        // 배터리·미착용·연결 끊김은 다시 보내지 않는다.
        sentAlert(3L, ReasonCode.OFF_WRIST, Duration.ofMinutes(10));
        assertThat(service.repushIfDue(3L)).isZero();
        // 한 번도 보내지 못한 알림(관리자 토큰 없음)은 다시 보낼 것이 없다.
        Alert unsent = new Alert(7L, "00000000-0000-0000-0000-000000000004", ReasonCode.SOS, NOW, NOW);
        ReflectionTestUtils.setField(unsent, "id", 4L);
        given(alerts.findForUpdate(4L)).willReturn(Optional.of(unsent));
        assertThat(service.repushIfDue(4L)).isZero();
        verify(events, never()).publishEvent(any(AlertRepushEvent.class));
    }
}

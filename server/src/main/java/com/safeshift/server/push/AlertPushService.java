package com.safeshift.server.push;

import com.safeshift.server.status.Alert;
import com.safeshift.server.status.AlertCreatedEvent;
import com.safeshift.server.status.AlertRepository;
import com.safeshift.server.user.Role;
import com.safeshift.server.user.User;
import com.safeshift.server.user.UserRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 새 알림을 모든 관리자 폰에 FCM으로 보낸다(8단계, docs/step-plan.md 8단계).
 *
 * 작업자 상태 보고가 커밋된 뒤([TransactionPhase.AFTER_COMMIT]) 별도 스레드([Async])에서 보낸다. FCM이 느리거나 실패해도
 * 작업자 보고는 이미 끝났고, 알림 기록도 남아 관리자는 앱의 알림 목록에서 볼 수 있다.
 * 알림은 구역과 상관없이 모든 관리자에게 간다(2026-11-10). 한 토큰이라도 보내면 보내기 직전 서버 시각을 `alerts.sent_at`에
 * 남기고, 등록이 풀린 토큰은 지운다. 같은 알림을 두 번 보내지 않도록 이미 보낸 알림(sent_at이 있음)은 건너뛴다.
 */
@Service
public class AlertPushService {

    private static final Logger log = LoggerFactory.getLogger(AlertPushService.class);

    /** 데이터 메시지의 종류 값. 폰 `SafeShiftMessagingService`가 이 값으로 처리를 나눈다(9단계 SOS 해제는 다른 값). */
    public static final String TYPE_ALERT = "ALERT";

    private final AlertRepository alerts;
    private final UserRepository users;
    private final Optional<PushGateway> gateway;
    private final Clock clock;

    @Autowired
    public AlertPushService(AlertRepository alerts, UserRepository users, Optional<PushGateway> gateway) {
        this(alerts, users, gateway, Clock.systemUTC());
    }

    /** 테스트에서 서버 시각을 고정할 때 쓴다. */
    AlertPushService(AlertRepository alerts, UserRepository users, Optional<PushGateway> gateway, Clock clock) {
        this.alerts = alerts;
        this.users = users;
        this.gateway = gateway;
        this.clock = clock;
    }

    /** 알림이 저장된 보고가 커밋되면 받는다. 새 트랜잭션에서 발송 시각과 지울 토큰을 저장한다. */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onAlertCreated(AlertCreatedEvent event) {
        try {
            push(event.alertId());
        } catch (RuntimeException e) {
            // 별도 스레드라 예외가 호출자에게 가지 않는다. 로그로 남기고 알림 기록은 그대로 둔다.
            log.warn("알림 {} 푸시 실패", event.alertId(), e);
        }
    }

    /** 알림 [alertId]를 모든 관리자 토큰에 보낸다. 보낸 토큰 수를 돌려준다(테스트·로그용). */
    int push(Long alertId) {
        if (alertId == null) {
            return 0;
        }
        Alert alert = alerts.findById(alertId).orElse(null);
        if (alert == null || alert.getSentAt() != null) {
            return 0;
        }
        if (gateway.isEmpty()) {
            log.info("FCM 키가 없어 알림 {}을 보내지 않습니다(FIREBASE_CREDENTIALS)", alertId);
            return 0;
        }
        // 한 폰에서 계정을 바꿔도 토큰은 한 계정에만 남지만(등록 때 정리), 혹시 겹치면 한 번만 보낸다.
        List<String> tokens = users.findByRoleAndFcmTokenIsNotNull(Role.MANAGER).stream()
                .map(User::getFcmToken).distinct().toList();
        if (tokens.isEmpty()) {
            log.info("FCM 토큰이 있는 관리자가 없어 알림 {}을 보내지 않습니다", alertId);
            return 0;
        }
        String workerName = users.findById(alert.getUserId()).map(User::getName).orElse("");
        // 보내기 직전 시각. 한 토큰이라도 보냈을 때만 sent_at에 남긴다(전부 실패하면 비워 둬 지연 분석에서 보낸 것처럼
        // 보이지 않게, PR #61 리뷰 2). 메시지에는 넣어 폰이 구간을 나눠 볼 수 있게 한다.
        Instant sentAt = clock.instant();
        List<PushGateway.SendResult> results = gateway.get().send(tokens, payload(alert, workerName, sentAt));

        List<String> invalid = new ArrayList<>();
        int sent = 0;
        for (int i = 0; i < results.size(); i++) {
            PushGateway.SendResult result = results.get(i);
            if (result.success()) {
                sent++;
            } else {
                log.warn("알림 {} 토큰 {}번 발송 실패: {}", alertId, i, result.error());
                if (result.tokenInvalid()) {
                    invalid.add(tokens.get(i));
                }
            }
        }
        if (sent > 0) {
            alert.markSent(sentAt);
        } else {
            log.warn("알림 {}을 어느 관리자에게도 보내지 못했습니다(sent_at 비움)", alertId);
        }
        if (!invalid.isEmpty()) {
            users.clearFcmTokens(invalid);
        }
        log.info("알림 {}({}) 푸시: 관리자 토큰 {}개 중 {}개 보냄", alertId, alert.getReasonCode(), tokens.size(), sent);
        return sent;
    }

    /**
     * 데이터 메시지 내용. 값은 모두 문자열이다(FCM 데이터 메시지 규칙). 키는 폰 `SafeShiftMessagingService`와 같아야 한다.
     * 생체 신호는 넣지 않는다(서버에도 없다). sentAt은 폰이 지연을 나눠 볼 때 쓴다.
     */
    static Map<String, String> payload(Alert alert, String workerName, Instant sentAt) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("type", TYPE_ALERT);
        data.put("alertId", String.valueOf(alert.getId()));
        data.put("userId", String.valueOf(alert.getUserId()));
        data.put("workerName", workerName);
        data.put("reasonCode", alert.getReasonCode().name());
        data.put("message", alert.getMessage() == null ? "" : alert.getMessage());
        data.put("urgent", String.valueOf(alert.getReasonCode().urgent()));
        data.put("receivedAt", alert.getReceivedAt().toString());
        data.put("sentAt", sentAt.toString());
        return data;
    }
}

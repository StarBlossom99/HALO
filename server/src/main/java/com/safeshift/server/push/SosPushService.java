package com.safeshift.server.push;

import com.safeshift.server.status.Alert;
import com.safeshift.server.status.AlertRepository;
import com.safeshift.server.status.ReasonCode;
import com.safeshift.server.status.SosEvent;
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
 * SOS 처리 상태가 바뀌면 FCM을 보낸다(9단계, docs/step-plan.md 9단계 설계).
 *
 * - 관리자가 확인함(ACKNOWLEDGED) → 그 작업자 폰에 `SOS_ACKNOWLEDGED`. 작업자 화면이 '관리자 확인'으로 바뀐다
 * - 관리자가 대응 완료함(RESOLVED) → 그 작업자 폰에 `SOS_RESOLVED`. 폰이 SOS 사유를 닫아 서버에 보고한다
 * - 작업자가 취소함(CANCELLED) → 모든 관리자 폰에 `SOS_CANCELLED`. 관리자 폰이 '작업자가 취소함'을 띄운다
 * - (11단계) 관리자가 생체 이상을 대응 완료함 → 그 작업자 폰에 `VITAL_RESOLVED`. 폰이 VITAL_ANOMALY 사유를 닫는다
 * - (SOS 2차, PR #139 리뷰) 관리자가 SOS를 확인·대응 완료함 → 위 작업자 푸시와 함께 모든 관리자 폰에 `SOS_HANDLED`.
 *   관리자 폰이 그 SOS의 알람과 관리자 워치를 멈춘다(다른 관리자가 처리했는데 이 관리자가 앱을 열지 않아도). 화면에 띄우지 않는다
 *
 * [AlertPushService]처럼 바꾼 트랜잭션이 커밋된 뒤 별도 스레드에서 보낸다. 작업자 폰이 FCM을 놓쳐도 하트비트 응답의 SOS
 * 상태로 1분 안에 따라잡으므로 다시 보내지 않는다. 등록이 풀린 토큰은 지운다.
 */
@Service
public class SosPushService {

    private static final Logger log = LoggerFactory.getLogger(SosPushService.class);

    /** 데이터 메시지의 종류 값. 폰 `SafeShiftMessagingService`가 이 값으로 처리를 나눈다. */
    public static final String TYPE_ACKNOWLEDGED = "SOS_ACKNOWLEDGED";
    public static final String TYPE_RESOLVED = "SOS_RESOLVED";
    public static final String TYPE_CANCELLED = "SOS_CANCELLED";
    public static final String TYPE_VITAL_RESOLVED = "VITAL_RESOLVED";
    public static final String TYPE_HANDLED = "SOS_HANDLED";

    // 관리자 폰에 띄울 취소 문구.
    static final String CANCELLED_MESSAGE = "작업자가 SOS를 취소함";

    private final AlertRepository alerts;
    private final UserRepository users;
    private final Optional<PushGateway> gateway;
    private final Clock clock;

    @Autowired
    public SosPushService(AlertRepository alerts, UserRepository users, Optional<PushGateway> gateway) {
        this(alerts, users, gateway, Clock.systemUTC());
    }

    /** 테스트에서 서버 시각을 고정할 때 쓴다. */
    SosPushService(AlertRepository alerts, UserRepository users, Optional<PushGateway> gateway, Clock clock) {
        this.alerts = alerts;
        this.users = users;
        this.gateway = gateway;
        this.clock = clock;
    }

    /** SOS 처리가 커밋되면 받는다. 지울 토큰을 새 트랜잭션에서 저장한다. */
    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void onSosEvent(SosEvent event) {
        try {
            push(event);
        } catch (RuntimeException e) {
            // 별도 스레드라 예외가 호출자에게 가지 않는다. 로그로 남기고 처리 기록은 그대로 둔다.
            log.warn("SOS {} {} 푸시 실패", event.alertId(), event.kind(), e);
        }
    }

    /** [event]를 보낼 폰에 보낸다. 보낸 토큰 수(작업자·관리자 합계)를 돌려준다(테스트·로그용). */
    int push(SosEvent event) {
        Alert alert = event.alertId() == null ? null : alerts.findById(event.alertId()).orElse(null);
        if (alert == null || !sends(alert.getReasonCode(), event.kind())) {
            return 0;
        }
        if (gateway.isEmpty()) {
            log.info("FCM 키가 없어 SOS {} {}을 보내지 않습니다(FIREBASE_CREDENTIALS)", alert.getId(), event.kind());
            return 0;
        }
        User worker = users.findById(alert.getUserId()).orElse(null);
        Instant sentAt = clock.instant();
        if (event.kind() == SosEvent.Kind.CANCELLED) {
            String workerName = worker == null ? "" : worker.getName();
            return send(alert, event.kind(), managerTokens(), cancelledPayload(alert, workerName, sentAt));
        }
        List<String> workerTokens = worker == null || worker.getFcmToken() == null ? List.of() : List.of(worker.getFcmToken());
        int sent = send(alert, event.kind(), workerTokens, workerPayload(alert, event.kind(), sentAt));
        if (alert.getReasonCode() == ReasonCode.SOS) {
            // SOS 2차: 다른 관리자 폰에서 울리던 SOS 알람과 관리자 워치를 멈추게 모든 관리자 폰에도 알린다.
            sent += send(alert, event.kind(), managerTokens(), handledPayload(alert, event.kind(), sentAt));
        }
        return sent;
    }

    /** FCM 토큰이 있는 관리자 폰. 한 폰에서 계정을 바꿔도 토큰은 한 계정에만 남지만, 혹시 겹치면 한 번만 보낸다. */
    private List<String> managerTokens() {
        return users.findByRoleAndFcmTokenIsNotNull(Role.MANAGER).stream().map(User::getFcmToken).distinct().toList();
    }

    /** [data]를 [tokens]에 보내고 보낸 수를 돌려준다. 등록이 풀린 토큰은 지운다. */
    private int send(Alert alert, SosEvent.Kind kind, List<String> tokens, Map<String, String> data) {
        if (tokens.isEmpty()) {
            log.info("보낼 FCM 토큰이 없어 SOS {} {} {}을 보내지 않습니다", alert.getId(), kind, data.get("type"));
            return 0;
        }
        List<PushGateway.SendResult> results = gateway.get().send(tokens, data);
        List<String> invalid = new ArrayList<>();
        int sent = 0;
        for (int i = 0; i < results.size(); i++) {
            PushGateway.SendResult result = results.get(i);
            if (result.success()) {
                sent++;
            } else {
                log.warn("SOS {} {} 토큰 {}번 발송 실패: {}", alert.getId(), kind, i, result.error());
                if (result.tokenInvalid()) {
                    invalid.add(tokens.get(i));
                }
            }
        }
        if (!invalid.isEmpty()) {
            users.clearFcmTokens(invalid);
        }
        log.info("SOS {} {} {} 푸시: 토큰 {}개 중 {}개 보냄", alert.getId(), kind, data.get("type"), tokens.size(), sent);
        return sent;
    }

    /**
     * 관리자 폰으로 가는 'SOS를 누가 확인·대응 완료함' 메시지(SOS 2차). 관리자 폰은 알림 번호로 울리던 SOS 알람과 관리자 워치를
     * 멈춘다. 화면에 새 알림을 띄우지 않으므로 알림 번호·종류·시각만 담는다.
     */
    static Map<String, String> handledPayload(Alert alert, SosEvent.Kind kind, Instant sentAt) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("type", TYPE_HANDLED);
        data.put("alertId", String.valueOf(alert.getId()));
        data.put("alertStatus", kind.name());
        data.put("sentAt", sentAt.toString());
        return data;
    }

    /** 보낼 사유·종류인지. SOS는 모두, 생체 이상은 대응 완료만 보낸다(11단계). */
    static boolean sends(ReasonCode reason, SosEvent.Kind kind) {
        return reason == ReasonCode.SOS || (reason == ReasonCode.VITAL_ANOMALY && kind == SosEvent.Kind.RESOLVED);
    }

    /**
     * 작업자 폰으로 가는 확인·해제 메시지. 폰은 clientEventId로 자기가 연 SOS인지 맞춰 본다(같은 작업자가 SOS를 다시 눌렀을
     * 때 앞 SOS의 해제가 새 SOS를 닫지 않게). 값은 모두 문자열이다(FCM 데이터 메시지 규칙).
     */
    static Map<String, String> workerPayload(Alert alert, SosEvent.Kind kind, Instant sentAt) {
        Map<String, String> data = new LinkedHashMap<>();
        if (alert.getReasonCode() == ReasonCode.VITAL_ANOMALY) {
            // 생체 이상 대응 완료(11단계). 폰은 clientEventId로 자기가 보낸 알림인지 맞춰 보고 사유를 닫는다.
            data.put("type", TYPE_VITAL_RESOLVED);
        } else {
            data.put("type", kind == SosEvent.Kind.RESOLVED ? TYPE_RESOLVED : TYPE_ACKNOWLEDGED);
        }
        data.put("alertId", String.valueOf(alert.getId()));
        data.put("clientEventId", alert.getClientEventId());
        data.put("sentAt", sentAt.toString());
        return data;
    }

    /**
     * 관리자 폰으로 가는 취소 메시지. 키는 일반 알림(`AlertPushService.payload`)과 같게 두어 폰이 같은 알림 번호의 SOS 알림을
     * 이 문구로 바꿔 띄울 수 있게 한다. 취소는 긴급이 아니므로 urgent는 거짓이다.
     */
    static Map<String, String> cancelledPayload(Alert alert, String workerName, Instant sentAt) {
        Map<String, String> data = new LinkedHashMap<>();
        data.put("type", TYPE_CANCELLED);
        data.put("alertId", String.valueOf(alert.getId()));
        data.put("userId", String.valueOf(alert.getUserId()));
        data.put("workerName", workerName);
        data.put("reasonCode", alert.getReasonCode().name());
        data.put("message", CANCELLED_MESSAGE);
        data.put("urgent", "false");
        data.put("receivedAt", alert.getReceivedAt().toString());
        data.put("cancelledAt", alert.getCancelledAt() == null ? "" : alert.getCancelledAt().toString());
        data.put("sentAt", sentAt.toString());
        return data;
    }
}

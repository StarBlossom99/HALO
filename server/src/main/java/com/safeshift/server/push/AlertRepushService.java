package com.safeshift.server.push;

import com.safeshift.server.status.Alert;
import com.safeshift.server.status.AlertRepository;
import com.safeshift.server.status.ReasonCode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 미확인 재알림(14단계, 2026-11-17 팀 결정·공지). 관리자가 아무도 '확인'하지 않은(OPEN) SOS·생체 이상 알림을
 * [INTERVAL]마다 최대 [MAX_REPEATS]번 다시 푸시한다. 첫 발송에서 [MAX_AGE]가 지난 알림은 다시 보내지 않는다.
 * '확인'·대응 완료·작업자 취소면 OPEN이 아니라 멈춘다.
 *
 * 서버 스케줄러([com.safeshift.server.ops.OpsScheduler])가 [candidates]로 후보를 읽고, 하나씩 [repushIfDue]를 부른다.
 * [repushIfDue]는 알림 행을 잠그고 조건을 다시 본 뒤 회차를 남기므로, 공용 DB에 서버가 여러 대 붙어도 한 번만 보낸다.
 * 실제 발송은 커밋 뒤 [AlertPushService]가 한다(첫 알림과 같은 방식).
 */
@Service
public class AlertRepushService {

    private static final Logger log = LoggerFactory.getLogger(AlertRepushService.class);

    /** 다시 보내는 간격. 첫 발송(sent_at)이나 마지막 재알림부터 센다. */
    static final Duration INTERVAL = Duration.ofMinutes(3);

    /** 다시 보내는 최대 횟수. 첫 알림을 빼고 센다. */
    static final int MAX_REPEATS = 3;

    /**
     * 첫 발송에서 이 시간이 지난 알림은 다시 보내지 않는다. 3분 간격 3번은 약 9분이면 끝나므로 넉넉히 15분이다. 이 기능을 처음
     * 배포하거나 서버가 오래 꺼졌다 켜진 순간, 오래된 미확인 시험 알림(공용 DB에 수십 건)이 한꺼번에 다시 울리지 않게 한다
     * (2026-11-17 로컬 시험에서 85분 전 알림이 다시 울려 더함).
     */
    static final Duration MAX_AGE = Duration.ofMinutes(15);

    /** 다시 보내는 사유. 배터리·미착용·연결 끊김까지 반복하면 관리자 폰이 너무 자주 울려 뺐다. */
    static final List<ReasonCode> REASONS = List.of(ReasonCode.SOS, ReasonCode.VITAL_ANOMALY);

    private final AlertRepository alerts;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    @Autowired
    public AlertRepushService(AlertRepository alerts, ApplicationEventPublisher events) {
        this(alerts, events, Clock.systemUTC());
    }

    /** 테스트에서 서버 시각을 고정할 때 쓴다. */
    AlertRepushService(AlertRepository alerts, ApplicationEventPublisher events, Clock clock) {
        this.alerts = alerts;
        this.events = events;
        this.clock = clock;
    }

    /** 다시 보낼 때가 된 알림 번호. 잠그지 않고 읽는다. */
    @Transactional(readOnly = true)
    public List<Long> candidates() {
        Instant now = clock.instant();
        return alerts.findRepushCandidates(REASONS, MAX_REPEATS, now.minus(INTERVAL), now.minus(MAX_AGE));
    }

    /**
     * 알림 [alertId]가 아직 다시 보낼 때면 회차를 남기고 커밋 뒤 보내도록 이벤트를 낸다. 보냈으면 회차를, 아니면 0을 돌려준다.
     * 잠근 뒤 조건(OPEN, 대상 사유, 첫 발송 있음, 횟수, 간격)을 다시 보므로 다른 서버가 먼저 보냈으면 0이다.
     *
     * 회차는 보내기 전에 커밋하므로, 그 회차의 발송이 실패해도(관리자 토큰 없음, FCM 전부 실패) 쓴 것으로 센다(PR #84 리뷰 3).
     * 회차를 발송 결과로 되돌리면 서버가 여러 대일 때 같은 회차를 두 번 보낼 수 있어, 단순하게 "최대 3번 시도"로 둔다. 첫 알림을
     * 보내지 못한 알림(sent_at 없음)은 재알림 대상이 아니므로, 관리자가 아무도 없는 동안 회차가 쓰이지는 않는다.
     */
    @Transactional
    public int repushIfDue(long alertId) {
        Alert alert = alerts.findForUpdate(alertId).orElse(null);
        Instant now = clock.instant();
        if (!due(alert, now)) {
            return 0;
        }
        int repeat = alert.markRepushed(now);
        events.publishEvent(new AlertRepushEvent(alert.getId(), repeat));
        log.info("알림 {}({}) 미확인 재알림 {}회", alert.getId(), alert.getReasonCode(), repeat);
        return repeat;
    }

    /** [alert]가 [now]에 다시 보낼 때인지. */
    static boolean due(Alert alert, Instant now) {
        if (alert == null || alert.getAlertStatus() != Alert.AlertStatus.OPEN || !REASONS.contains(alert.getReasonCode())) {
            return false;
        }
        if (alert.getSentAt() == null || alert.getRepushCount() >= MAX_REPEATS || !alert.getSentAt().isAfter(now.minus(MAX_AGE))) {
            return false;
        }
        Instant last = alert.getLastPushedAt() != null ? alert.getLastPushedAt() : alert.getSentAt();
        return !last.plus(INTERVAL).isAfter(now);
    }
}

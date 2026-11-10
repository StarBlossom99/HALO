-- 6단계: 작업자 현재 상태와 알림 기록. 설계는 docs/guide.md "서버 DB"·"상태를 정하는 규칙"을 따른다.
-- 열 이름은 V3 규칙(2026-11-10)대로 테이블이 드러나게 쓴다(alert_id, alert_status, worker_status).

-- 작업자 1명당 1행. 폰이 처음 상태·근무 단계·하트비트를 보낼 때 만든다. 이력은 쌓지 않는다(2026-11-06).
CREATE TABLE worker_status (
    user_id               BIGINT       NOT NULL PRIMARY KEY,
    -- 열린 사유가 하나라도 있으면 WARNING, 없으면 NORMAL이다.
    worker_status         VARCHAR(20)  NOT NULL DEFAULT 'NORMAL',
    -- 열린 사유 코드를 쉼표로 이어 둔다. 없으면 빈 문자열이다.
    reasons               VARCHAR(255) NOT NULL DEFAULT '',
    -- 폰이 보낸 상태 변경 시각. 이보다 오래된 보고는 버린다.
    status_changed_at     DATETIME(3)  NULL,
    -- 마지막으로 반영한 상태 보고의 client_event_id. 같은 보고를 다시 받으면 버린다.
    status_event_id       CHAR(36)     NULL,
    -- 근무 단계: 근무 전/근무 중/휴게/근무 종료. 근무·휴게 이력은 폰 work_events에만 남긴다.
    phase                 VARCHAR(20)  NOT NULL DEFAULT 'BEFORE_WORK',
    phase_changed_at      DATETIME(3)  NULL,
    phase_event_id        CHAR(36)     NULL,
    -- 마지막 하트비트를 받은 서버 시각과 그때 폰이 알린 워치 연결 여부. 끊김 판정은 14단계다.
    last_heartbeat_at     DATETIME(3)  NULL,
    watch_connected       BOOLEAN      NULL,
    CONSTRAINT fk_worker_status_user FOREIGN KEY (user_id) REFERENCES users (user_id),
    CONSTRAINT ck_worker_status_status CHECK (worker_status IN ('NORMAL', 'WARNING')),
    CONSTRAINT ck_worker_status_phase CHECK (phase IN ('BEFORE_WORK', 'WORKING', 'BREAK', 'OFF_WORK'))
);

-- 새로 열린 사유마다 1행. 발송(FCM)은 8단계, SOS 위치는 9단계에 열을 더한다. 측정값은 넣지 않는다.
CREATE TABLE alerts (
    alert_id         BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id          BIGINT       NOT NULL,
    -- 이 사유를 연 상태 보고의 client_event_id. 한 보고에 사유가 여러 개 열리면 같은 값이 여러 행에 들어간다.
    client_event_id  CHAR(36)     NOT NULL,
    reason_code      VARCHAR(30)  NOT NULL,
    -- 사유 문구. 관리자 화면에 보일 이름이다.
    message          VARCHAR(255) NULL,
    -- 폰 기준 발생 시각(상태 보고의 changedAt)과 서버 수신 시각. 재알림 억제(5분)는 received_at으로 판정한다.
    occurred_at      DATETIME(3)  NOT NULL,
    received_at      DATETIME(3)  NOT NULL,
    alert_status     VARCHAR(20)  NOT NULL DEFAULT 'OPEN',
    acknowledged_at  DATETIME(3)  NULL,
    acknowledged_by  BIGINT       NULL,
    resolved_at      DATETIME(3)  NULL,
    resolved_by      BIGINT       NULL,
    CONSTRAINT fk_alerts_user FOREIGN KEY (user_id) REFERENCES users (user_id),
    CONSTRAINT fk_alerts_acknowledged_by FOREIGN KEY (acknowledged_by) REFERENCES users (user_id),
    CONSTRAINT fk_alerts_resolved_by FOREIGN KEY (resolved_by) REFERENCES users (user_id),
    CONSTRAINT uq_alerts_event_reason UNIQUE (user_id, client_event_id, reason_code),
    CONSTRAINT ck_alerts_status CHECK (alert_status IN ('OPEN', 'ACKNOWLEDGED', 'RESOLVED', 'AUTO_CLEARED')),
    INDEX idx_alerts_user_reason_received (user_id, reason_code, received_at),
    INDEX idx_alerts_received (received_at)
);

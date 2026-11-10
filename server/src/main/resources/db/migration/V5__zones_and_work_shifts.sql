-- 근무 구역과 서버 근무 이력. 설계는 docs/guide.md "서버 DB"를 따른다.
-- 2026-11-10 결정으로 2026-11-06 "서버에 근무 이력을 쌓지 않는다", "구역을 두지 않는다"를 바꿨다.
-- 관리자 '근무 기록' 탭에서 지난 근무를 보고, 작업자가 근무 시작 설문에서 고른 구역을 남기기 위해서다.
-- 구역은 표시·필터용이다. 구역별 담당 관리자는 여전히 두지 않고 모든 관리자가 모든 작업자를 본다.
-- V4 worker_status의 "이력은 쌓지 않는다" 주석은 적용된 파일이라 고치지 않는다.
--
-- 이 파일은 테이블과 열만 더한다. 근무 이력을 쓰고 읽는 서버 코드는 7단계에 만든다.
-- MySQL은 DDL을 되돌리지 않으므로, 중간에 실패해도 어디까지 바뀌었는지 알 수 있게 문장을 하나씩 나눈다.

-- 근무 구역. 관리자가 추가·이름 수정·사용 끄기를 한다. 과거 근무가 가리키므로 행을 지우지 않고 active로 끈다.
CREATE TABLE zones (
    zone_id    BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    zone_name  VARCHAR(50) NOT NULL,
    -- 꺼진 구역은 근무 시작 설문의 선택 블록에서만 숨기고 근무 기록에는 그대로 보인다.
    active     BOOLEAN     NOT NULL DEFAULT TRUE,
    -- 선택 블록 표시 순서. 작은 값이 먼저다.
    sort_order INT         NOT NULL DEFAULT 0,
    created_at DATETIME(3) NOT NULL,
    CONSTRAINT uq_zones_zone_name UNIQUE (zone_name)
);

-- 근무 1회 = 1행. 폰이 보낸 근무 단계 보고(PUT /api/worker/phase)로 서버가 만들고 닫는다.
-- 7단계부터 폰이 보고에 누른 버튼(workEvent)을 넣고, WORK_START면 새 근무다(docs/guide.md "근무 이력 규칙").
CREATE TABLE work_shifts (
    shift_id       BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id        BIGINT      NOT NULL,
    -- 근무 시작 설문에서 고른 구역. 구역을 보내지 않는 옛 앱의 보고, 모르는 구역 번호는 NULL로 남긴다.
    -- 폰 outbox는 400을 받으면 보고를 버리므로, 구역 때문에 근무 시작 보고를 거절하지 않는다.
    zone_id        BIGINT      NULL,
    -- 근무 시작 보고의 clientEventId. outbox가 같은 보고를 다시 보내도 근무가 두 번 생기지 않게 한다.
    -- 넣기 전에 먼저 조회한다. 제약 위반 예외에 기대면 근무 단계 보고 트랜잭션 전체가 롤백된다.
    start_event_id CHAR(36)    NOT NULL,
    -- 폰 기준 근무 시작·종료 시각(보고의 changedAt). ended_at이 NULL이면 진행 중이거나 종료 보고를 못 받은 것이다.
    started_at     DATETIME(3) NOT NULL,
    ended_at       DATETIME(3) NULL,
    -- 휴게 합계. BREAK가 끝날 때(BREAK → WORKING, BREAK → OFF_WORK) 휴게 길이를 더한다.
    break_seconds  INT         NOT NULL DEFAULT 0,
    CONSTRAINT fk_work_shifts_user FOREIGN KEY (user_id) REFERENCES users (user_id),
    CONSTRAINT fk_work_shifts_zone FOREIGN KEY (zone_id) REFERENCES zones (zone_id),
    CONSTRAINT uq_work_shifts_start_event UNIQUE (start_event_id),
    CONSTRAINT ck_work_shifts_break CHECK (break_seconds >= 0),
    INDEX idx_work_shifts_user_started (user_id, started_at),
    INDEX idx_work_shifts_started (started_at),
    INDEX idx_work_shifts_zone (zone_id)
);

-- 지금 진행 중인 근무. 근무가 끝나면 NULL로 비운다. 현재 구역은 따로 두지 않고 work_shifts.zone_id로 읽는다.
-- "끝나지 않은 근무는 한 사람에 하나"는 UNIQUE로 나타낼 수 없어, worker_status 행을 잠근 채 이 열로 지킨다.
-- 이 열이 차 있는데 WORK_START가 오면 앞 근무의 종료 보고를 잃은 것으로 보고 새 시작 시각으로 닫는다.
-- 과제 종료 때 지울 때는 이 열을 먼저 비우거나 worker_status를 먼저 지운 뒤 work_shifts를 지운다.
ALTER TABLE worker_status ADD COLUMN shift_id BIGINT NULL;

ALTER TABLE worker_status
    ADD CONSTRAINT fk_worker_status_shift FOREIGN KEY (shift_id) REFERENCES work_shifts (shift_id);

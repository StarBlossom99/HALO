-- 근무 시간표(2026-11-13 13단계 결정, 2026-11-16 팀 결정으로 10단계에 앞당김). 설계는 docs/guide.md "서버 DB".
--
-- 관리자가 날짜·구역마다 작업 n분·휴식 m분을 입력한다. 같은 날짜·구역을 다시 입력하면 행을 새로 더하고(이력),
-- 그 날짜·구역의 가장 큰 schedule_id가 그 값이다. 행은 지우지 않는다. 작업자 폰은 근무 시작 때 고른 구역의 값을
-- 받아 하루 시간표를 만들어 워치에 보낸다. 점심(근무 시작 + 4시간부터 1시간)과 측정 주기(105초/15초)는 테이블에 두지 않는다.
-- 생체 값은 넣지 않는다. 과제가 끝나 지울 때는 work_shifts.schedule_id를 먼저 비우고, zones보다 먼저 지운다.
--
-- MySQL은 DDL을 되돌리지 않으므로, 중간에 실패해도 어디까지 바뀌었는지 알 수 있게 문장을 하나씩 나눈다.

CREATE TABLE work_schedules (
    schedule_id   BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    -- 한국 날짜. 근무 날짜는 근무 시작 날짜다(자정을 넘는 근무는 다루지 않음).
    work_date     DATE        NOT NULL,
    -- 구역. NULL이면 전체 값이고, 그날 구역 값이 없는 작업자가 쓴다.
    zone_id       BIGINT      NULL,
    -- 작업 n분(30~110, 10분 단위)과 휴식 m분(10~30). 범위는 서버가 먼저 막고 CHECK로 한 번 더 막는다.
    -- 2026-11-16 PR #76 리뷰로 15분 단위에서 바꿨다(기본값 50분을 입력할 수 있게). 공용 DB 적용 전이라 V9를 고쳤다.
    work_minutes  INT         NOT NULL,
    break_minutes INT         NOT NULL,
    -- 입력한 관리자와 입력 시각(서버 시계, UTC).
    created_by    BIGINT      NOT NULL,
    created_at    DATETIME(3) NOT NULL,
    CONSTRAINT fk_work_schedules_zone FOREIGN KEY (zone_id) REFERENCES zones (zone_id),
    CONSTRAINT fk_work_schedules_created_by FOREIGN KEY (created_by) REFERENCES users (user_id),
    CONSTRAINT ck_work_schedules_work CHECK (work_minutes BETWEEN 30 AND 110 AND work_minutes % 10 = 0),
    CONSTRAINT ck_work_schedules_break CHECK (break_minutes BETWEEN 10 AND 30),
    -- 날짜·구역별 최신 값과 "그날 이전 가장 최근 날짜" 찾기에 쓴다.
    INDEX idx_work_schedules_zone_date (zone_id, work_date, schedule_id),
    INDEX idx_work_schedules_date (work_date)
);

-- 그 근무에 쓴 시간표. 폰이 근무 시작 보고(WORK_START)에 넣는다. 옛 앱·기본값·오프라인 근무 시작·모르는 번호는 NULL이다.
ALTER TABLE work_shifts ADD COLUMN schedule_id BIGINT NULL;

ALTER TABLE work_shifts
    ADD CONSTRAINT fk_work_shifts_schedule FOREIGN KEY (schedule_id) REFERENCES work_schedules (schedule_id);

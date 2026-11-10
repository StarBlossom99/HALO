-- 7단계 준비(2026-11-10 결정). 열을 더하고 작업자 동의를 다시 받게 한다. 열을 쓰고 읽는 서버 코드는 7단계에 만든다.
--
-- 1) alerts.resolution_note: 관리자가 알림을 확인·대응 완료할 때 남기는 처리 메모다(작업자가 쓰는 글이 아니다).
--    알림 문구는 기존 message(사유 코드로 서버가 정한 문구)이고, 이 열과 섞지 않는다.
-- 2) worker_status 워치 배터리: 관리자 작업자 상세에 배터리 %와 충전 여부를 보이려고 폰 하트비트로 받는다.
--    배터리는 생체 신호가 아닌 기기 상태라 "생체 신호는 서버에 저장하지 않는다"와 부딪치지 않는다.
--    watch_battery_at은 폰이 워치에게서 그 값을 받은 시각(폰 기준)이다. 워치가 끊겨도 마지막 값이 언제 것인지 보인다.
--    watch_last_received_at은 폰이 워치 데이터를 마지막으로 받은 시각(폰 기준)이다. 관리자 화면에 "12:26부터 수신 없음"처럼
--    얼마나 오래 끊겼는지 보인다. 측정값이 아니라 시각 하나다. 하트비트가 1분마다라 최대 1분 늦다.
-- 3) alerts.resolution_result: 관리자가 대응 완료 때 고르는 처리 결과(2026-11-10, safe-shift-v5 시안).
--    REST_CHECKED(휴식 후 상태 확인), HANDED_OVER(추가 지원 인계), FALSE_ALARM(오작동·잘못된 요청).
--    15단계 오알람률을 관리자 기록으로 나눠 보는 데 쓴다. 메모(resolution_note)와 따로 둔다.
-- 4) users.managed_zone_id: 관리자의 담당 구역(2026-11-10). 관리자 화면은 처음에 이 구역의 작업자를 보여 주고,
--    다른 구역·전체로 바꿔 볼 수 있다. 알림은 지금처럼 모든 관리자가 받는다(구역별 알림 분배는 하지 않는다).
--    한 관리자에 구역 하나라 테이블 대신 열로 둔다. 작업자 계정은 NULL이다.
-- 5) users.birth_year: 작업자 '내 정보'의 나이 표시와 13단계 최소 안전선(180 − 나이)에 쓴다(13단계 계획에서 앞당김).
--    나이는 저장하지 않고 폰이 계산한다.
-- 6) 다시 동의: 동의서(phone/assets/consent/collection_consent.txt)에 근무 기록(구역·근무 시각·휴게 합계),
--    근무 시작 설문·반응 검사(PVT-B), 워치 배터리, 출생연도, 관리자 처리 기록·CSV 저장을 넣어 문구가 바뀌었다(같은 PR).
--    동의서 버전을 두지 않으므로(2026-11-06) 작업자 계정의 consent_agreed를 거짓으로 돌려 다시 받는다.
--    consent_agreed_at은 "마지막 동의 시각"이라 그대로 둔다. 다시 동의하면 새 시각으로 바뀐다.
--    관리자 계정은 수집 동의를 받지 않으므로 바꾸지 않는다.
--    폰은 앱을 켤 때·로그인할 때 /api/me를 읽어 동의 화면으로 보낸다. 새 동의서가 든 APK를 깐 뒤 앱을 열어야 한다.
--
-- MySQL은 DDL을 되돌리지 않으므로, 중간에 실패해도 어디까지 바뀌었는지 알 수 있게 문장을 하나씩 나눈다.
-- 다시 동의 UPDATE는 DDL이 모두 끝난 뒤 맨 마지막에 둔다.

ALTER TABLE alerts ADD COLUMN resolution_note VARCHAR(255) NULL;

ALTER TABLE alerts ADD COLUMN resolution_result VARCHAR(20) NULL;

ALTER TABLE alerts
    ADD CONSTRAINT ck_alerts_resolution_result
        CHECK (resolution_result IS NULL OR resolution_result IN ('REST_CHECKED', 'HANDED_OVER', 'FALSE_ALARM'));

ALTER TABLE users ADD COLUMN managed_zone_id BIGINT NULL;

ALTER TABLE users
    ADD CONSTRAINT fk_users_managed_zone FOREIGN KEY (managed_zone_id) REFERENCES zones (zone_id);

-- 담당 구역은 관리자만 갖는다.
ALTER TABLE users
    ADD CONSTRAINT ck_users_managed_zone CHECK (managed_zone_id IS NULL OR role = 'MANAGER');

ALTER TABLE users ADD COLUMN birth_year SMALLINT NULL;

-- 워치 배터리 %(0~100). 하트비트에 값이 없으면(옛 앱, 워치 값 아직 없음) 앞 값을 그대로 둔다.
ALTER TABLE worker_status ADD COLUMN watch_battery TINYINT NULL;

ALTER TABLE worker_status ADD COLUMN watch_charging BOOLEAN NULL;

ALTER TABLE worker_status ADD COLUMN watch_battery_at DATETIME(3) NULL;

ALTER TABLE worker_status ADD COLUMN watch_last_received_at DATETIME(3) NULL;

-- 범위를 벗어난 값은 API가 먼저 걸러야 한다. 여기서 막히면 하트비트 트랜잭션이 실패한다.
ALTER TABLE worker_status
    ADD CONSTRAINT ck_worker_status_battery CHECK (watch_battery IS NULL OR watch_battery BETWEEN 0 AND 100);

UPDATE users SET consent_agreed = FALSE WHERE role = 'WORKER';

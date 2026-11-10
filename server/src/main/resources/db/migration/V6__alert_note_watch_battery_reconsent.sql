-- 7단계 준비(2026-11-10 결정). 열을 더하고 작업자 동의를 다시 받게 한다. 열을 쓰고 읽는 서버 코드는 7단계에 만든다.
--
-- 1) alerts.resolution_note: 관리자가 알림을 확인·대응 완료할 때 남기는 처리 메모다(작업자가 쓰는 글이 아니다).
--    알림 문구는 기존 message(사유 코드로 서버가 정한 문구)이고, 이 열과 섞지 않는다.
-- 2) worker_status 워치 배터리: 관리자 작업자 상세에 배터리 %와 충전 여부를 보이려고 폰 하트비트로 받는다.
--    배터리는 생체 신호가 아닌 기기 상태라 "생체 신호는 서버에 저장하지 않는다"와 부딪치지 않는다.
--    watch_battery_at은 폰이 워치에게서 그 값을 받은 시각(폰 기준)이다. 워치가 끊겨도 마지막 값이 언제 것인지 보인다.
-- 3) 다시 동의: 동의서(phone/assets/consent/collection_consent.txt)에 근무 기록(구역·근무 시각·휴게 합계),
--    근무 시작 설문, 워치 배터리, 관리자 처리 메모를 넣어 문구가 바뀌었다(같은 PR).
--    동의서 버전을 두지 않으므로(2026-11-06) 작업자 계정의 consent_agreed를 거짓으로 돌려 다시 받는다.
--    consent_agreed_at은 "마지막 동의 시각"이라 그대로 둔다. 다시 동의하면 새 시각으로 바뀐다.
--    관리자 계정은 수집 동의를 받지 않으므로 바꾸지 않는다.
--    폰은 앱을 켤 때·로그인할 때 /api/me를 읽어 동의 화면으로 보낸다. 새 동의서가 든 APK를 깐 뒤 앱을 열어야 한다.
--
-- MySQL은 DDL을 되돌리지 않으므로, 중간에 실패해도 어디까지 바뀌었는지 알 수 있게 문장을 하나씩 나눈다.
-- 다시 동의 UPDATE는 DDL이 모두 끝난 뒤 맨 마지막에 둔다.

ALTER TABLE alerts ADD COLUMN resolution_note VARCHAR(255) NULL;

-- 워치 배터리 %(0~100). 하트비트에 값이 없으면(옛 앱, 워치 값 아직 없음) 앞 값을 그대로 둔다.
ALTER TABLE worker_status ADD COLUMN watch_battery TINYINT NULL;

ALTER TABLE worker_status ADD COLUMN watch_charging BOOLEAN NULL;

ALTER TABLE worker_status ADD COLUMN watch_battery_at DATETIME(3) NULL;

-- 범위를 벗어난 값은 API가 먼저 걸러야 한다. 여기서 막히면 하트비트 트랜잭션이 실패한다.
ALTER TABLE worker_status
    ADD CONSTRAINT ck_worker_status_battery CHECK (watch_battery IS NULL OR watch_battery BETWEEN 0 AND 100);

UPDATE users SET consent_agreed = FALSE WHERE role = 'WORKER';

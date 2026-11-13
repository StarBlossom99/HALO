-- 9단계 SOS(2026-11-12). 열과 상태 값만 더하고 기존 값은 바꾸지 않는다.
--
-- 1) alerts.latitude, alerts.longitude: 작업자가 SOS를 누른 때의 위치(위도·경도만, 2026-11-12 팀 결정). SOS 알림에만 쓰고
--    다른 사유는 NULL이다. 폰은 위치를 잡을 때까지 SOS를 붙잡지 않고 먼저 보낸 뒤 위치를 따로 보내므로(통보 지연 3초),
--    처음에는 NULL이고 위치가 오면 채운다. 위치를 못 잡으면 NULL로 남는다. 동의서 "SOS를 누른 때의 위치"에 해당한다.
--    소수 6자리(약 0.1m)면 폰 GPS 정확도보다 충분히 세밀하다.
-- 2) alerts.cancelled_at: 작업자가 SOS를 직접 취소한 시각(서버 시계). 취소하지 않은 알림은 NULL이다.
-- 3) alert_status에 CANCELLED(작업자 취소)를 더한다. 관리자의 대응 완료(RESOLVED)와 나눠, 15단계 오알람률에서 작업자가
--    스스로 취소한 SOS를 따로 셀 수 있게 한다.
--
-- MySQL은 DDL을 되돌리지 않으므로, 중간에 실패해도 어디까지 바뀌었는지 알 수 있게 문장을 하나씩 나눈다.

ALTER TABLE alerts ADD COLUMN latitude DECIMAL(9, 6) NULL;

ALTER TABLE alerts ADD COLUMN longitude DECIMAL(9, 6) NULL;

ALTER TABLE alerts ADD COLUMN cancelled_at DATETIME(3) NULL;

ALTER TABLE alerts DROP CHECK ck_alerts_status;

ALTER TABLE alerts
    ADD CONSTRAINT ck_alerts_status CHECK (alert_status IN ('OPEN', 'ACKNOWLEDGED', 'RESOLVED', 'AUTO_CLEARED', 'CANCELLED'));

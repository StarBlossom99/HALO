-- 14단계 미확인 재알림(2026-11-17 팀 결정·공지). 열만 더하고 기존 값은 바꾸지 않는다.
--
-- 1) alerts.repush_count: 관리자가 아무도 확인하지 않은(OPEN) SOS·생체 이상 알림을 다시 푸시한 횟수. 첫 알림은 세지 않는다.
--    3분마다 최대 3번 보내므로 0~3이다.
-- 2) alerts.last_pushed_at: 마지막으로 다시 푸시한 시각(서버 시계). 한 번도 다시 보내지 않았으면 NULL이고, 그때는 첫 발송
--    시각(sent_at)부터 3분을 센다.
--
-- 서버가 여러 대 붙어도 한 번만 다시 보내도록 서버는 알림 행을 잠그고 이 두 값을 다시 확인한 뒤 바꾼다.
-- MySQL은 DDL을 되돌리지 않으므로, 중간에 실패해도 어디까지 바뀌었는지 알 수 있게 문장을 하나씩 나눈다.

ALTER TABLE alerts ADD COLUMN repush_count INT NOT NULL DEFAULT 0;

ALTER TABLE alerts ADD COLUMN last_pushed_at DATETIME(3) NULL;

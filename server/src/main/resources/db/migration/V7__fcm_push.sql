-- 8단계 관리자 푸시(FCM, 2026-11-11). 열만 더하고 기존 값은 바꾸지 않는다.
--
-- 1) users.fcm_token: 그 계정이 마지막으로 로그인한 폰의 FCM 등록 토큰이다. 1인 1폰이라 테이블 대신 열로 둔다(2026-11-06).
--    로그인할 때와 토큰이 바뀔 때 폰이 등록하고, 로그아웃하면 지운다. 관리자는 알림 푸시를, 작업자는 9단계 SOS 해제를 받는다.
--    한 폰에서 다른 계정으로 로그인하면 같은 토큰이 앞 계정에 남지 않게 서버가 앞 계정의 값을 지운다.
--    FCM 토큰은 보통 160자 안팎이지만 길이가 정해져 있지 않아 넉넉히 512자로 둔다.
-- 2) alerts.sent_at: 서버가 이 알림을 FCM으로 보낸 시각(서버 시계). 관리자 토큰이 하나도 없으면 NULL로 남는다.
-- 3) alerts.delivered_at: 관리자 폰 중 처음으로 받았다고 보고한 시각(서버 시계로 고친 값). 통보 지연 3초를 이 값으로 잰다.
--    received_at(서버 수신)과 sent_at으로 작업자 폰→서버, 서버 처리, FCM 전달 구간을 나눠 본다(docs/guide.md "DB 설계").
--
-- MySQL은 DDL을 되돌리지 않으므로, 중간에 실패해도 어디까지 바뀌었는지 알 수 있게 문장을 하나씩 나눈다.

ALTER TABLE users ADD COLUMN fcm_token VARCHAR(512) NULL;

ALTER TABLE alerts ADD COLUMN sent_at DATETIME(3) NULL;

ALTER TABLE alerts ADD COLUMN delivered_at DATETIME(3) NULL;

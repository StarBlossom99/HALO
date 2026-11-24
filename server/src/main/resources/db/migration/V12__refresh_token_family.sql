-- refresh 토큰 계열(2026-11-24, PR #142 리뷰). 열만 더하고 기존 토큰은 하나씩 따로 계열로 둔다.
--
-- refresh_tokens.family_id: 로그인 한 번에서 회전으로 이어진 토큰들이 같이 갖는 값(UUID). 로그인하면 새 값을 만들고,
-- 갱신으로 받은 토큰은 쓴 토큰의 값을 이어받는다. 웹 세션 로그아웃(POST /api/auth/logout/session)은 이 값이 같은 행을
-- 모두 지운다. 쓴 토큰은 30분 유예로 남겨 두므로, 보낸 토큰 한 행만 지우면 유예 중인 옛 토큰으로 다시 갱신할 수 있었다.
--
-- MySQL은 DDL을 되돌리지 않으므로, 중간에 실패해도 어디까지 바뀌었는지 알 수 있게 문장을 하나씩 나눈다.

ALTER TABLE refresh_tokens ADD COLUMN family_id CHAR(36) NULL;

UPDATE refresh_tokens SET family_id = UUID() WHERE family_id IS NULL;

ALTER TABLE refresh_tokens MODIFY COLUMN family_id CHAR(36) NOT NULL;

CREATE INDEX idx_refresh_tokens_family ON refresh_tokens (family_id);

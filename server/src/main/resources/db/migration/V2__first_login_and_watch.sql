-- 5단계: 첫 로그인(비밀번호 변경·수집 동의)과 워치 등록. 설계는 docs/guide.md "서버 DB"를 따른다.

ALTER TABLE users
    -- 관리자가 만든 임시 비밀번호로 처음 로그인하면 바꾸게 한다. 기존 계정도 모두 바꿔야 한다(2026-11-09 결정).
    ADD COLUMN must_change_password BOOLEAN     NOT NULL DEFAULT TRUE,
    -- 생체 정보 수집 동의. 동의서 버전과 철회 시각은 두지 않는다(2026-11-06). 문구를 바꾸면 모두 거짓으로 돌린다.
    ADD COLUMN consent_agreed       BOOLEAN     NOT NULL DEFAULT FALSE,
    ADD COLUMN consent_agreed_at    DATETIME(3) NULL,
    -- 계정에 등록한 워치의 Wear OS 노드 id. 1인 1워치라 별도 테이블 없이 둔다. 워치를 초기화하면 다시 등록한다.
    ADD COLUMN watch_node_id        VARCHAR(64) NULL;

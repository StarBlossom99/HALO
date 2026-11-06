-- 계정과 로그인 토큰. 설계는 docs/guide.md "서버 DB"를 따른다.
-- 2026-11-06 DB 단순화 때 공용 DB를 비우고 이 파일로 다시 시작했다. 이전 V1(구역·근무 테이블 포함)은 쓰지 않는다.

-- 계정. 회원가입이 없어 미리 만들어 나눠 준다. 비밀번호는 bcrypt 해시만 저장한다.
CREATE TABLE users (
    id            BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    employee_no   VARCHAR(30)  NOT NULL,
    name          VARCHAR(50)  NOT NULL,
    phone         VARCHAR(30)  NULL,
    login_id      VARCHAR(50)  NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    role          VARCHAR(20)  NOT NULL,
    CONSTRAINT uq_users_employee_no UNIQUE (employee_no),
    CONSTRAINT uq_users_login_id UNIQUE (login_id),
    CONSTRAINT ck_users_role CHECK (role IN ('WORKER', 'MANAGER'))
);

-- 발급한 refresh 토큰. 원문은 저장하지 않고 SHA-256 해시만 둔다. 한 번 쓰면 행을 지운다.
CREATE TABLE refresh_tokens (
    id         BIGINT      NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id    BIGINT      NOT NULL,
    token_hash CHAR(64)    NOT NULL,
    expires_at DATETIME(3) NOT NULL,
    CONSTRAINT uq_refresh_tokens_hash UNIQUE (token_hash),
    CONSTRAINT fk_refresh_tokens_user FOREIGN KEY (user_id) REFERENCES users (id),
    INDEX idx_refresh_tokens_user (user_id)
);

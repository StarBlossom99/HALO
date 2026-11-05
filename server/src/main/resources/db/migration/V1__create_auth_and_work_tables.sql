-- 2단계: 로그인, 역할, 작업 구역 테이블. 설계는 docs/guide.md "서버 DB"를 따른다.

-- 현장.
CREATE TABLE sites (
    id   BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(100) NOT NULL
);

-- 현장 안의 작업 구역(예: A동 상차).
CREATE TABLE zones (
    id       BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    site_id  BIGINT       NOT NULL,
    name     VARCHAR(100) NOT NULL,
    location VARCHAR(100) NULL,
    CONSTRAINT fk_zones_site FOREIGN KEY (site_id) REFERENCES sites (id)
);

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

-- 관리자가 담당하는 구역. 한 관리자가 여러 구역을 맡을 수 있다.
CREATE TABLE manager_zones (
    manager_id BIGINT NOT NULL,
    zone_id    BIGINT NOT NULL,
    PRIMARY KEY (manager_id, zone_id),
    CONSTRAINT fk_manager_zones_manager FOREIGN KEY (manager_id) REFERENCES users (id),
    CONSTRAINT fk_manager_zones_zone FOREIGN KEY (zone_id) REFERENCES zones (id)
);

-- 작업자의 날짜별 근무와 근무 구역.
CREATE TABLE work_shifts (
    id            BIGINT   NOT NULL AUTO_INCREMENT PRIMARY KEY,
    worker_id     BIGINT   NOT NULL,
    work_date     DATE     NOT NULL,
    zone_id       BIGINT   NOT NULL,
    planned_start DATETIME NOT NULL,
    planned_end   DATETIME NOT NULL,
    actual_start  DATETIME NULL,
    actual_end    DATETIME NULL,
    CONSTRAINT fk_work_shifts_worker FOREIGN KEY (worker_id) REFERENCES users (id),
    CONSTRAINT fk_work_shifts_zone FOREIGN KEY (zone_id) REFERENCES zones (id),
    INDEX idx_work_shifts_worker_date (worker_id, work_date)
);

-- 계정별 설치된 폰. FCM 토큰과 하트비트는 이후 단계에서 채운다.
CREATE TABLE app_installs (
    id                BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    user_id           BIGINT       NOT NULL,
    device_id         VARCHAR(100) NOT NULL,
    fcm_token         VARCHAR(255) NULL,
    app_version       VARCHAR(30)  NULL,
    last_heartbeat_at DATETIME(3)  NULL,
    CONSTRAINT uq_app_installs_user_device UNIQUE (user_id, device_id),
    CONSTRAINT fk_app_installs_user FOREIGN KEY (user_id) REFERENCES users (id)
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

-- 개발·시험용 데이터. local 프로필에서만 실행된다. bootRun(local)과 bootRunShared(local,shared) 모두 이 프로필을 켜므로
-- 로컬 DB와 공용 DB에 들어가고, local 프로필 없이 켜는 운영 DB에는 들어가지 않는다.
-- 비밀번호 원문은 저장소에 두지 않고 팀 채널로 공유한다. 파일을 고치면 Flyway가 다시 실행하므로 여러 번 실행돼도 되게 쓴다.

-- 작업자 worker01~05, 관리자 manager01~05. 팀원마다 계정 하나씩 쓴다(2026-11-09). 처음 비밀번호는 모두 같고,
-- 첫 로그인 때 각자 바꾼다(must_change_password 기본값 TRUE). 다시 실행돼도 바꾼 비밀번호를 덮어쓰지 않도록
-- 이미 있는 계정은 비밀번호와 첫 로그인 상태를 고치지 않는다.
INSERT INTO users (user_id, emp_no, name, phone, login_id, password_hash, role) VALUES
    (1, 'W0001', '시험 작업자', NULL, 'worker01', '$2a$10$9wziYbLxhfQsQ064FfdnfOBAtmXKFxNL.CDklw7CVx08A0jVG0Fye', 'WORKER'),
    (2, 'M0001', '시험 관리자', NULL, 'manager01', '$2a$10$9wziYbLxhfQsQ064FfdnfOBAtmXKFxNL.CDklw7CVx08A0jVG0Fye', 'MANAGER'),
    (3, 'W0002', '시험 작업자 2', NULL, 'worker02', '$2a$10$9wziYbLxhfQsQ064FfdnfOBAtmXKFxNL.CDklw7CVx08A0jVG0Fye', 'WORKER'),
    (4, 'W0003', '시험 작업자 3', NULL, 'worker03', '$2a$10$9wziYbLxhfQsQ064FfdnfOBAtmXKFxNL.CDklw7CVx08A0jVG0Fye', 'WORKER'),
    (5, 'W0004', '시험 작업자 4', NULL, 'worker04', '$2a$10$9wziYbLxhfQsQ064FfdnfOBAtmXKFxNL.CDklw7CVx08A0jVG0Fye', 'WORKER'),
    (6, 'W0005', '시험 작업자 5', NULL, 'worker05', '$2a$10$9wziYbLxhfQsQ064FfdnfOBAtmXKFxNL.CDklw7CVx08A0jVG0Fye', 'WORKER'),
    (7, 'M0002', '시험 관리자 2', NULL, 'manager02', '$2a$10$9wziYbLxhfQsQ064FfdnfOBAtmXKFxNL.CDklw7CVx08A0jVG0Fye', 'MANAGER'),
    (8, 'M0003', '시험 관리자 3', NULL, 'manager03', '$2a$10$9wziYbLxhfQsQ064FfdnfOBAtmXKFxNL.CDklw7CVx08A0jVG0Fye', 'MANAGER'),
    (9, 'M0004', '시험 관리자 4', NULL, 'manager04', '$2a$10$9wziYbLxhfQsQ064FfdnfOBAtmXKFxNL.CDklw7CVx08A0jVG0Fye', 'MANAGER'),
    (10, 'M0005', '시험 관리자 5', NULL, 'manager05', '$2a$10$9wziYbLxhfQsQ064FfdnfOBAtmXKFxNL.CDklw7CVx08A0jVG0Fye', 'MANAGER')
ON DUPLICATE KEY UPDATE emp_no = VALUES(emp_no), name = VALUES(name),
    login_id = VALUES(login_id), role = VALUES(role);


-- 7단계 시험용 근무 구역(2026-11-11). 이름은 safe-shift-v5 시안과 같다. 구역 이름이 UNIQUE라 이름으로 맞춰
-- 다시 실행돼도 행이 늘지 않는다. 관리자가 구역 관리 화면에서 바꾼 이름·순서·사용 여부는 덮어쓰지 않는다.
-- bootRunShared(local,shared)에서도 이 시드가 돌므로 공용 DB에도 같은 구역이 생긴다.
-- 시각은 UTC로 넣는다(2026-11-11). 서버(Hibernate)가 DATETIME에 Instant를 UTC로 쓰므로 NOW()(DB 세션 시간대, 한국 시간)를
-- 쓰면 한 열에 기준이 섞인다(docs/guide.md "DB 시각은 UTC"). 이미 들어간 구역의 created_at은 다시 쓰지 않는다.
INSERT INTO zones (zone_name, active, sort_order, created_at) VALUES
    ('A동 상차', TRUE, 1, UTC_TIMESTAMP(3)),
    ('B동 분류', TRUE, 2, UTC_TIMESTAMP(3)),
    ('C동 입고', TRUE, 3, UTC_TIMESTAMP(3))
ON DUPLICATE KEY UPDATE zone_name = zone_name;

-- 담당 구역이 다른 관리자 두 명(7단계 완료 기준). 비어 있을 때만 채워, 설정 화면에서 고른 값을 되돌리지 않는다.
-- role = 'MANAGER' 조건은 ck_users_managed_zone(담당 구역은 관리자만)에 걸리지 않게 하는 안전장치다.
UPDATE users SET managed_zone_id = (SELECT zone_id FROM zones WHERE zone_name = 'A동 상차')
WHERE login_id = 'manager01' AND role = 'MANAGER' AND managed_zone_id IS NULL;

UPDATE users SET managed_zone_id = (SELECT zone_id FROM zones WHERE zone_name = 'B동 분류')
WHERE login_id = 'manager02' AND role = 'MANAGER' AND managed_zone_id IS NULL;

-- 작업자 출생연도('내 정보' 나이 표시, 13단계 최소 안전선). 시험 값이며 비어 있을 때만 채운다.
UPDATE users SET birth_year = CASE login_id
        WHEN 'worker01' THEN 1995
        WHEN 'worker02' THEN 1988
        WHEN 'worker03' THEN 1979
        WHEN 'worker04' THEN 1970
        WHEN 'worker05' THEN 1999
    END
WHERE login_id IN ('worker01', 'worker02', 'worker03', 'worker04', 'worker05') AND birth_year IS NULL;

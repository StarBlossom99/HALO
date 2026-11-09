-- 로컬 개발용 시험 데이터. local 프로필에서만 실행되고 운영 DB에는 들어가지 않는다.
-- 비밀번호 원문은 저장소에 두지 않고 팀 채널로 공유한다. 파일을 고치면 Flyway가 다시 실행하므로 여러 번 실행돼도 되게 쓴다.

-- 작업자 worker01~05, 관리자 manager01~05. 팀원마다 계정 하나씩 쓴다(2026-11-09). 처음 비밀번호는 모두 같고,
-- 첫 로그인 때 각자 바꾼다(must_change_password 기본값 TRUE). 다시 실행돼도 바꾼 비밀번호를 덮어쓰지 않도록
-- 이미 있는 계정은 비밀번호와 첫 로그인 상태를 고치지 않는다.
INSERT INTO users (id, employee_no, name, phone, login_id, password_hash, role) VALUES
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
ON DUPLICATE KEY UPDATE employee_no = VALUES(employee_no), name = VALUES(name),
    login_id = VALUES(login_id), role = VALUES(role);


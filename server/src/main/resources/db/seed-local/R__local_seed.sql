-- 로컬 개발용 시험 데이터. local 프로필에서만 실행되고 운영 DB에는 들어가지 않는다.
-- 비밀번호 원문은 저장소에 두지 않고 팀 채널로 공유한다. 파일을 고치면 Flyway가 다시 실행하므로 여러 번 실행돼도 되게 쓴다.

INSERT INTO sites (id, name) VALUES (1, '시험 물류센터')
ON DUPLICATE KEY UPDATE name = VALUES(name);

INSERT INTO zones (id, site_id, name, location) VALUES (1, 1, 'A동 상차', 'A동 1번 도크')
ON DUPLICATE KEY UPDATE site_id = VALUES(site_id), name = VALUES(name), location = VALUES(location);

-- 작업자 worker01, 관리자 manager01. 두 계정의 비밀번호는 같다.
INSERT INTO users (id, employee_no, name, phone, login_id, password_hash, role) VALUES
    (1, 'W0001', '시험 작업자', NULL, 'worker01', '$2a$10$9wziYbLxhfQsQ064FfdnfOBAtmXKFxNL.CDklw7CVx08A0jVG0Fye', 'WORKER'),
    (2, 'M0001', '시험 관리자', NULL, 'manager01', '$2a$10$9wziYbLxhfQsQ064FfdnfOBAtmXKFxNL.CDklw7CVx08A0jVG0Fye', 'MANAGER')
ON DUPLICATE KEY UPDATE employee_no = VALUES(employee_no), name = VALUES(name),
    login_id = VALUES(login_id), password_hash = VALUES(password_hash), role = VALUES(role);

-- 관리자의 담당 구역.
INSERT IGNORE INTO manager_zones (manager_id, zone_id) VALUES (2, 1);

-- 작업자의 근무. GET /api/me가 가장 최근 근무의 구역을 보여 주므로 날짜를 고정해도 된다.
INSERT INTO work_shifts (id, worker_id, work_date, zone_id, planned_start, planned_end) VALUES
    (1, 1, '2026-11-02', 1, '2026-11-02 09:00:00', '2026-11-02 18:00:00')
ON DUPLICATE KEY UPDATE zone_id = VALUES(zone_id);

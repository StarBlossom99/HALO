-- 열 이름을 테이블이 드러나게 바꾼다(2026-11-10 팀 결정, 2026-11-09 "PK 이름은 id로 둔다"를 바꿈).
-- users: id → user_id, employee_no → emp_no / refresh_tokens: id → token_id
-- refresh_tokens.user_id의 FK는 MySQL이 users.user_id를 가리키도록 따라 바꾼다.
--
-- 이 파일이 적용된 DB에 V3 이전 코드로 서버를 켜면 옛 시드가 없는 id·employee_no 열에 INSERT하다 실패하고,
-- 그 실패 기록 때문에 최신 코드도 켜지지 않는다. 합친 뒤에는 모두 main을 받고 옛 브랜치로 서버를 켜지 않는다.
-- 복구 방법은 docs/troubleshooting.md "열 이름 변경(V3)"에 있다.
--
-- MySQL은 DDL을 되돌리지 않으므로, 중간에 실패해도 어디까지 바뀌었는지 알 수 있게 문장을 하나씩 나눈다.

ALTER TABLE users RENAME COLUMN id TO user_id;

ALTER TABLE users RENAME COLUMN employee_no TO emp_no;

ALTER TABLE users RENAME INDEX uq_users_employee_no TO uq_users_emp_no;

ALTER TABLE refresh_tokens RENAME COLUMN id TO token_id;

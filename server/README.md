# server

Spring Boot 4.1 + Java 21 + MySQL 8 백엔드(`com.safeshift.server`).

1. `server/.env`(git 제외)에 팀 공용 DB 값을 적는다. 값은 팀 채널에서 받는다.
2. 실행: `./gradlew bootRun`(Windows: `.\gradlew.bat bootRun`)
3. 확인: `curl http://localhost:8080/api/health` → 200 `{"success":true,"message":"OK","data":{"db":"UP"}}`

```properties
DB_HOST=호스트(jdbc:mysql://, 포트, DB 이름 제외)
DB_PORT=포트
DB_NAME=DB 이름
DB_USER=계정
DB_PASSWORD=비밀번호
# 8080을 다른 프로그램이 쓰는 PC만 적는다.
SERVER_PORT=8081
```

**공용 DB 규칙**

- 서버를 켜기 전에 `git pull`로 최신 코드를 받는다. 다른 팀원이 적용한 Flyway 파일이 내 코드에 없으면 서버 시작이 멈춘다.
- 적용된 Flyway 파일(`db/migration/`, `db/seed-local/`)은 고치지 않는다. 구조를 바꿀 때는 다음 번호의 `V` 파일을 추가한다.
- 테이블과 `flyway_schema_history`를 직접 바꾸지 않는다. 공용 DB에서 쓴 `DELETE`, `UPDATE`는 모든 팀원에게 바로 적용된다.
- 공용 DB는 MySQL 8.0이다. SQL은 8.0에서 동작하게 쓴다.

혼자 시험할 DB가 필요하면 `.env`의 `DB_*`를 지우고 `docker compose up -d --wait`로 로컬 MySQL(`compose.yaml`, 8.4)을 쓴다. 3306이 이미 쓰이는 PC는 `.env`에 `DB_PORT=3307`을 적는다.

`gradlew bootRun`은 `local` 프로필로 켜진다. 개발용 JWT 키를 쓰고 시험 계정을 넣는다.

| 계정 | 역할 |
| --- | --- |
| `worker01` | WORKER |
| `manager01` | MANAGER |

비밀번호는 저장소에 없으므로 팀 채널에서 확인한다. `local` 프로필이 아니면 시험 계정이 들어가지 않고, `JWT_SECRET`(32바이트 이상)이 없으면 서버가 시작되지 않는다.

API와 스키마 관리 방법은 [docs/guide.md](../docs/guide.md)의 "서버 DB"와 "서버 API"에 있다.

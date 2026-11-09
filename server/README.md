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
- 적용된 `V` 파일(`db/migration/`)은 고치지 않는다. 구조를 바꿀 때는 다음 번호의 `V` 파일을 추가한다. 시험 데이터(`db/seed-local/R__local_seed.sql`)는 반복 실행 파일이라 스키마가 바뀌면 함께 고친다. 고치면 다음 서버 시작 때 다시 실행된다.
- `V` 파일이나 시험 데이터를 바꾼 PR을 합친 뒤에는 모든 팀원이 `main`을 받고 나서 서버를 켠다. 받지 않은 코드로 켜면 서버가 시작되지 않는다. 시험 데이터가 바뀐 경우에는 공용 DB에 실패 기록까지 남아 최신 코드의 서버도 켜지지 않는다(2026-11-06 확인, 복구 방법은 [troubleshooting.md](../docs/troubleshooting.md) "DB 단순화").
- 테이블과 `flyway_schema_history`를 직접 바꾸지 않는다. 공용 DB에서 쓴 `DELETE`, `UPDATE`는 모든 팀원에게 바로 적용된다. 예외로 위의 실패 기록을 지울 때는 팀 채널에 알린 뒤 한 사람만 한다.
- 공용 DB는 MySQL 8.0이다. SQL은 8.0에서 동작하게 쓴다.
- 2026-11-06 DB 단순화 때 한 번만 예외로 공용 DB를 비우고 V1을 다시 썼다. 그 이전 코드(`main` `bdc3f04` 이하)는 지금 DB에서 `Migration checksum mismatch for migration version 1`로 시작되지 않는다.

DB 접속 값은 두 파일로 나눈다. 둘 다 git에서 제외된다.

| 파일 | 내용 | 읽는 명령 |
| --- | --- | --- |
| `server/.env` | 로컬 개발용 값(`SERVER_PORT`, `DB_*`) | `gradlew bootRun`, `docker compose` |
| `server/.env.shared` | 공용 DB 값(`DB_*` 5개, 팀 채널로만 공유) | `gradlew bootRunShared` |

로컬 `.env`의 DB 값은 `compose.yaml` 기본값과 같게 `DB_HOST=localhost`, `DB_NAME=safeshift`, `DB_USER=safeshift`, `DB_PASSWORD=safeshift`로 적는다. `DB_PORT`는 3306이 비어 있으면 `3306`, 다른 MySQL(Windows `MySQL80` 서비스 등)이 쓰고 있으면 `3307`로 적는다.

- **평소 개발과 브랜치 시험:** `docker compose up -d --wait`로 로컬 MySQL(공용 DB와 같은 8.0)을 켜고 `gradlew bootRun`. 어느 브랜치든 공용 DB에 영향이 없다.
- **공용 DB 통합 시험:** `gradlew bootRunShared`. 최신 `main`(origin/main과 같고 커밋하지 않은 변경 없음)에서만 실행되고, 아니면 이유를 알리고 멈춘다. 다른 브랜치의 Flyway 파일과 시드가 공용 DB에 실행되는 사고를 막기 위해서다. `bootRun`에 `shared` 프로필을 넘기면 거부한다.
- **서버 쪽 검사:** 서버는 시작할 때 최종 DB 주소를 확인해, `localhost`가 아닌 주소는 `bootRunShared`로 켰을 때만 붙는다(`SharedDbGuard`). 환경 변수(`DB_HOST`, `SPRING_DATASOURCE_URL`)나 IDE에서 `ServerApplication`을 바로 실행해 공용 DB 주소가 들어가도 시작을 멈춘다. 운영 배포 때는 운영 프로필에서 이 검사를 끄는 예외가 필요하다.

`gradlew bootRun`은 `local` 프로필로 켜진다. 개발용 JWT 키를 쓰고 시험 계정을 넣는다.

| 계정 | 역할 |
| --- | --- |
| `worker01`~`worker05` | WORKER |
| `manager01`~`manager05` | MANAGER |

팀원마다 작업자·관리자 계정을 하나씩 정해 쓴다. 같은 계정을 두 사람이 쓰면 로그아웃이나 워치 등록이 서로 덮어쓴다. 비밀번호는 모든 계정이 같고, 저장소에 없으므로 팀 채널에서 확인한다. `local` 프로필이 아니면 시험 계정이 들어가지 않고, `JWT_SECRET`(32바이트 이상)이 없으면 서버가 시작되지 않는다.

API와 스키마 관리 방법은 [docs/guide.md](../docs/guide.md)의 "서버 DB"와 "서버 API"에 있다.

# server

Spring Boot 4.1 + Java 21 + MySQL 8 백엔드(`com.safeshift.server`).

1. `server/.env`(git 제외)에 로컬 개발용 값을 적는다(아래 예시).
2. 로컬 MySQL 8.0 켜기: `docker compose up -d --wait`
3. 실행: `./gradlew bootRun`(Windows: `.\gradlew.bat bootRun`). 로컬 DB에 붙는다.
4. 확인: `curl http://localhost:8081/api/health` → 200 `{"success":true,"message":"OK","data":{"db":"UP"}}`

```properties
# server/.env: 로컬 개발용. compose.yaml 기본값과 같다(비밀 값 아님).
DB_HOST=localhost
# 3306이 비어 있으면 3306, 다른 MySQL(Windows MySQL80 서비스 등)이 쓰고 있으면 3307
DB_PORT=3306
DB_NAME=safeshift
DB_USER=safeshift
DB_PASSWORD=safeshift
# 서버 포트는 기본 8081(팀 표준)이라 적지 않는다. 8081을 다른 프로그램이 쓰는 PC만 다른 값을 적는다.
# SERVER_PORT=8082
```

폰 앱은 기본으로 `http://localhost:8081`에 붙는다. 폰에서 `adb reverse tcp:8081 tcp:8081`을 하면 이 서버로 이어진다. `SERVER_PORT`를 바꾼 PC는 `adb reverse tcp:8081 tcp:<그 포트>`로 잇는다([docs/setup.md](../docs/setup.md) "폰에서 PC 서버에 붙기").

- **주석은 줄 맨 앞에만 쓴다.** 서버는 `.env`와 `.env.shared`를 `.properties` 형식으로 읽어 줄 맨 앞의 `#`만 주석으로 본다. `DB_PORT=3306  # 설명`처럼 값 뒤에 쓰면 `#` 뒤까지 값이 되어 서버가 DB에 붙지 못한다. `docker compose`는 값 뒤 주석을 지원해 컨테이너는 정상으로 뜨므로 원인을 찾기 어렵다(2026-11-09).

**2026-11-25부터 공용 DB에는 클라우드 VM의 공용 서버만 붙는다**([docs/deploy.md](../docs/deploy.md)). 서버 코드를 바꿔 공용 서버에 반영하려면 배포 담당이 `scripts/deploy-server.sh`로 다시 배포한다. 아래 `bootRunShared`는 그 전에 팀원 PC에서 공용 서버를 켜던 방법이고, 지금은 쓰지 않는다(클라우드의 옛 jar가 팀원 PC가 먼저 적용한 새 V 파일 때문에 멈출 수 있음).

공용 DB 값은 `server/.env`가 아니라 `server/.env.shared`(git 제외)에 적고, 값은 팀 채널에서 받는다. 팀원 PC에서 공용 DB로 켜는 방법은 `./gradlew bootRunShared` 하나였다(지금은 쓰지 않음, 위 안내).

```properties
# server/.env.shared: 공용 DB(MySQL 8.0). bootRunShared만 읽는다.
DB_HOST=호스트(jdbc:mysql://, 포트, DB 이름 제외)
DB_PORT=포트
DB_NAME=DB 이름
DB_USER=계정
DB_PASSWORD=비밀번호
# 공용 서버의 access 토큰 서명 키(32바이트 이상). 팀 채널의 값을 쓴다. 처음 만드는 사람은 openssl rand -base64 48
JWT_SECRET=키
# 8단계부터: FCM 발송용 Firebase 서비스 계정 키 파일 경로. 키는 저장소 밖 safe_shift_secret/에 둔다(docs/setup.md 4절 "Firebase")
FIREBASE_CREDENTIALS=../../safe_shift_secret/safe-shift-78307-firebase-adminsdk-....json
```

- **`FIREBASE_CREDENTIALS`가 없으면 푸시만 꺼진다**(8단계, 2026-11-11). 서버는 켜지고 알림 기록도 남지만 관리자 폰으로 FCM을 보내지 않는다(로그 "FCM 키가 없어 알림 N을 보내지 않습니다"). 키가 없는 팀원도 개발할 수 있게 하기 위해서다. 값이 있으면 켤 때 "FCM 발송을 켭니다(Firebase 프로젝트 safe-shift-78307)"가 나오고, 값이 있는데 파일을 읽지 못하면 시작을 멈춘다. 상대 경로는 `server/` 기준이다. 키 파일 내용은 로그·문서·채널 어디에도 붙이지 않는다.
- **`JWT_SECRET`이 있어야 공용 서버가 켜진다**(2026-11-09). 통합 시험은 폰들이 같은 Wi-Fi로 공용 서버에 접속하는 방식이라([docs/setup.md](../docs/setup.md) "같은 Wi-Fi로 공용 서버에 붙기") 같은 Wi-Fi의 다른 기기도 서버에 닿는다. `local` 프로필의 개발용 키는 저장소에 공개돼 있어, 그 키로 켜면 누구나 관리자 토큰을 만들 수 있다(개발용 키로 만든 관리자 토큰이 `local` 프로필에서는 200, `shared` 프로필에서는 401임을 확인). 그래서 `shared` 프로필은 `JWT_SECRET`을 반드시 읽고, `bootRunShared`도 키가 없으면 먼저 멈춘다.
- 팀원 모두 같은 키를 쓴다. 키가 달라도 서버는 켜지지만, 다른 팀원이 켠 공용 서버로 바뀌면 폰이 access 토큰을 한 번 갱신한다(refresh 토큰은 DB에 있어 로그인은 유지된다).

| 파일 | 내용 | 읽는 명령 |
| --- | --- | --- |
| `server/.env` | 로컬 개발용 값(`SERVER_PORT`, `DB_*`). 8단계부터 로컬 서버도 푸시를 보내려면 `FIREBASE_CREDENTIALS`(선택) | `gradlew bootRun`, `docker compose` |
| `server/.env.shared` | 공용 DB 값(`DB_*` 5개)과 공용 서버 키(`JWT_SECRET`). 8단계부터 FCM 키 경로(`FIREBASE_CREDENTIALS`). 팀 채널로만 공유 | `gradlew bootRunShared` |

- **평소 개발과 브랜치 시험:** 로컬 MySQL과 `gradlew bootRun`. 어느 브랜치든 공용 DB에 영향이 없다.
- **공용 DB 통합 시험:** `gradlew bootRunShared`. 아래가 모두 맞을 때만 실행되고, 아니면 이유를 알리고 멈춘다. 다른 브랜치나 커밋하지 않은 Flyway 파일과 시드가 공용 DB에 실행되는 사고를 막기 위해서다.
  - 지금 브랜치가 `main`이고 `origin/main`과 같다.
  - 커밋하지 않은 변경과 git에 추가하지 않은 새 파일이 없다(예: 커밋 전 `V3__test.sql`).
  - `server/src` 안에 `.gitignore`에 걸린 파일이 없다.
  - `server/.env.shared`가 있고, 그 안에 `JWT_SECRET`(32바이트 이상, 개발용 키가 아닌 값)이 있다.
- **`bootRun` 거부:** `bootRun`에 `--args`(`--spring.profiles.active`·`include`)나 `SPRING_PROFILES_ACTIVE`·`INCLUDE`로 `shared`나 `prod` 프로필을 넘기면 거부한다. 쉼표로 나눈 프로필 이름 전체로 비교한다(`production_copy` 같은 값에는 걸리지 않음).
- **서버 쪽 검사:** 서버는 시작할 때 최종 DB 주소를 확인해, `localhost`가 아닌 주소는 `bootRunShared`로 켰을 때만 붙는다(`SharedDbGuard`). 환경 변수(`DB_HOST`, `SPRING_DATASOURCE_URL`)나 IDE에서 `ServerApplication`을 바로 실행해 공용 DB 주소가 들어가도 시작을 멈춘다. 예외로 클라우드 VM의 `prod` 프로필은 공용 DB에 붙을 수 있다. 단 systemd가 넘기는 `-Dsafeshift.cloud-vm=true`가 있어야 하고, `local`·`shared`와 함께 켜거나 작업 폴더에 `.env`가 있거나 DB 주소에 TLS 강제(`sslMode=REQUIRED` 이상)가 없으면 멈춘다([docs/deploy.md](../docs/deploy.md) "1. 코드 준비"). `bootRun`에 `prod`를 넘겨도 거부한다.

**공용 DB 규칙**

- 공용 DB로 켜기 전에 `main`에서 `git pull`로 최신 코드를 받는다. `bootRunShared`는 받지 않았으면 멈춘다.
- 적용된 `V` 파일(`db/migration/`)은 고치지 않는다. 구조를 바꿀 때는 다음 번호의 `V` 파일을 추가한다. 시험 데이터(`db/seed-local/R__local_seed.sql`)는 반복 실행 파일이라 스키마가 바뀌면 함께 고친다. 고치면 다음 서버 시작 때 다시 실행된다.
- `V` 파일이나 시험 데이터를 바꾼 PR을 합친 뒤에는 모든 팀원이 `main`을 받고 나서 서버를 켠다. 받지 않은 코드로 켜면 서버가 시작되지 않는다. 시험 데이터가 바뀐 경우에는 공용 DB에 실패 기록까지 남아 최신 코드의 서버도 켜지지 않는다(2026-11-06 확인, 복구 방법은 [troubleshooting.md](../docs/troubleshooting.md) "DB 단순화").
- 계정 데이터를 바꾸는 `V` 파일(예: V6의 다시 동의 `UPDATE`)은 합친 뒤 다음 배포(2026-11-25 전에는 다음 `bootRunShared`) 때 바로 공용 DB에 적용된다. 배포 스크립트는 배포된 커밋과 비교해 바뀐 V 파일을 먼저 보여 준다. 수집 시험과 겹치지 않게 적용 날짜를 팀과 맞추고, 적용한 사람이 팀 채널에 알린다. 2026-11-10 기준 공용 DB는 V6까지 적용됐다.
- 테이블과 `flyway_schema_history`를 직접 바꾸지 않는다. 공용 DB에서 쓴 `DELETE`, `UPDATE`는 모든 팀원에게 바로 적용된다. 예외로 위의 실패 기록을 지울 때는 팀 채널에 알린 뒤 한 사람만 한다. 지우는 API가 없는 시험 데이터(예: 2026-11-11 통합 시험 구역)를 지울 때도 같다. 먼저 그 행을 가리키는 행이 0건인지 확인한다([troubleshooting.md](../docs/troubleshooting.md) "7단계").
- **DB의 시각은 UTC다**(2026-11-11). 서버가 쓴 근무·알림·하트비트 시각은 Workbench에서 한국 시간보다 9시간 이르게 보인다. SQL로 시각을 넣을 때는 `NOW()` 대신 `UTC_TIMESTAMP(3)`를 쓰고, 날짜별 집계는 `CONVERT_TZ(열, '+00:00', '+09:00')`로 바꿔서 한다([docs/guide.md](../docs/guide.md) "DB 시각은 UTC다").
- 공용 DB는 MySQL 8.0이다. SQL은 8.0에서 동작하게 쓴다. 정확한 버전은 공용 DB 8.0.26, 로컬 `mysql:8.0` 이미지는 받을 때의 최신 8.0 패치(2026-11-09 기준 8.0.46)다. 같은 8.0이라 SQL 문법 차이는 거의 없지만, 로컬에서 되고 공용 DB에서 안 되는 일이 생기면 이 차이를 먼저 의심한다.
- 2026-11-06 DB 단순화 때 한 번만 예외로 공용 DB를 비우고 V1을 다시 썼다. 그 이전 코드(`main` `bdc3f04` 이하)는 지금 DB에서 `Migration checksum mismatch for migration version 1`로 시작되지 않는다.

`gradlew bootRun`은 `local` 프로필로 켜진다. 개발용 JWT 키를 쓰고 시험 계정을 넣는다. `gradlew bootRunShared`도 `local,shared` 프로필로 켜지므로 공용 DB에도 같은 시험 계정이 들어간다. 시드 파일 첫 줄 주석도 이 뜻으로 고쳤다(2026-11-11, 구역 시각을 UTC로 바꾸면서 함께). 시드 파일은 주석만 바꿔도 Flyway 체크섬이 달라져 모든 DB에서 다시 실행된다. 구역 시드는 이름으로 중복을 막으므로, 공용 DB에서 관리자가 시드 구역(`A동 상차` 등)의 이름을 바꿨다면 시드가 다시 실행될 때 옛 이름의 구역이 새로 생긴다. 시드의 담당 구역 `UPDATE`도 이름으로 구역을 찾으므로, 담당 구역이 비어 있는 `manager01`·`manager02`는 새로 생긴 중복 구역에 배정된다. 그래서 시드가 바뀐 `main`으로 공용 서버를 켜기 전에 공용 DB의 구역 이름이 바뀌지 않았는지 확인한다(PR #52 리뷰).

| 계정 | 역할 |
| --- | --- |
| `worker01`~`worker05` | WORKER |
| `manager01`~`manager05` | MANAGER |

팀원마다 작업자·관리자 계정을 하나씩 정해 쓴다. 같은 계정을 두 사람이 쓰면 로그아웃이나 워치 등록이 서로 덮어쓴다. 비밀번호는 모든 계정이 같고, 저장소에 없으므로 팀 채널에서 확인한다. `local` 프로필이 아니면 시험 계정이 들어가지 않고, `JWT_SECRET`(32바이트 이상)이 없으면 서버가 시작되지 않는다.

API와 스키마 관리 방법은 [docs/guide.md](../docs/guide.md)의 "서버 DB"와 "서버 API"에 있다.

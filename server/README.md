# server

Spring Boot 4.1 + Java 21 + MySQL 8 백엔드(`com.safeshift.server`).

1. MySQL: `docker compose up -d --wait`
2. 실행: `./gradlew bootRun`(Windows: `.\gradlew.bat bootRun`)
3. 확인: `curl http://localhost:8080/api/health` → 200 `{"success":true,"message":"OK","data":{"db":"UP"}}`

DB 접속 정보는 `compose.yaml`과 `application.properties`의 로컬 기본값이다. 바꾸려면 환경 변수 `DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USER`, `DB_PASSWORD`를 쓰고, compose 쪽은 `server/.env`(git 제외)에 적는다.

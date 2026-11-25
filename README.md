# SAFE SHIFT

갤럭시 워치로 산업 현장 작업자의 생체 신호를 모니터링하고, 이상이 생기면 관리자에게 알리는 서비스다.

- 작업자와 관리자는 같은 폰 앱을 쓰고, 로그인한 계정의 역할에 따라 화면과 기능이 달라진다.
- 생체 신호는 작업자 폰 안에서만 저장하고 분석한다. 서버에는 작업자 상태(정상/경고)와 알림 기록만 올라간다.
- 계정은 미리 만들어 나눠 주므로 회원가입 기능은 없다.

## 폴더 구조

| 폴더 | 내용 | 기술 |
| --- | --- | --- |
| `phone/` | 작업자·관리자 공용 폰 앱 | Flutter + Android 네이티브(Kotlin) |
| `watch/` | 갤럭시 워치 앱(센서 수집, 알림 진동·취소) | Wear OS, Samsung Health Sensor SDK |
| `server/` | 로그인·역할 권한, 작업자 상태, 관리자 알림(FCM) | Spring Boot 4.1, MySQL 8 |
| `scripts/` | 공용 서버(클라우드 VM) 배포 스크립트 | Bash |
| `docs/` | 개발 가이드라인, 단계별 계획 | |

## 개발 순서

16단계(0~15)로 나눠 하나씩 진행한다. 단계마다 `step/NN-이름` 브랜치에서 작업하고, 완료 기준을 통과하면 `main`에 합친 뒤 `step-NN` 태그를 단다.

| 묶음 | 단계 |
| --- | --- |
| A. 기반 | 0 개발 환경 · 1 워치 통신 검증 · 2 서버·로그인·역할 분기 |
| B. 작업자 데이터 | 3 생체 신호 수신·표시 · 4 폰 내부 DB · 5 워치 연동·기기 상태 |
| C. 알림 파이프라인 | 6 폰 상태 엔진·서버 반영 · 7 관리자 화면 · 8 푸시 알림 · 9 SOS |
| D. 워치 확장 | 10 워치 앱 수정 · 11 10초 취소 흐름 |
| E. 기능 완성 | 12 (삭제) · 13 개인 기준선 분석기 · 14 운영 안정성 |
| F. 검증 | 15 통합 테스트와 평가 지표 측정 |

각 단계의 상세 내용과 완료 기준은 [docs/step-plan.md](docs/step-plan.md), 설계 배경·위험 요소·DB 설계는 [docs/guide.md](docs/guide.md)에 있다. 팀 개발 규칙은 [CONTRIBUTING.md](CONTRIBUTING.md), Claude와 함께 한 단계를 개발하는 순서는 [docs/dev-flow.md](docs/dev-flow.md), Claude Code로 작업할 때의 규칙은 [CLAUDE.md](CLAUDE.md), 단계별로 겪은 문제와 해결 방법은 [docs/troubleshooting.md](docs/troubleshooting.md)에 있다.

## 처음 설정할 때 주의할 점

처음 참여하면 [docs/setup.md](docs/setup.md)대로 개발 환경(JDK 21, 저장소 clone, 서명 키, 기기)을 준비한다.

- **패키지명과 서명 키:** 폰 앱과 워치 앱은 `applicationId`(`com.safeshift.app`)가 같고 같은 키로 서명해야 워치와 폰이 통신한다(Wear OS Data Layer). 그래서 서명 키는 팀 전체가 하나(`safeshift.jks`)를 함께 쓴다.
- **서명 키는 저장소에 올리지 않는다:** 키 파일과 `key.properties`는 저장소 옆 `signing/` 폴더에 두고 팀 내부 채널로 주고받는다. `*.jks`, `*.keystore`, `key.properties`는 `.gitignore`에도 들어 있다.
- **서버와 DB:** 평소 개발은 각자 로컬 MySQL 8.0(`server/compose.yaml`)과 `gradlew bootRun`으로 하고, 폰은 `adb reverse tcp:8081 tcp:8081`로 PC 서버에 붙는다. 팀 공용 서버는 2026-11-25부터 클라우드 VM(`https://54-116-227-19.sslip.io`)에서 돌고, 작업자·관리자 폰을 함께 쓰는 통합 시험은 이 주소로 빌드한 앱으로 한다. 서버 코드가 바뀌면 배포 담당이 `scripts/deploy-server.sh`로 다시 배포한다([docs/deploy.md](docs/deploy.md)). 자세한 내용은 [server/README.md](server/README.md)와 [docs/setup.md](docs/setup.md) "폰에서 PC 서버에 붙기", "같은 Wi-Fi로 공용 서버에 붙기".
- **실기기가 필요하다:** Samsung Health Sensor SDK는 에뮬레이터에서 동작하지 않는다. Galaxy Watch4 이상이 필요하고, 워치의 Health Platform에서 개발자 모드를 켜야 한다(Health Platform 버전 정보를 여러 번 탭).
- **산출문서:** 기획서·요구사항 정의서·DB 문서와 화면 시안(`safe-shift-v8.html`)의 최신본은 [docs/산출문서/](docs/산출문서/README.md)에 있다. 고친 내용도 이 폴더에 반영한다.
- **기존 앱 코드:** 기존 P-Safety 폰·워치 앱과 Samsung Sensor SDK는 팀원이 각자 가진 사본을 쓴다. 저장소와 같은 상위 폴더에 `app/`, `1.4.1/`, `signing/`, `docs/`로 둔다. `1.4.1/`과 `signing/`은 빌드가 직접 참조하므로 위치를 지켜야 한다. 기존 앱은 참고용이며, 필요한 파일만 단계마다 이 저장소로 복사해 온다.

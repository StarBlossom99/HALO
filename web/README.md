# 관리자 웹 대시보드 (`web/`)

폰 관리자 화면과 같은 기능을 브라우저에서 쓰는 화면이다(2026-11-23 팀 결정).
메뉴는 현장 현황, 위험 알림(확인·대응 완료), 작업자, 근무 시간표(시간표·근무 구역 관리), 근무 기록(CSV 저장)이고,
담당 구역은 왼쪽 메뉴 아래쪽 관리자 이름을 눌러 바꾼다.
기존 `/api/manager/**` API를 그대로 쓰고, 빌드 결과는 서버가 같은 주소(`http://localhost:8081/`)로 내보낸다.

화면은 HALO 디자인으로 바꾸는 중이다(2026-11-25~). 로그인 화면과 왼쪽 메뉴·위쪽 줄(시계)은 바꿨고, 각 탭 안은 아직 예전 화면이다.
시안 HTML은 저장소 밖에 있고, 시안과 다르게 만든 점과 보류한 점은 [진행 기록](../docs/progress-log.md) "HALO 웹 디자인"에 있다.

React 19 + Vite 6 + TypeScript로 만들고, Node.js 20 이상이 필요하다(설치: Windows `winget install OpenJS.NodeJS.LTS`, macOS `brew install node`).
서버만 빌드하는 팀원은 Node.js가 없어도 된다. 웹 빌드 결과가 없으면 서버는 API만 내보낸다.

## 명령

| 할 일 | macOS / Windows (PowerShell) |
| --- | --- |
| 의존성 설치(처음 한 번) | `cd web; npm install` |
| 개발 서버 (`http://localhost:5173`) | `cd web; npm run dev` |
| 타입 검사 | `cd web; npm run typecheck` |
| 빌드 → 서버에 넣기 | `cd web; npm run build` |

- **개발 서버**는 `/api` 요청을 `http://localhost:8081`로 넘긴다. 같은 주소처럼 동작하므로 CORS 설정이 필요 없다. 서버를 다른 포트로 켰으면 `SAFESHIFT_API=http://localhost:8082 npm run dev`(PowerShell: `$env:SAFESHIFT_API='http://localhost:8082'; npm run dev`)처럼 쓴다.
- **빌드** 결과는 `server/src/main/resources/static/`에 생긴다(git 제외). 그 뒤 서버를 켜면 `http://localhost:8081/`에서 열린다. 서버 보안 설정은 `/`, `/index.html`, `/assets/**`, `/favicon.svg`만 로그인 없이 열고, 데이터는 MANAGER 토큰이 있어야 받는다.

## 폰 관리자 화면과 다른 점

- **푸시가 없다.** 알림 푸시는 관리자 폰 FCM으로만 간다. 웹은 15초마다 다시 불러오고(근무 기록은 60초), 새 '확인 필요' 알림이 생기면 위쪽 띠·짧은 소리·탭 제목과 '위험 알림' 메뉴의 건수로 알린다. 브라우저는 페이지를 한 번 누르기 전에는 소리를 막으므로(새로고침으로 로그인을 되살린 경우 등) 그때는 위쪽에 '소리 켜기' 버튼이 보이고, 페이지 어디든 누르면 소리가 켜진다. 브라우저 탭이 안 보이면 쉬었다가 다시 보이면 바로 불러온다. 알림을 놓치지 않는 책임은 여전히 관리자 폰에 있다.
- **수신 보고를 하지 않는다.** `POST /api/manager/alerts/{id}/delivered`는 관리자 폰이 푸시를 받은 시각(3초 지연 측정)이라 웹은 부르지 않는다.
- **로그아웃은 이 브라우저 세션만 끝낸다**(`POST /api/auth/logout/session`, 이 세션에서 회전으로 이어진 토큰을 모두 지움). access 토큰이 만료됐으면 한 번 갱신한 뒤 보낸다. `/api/auth/logout`은 계정의 모든 refresh 토큰과 FCM 토큰을 지워, 웹에서 부르면 같은 관리자 폰이 푸시를 못 받는다.
- **토큰 보관:** access 토큰은 메모리에, refresh 토큰은 `sessionStorage`에 둔다. 새로고침해도 로그인이 남고 탭을 닫으면 지워진다. 갱신하는 순간 통신이 끊기거나 서버가 5xx로 답하면(서버 재시작 직후 등) 로그인을 유지하고 다음 새로고침에서 다시 시도한다(서버가 401·403으로 거절했을 때만 로그인 화면으로 간다).
- **관리자만 들어간다.** 작업자 계정으로 로그인하면 그 세션을 바로 끝내고 거부한다(작업자 폰 로그인에는 영향 없음). 첫 로그인 비밀번호 변경은 폰 앱에서 한다.
- 시각(위쪽 줄 시계 포함)은 브라우저 시간대와 상관없이 한국 시간으로 보인다.
- **브라우저에 남기는 편의 값**(`localStorage`, 이 브라우저에만): '아이디 저장'을 켰을 때의 아이디, 왼쪽 메뉴를 접었는지. 비밀번호·토큰은 넣지 않는다. 저장소를 못 쓰는 환경(사생활 보호 창 등)에서도 화면은 그대로 동작한다.
- 예전 주소 `#settings`는 '근무 시간표'로 연다(옛 '설정' 탭을 나눔).

## 파일

| 파일 | 내용 |
| --- | --- |
| `src/api.ts` | 서버 호출, 응답 봉투 풀기, 401이면 한 번 토큰 갱신(동시에 한 번만), 로그인·로그아웃 |
| `src/types.ts` | 서버 응답 형식과 화면 문구. 서버 `ReasonCode`·폰 `manager_api.dart`와 맞춘다 |
| `src/util.ts` | 한국 시간 표시, 날짜 계산, CSV 저장(BOM), 주기적 새로고침 훅 |
| `src/App.tsx` | 로그인 확인, 뼈대(왼쪽 메뉴·위쪽 줄 시계·새 알림 띠), 탭(주소 `#`), 상세 창, 새 알림 감시 |
| `src/Login.tsx` | 로그인 화면(HALO) |
| `src/Sidebar.tsx` | 왼쪽 메뉴: 메뉴·알림 건수, 접기, 아래쪽 관리자 이름·담당 구역·로그아웃 |
| `src/ManagedZoneDialog.tsx` | 담당 구역 고르기 창 |
| `src/icons.tsx`, `src/assets/halo-logo.png` | 메뉴 아이콘, HALO 로고(로그인·메뉴·탭 아이콘) |
| `src/tabs/*.tsx` | 탭 5개(`ScheduleTab`은 시간표와 근무 구역 관리) |
| `src/AlertDetail.tsx`, `src/WorkerDetail.tsx` | 알림 처리 창, 작업자 상세 창 |

서버에 사유 코드·알림 상태·처리 결과를 더하면 `src/types.ts`도 같이 고친다(폰 `manager_api.dart`와 같은 규칙).

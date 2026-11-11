# phone

작업자·관리자 공용 Flutter 폰 앱(`com.safeshift.app`). 스플래시 → 로그인 → 역할별 탭 순서로 이동한다. 탭 내용은 이후 단계에서 채운다. 워치 디버그 화면(`lib/common/debug/`)은 작업자 계정 메뉴의 "워치 디버그"로 들어간다.

- 실행: `flutter run` / APK: `flutter build apk --debug`. 서버 주소 기본값은 `http://localhost:8081`이다.
- 서버 주소: 개발 중에는 `http://localhost:8081`로 통일한다(2026-11-09). 폰에서 `adb reverse tcp:8081 tcp:8081`을 하면 PC의 서버로 이어져, 누가 빌드한 APK든 쓸 수 있고 Wi-Fi·방화벽 설정이 필요 없다. 다시 꽂거나 재부팅하면 풀리므로 다시 한다. 다른 서버에 붙일 때만 `--dart-define=API_BASE_URL=http://주소:포트`를 넘긴다. 자세한 방법은 [docs/setup.md](../docs/setup.md) "폰에서 PC 서버에 붙기".
- `http://`는 debug 빌드에서만 허용한다(`android/app/src/debug/AndroidManifest.xml`). release 빌드는 https 서버가 필요하다.
- 로그인: 토큰 저장과 로그인·갱신·로그아웃 요청은 네이티브 `AuthCore.kt`가 맡는다(2026-11-09, 채널 `com.safeshift.app/auth`). Dart `lib/common/auth/auth_service.dart`는 이 채널을 부르고 세션 값을 화면에 보여 주며, 로그인이 필요한 API 호출은 `lib/common/api/api_client.dart`가 맡는다. 서버가 토큰을 거절했을 때만 세션을 지우고, 서버에 닿지 못하면 유지한다.
    - 토큰을 네이티브에 두는 이유: refresh 토큰은 갱신에 쓰면 서버가 유예 시간(30분) 뒤에 무효로 만든다. 화면 없이 도는 네이티브 서비스(6단계 상태 전송·하트비트)와 Flutter가 토큰을 각자 들고 갱신하면, 한쪽이 옛 토큰을 들고 있다가 거절되어 로그아웃된다. 그래서 갱신은 `AuthCore` 한 곳에서 잠금을 걸고 차례로 한다. 네이티브 코드는 `AuthSession.get(context)`로 토큰을 읽고, 401을 받으면 `refresh(받은 access 토큰)` 뒤 `current()`를 다시 읽는다. 다른 쪽이 먼저 갱신했으면 서버에 보내지 않는다. 메인 스레드에서 부르지 않는다. 세션을 바꾸는 호출(로그인·갱신·로그아웃)만 잠금을 걸고, 읽기(`current()`)와 앱 시작의 세션 읽기는 잠금 없이 따로 처리해 갱신이 서버를 기다리는 동안에도 막히지 않는다.
    - 세션은 `shared_prefs/auth_session.xml`에 Android Keystore 키로 암호화해 둔다. 다시는 풀 수 없을 때(백업 복원, 키 분실, 저장값 손상)만 지우고, Keystore가 잠깐 오류를 내면 지우지 않는다. 이때 갱신은 `UNREACHABLE`로 답해 로그아웃되지 않는다. 2026-11-09 이전 버전이 `flutter_secure_storage`에 저장한 세션은 처음 켤 때 옮기고 그 키만 지운다(다시 로그인할 필요 없음).
    - 네이티브 HTTP는 Android의 평문 차단 규칙을 따른다. 예전 Dart `http`는 이 규칙을 받지 않아 release 빌드에서도 `http://`로 로그인됐지만, 이제는 위 규칙대로 debug 빌드에서만 된다.
- 네이티브 단위 테스트: `cd android && ./gradlew :app:testDebugUnitTest`(Windows: `.\gradlew.bat :app:testDebugUnitTest`). 로그인 세션 판정(`AuthCoreTest`, `HttpAuthServerTest`)을 기기 없이 검사한다. Dart 테스트(`flutter test`)는 네이티브를 가짜 채널로 바꿔 쓴다(`test/auth_test_helpers.dart`).
- 아이콘: SAFE SHIFT 로고로 교체했다(워치 앱과 같은 이미지).
- 서명: 디버그·릴리스 모두 저장소 옆 `signing/`의 팀 키를 쓴다(`android/app/build.gradle.kts`).
- 워치 통신: `play-services-wearable:19.0.0`을 쓴다. 네이티브는 `WatchLink.kt`, Dart는 `lib/common/watch/watch_link.dart`이고 채널은 `com.safeshift.app/watch` 하나다.
- 생체 신호: `WatchVitals.kt`가 청크 수신·ACK·신호별 최신값을 맡고, `WatchService.kt`(포그라운드 서비스)가 화면이 꺼져도 수신을 이어 간다. 작업자로 로그인하면 켜고 로그인 화면에서 끈다. 재부팅·앱 업데이트 뒤에는 네이티브 작업자 세션이 남아 있을 때만 다시 켠다. Dart는 `lib/worker/worker_vitals_controller.dart`로 최신값을 받는다.
- 저장(4단계): 받은 값은 `VitalsStore.kt`가 `vitals.db`의 `raw_samples`에 저장하고, 작업자 계정 메뉴 'CSV 내보내기'로 날짜별 CSV를 `Download/`에 만든다(`CsvExport.kt`). 청크는 번호를 `received_chunks`에 함께 남겨 재전송을 두 번 저장하지 않고, 저장에 성공한 청크만 ACK한다(`ChunkIntake.kt`). 시험 폰은 한 사람이 자기 작업자 계정으로만 쓴다(계정 구분이 없어 바꿔 쓰면 데이터가 섞인다).
- 상태 엔진(6단계): 네이티브 `StatusEngine`이 사유 3개(배터리·미착용·연결 끊김)를 판정하고, `StatusStore.kt`가 `status.db`의 `active_reasons`·`work_events`·`outbox`에 행마다 계정 번호를 두고 저장한다. 서버 보고는 outbox로 순서대로 보내고, 1분마다 하트비트를 보낸다. 7단계에 `daily_surveys`(근무 시작 설문)·`pvt_results`(반응 검사)를 같은 파일에 더했다. 근무 시작은 `lib/worker/work_start_screen.dart`(구역·건강 설문, 선택 반응 검사)에서 내고, 네이티브가 근무 시작 기록·설문·서버 보고를 한 트랜잭션으로 남긴다. 하트비트는 워치 배터리·마지막 수신 시각을 싣고, 응답의 `consentAgreed`가 거짓이면 저장을 멈추고 다시 동의 알림(`ConsentNotice.kt`)을 띄운다.
- 수집 동의: 동의서 본문은 `assets/consent/collection_consent.txt`이고 화면은 이 파일을 그대로 보인다. 앱은 켤 때와 로그인할 때 `/api/me`로 동의 값을 다시 읽어 동의 화면으로 보낸다. 동의서를 바꾸면 서버 V 파일로 작업자 동의를 거짓으로 돌려 다시 받는다(2026-11-10 V6). 새 동의서는 새 APK를 깔아야 보인다.
- 수신 기록: 생체 값 없이 표본 수와 측정 시각만 남긴다. 꺼내는 방법은 `adb exec-out run-as com.safeshift.app cat files/vitals_log.txt`다.
- 관리자 화면(7단계, `lib/manager/`): 탭 5개(현장 현황·작업자·위험 알림·근무 기록·설정). 화면 파일(`*_tab.dart`, `*_screen.dart`, `manager_widgets.dart`)은 기능 확인용이라 프론트 담당이 시안대로 다시 그린다. 서버 호출·모델(`manager_api.dart`), 지금 보는 구역과 15초 자동 새로고침(`manager_controller.dart`), CSV 만들기(`manager_csv.dart`, 네이티브 `DownloadFile.kt`가 `Download/`에 저장)는 그대로 쓴다.
- 비행기 모드 시험: `adb reverse`는 비행기 모드에서도 끊기지 않아 시험이 무의미하다. 같은 Wi-Fi에서 `flutter build apk --debug --dart-define=API_BASE_URL=http://<PC Wi-Fi 주소>:8081`로 빌드하고 `adb reverse --remove-all`로 터널을 지운 뒤 한다. 앱을 한 번 열어야 네이티브에도 새 주소가 들어간다.

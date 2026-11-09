# phone

작업자·관리자 공용 Flutter 폰 앱(`com.safeshift.app`). 스플래시 → 로그인 → 역할별 탭 순서로 이동한다. 탭 내용은 이후 단계에서 채운다. 워치 디버그 화면(`lib/common/debug/`)은 작업자 계정 메뉴의 "워치 디버그"로 들어간다.

- 실행: `flutter run` / APK: `flutter build apk --debug`. 서버 주소 기본값은 `http://localhost:8081`이다.
- 서버 주소: 개발 중에는 `http://localhost:8081`로 통일한다(2026-11-09). 폰에서 `adb reverse tcp:8081 tcp:8081`을 하면 PC의 서버로 이어져, 누가 빌드한 APK든 쓸 수 있고 Wi-Fi·방화벽 설정이 필요 없다. 다시 꽂거나 재부팅하면 풀리므로 다시 한다. 다른 서버에 붙일 때만 `--dart-define=API_BASE_URL=http://주소:포트`를 넘긴다. 자세한 방법은 [docs/setup.md](../docs/setup.md) "폰에서 PC 서버에 붙기".
- `http://`는 debug 빌드에서만 허용한다(`android/app/src/debug/AndroidManifest.xml`). release 빌드는 https 서버가 필요하다.
- 로그인: 세션은 `lib/common/auth/auth_service.dart`, 로그인이 필요한 API 호출은 `lib/common/api/api_client.dart`가 맡는다. 서버가 토큰을 거절했을 때만 세션을 지우고, 서버에 닿지 못하면 유지한다.
- 아이콘: SAFE SHIFT 로고로 교체했다(워치 앱과 같은 이미지).
- 서명: 디버그·릴리스 모두 저장소 옆 `signing/`의 팀 키를 쓴다(`android/app/build.gradle.kts`).
- 워치 통신: `play-services-wearable:19.0.0`을 쓴다. 네이티브는 `WatchLink.kt`, Dart는 `lib/common/watch/watch_link.dart`이고 채널은 `com.safeshift.app/watch` 하나다.
- 생체 신호: `WatchVitals.kt`가 청크 수신·ACK·신호별 최신값을 맡고, `WatchService.kt`(포그라운드 서비스)가 화면이 꺼져도 수신을 이어 간다. 작업자로 로그인하면 켜고 로그인 화면에서 끈다. 값은 저장하지 않으며 Dart는 `lib/worker/worker_vitals_controller.dart`로 받는다.
- 수신 기록: 생체 값 없이 표본 수와 측정 시각만 남긴다. 꺼내는 방법은 `adb exec-out run-as com.safeshift.app cat files/vitals_log.txt`다.

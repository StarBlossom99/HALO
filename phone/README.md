# phone

작업자·관리자 공용 Flutter 폰 앱(`com.safeshift.app`). 0단계에서 `flutter create`로 만들었고 지금은 빈 화면만 있다.

- 실행: `flutter run` / APK: `flutter build apk --debug`
- 아이콘: SAFE SHIFT 로고로 교체했다(워치 앱과 같은 이미지).
- 서명: 디버그·릴리스 모두 저장소 옆 `signing/`의 팀 키를 쓴다(`android/app/build.gradle.kts`).
- 워치 통신용 `play-services-wearable:19.0.0`이 미리 들어 있다(1단계부터 사용).

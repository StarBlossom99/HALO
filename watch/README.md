# watch

갤럭시 워치 앱. 기존 워치 앱 0.1.12(`../../app/P-Safety-Solution-Watch-App`)를 복사하고 0단계에서 아래만 바꿨다.

- `applicationId`를 `com.safeshift.app`으로 바꿨다. Kotlin 패키지와 `namespace`는 기존 `com.lifecare.p_safety_solution` 그대로다.
- 앱 이름을 `SAFE SHIFT`로 바꾸고 아이콘을 SAFE SHIFT 로고로 교체했다.
- 서명: 디버그·릴리스 모두 저장소 옆 `signing/`의 팀 키를 쓴다.
- Samsung SDK는 저장소에 넣지 않고 저장소 옆 `1.4.1/libs/samsung-health-sensor-api-1.4.1.aar`를 직접 참조한다.

1단계에서 통신 확인용으로 아래를 더했다.

- 측정 서비스의 메시지 리스너에 `/psafety/test` 분기를 넣었다. 회신의 받은 쪽은 `tracking`이다.
- 매니페스트 등록 `TestMessageListenerService`를 추가했다. 회신의 받은 쪽은 `listener`이다.

빌드: `./gradlew :app:installDebug`(Windows: `.\gradlew.bat :app:installDebug`). `local.properties`에 `sdk.dir`이 필요하다.

3단계(앱 0.1.13)에서 아래를 더했다.

- SDK의 지원 트래커 목록으로 EDA 지원 여부를 읽어 `watch_info`의 `eda`로 폰에 알린다. 2026-11-09 EDA를 범위에서 빼서 폰은 이 값을 쓰지 않고 일정에도 `eda`를 넣지 않는다.

0.1.20(2026-11-25): 근무 중(센서를 켜는 일정이 돌 때)에만 착용·배터리·`watch_info`를 저절로 보내고, 근무 밖에는 폰이 `set_interval`로 물을 때만 답한다. 받은 일정이 없으면 센서를 켜지 않는다.

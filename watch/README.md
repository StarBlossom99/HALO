# watch

갤럭시 워치 앱. 기존 워치 앱 0.1.12(`../../app/P-Safety-Solution-Watch-App`)를 복사하고 0단계에서 아래만 바꿨다.

- `applicationId`를 `com.safeshift.app`으로 바꿨다. Kotlin 패키지와 `namespace`는 기존 `com.lifecare.p_safety_solution` 그대로다.
- 앱 이름을 `SAFE SHIFT`로 바꾸고 아이콘을 SAFE SHIFT 로고로 교체했다.
- 서명: 디버그·릴리스 모두 저장소 옆 `signing/`의 팀 키를 쓴다.
- Samsung SDK는 저장소에 넣지 않고 저장소 옆 `1.4.1/libs/samsung-health-sensor-api-1.4.1.aar`를 직접 참조한다.

빌드: `./gradlew :app:installDebug`(Windows: `.\gradlew.bat :app:installDebug`). `local.properties`에 `sdk.dir`이 필요하다.

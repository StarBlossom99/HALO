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

0.1.26(2026-12-02): 근무 종료를 폰 없이 맞은 워치의 측정 멈춤 기준을 "근처(`isNearby`) 폰이 30분 안 보임"(0.1.21, PR #164)에서 "폰이 30분 받아 주지 않음"으로 바꿨다. 받아 줌은 청크 ACK, 근무 중 1분마다 오는 `set_interval`, `restart_sensors`, 일정(`set_day_plan`·`set_schedule`)이고 모두 작업자로 로그인한 폰만 보낸다(`DeviceNoticeWatcher.onPhoneActive`·`onPhoneContact`). 폰 블루투스만 꺼지고 Wi-Fi·클라우드로 ACK가 오는 동안에는 멈추지 않고, 끊긴 채 근무를 끝내고 로그아웃한 폰이 근처에 있어도 30분 뒤 멈춘다. 멈춘 동안에도 ACK받지 못한 청크는 20초마다 다시 보내므로, 폰이 다시 받으면 ACK가 와서 지금 구간부터 이어 잰다. 워치 로그는 멈출 때 `PHONE_SILENT <초>s`, 풀릴 때 `PHONE_ACTIVE_AGAIN`(그 뒤 `DAY_PLAN_PAUSED phone_away`·`DAY_PLAN_UNPAUSED`는 그대로)이다. 워치↔폰 메시지 형식은 바뀌지 않았다.

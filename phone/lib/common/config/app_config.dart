/// 빌드할 때 정하는 앱 설정.
class AppConfig {
  AppConfig._();

  /// 서버 주소. 개발 중에는 기본값을 쓰고, 폰에서 `adb reverse tcp:8081 tcp:8081`로
  /// PC의 서버(기본 포트 8081)에 잇는다(docs/setup.md "폰에서 PC 서버에 붙기").
  /// 다른 서버에 붙일 때만 넘긴다.
  ///
  ///   flutter run --dart-define=API_BASE_URL=http://192.168.0.10:8081
  static const String apiBaseUrl = String.fromEnvironment(
    'API_BASE_URL',
    defaultValue: 'http://localhost:8081',
  );

  /// 시연판 빌드인지(C-16, 2026-11-26 팀 결정). 참이면 작업자 '내 정보'의 시험용 메뉴(CSV 내보내기·수집 기록·
  /// 상태 엔진 디버그·워치 디버그)를 숨긴다. CSV 내보내기는 생체 원시값을 파일로 꺼내는 입구라 시연판에는 두지 않는다.
  /// 회복탄력성 수집은 지금도 CSV 내보내기를 쓰므로 기본값은 거짓이고, 시연판만 이렇게 빌드한다.
  ///
  ///   flutter build apk --release --dart-define=DEMO_BUILD=true --dart-define=API_BASE_URL=<서버 주소>
  static const bool demoBuild = bool.fromEnvironment('DEMO_BUILD');
}

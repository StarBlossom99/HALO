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
}

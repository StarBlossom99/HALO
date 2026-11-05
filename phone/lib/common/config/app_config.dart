/// 빌드할 때 정하는 앱 설정.
class AppConfig {
  AppConfig._();

  /// 서버 주소. 실기기에서는 PC의 IP로 넘긴다.
  ///
  ///   flutter run --dart-define=API_BASE_URL=http://192.168.0.10:8080
  static const String apiBaseUrl = String.fromEnvironment(
    'API_BASE_URL',
    defaultValue: 'http://localhost:8080',
  );
}

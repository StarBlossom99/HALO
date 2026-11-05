import 'dart:convert';

import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:http/http.dart' as http;

import '../config/app_config.dart';

/// 토큰 갱신 결과.
enum RefreshOutcome {
  /// 새 토큰을 받았다.
  refreshed,

  /// 서버가 토큰을 거절했다. 다시 로그인해야 한다.
  rejected,

  /// 서버에 닿지 못했다. 토큰이 틀렸다는 뜻이 아니므로 세션을 유지한다.
  unreachable,
}

/// 로그인 결과. 실패하면 [message]에 화면에 보여 줄 문구가 있다.
class AuthResult {
  const AuthResult({required this.success, this.message});

  final bool success;
  final String? message;
}

/// 로그인 세션을 관리한다. 토큰과 사용자 정보를 secure storage에 보관하고 로그인·갱신·로그아웃을 호출한다.
///
/// 이 세 호출은 [ApiClient]를 거치지 않는다. 로그인은 토큰이 없고, 갱신을 ApiClient의 401 재시도로
/// 보내면 갱신이 갱신을 다시 부르게 되기 때문이다.
class AuthService {
  AuthService._();

  /// 앱 전체에서 하나만 쓰는 인스턴스.
  static final AuthService instance = AuthService._();

  // 앱의 FlutterSecureStorage는 모두 같은 기본 옵션을 써야 한다. 플러그인이 프로세스에서 처음 본
  // 옵션에 고정되어, 옵션을 섞으면 저장된 값이 시작 순서에 따라 비어 보인다(기존 앱 2026-10-05 확인).
  static const _storage = FlutterSecureStorage();
  static const _keyAccessToken = 'access_token';
  static const _keyRefreshToken = 'refresh_token';
  static const _keyUserId = 'user_id';
  static const _keyLoginId = 'login_id';
  static const _keyName = 'name';
  static const _keyRole = 'role';

  String? _accessToken;
  String? _refreshToken;
  int? _userId;
  String? _loginId;
  String? _name;
  String? _role;
  bool _restored = false;

  // 진행 중인 갱신 요청. 비어 있지 않으면 새 요청을 보내지 않고 이 결과를 함께 기다린다.
  Future<RefreshOutcome>? _refreshInFlight;

  String? get accessToken => _accessToken;
  int? get userId => _userId;
  String? get loginId => _loginId;
  String? get name => _name;

  /// 서버가 준 역할(WORKER, MANAGER).
  String? get role => _role;

  bool get isLoggedIn => _accessToken != null;

  /// 저장된 세션을 메모리로 읽는다. 처음 호출할 때만 실행한다.
  ///
  /// secure storage 읽기는 기기에 따라 멈출 수 있어 시간 제한을 둔다. 시간이 넘으면 세션이 없는 것으로 보고
  /// 로그인 화면으로 간다. 앱이 켜지지 않는 것보다 낫기 때문이다.
  Future<void> restoreSession() async {
    if (_restored) return;
    _restored = true;
    try {
      final results = await Future.wait([
        _storage.read(key: _keyAccessToken),
        _storage.read(key: _keyRefreshToken),
        _storage.read(key: _keyUserId),
        _storage.read(key: _keyLoginId),
        _storage.read(key: _keyName),
        _storage.read(key: _keyRole),
      ]).timeout(const Duration(seconds: 5));
      _accessToken = results[0];
      _refreshToken = results[1];
      _userId = results[2] == null ? null : int.tryParse(results[2]!);
      _loginId = results[3];
      _name = results[4];
      _role = results[5];
    } catch (_) {
      // 읽기 실패나 시간 초과는 세션 없음으로 처리한다.
    }
  }

  /// 로그인하고 세션을 저장한다.
  Future<AuthResult> login(String loginId, String password) async {
    try {
      final response = await http
          .post(
            Uri.parse('${AppConfig.apiBaseUrl}/api/auth/login'),
            headers: {'Content-Type': 'application/json'},
            body: jsonEncode({'loginId': loginId, 'password': password}),
          )
          .timeout(const Duration(seconds: 10));
      final decoded = jsonDecode(response.body) as Map<String, dynamic>;
      final success = decoded['success'] as bool? ?? false;
      if (!success) {
        return AuthResult(success: false, message: decoded['message'] as String? ?? '로그인에 실패했습니다');
      }
      final data = decoded['data'] as Map<String, dynamic>;
      await _saveSession(
        accessToken: data['accessToken'] as String,
        refreshToken: data['refreshToken'] as String,
        userId: data['userId'] as int,
        loginId: data['loginId'] as String,
        name: data['name'] as String,
        role: data['role'] as String,
      );
      return const AuthResult(success: true);
    } catch (_) {
      return const AuthResult(success: false, message: '서버에 연결할 수 없습니다');
    }
  }

  /// access 토큰을 갱신한다. 동시에 불러도 요청은 하나만 보낸다.
  ///
  /// 서버는 refresh 토큰을 한 번만 받으므로, 같은 토큰으로 두 번 보내면 늦은 쪽이 거절되어 멀쩡한 세션이
  /// 지워진다. 세션을 끝내는 결과는 [RefreshOutcome.rejected]뿐이다.
  Future<RefreshOutcome> refreshSession() {
    return _refreshInFlight ??= _doRefresh().whenComplete(() => _refreshInFlight = null);
  }

  /// 실제 갱신 요청. 응답을 해석해 [RefreshOutcome]으로 바꾼다.
  Future<RefreshOutcome> _doRefresh() async {
    final refreshToken = _refreshToken;
    if (refreshToken == null) return RefreshOutcome.rejected;
    final http.Response response;
    try {
      response = await http
          .post(
            Uri.parse('${AppConfig.apiBaseUrl}/api/auth/refresh'),
            headers: {'Content-Type': 'application/json'},
            body: jsonEncode({'refreshToken': refreshToken}),
          )
          .timeout(const Duration(seconds: 10));
    } catch (_) {
      return RefreshOutcome.unreachable;
    }
    if (response.statusCode >= 500) return RefreshOutcome.unreachable;
    try {
      final decoded = jsonDecode(response.body) as Map<String, dynamic>;
      final success = decoded['success'] as bool? ?? false;
      if (!success) return RefreshOutcome.rejected;
      final data = decoded['data'] as Map<String, dynamic>;
      _accessToken = data['accessToken'] as String;
      _refreshToken = data['refreshToken'] as String;
      await Future.wait([
        _storage.write(key: _keyAccessToken, value: _accessToken),
        _storage.write(key: _keyRefreshToken, value: _refreshToken),
      ]);
      return RefreshOutcome.refreshed;
    } catch (_) {
      // JSON이 아닌 본문(프록시 오류 화면 등)은 토큰에 대한 판정이 아니다.
      return response.statusCode == 401 || response.statusCode == 403
          ? RefreshOutcome.rejected
          : RefreshOutcome.unreachable;
    }
  }

  /// 로그아웃한다. 서버 호출이 실패해도 폰의 세션은 지운다.
  Future<void> logout() async {
    final token = _accessToken;
    if (token != null) {
      try {
        await http
            .post(
              Uri.parse('${AppConfig.apiBaseUrl}/api/auth/logout'),
              headers: {'Authorization': 'Bearer $token'},
            )
            .timeout(const Duration(seconds: 10));
      } catch (_) {
        // 폰 세션은 아래에서 어차피 지운다.
      }
    }
    await _clearSession();
  }

  /// 세션을 메모리와 secure storage에 저장한다.
  Future<void> _saveSession({
    required String accessToken,
    required String refreshToken,
    required int userId,
    required String loginId,
    required String name,
    required String role,
  }) async {
    _accessToken = accessToken;
    _refreshToken = refreshToken;
    _userId = userId;
    _loginId = loginId;
    _name = name;
    _role = role;
    await Future.wait([
      _storage.write(key: _keyAccessToken, value: accessToken),
      _storage.write(key: _keyRefreshToken, value: refreshToken),
      _storage.write(key: _keyUserId, value: userId.toString()),
      _storage.write(key: _keyLoginId, value: loginId),
      _storage.write(key: _keyName, value: name),
      _storage.write(key: _keyRole, value: role),
    ]);
  }

  /// 세션을 지운다. 로그인 화면의 아이디 칸을 미리 채우도록 아이디만 남긴다.
  Future<void> _clearSession() async {
    _accessToken = null;
    _refreshToken = null;
    _userId = null;
    _name = null;
    _role = null;
    await Future.wait([
      _storage.delete(key: _keyAccessToken),
      _storage.delete(key: _keyRefreshToken),
      _storage.delete(key: _keyUserId),
      _storage.delete(key: _keyName),
      _storage.delete(key: _keyRole),
    ]);
  }
}

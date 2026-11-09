import 'package:flutter/services.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';

import '../config/app_config.dart';

/// 토큰 갱신 결과. 네이티브 `RefreshOutcome`과 이름이 같다.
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

/// 로그인 세션을 화면에 보여 주고 로그인·갱신·로그아웃을 요청한다.
///
/// 토큰을 저장하고 서버에 로그인·갱신·로그아웃을 보내는 것은 네이티브 `AuthCore`(AuthCore.kt)다(2026-11-09).
/// refresh 토큰은 갱신에 쓰면 서버가 유예 시간(30분) 뒤에 무효로 만든다. 화면 없이 도는 네이티브 서비스(6단계)와
/// 이 클래스가 토큰을 각자 들고 갱신하면, 옛 토큰을 들고 있던 쪽이 유예가 지난 뒤 거절되어 세션이 끝난다. 그래서 갱신은 네이티브 한 곳에서만 하고, 이 클래스는 네이티브가
/// 돌려준 세션을 메모리에 들고 있다.
class AuthService {
  AuthService._();

  /// 앱 전체에서 하나만 쓰는 인스턴스.
  static final AuthService instance = AuthService._();

  // 네이티브 세션 채널. 이름은 AuthChannel.kt와 같아야 한다.
  static const _channel = MethodChannel('com.safeshift.app/auth');

  // 2026-11-09 이전 버전은 토큰을 여기에 저장했다. 처음 켤 때 네이티브로 옮기고 지운다.
  // 앱의 FlutterSecureStorage는 모두 같은 기본 옵션을 써야 한다. 플러그인이 프로세스에서 처음 본
  // 옵션에 고정되어, 옵션을 섞으면 저장된 값이 시작 순서에 따라 비어 보인다(기존 앱 2026-10-05 확인).
  static const _legacyStorage = FlutterSecureStorage();
  static const _legacyKeys = ['access_token', 'refresh_token', 'user_id', 'login_id', 'name', 'role'];

  String? _accessToken;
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

  /// 네이티브에 저장된 세션을 메모리로 읽는다. 처음 호출할 때만 실행한다.
  ///
  /// 기기에 따라 저장소 읽기가 멈출 수 있어 시간 제한을 둔다. 시간이 넘으면 세션이 없는 것으로 보고
  /// 로그인 화면으로 간다. 앱이 켜지지 않는 것보다 낫기 때문이다.
  Future<void> restoreSession() async {
    if (_restored) return;
    _restored = true;
    try {
      await _restore().timeout(const Duration(seconds: 5));
    } catch (_) {
      // 읽기 실패나 시간 초과는 세션 없음으로 처리한다.
    }
  }

  Future<void> _restore() async {
    var snapshot = await _channel.invokeMapMethod<String, Object?>('restore', {'baseUrl': AppConfig.apiBaseUrl});
    final legacy = await _readLegacy();
    if (legacy != null) {
      snapshot = await _channel.invokeMapMethod<String, Object?>('importLegacy', legacy);
      await Future.wait(_legacyKeys.map((key) => _legacyStorage.delete(key: key)));
    }
    _applySnapshot(snapshot);
  }

  /// 예전 버전이 저장한 세션. 남은 값이 하나도 없으면 null이다.
  Future<Map<String, Object?>?> _readLegacy() async {
    final values = await Future.wait(_legacyKeys.map((key) => _legacyStorage.read(key: key)));
    if (values.every((value) => value == null)) return null;
    final [access, refresh, userId, loginId, name, role] = values;
    final parsedUserId = userId == null ? null : int.tryParse(userId);
    final complete =
        access != null && refresh != null && parsedUserId != null && loginId != null && name != null && role != null;
    return {
      'session': complete
          ? {
              'accessToken': access,
              'refreshToken': refresh,
              'userId': parsedUserId,
              'loginId': loginId,
              'name': name,
              'role': role,
            }
          : null,
      'loginId': loginId,
    };
  }

  /// 로그인하고 세션을 저장한다.
  Future<AuthResult> login(String loginId, String password) async {
    try {
      final result = await _channel.invokeMapMethod<String, Object?>(
        'login',
        {'baseUrl': AppConfig.apiBaseUrl, 'loginId': loginId, 'password': password},
      );
      final session = result?['session'] as Map<Object?, Object?>?;
      if (session == null) {
        return AuthResult(success: false, message: result?['message'] as String? ?? '로그인에 실패했습니다');
      }
      _applySession(session);
      return const AuthResult(success: true);
    } catch (_) {
      return const AuthResult(success: false, message: '서버에 연결할 수 없습니다');
    }
  }

  /// access 토큰을 갱신한다. 동시에 불러도 요청은 하나만 보낸다.
  ///
  /// 네이티브는 지금 들고 있는 access 토큰을 받아, 다른 쪽이 이미 갱신했으면 서버에 보내지 않고 새 토큰을
  /// 돌려준다. 세션을 끝내는 결과는 [RefreshOutcome.rejected]뿐이다.
  Future<RefreshOutcome> refreshSession() {
    return _refreshInFlight ??= _doRefresh().whenComplete(() => _refreshInFlight = null);
  }

  Future<RefreshOutcome> _doRefresh() async {
    if (_accessToken == null) return RefreshOutcome.rejected;
    try {
      final result = await _channel.invokeMapMethod<String, Object?>('refresh', {'staleAccessToken': _accessToken});
      final outcome = switch (result?['outcome']) {
        'REFRESHED' => RefreshOutcome.refreshed,
        'REJECTED' => RefreshOutcome.rejected,
        _ => RefreshOutcome.unreachable,
      };
      final session = result?['session'] as Map<Object?, Object?>?;
      if (outcome == RefreshOutcome.refreshed && session != null) _applySession(session);
      return outcome;
    } catch (_) {
      // 채널 오류는 토큰에 대한 판정이 아니다.
      return RefreshOutcome.unreachable;
    }
  }

  /// 로그아웃한다. 서버 호출이 실패해도 폰의 세션은 지운다.
  Future<void> logout() async {
    try {
      await _channel.invokeMethod<void>('logout');
    } catch (_) {
      // 메모리의 세션은 아래에서 어차피 지운다.
    }
    // 로그인 화면의 아이디 칸을 미리 채우도록 아이디만 남긴다.
    _accessToken = null;
    _userId = null;
    _name = null;
    _role = null;
  }

  /// 네이티브의 `{session, loginId}`를 메모리에 반영한다.
  void _applySnapshot(Map<String, Object?>? snapshot) {
    _loginId = snapshot?['loginId'] as String? ?? _loginId;
    final session = snapshot?['session'] as Map<Object?, Object?>?;
    if (session != null) _applySession(session);
  }

  void _applySession(Map<Object?, Object?> session) {
    _accessToken = session['accessToken'] as String;
    _userId = (session['userId'] as num).toInt();
    _loginId = session['loginId'] as String;
    _name = session['name'] as String;
    _role = session['role'] as String;
  }
}

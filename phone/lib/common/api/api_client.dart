import 'dart:async';
import 'dart:convert';

import 'package:http/http.dart' as http;

import '../auth/auth_service.dart';
import '../config/app_config.dart';

/// API 호출 실패. 응답을 받지 못했으면 [statusCode]는 0이다.
class ApiException implements Exception {
  const ApiException(this.statusCode, this.message, {this.code});

  final int statusCode;
  final String message;

  /// 같은 상태 코드 안에서 이유를 가르는 서버 구분 코드(응답 `data.code`, 예: `CONSENT_REQUIRED`). 없으면 null이다.
  final String? code;

  @override
  String toString() => 'ApiException($statusCode): $message';
}

/// 로그인이 필요한 API를 호출한다.
///
/// access 토큰을 붙이고 `{success, message, data}`를 풀어 준다. 401이면 토큰을 한 번 갱신해 다시 보내고,
/// refresh 토큰까지 거절되면 [onSessionExpired]로 알려 화면이 로그인으로 돌아가게 한다.
class ApiClient {
  ApiClient._();

  /// 앱 전체에서 하나만 쓰는 인스턴스.
  static final ApiClient instance = ApiClient._();

  final _sessionExpiredController = StreamController<void>.broadcast();

  // 세션 만료를 이미 알렸으면 true다. 밀린 요청들이 같은 만료를 여러 번 알려 화면이 겹쳐 이동하는 것을 막는다.
  bool _sessionExpiredFired = false;

  /// 세션을 되살릴 수 없을 때 신호를 보낸다. 이때 폰의 세션은 이미 지워져 있다.
  Stream<void> get onSessionExpired => _sessionExpiredController.stream;

  /// GET 요청을 보내고 `data`를 [parse]로 바꿔 돌려준다.
  Future<T> get<T>(String path, T Function(dynamic data) parse) {
    return _send('GET', path, null, parse);
  }

  /// POST 요청을 보내고 `data`를 [parse]로 바꿔 돌려준다.
  Future<T> post<T>(String path, Object? body, T Function(dynamic data) parse) {
    return _send('POST', path, body, parse);
  }

  /// PATCH 요청을 보내고 `data`를 [parse]로 바꿔 돌려준다. 관리자 알림 처리·구역 수정에 쓴다(7단계).
  Future<T> patch<T>(String path, Object? body, T Function(dynamic data) parse) {
    return _send('PATCH', path, body, parse);
  }

  /// PUT 요청을 보내고 `data`를 [parse]로 바꿔 돌려준다. 관리자 근무 시간표 입력에 쓴다(2026-11-17 시안 v8 '시간표' 탭).
  Future<T> put<T>(String path, Object? body, T Function(dynamic data) parse) {
    return _send('PUT', path, body, parse);
  }

  /// 요청을 보낸다. 401 재시도는 [isRetry]로 한 번만 한다.
  Future<T> _send<T>(
    String method,
    String path,
    Object? body,
    T Function(dynamic data) parse, {
    bool isRetry = false,
  }) async {
    if (!AuthService.instance.isLoggedIn) {
      // 세션이 끝난 줄 이미 알고 있으므로 서버에 묻지 않고, 만료 신호도 다시 보내지 않는다.
      throw const ApiException(401, '세션이 만료되었습니다. 다시 로그인해 주세요.');
    }
    // 다시 로그인했으면 다음 만료를 알릴 수 있게 되돌린다.
    _sessionExpiredFired = false;

    final uri = Uri.parse('${AppConfig.apiBaseUrl}$path');
    final headers = <String, String>{
      'Content-Type': 'application/json',
      'Authorization': 'Bearer ${AuthService.instance.accessToken}',
    };

    final http.Response response;
    try {
      response = await switch (method) {
        'GET' => http.get(uri, headers: headers),
        'POST' => http.post(uri, headers: headers, body: body == null ? null : jsonEncode(body)),
        'PATCH' => http.patch(uri, headers: headers, body: body == null ? null : jsonEncode(body)),
        'PUT' => http.put(uri, headers: headers, body: body == null ? null : jsonEncode(body)),
        _ => throw UnsupportedError('지원하지 않는 메서드: $method'),
      }.timeout(const Duration(seconds: 10));
    } on UnsupportedError {
      rethrow;
    } catch (_) {
      throw const ApiException(0, '서버에 연결할 수 없습니다');
    }

    if (response.statusCode == 401 && !isRetry) {
      final outcome = await AuthService.instance.refreshSession();
      if (outcome == RefreshOutcome.refreshed) {
        return _send(method, path, body, parse, isRetry: true);
      }
      // 서버에 닿지 못한 것은 세션이 끝났다는 증거가 아니므로 세션을 지우지 않는다.
      if (outcome == RefreshOutcome.unreachable) {
        throw const ApiException(0, '서버에 연결할 수 없습니다');
      }
      await AuthService.instance.logout();
      if (!_sessionExpiredFired) {
        _sessionExpiredFired = true;
        _sessionExpiredController.add(null);
      }
      throw const ApiException(401, '세션이 만료되었습니다. 다시 로그인해 주세요.');
    }

    final Map<String, dynamic> decoded;
    try {
      decoded = jsonDecode(response.body) as Map<String, dynamic>;
    } on FormatException {
      // 프록시 오류 화면처럼 JSON이 아닌 응답이다.
      throw ApiException(response.statusCode, '요청에 실패했습니다');
    }
    final success = decoded['success'] as bool? ?? false;
    if (!success) {
      final data = decoded['data'];
      throw ApiException(
        response.statusCode,
        decoded['message'] as String? ?? '요청에 실패했습니다',
        code: data is Map<String, dynamic> ? data['code'] as String? : null,
      );
    }
    return parse(decoded['data']);
  }
}

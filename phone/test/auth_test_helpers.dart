import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:safe_shift/common/auth/auth_service.dart';

/// 서버 응답 처리 함수. 요청을 받아 가짜 응답을 돌려준다.
typedef FakeServer = http.Response Function(http.Request request);

/// [body] 안의 모든 HTTP 호출을 [server]로 보낸다. 로그인·갱신은 HTTP가 아니라 [FakeNativeAuth]로 간다.
Future<T> withServer<T>(FakeServer server, Future<T> Function() body) {
  return http.runWithClient(body, () => MockClient((request) async => server(request)));
}

/// 한글 메시지가 깨지지 않게 UTF-8로 만든 JSON 응답.
http.Response jsonResponse(int status, Map<String, Object?> body) {
  return http.Response.bytes(
    utf8.encode(jsonEncode(body)),
    status,
    headers: {'content-type': 'application/json; charset=utf-8'},
  );
}

/// 네이티브가 돌려주는 세션 값.
Map<String, Object?> sessionMap({String access = 'access-1', String role = 'WORKER', String loginId = 'tester'}) {
  return {
    'accessToken': access,
    'refreshToken': 'refresh-of-$access',
    'userId': 1,
    'loginId': loginId,
    'name': '시험',
    'role': role,
  };
}

/// 네이티브 `AuthChannel`(AuthChannel.kt) 흉내. 서버 응답 해석은 네이티브 단위 테스트(AuthCoreTest)가 검사하고,
/// 여기서는 Flutter 쪽이 채널 결과를 어떻게 쓰는지만 본다.
class FakeNativeAuth {
  static const _channel = MethodChannel('com.safeshift.app/auth');

  /// 저장된 세션. 없으면 null이다.
  Map<String, Object?>? session;

  /// 마지막 로그인 아이디.
  String? lastLoginId;

  /// 로그인 결과. 기본은 성공이다.
  Map<String, Object?> Function(String loginId, String password, String role) onLogin =
      (loginId, _, role) => {'session': sessionMap(loginId: loginId, role: role), 'message': null};

  /// 다음 로그인의 역할.
  String loginRole = 'WORKER';

  /// 서버가 갱신에 어떻게 답하는지. REFRESHED, REJECTED, UNREACHABLE.
  String refreshAnswer = 'REFRESHED';

  /// true면 갱신 호출이 채널 오류를 낸다.
  bool refreshThrows = false;

  /// 서버로 보낸 갱신 횟수.
  int serverRefreshes = 0;

  /// 마지막 갱신 호출의 staleAccessToken.
  String? lastStaleToken;

  /// importLegacy로 받은 값.
  Map<Object?, Object?>? imported;

  int _nextAccess = 2;

  /// 채널을 가짜로 바꾼다. 테스트가 끝나면 되돌린다.
  void install() {
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(_channel, _handle);
    addTearDown(() => messenger.setMockMethodCallHandler(_channel, null));
  }

  Future<Object?> _handle(MethodCall call) async {
    // 네이티브는 작업 스레드에서 처리하므로 바로 답하지 않는다.
    await Future<void>.delayed(Duration.zero);
    final args = (call.arguments as Map<Object?, Object?>?) ?? const {};
    switch (call.method) {
      case 'restore':
        return {'session': session, 'loginId': lastLoginId};
      case 'importLegacy':
        imported = args;
        final legacy = args['session'] as Map<Object?, Object?>?;
        if (legacy != null && session == null) session = legacy.cast<String, Object?>();
        lastLoginId ??= (legacy?['loginId'] ?? args['loginId']) as String?;
        return {'session': session, 'loginId': lastLoginId};
      case 'login':
        final result = onLogin(args['loginId'] as String, args['password'] as String, loginRole);
        if (result['session'] != null) {
          session = result['session'] as Map<String, Object?>;
          lastLoginId = session!['loginId'] as String;
        }
        return result;
      case 'refresh':
        if (refreshThrows) throw PlatformException(code: 'auth_failed');
        lastStaleToken = args['staleAccessToken'] as String?;
        final current = session;
        if (current == null) return {'outcome': 'REJECTED', 'session': null};
        if (lastStaleToken != null && current['accessToken'] != lastStaleToken) {
          return {'outcome': 'REFRESHED', 'session': current};
        }
        serverRefreshes++;
        switch (refreshAnswer) {
          case 'REFRESHED':
            session = sessionMap(access: 'access-${_nextAccess++}', role: current['role'] as String);
          case 'REJECTED':
            session = null;
        }
        return {'outcome': refreshAnswer, 'session': session};
      case 'logout':
        session = null;
        return null;
    }
    throw MissingPluginException(call.method);
  }
}

/// 세션이 있는 상태를 만든다.
Future<void> logIn(FakeNativeAuth native, {String role = 'WORKER'}) async {
  native.loginRole = role;
  await AuthService.instance.login('tester', 'pw');
}

/// 다음 테스트에 영향이 없도록 세션을 지운다.
Future<void> clearSession() => AuthService.instance.logout();

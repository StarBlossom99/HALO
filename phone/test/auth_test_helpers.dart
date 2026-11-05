import 'dart:convert';

import 'package:http/http.dart' as http;
import 'package:http/testing.dart';
import 'package:safe_shift/common/auth/auth_service.dart';

/// 서버 응답 처리 함수. 요청을 받아 가짜 응답을 돌려준다.
typedef FakeServer = http.Response Function(http.Request request);

/// [body] 안의 모든 HTTP 호출을 [server]로 보낸다.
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

/// 로그인·갱신의 성공 응답.
http.Response tokenResponse({String access = 'access-1', String refresh = 'refresh-1', String role = 'WORKER'}) {
  return jsonResponse(200, {
    'success': true,
    'message': 'OK',
    'data': {
      'accessToken': access,
      'refreshToken': refresh,
      'userId': 1,
      'loginId': 'tester',
      'name': '시험',
      'role': role,
    },
  });
}

/// 세션이 있는 상태를 만든다. 테스트 안의 저장소는 가짜다.
Future<void> logIn({String role = 'WORKER'}) async {
  await withServer(
    (_) => tokenResponse(role: role),
    () => AuthService.instance.login('tester', 'pw'),
  );
}

/// 다음 테스트에 영향이 없도록 세션을 지운다.
Future<void> clearSession() async {
  await withServer((_) => jsonResponse(200, {'success': true}), AuthService.instance.logout);
}

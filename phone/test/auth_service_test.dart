import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:http/http.dart' as http;
import 'package:safe_shift/common/auth/auth_service.dart';

import 'auth_test_helpers.dart';

// 로그인 결과와 토큰 갱신 판정을 검사한다. 세션을 지우는 판정이 틀리면 작업자가 현장에서 로그아웃되기 때문이다.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final auth = AuthService.instance;

  setUp(() => FlutterSecureStorage.setMockInitialValues({}));
  tearDown(clearSession);

  test('로그인에 성공하면 역할과 토큰을 저장한다', () async {
    final result = await withServer((_) => tokenResponse(role: 'MANAGER'), () => auth.login('tester', 'pw'));

    expect(result.success, isTrue);
    expect(auth.isLoggedIn, isTrue);
    expect(auth.role, 'MANAGER');
    expect(auth.name, '시험');
  });

  test('로그인 실패는 서버 메시지를 그대로 전달한다', () async {
    final result = await withServer(
      (_) => jsonResponse(401, {'success': false, 'message': '아이디 또는 비밀번호가 올바르지 않습니다'}),
      () => auth.login('tester', 'wrong'),
    );

    expect(result.success, isFalse);
    expect(result.message, '아이디 또는 비밀번호가 올바르지 않습니다');
    expect(auth.isLoggedIn, isFalse);
  });

  test('갱신에 성공하면 새 토큰으로 바꾼다', () async {
    await logIn();
    final outcome = await withServer(
      (_) => tokenResponse(access: 'access-2', refresh: 'refresh-2'),
      auth.refreshSession,
    );

    expect(outcome, RefreshOutcome.refreshed);
    expect(auth.accessToken, 'access-2');
  });

  test('서버가 토큰을 거절하면 rejected다', () async {
    await logIn();
    final outcome = await withServer(
      (_) => jsonResponse(401, {'success': false, 'message': '다시 로그인해 주세요'}),
      auth.refreshSession,
    );

    expect(outcome, RefreshOutcome.rejected);
  });

  test('서버 오류와 통신 실패는 unreachable이고 세션을 유지한다', () async {
    await logIn();

    final serverError = await withServer((_) => http.Response('', 500), auth.refreshSession);
    final networkError = await withServer((_) => throw http.ClientException('연결 실패'), auth.refreshSession);

    expect(serverError, RefreshOutcome.unreachable);
    expect(networkError, RefreshOutcome.unreachable);
    expect(auth.isLoggedIn, isTrue);
  });

  test('동시에 갱신해도 요청은 한 번만 보낸다', () async {
    await logIn();
    var requests = 0;
    final outcomes = await withServer((_) {
      requests++;
      return tokenResponse(access: 'access-2', refresh: 'refresh-2');
    }, () => Future.wait([auth.refreshSession(), auth.refreshSession()]));

    expect(requests, 1);
    expect(outcomes, [RefreshOutcome.refreshed, RefreshOutcome.refreshed]);
  });
}

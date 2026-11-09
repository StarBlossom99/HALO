import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/common/auth/auth_service.dart';

import 'auth_test_helpers.dart';

// Flutter 쪽 세션 처리를 검사한다. 토큰 저장과 서버 응답 판정은 네이티브(AuthCoreTest, HttpAuthServerTest)가 맡는다.
// 세션을 지우는 판정이 틀리면 작업자가 현장에서 로그아웃되기 때문이다.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final auth = AuthService.instance;
  late FakeNativeAuth native;

  setUp(() {
    FlutterSecureStorage.setMockInitialValues({});
    native = FakeNativeAuth()..install();
  });
  tearDown(clearSession);

  test('로그인에 성공하면 역할과 토큰을 가진다', () async {
    native.loginRole = 'MANAGER';
    final result = await auth.login('tester', 'pw');

    expect(result.success, isTrue);
    expect(auth.isLoggedIn, isTrue);
    expect(auth.role, 'MANAGER');
    expect(auth.name, '시험');
    expect(native.session, isNotNull);
  });

  test('로그인 실패는 네이티브가 준 서버 메시지를 그대로 전달한다', () async {
    native.onLogin = (_, _, _) => {'session': null, 'message': '아이디 또는 비밀번호가 올바르지 않습니다'};
    final result = await auth.login('tester', 'wrong');

    expect(result.success, isFalse);
    expect(result.message, '아이디 또는 비밀번호가 올바르지 않습니다');
    expect(auth.isLoggedIn, isFalse);
  });

  test('갱신에 성공하면 새 토큰으로 바꾸고, 들고 있던 토큰을 네이티브에 알린다', () async {
    await logIn(native);
    final outcome = await auth.refreshSession();

    expect(outcome, RefreshOutcome.refreshed);
    expect(native.lastStaleToken, 'access-1');
    expect(auth.accessToken, 'access-2');
  });

  test('네이티브가 먼저 갱신했으면 서버에 보내지 않고 새 토큰을 받는다', () async {
    await logIn(native);
    // 화면 없이 도는 서비스가 먼저 갱신한 상황.
    native.session = sessionMap(access: 'access-9');

    final outcome = await auth.refreshSession();

    expect(outcome, RefreshOutcome.refreshed);
    expect(native.serverRefreshes, 0);
    expect(auth.accessToken, 'access-9');
  });

  test('서버가 토큰을 거절하면 rejected다', () async {
    await logIn(native);
    native.refreshAnswer = 'REJECTED';

    expect(await auth.refreshSession(), RefreshOutcome.rejected);
  });

  test('서버에 닿지 못하거나 채널이 실패하면 unreachable이고 세션을 유지한다', () async {
    await logIn(native);
    native.refreshAnswer = 'UNREACHABLE';
    final serverDown = await auth.refreshSession();
    native.refreshThrows = true;
    final channelError = await auth.refreshSession();

    expect(serverDown, RefreshOutcome.unreachable);
    expect(channelError, RefreshOutcome.unreachable);
    expect(auth.isLoggedIn, isTrue);
  });

  test('동시에 갱신해도 요청은 한 번만 보낸다', () async {
    await logIn(native);
    final outcomes = await Future.wait([auth.refreshSession(), auth.refreshSession()]);

    expect(native.serverRefreshes, 1);
    expect(outcomes, [RefreshOutcome.refreshed, RefreshOutcome.refreshed]);
  });

  test('로그아웃하면 세션을 지우고 아이디는 남긴다', () async {
    await logIn(native);
    await auth.logout();

    expect(auth.isLoggedIn, isFalse);
    expect(auth.loginId, 'tester');
    expect(native.session, isNull);
  });
}

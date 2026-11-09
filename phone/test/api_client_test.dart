import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/common/api/api_client.dart';
import 'package:safe_shift/common/auth/auth_service.dart';

import 'auth_test_helpers.dart';

// access 토큰 만료 처리를 검사한다. 2단계 완료 기준의 자동 갱신과 로그인 화면 복귀가 여기서 결정된다.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final auth = AuthService.instance;
  final client = ApiClient.instance;

  // /api/me 성공 응답.
  final meResponse = jsonResponse(200, {'success': true, 'message': 'OK', 'data': 'me'});

  // 토큰이 만료된 API 응답.
  final expiredResponse = jsonResponse(401, {'success': false, 'message': '로그인이 필요합니다'});

  late FakeNativeAuth native;

  setUp(() async {
    FlutterSecureStorage.setMockInitialValues({});
    native = FakeNativeAuth()..install();
    await logIn(native);
  });
  tearDown(clearSession);

  test('성공 응답은 data를 풀어 주고 토큰을 붙인다', () async {
    String? authorization;
    final result = await withServer((request) {
      authorization = request.headers['Authorization'];
      return meResponse;
    }, () => client.get('/api/me', (data) => data as String));

    expect(result, 'me');
    expect(authorization, 'Bearer access-1');
  });

  test('401이면 토큰을 갱신하고 새 토큰으로 다시 보낸다', () async {
    // 갱신은 네이티브가 하고 access-2를 돌려준다.
    final result = await withServer((request) {
      return request.headers['Authorization'] == 'Bearer access-2' ? meResponse : expiredResponse;
    }, () => client.get('/api/me', (data) => data as String));

    expect(result, 'me');
    expect(auth.accessToken, 'access-2');
  });

  test('refresh 토큰도 거절되면 세션을 지우고 만료를 알린다', () async {
    var expired = 0;
    final subscription = client.onSessionExpired.listen((_) => expired++);
    addTearDown(subscription.cancel);
    native.refreshAnswer = 'REJECTED';

    final call = withServer(
      (_) => expiredResponse,
      () => client.get('/api/me', (data) => data as String),
    );

    await expectLater(call, throwsA(isA<ApiException>().having((e) => e.statusCode, 'statusCode', 401)));
    await pumpEventQueue();
    expect(expired, 1);
    expect(auth.isLoggedIn, isFalse);
  });

  test('갱신 중 서버에 닿지 못하면 세션을 유지한다', () async {
    native.refreshAnswer = 'UNREACHABLE';
    final call = withServer((_) => expiredResponse, () => client.get('/api/me', (data) => data as String));

    await expectLater(call, throwsA(isA<ApiException>().having((e) => e.statusCode, 'statusCode', 0)));
    expect(auth.isLoggedIn, isTrue);
  });
}

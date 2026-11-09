import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/common/auth/auth_service.dart';

import 'auth_test_helpers.dart';

// 2026-11-09 이전 버전이 Flutter secure storage에 저장한 세션을 네이티브로 옮기는지 검사한다.
// 옮기지 못하면 앱을 업데이트한 작업자가 모두 로그아웃된다. restoreSession은 앱마다 한 번만 실행되므로
// 이 파일에는 테스트를 하나만 둔다.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('예전 세션을 네이티브로 옮기고 Flutter 쪽 값은 지운다. 다른 기능의 값은 남긴다', () async {
    FlutterSecureStorage.setMockInitialValues({
      'access_token': 'old-access',
      'refresh_token': 'old-refresh',
      'user_id': '7',
      'login_id': 'worker07',
      'name': '예전 작업자',
      'role': 'WORKER',
      // 다른 기능(예: 5단계 첫 로그인 상태)의 값.
      'must_change_password': 'false',
    });
    final native = FakeNativeAuth()..install();

    await AuthService.instance.restoreSession();

    final imported = native.imported!['session'] as Map<Object?, Object?>;
    expect(imported['refreshToken'], 'old-refresh');
    expect(imported['userId'], 7);
    expect(AuthService.instance.isLoggedIn, isTrue);
    expect(AuthService.instance.accessToken, 'old-access');
    expect(AuthService.instance.loginId, 'worker07');

    const storage = FlutterSecureStorage();
    expect(await storage.read(key: 'refresh_token'), isNull);
    expect(await storage.read(key: 'login_id'), isNull);
    expect(await storage.read(key: 'must_change_password'), 'false');
  });
}

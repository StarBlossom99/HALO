import 'package:flutter/services.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/common/auth/account_setup.dart';

import 'auth_test_helpers.dart';

// 다시 동의하기 전에 마치지 못한 동의 철회의 지우기를 끝내는지 검사한다(14단계, PR #145 리뷰). 늦게 지우면 새로 동의한 뒤의
// 측정값과 근무 기록까지 지워진다.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const channel = MethodChannel('com.safeshift.app/watch');
  final setup = AccountSetup.instance;

  // 네이티브 호출과 서버 요청을 일어난 순서대로 적는다.
  late List<String> order;

  // 네이티브가 finishPendingWithdraw에 차례로 줄 답. 다 쓰면 null(지울 것 없음)이다.
  late List<String?> pendingAnswers;

  // 마지막 setWorkerSession 인자.
  Map<Object?, Object?>? lastSession;

  setUp(() async {
    FlutterSecureStorage.setMockInitialValues({});
    order = [];
    pendingAnswers = [];
    lastSession = null;
    final messenger = TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    messenger.setMockMethodCallHandler(channel, (call) async {
      order.add(call.method);
      if (call.method == 'setWorkerSession') lastSession = call.arguments as Map<Object?, Object?>;
      if (call.method == 'finishPendingWithdraw') return pendingAnswers.isEmpty ? null : pendingAnswers.removeAt(0);
      return null;
    });
    addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
    await logIn(FakeNativeAuth()..install());
    order.clear();
  });
  tearDown(clearSession);

  /// [consentAgreed]를 돌려주는 가짜 서버로 [setup]의 동의를 한다.
  Future<String?> agree({bool consentAgreed = false}) => withServer((request) {
        order.add('${request.method} ${request.url.path}');
        if (request.url.path == '/api/me') {
          return jsonResponse(200, {
            'success': true,
            'message': 'OK',
            'data': {
              'name': '시험',
              'employeeNo': 'W1',
              'mustChangePassword': false,
              'consentAgreed': consentAgreed,
              'watchNodeId': 'node',
            },
          });
        }
        return jsonResponse(200, {'success': true, 'message': 'OK', 'data': null});
      }, setup.agreeConsent);

  test('지울 것이 없으면 그대로 동의하고, 서버가 받은 동의라고 알린다', () async {
    expect(await agree(), isNull);
    expect(order, ['finishPendingWithdraw', 'POST /api/worker/consent', 'setWorkerSession']);
    expect(lastSession?['consent'], true);
    expect(lastSession?['consentAskedAt'], isA<int>());
  });

  test('철회 지우기가 남았으면 끝낸 뒤에 동의한다', () async {
    // 첫 답은 아직 남음, 서버에 물어 정한 뒤 두 번째 답은 다 지움이다.
    pendingAnswers = ['확인 중'];
    expect(await agree(), isNull);
    expect(order, [
      'finishPendingWithdraw',
      'GET /api/me',
      'setWorkerSession',
      'finishPendingWithdraw',
      'POST /api/worker/consent',
      'setWorkerSession',
    ]);
  });

  test('끝내 지우지 못하면 서버에 동의를 보내지 않는다', () async {
    pendingAnswers = ['못 지움', '못 지움'];
    expect(await agree(), '못 지움');
    expect(order, isNot(contains('POST /api/worker/consent')));
  });

  test('폰에 저장된 복사본을 알릴 때는 서버에 물은 시각을 싣지 않는다', () async {
    await setup.syncNative();
    expect(lastSession?['consentAskedAt'], isNull);
  });
}

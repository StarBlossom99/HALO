import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/common/auth/account_setup.dart';
import 'package:safe_shift/common/auth/me.dart';

// 첫 로그인 흐름의 단계 순서와 새 비밀번호 규칙을 검사한다.
void main() {
  group('첫 로그인 단계', () {
    /// [role] 계정이 다음에 볼 단계.
    SetupStep stepOf(String role, {bool mustChange = false, bool consent = true, String? watch = 'node'}) {
      return nextSetupStep(role: role, mustChangePassword: mustChange, consentAgreed: consent, watchNodeId: watch);
    }

    test('작업자는 비밀번호 → 동의 → 워치 등록 순서다', () {
      expect(stepOf('WORKER', mustChange: true, consent: false, watch: null), SetupStep.changePassword);
      expect(stepOf('WORKER', consent: false, watch: null), SetupStep.consent);
      expect(stepOf('WORKER', watch: null), SetupStep.registerWatch);
      expect(stepOf('WORKER'), SetupStep.done);
    });

    test('관리자는 비밀번호만 바꾸면 끝난다', () {
      expect(stepOf('MANAGER', mustChange: true, consent: false, watch: null), SetupStep.changePassword);
      expect(stepOf('MANAGER', consent: false, watch: null), SetupStep.done);
    });

    test('서버 응답의 첫 로그인 값을 읽는다', () {
      final me = Me.fromJson(<String, dynamic>{
        'name': '시험',
        'employeeNo': 'W1',
        'mustChangePassword': false,
        'consentAgreed': true,
        'watchNodeId': 'abc',
      });

      expect(me.mustChangePassword, isFalse);
      expect(me.consentAgreed, isTrue);
      expect(me.watchNodeId, 'abc');
    });
  });

  group('새 비밀번호 규칙', () {
    test('8자 이상이고 영문과 숫자가 모두 있어야 한다', () {
      expect(passwordViolation('abc1234'), isNotNull);
      expect(passwordViolation('abcdefgh'), isNotNull);
      expect(passwordViolation('12345678'), isNotNull);
      expect(passwordViolation('abcd1234'), isNull);
    });

    test('64자를 넘으면 안 된다', () {
      expect(passwordViolation('a1' * 32), isNull);
      expect(passwordViolation('${'a1' * 32}x'), isNotNull);
    });
  });
}

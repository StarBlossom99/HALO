import 'package:flutter/material.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/common/auth/role_home.dart';
import 'package:safe_shift/common/theme/app_theme.dart';
import 'package:safe_shift/common/ui/ss.dart';
import 'package:safe_shift/main.dart';

// 첫 화면 흐름과 역할별 탭을 검사한다.
void main() {
  setUp(() => FlutterSecureStorage.setMockInitialValues({}));

  /// [role]의 첫 화면을 띄운다.
  Future<void> pumpHome(WidgetTester tester, String role) async {
    await tester.pumpWidget(MaterialApp(theme: AppTheme.light, home: homeForRole(role)));
  }

  testWidgets('세션이 없으면 로그인 화면으로 간다', (tester) async {
    await tester.pumpWidget(const SafeShiftApp());
    await tester.pumpAndSettle();

    expect(find.widgetWithText(TextButton, '로그인'), findsOneWidget);
  });

  testWidgets('작업자는 작업자 탭을 본다', (tester) async {
    await pumpHome(tester, 'WORKER');

    // 2026-11-17 시안 v8의 작업자 탭 3개(아래 탭 줄 SsTabBar).
    final bar = find.byType(SsTabBar);
    for (final tab in ['홈', '기록', '내 정보']) {
      expect(find.descendant(of: bar, matching: find.text(tab)), findsOneWidget);
    }
    expect(find.descendant(of: bar, matching: find.text('현황')), findsNothing);
  });

  testWidgets('관리자는 관리자 탭을 본다', (tester) async {
    await pumpHome(tester, 'MANAGER');

    // 2026-11-17 시안 v8의 관리자 탭 5개.
    final bar = find.byType(SsTabBar);
    for (final tab in ['현황', '알림', '작업자', '시간표', '더보기']) {
      expect(find.descendant(of: bar, matching: find.text(tab)), findsOneWidget);
    }
    expect(find.descendant(of: bar, matching: find.text('홈')), findsNothing);
  });

  test('모르는 역할은 화면이 없다', () {
    expect(homeForRole('ADMIN'), isNull);
    expect(homeForRole(null), isNull);
  });
}

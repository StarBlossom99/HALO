import 'package:flutter/material.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/common/auth/role_home.dart';
import 'package:safe_shift/common/theme/app_theme.dart';
import 'package:safe_shift/main.dart';

// 첫 화면 흐름과 역할별 탭을 검사한다.
void main() {
  setUp(() => FlutterSecureStorage.setMockInitialValues({}));

  /// [role]의 첫 화면을 띄운다.
  Future<void> pumpHome(WidgetTester tester, String role) async {
    await tester.pumpWidget(MaterialApp(theme: AppTheme.darkTheme, home: homeForRole(role)));
  }

  testWidgets('세션이 없으면 로그인 화면으로 간다', (tester) async {
    await tester.pumpWidget(const SafeShiftApp());
    await tester.pumpAndSettle();

    expect(find.widgetWithText(FilledButton, '로그인'), findsOneWidget);
  });

  testWidgets('작업자는 작업자 탭을 본다', (tester) async {
    await pumpHome(tester, 'WORKER');

    for (final tab in ['내 상태', '내 기록']) {
      expect(find.widgetWithText(NavigationDestination, tab), findsOneWidget);
    }
    expect(find.widgetWithText(NavigationDestination, '건강 체크'), findsNothing);
    expect(find.widgetWithText(NavigationDestination, '현장 현황'), findsNothing);
  });

  testWidgets('관리자는 관리자 탭을 본다', (tester) async {
    await pumpHome(tester, 'MANAGER');

    // 7단계 safe-shift-v5 시안의 관리자 탭 5개.
    for (final tab in ['현장 현황', '작업자', '위험 알림', '근무 기록', '설정']) {
      expect(find.widgetWithText(NavigationDestination, tab), findsOneWidget);
    }
    expect(find.widgetWithText(NavigationDestination, '내 상태'), findsNothing);
  });

  test('모르는 역할은 화면이 없다', () {
    expect(homeForRole('ADMIN'), isNull);
    expect(homeForRole(null), isNull);
  });
}

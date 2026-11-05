import 'package:flutter_test/flutter_test.dart';

import 'package:safe_shift/main.dart';

void main() {
  testWidgets('빈 화면에 앱 이름이 보인다', (WidgetTester tester) async {
    await tester.pumpWidget(const SafeShiftApp());

    expect(find.text('SAFE SHIFT'), findsOneWidget);
  });
}

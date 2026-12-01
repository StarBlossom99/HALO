import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/common/ui/ss.dart';

// SsKv 값 자리 폭(2026-12-01): 값은 "55%와 (전체 폭 − 이름 한 줄 폭 − 12) 중 큰 쪽"까지 쓴다.
void main() {
  Future<Size> valueSize(WidgetTester tester, String label, String value) async {
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: Align(
          alignment: Alignment.topLeft,
          child: SizedBox(width: 300, child: SsKv(label, value)),
        ),
      ),
    ));
    return tester.getSize(find.text(value));
  }

  testWidgets('이름이 짧으면 값이 55%를 넘어 한 줄로 나온다', (tester) async {
    const value = 'ABCDEFGHIJKLMNO'; // 테스트 글꼴로 약 217px, 300의 55%(165)보다 넓다.
    final size = await valueSize(tester, 'A', value);
    expect(size.width, greaterThan(300 * 0.55));
    expect(size.height, lessThan(14.5 * 2)); // 한 줄
  });

  testWidgets('이름이 길면 값은 55% 안에서 줄을 바꾼다', (tester) async {
    const value = 'ABCDEFGHIJ KLMNO';
    final size = await valueSize(tester, 'ABCDEFGHIJKLMNOPQRSTUVWXYZ', value);
    expect(size.width, lessThanOrEqualTo(300 * 0.55));
    expect(tester.takeException(), isNull); // 넘치지 않음
  });
}

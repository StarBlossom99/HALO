import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/common/watch/watch_link.dart';
import 'package:safe_shift/worker/worker_me_tab.dart';

// '내 정보' 등록된 워치 줄(이슈 #231, 2026-12-01): '등록 안 됨' 판정이 풀리면 줄 글자도 바로 워치 이름으로 바뀌어야 한다.
// 다시 로그인한 직후 등록 워치 id를 받기 전의 판정이 줄에 굳어 남던 문제를 막는다.
void main() {
  const watch = ConnectedWatch(nodeId: 'node-a', name: 'Galaxy Watch6 (TEST)');

  // 부모가 다시 그리며 [unregistered]를 바꾸는 것을 흉내 내려고 같은 키로 다시 띄운다. 읽은 횟수를 [reads]에 센다.
  Future<void> pump(WidgetTester tester, ConnectedWatch? unregistered, List<int> reads) async {
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: WatchRow(
          key: const ValueKey('row'),
          unregistered: unregistered,
          readConnected: () async {
            reads[0]++;
            return watch;
          },
        ),
      ),
    ));
    await tester.pump(); // 연결된 워치 읽기(Future)가 끝나게 한다.
  }

  testWidgets('판정이 풀리면 워치 이름으로 바뀐다', (tester) async {
    final reads = [0];
    await pump(tester, watch, reads);
    expect(find.text('등록 안 된 워치 연결됨'), findsOneWidget);

    await pump(tester, null, reads);
    expect(find.text('Galaxy Watch6 (TEST)'), findsOneWidget);
    expect(find.text('등록 안 된 워치 연결됨'), findsNothing);
  });

  testWidgets('판정이 그대로면 다시 그려도 연결된 워치를 다시 읽지 않는다', (tester) async {
    final reads = [0];
    await pump(tester, null, reads);
    expect(reads[0], 1);
    // 측정값이 들어와 부모가 다시 그리는 경우: 판정이 같으면 네이티브를 다시 부르지 않는다.
    await pump(tester, null, reads);
    await pump(tester, null, reads);
    expect(reads[0], 1);
    // 판정의 워치가 바뀌면 그때만 다시 읽는다.
    await pump(tester, watch, reads);
    expect(reads[0], 2);
  });

  testWidgets('연결된 워치가 없으면 연결 안 됨', (tester) async {
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(body: WatchRow(unregistered: null, readConnected: () async => null)),
    ));
    await tester.pump();
    expect(find.text('연결 안 됨'), findsOneWidget);
  });
}

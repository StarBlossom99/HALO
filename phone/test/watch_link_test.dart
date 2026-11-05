import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:safe_shift/common/watch/watch_link.dart';

// 네이티브 없이 MethodChannel 응답을 흉내 내어 WatchLink의 결과 변환과 요약 계산을 검사한다.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const channel = MethodChannel('com.safeshift.app/watch');

  // checkConnection 호출에 [result]를 돌려주도록 채널 응답을 꾸민다.
  void mockResult(String? result) {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async => result);
  }

  // 다음 테스트에 영향이 없도록 꾸민 응답을 지운다.
  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, null);
  });

  test('네이티브 결과 문자열을 enum으로 바꾼다', () async {
    const expected = {
      'REACHABLE': WatchReachability.reachable,
      'NOT_RESPONDING': WatchReachability.notResponding,
      'NOT_PAIRED': WatchReachability.notPaired,
    };
    for (final entry in expected.entries) {
      mockResult(entry.key);
      expect(await WatchLink.instance.checkConnection(), entry.value);
    }
  });

  test('모르는 결과는 숨기지 않고 오류로 낸다', () async {
    mockResult('UNKNOWN');
    expect(WatchLink.instance.checkConnection(), throwsStateError);
  });

  test('테스트 결과의 받은 쪽별 왕복 시간을 읽고 회신이 없으면 null이다', () async {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger.setMockMethodCallHandler(
      channel,
      (call) async => {'seq': 3, 'tracking': null, 'listener': 120},
    );
    final result = await WatchLink.instance.sendTest();
    expect(result.seq, 3);
    expect(result.trackingMs, isNull);
    expect(result.listenerMs, 120);
  });

  test('왕복 시간 요약은 짝수 개일 때 가운데 두 값의 평균을 쓴다', () {
    final summary = WatchRttSummary.from([40, 10, 30, 20])!;
    expect(summary.count, 4);
    expect(summary.medianMs, 25);
    expect(summary.maxMs, 40);
  });

  test('회신이 하나도 없으면 요약이 없다', () {
    expect(WatchRttSummary.from([]), isNull);
  });
}

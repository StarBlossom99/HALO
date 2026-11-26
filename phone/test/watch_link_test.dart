import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:safe_shift/common/watch/watch_link.dart';
import 'package:safe_shift/worker/sos_screen.dart';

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

  // 9단계 SOS: 네이티브 상태의 sos 값을 읽는다. 키가 네이티브 StatusEngine.sosMap과 어긋나면 SOS 화면이 진행 단계를 못 보인다.
  test('SOS 진행 상태를 읽고 닫힌 SOS는 진행 중으로 보지 않는다', () {
    final state = WorkState.fromMap({
      'loggedIn': true,
      'phase': 'WORKING',
      'reasons': [
        {'reason': 'SOS', 'openedAt': 1000, 'forced': false},
      ],
      'sos': {
        'clientEventId': 'e1',
        'openedAt': 1000,
        'changedAt': 2000,
        'stage': 'SENDING',
        'location': 'QUEUED',
        'sendAttempts': 2,
      },
    });
    expect(state.reasons.single.label, 'SOS 요청');
    expect(state.sosActive, isTrue);
    expect(state.sos!.stage, SosStage.sending);
    expect(state.sos!.location, SosLocationState.queued);
    // 실패 횟수가 있으면 화면이 전송 실패를 크게 알린다.
    expect(state.sos!.failing, isTrue);

    final resolved = WorkState.fromMap({
      'loggedIn': true,
      'sos': {'clientEventId': 'e1', 'openedAt': 1000, 'changedAt': 3000, 'stage': 'RESOLVED', 'location': 'UNAVAILABLE'},
    });
    expect(resolved.sosActive, isFalse);
    expect(resolved.sos!.failing, isFalse);
    // SOS를 한 번도 누르지 않았으면 없다.
    expect(WorkState.fromMap({'loggedIn': true}).sos, isNull);
  });

  // 2026-11-26: 새 SOS는 근무 중에만. 화면은 네이티브가 준 canOpenSos만 쓴다(PR #192 리뷰 5).
  // 값이 없으면(상태를 아직 못 읽음·읽다 실패함·로그인 안 함) 화면이 막지 않고 네이티브에 맡긴다.
  test('SOS 줄은 네이티브가 막을 때만 막는다', () {
    expect(sosBlockedOffDuty(WorkState.fromMap({'loggedIn': true, 'phase': 'WORKING', 'canOpenSos': true})), isFalse);
    expect(sosBlockedOffDuty(WorkState.fromMap({'loggedIn': true, 'phase': 'BREAK', 'canOpenSos': true})), isFalse);
    expect(sosBlockedOffDuty(WorkState.fromMap({'loggedIn': true, 'phase': 'BEFORE_WORK', 'canOpenSos': false})), isTrue);
    expect(sosBlockedOffDuty(WorkState.fromMap({'loggedIn': true, 'phase': 'OFF_WORK', 'canOpenSos': false})), isTrue);
    // 값 없음: 로그인 안 함, 조회 실패(error 키만), 아직 읽기 전(기본값).
    expect(sosBlockedOffDuty(WorkState.fromMap({'loggedIn': false, 'phase': 'BEFORE_WORK'})), isFalse);
    expect(sosBlockedOffDuty(WorkState.fromMap({'phase': 'OFF_WORK', 'error': 'x'})), isFalse);
    expect(sosBlockedOffDuty(const WorkState()), isFalse);
  });

  // 13단계 기준선 학습 진행: 네이티브 상태의 analysis 값(AnalysisRunner.progress)을 읽는다. 측정 불량 사유 이름도 본다.
  test('기준선 학습 진행과 측정 불량 사유를 읽는다', () {
    final state = WorkState.fromMap({
      'loggedIn': true,
      'phase': 'WORKING',
      'reasons': [
        {'reason': 'MEASUREMENT_POOR', 'openedAt': 1000, 'forced': false},
      ],
      'analysis': {'learnedRests': 7, 'learningRests': 12, 'baselineReady': false},
    });
    expect(state.learnedRests, 7);
    expect(state.learningRests, 12);
    expect(state.baselineReady, isFalse);
    expect(state.reasons.single.label, '측정 불량');
    // 분석기를 아직 읽지 않았으면 없다(화면은 0번으로 보인다).
    expect(WorkState.fromMap({'loggedIn': true}).learnedRests, isNull);
  });
}

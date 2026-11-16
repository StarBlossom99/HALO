import 'package:flutter/material.dart';

import '../watch/watch_link.dart';

/// 1단계 워치 통신 확인용 디버그 화면.
///
/// 연결 상태 확인, 왕복 시간 10회 측정, 휴식 단계 왕복 시간 측정을 버튼으로 실행한다.
/// 10단계부터 워치 알림 시험(작업자·관리자 알림을 띄우고 워치 ack까지의 시간)도 여기서 한다.
/// 작업자 화면의 계정 메뉴에서 "워치 디버그"로 들어온다.
class WatchDebugScreen extends StatefulWidget {
  const WatchDebugScreen({super.key});

  @override
  State<WatchDebugScreen> createState() => _WatchDebugScreenState();
}

class _WatchDebugScreenState extends State<WatchDebugScreen> {
  // 왕복 측정 1번에 보내는 테스트 메시지 수.
  static const int _testRounds = 10;

  // 일정의 측정 단계 105초가 끝나고 전송 지연을 넘긴 뒤 재도록 2초 여유를 둔다.
  static const int _secondsUntilRest = 107;

  // 작업이 진행 중이면 true다. 이때는 버튼을 눌러도 동작하지 않게 막는다.
  bool _busy = false;

  // 화면에 보여 주는 연결 확인 결과.
  String _connection = '아직 확인하지 않음';

  // 화면에 보여 주는 왕복 측정 진행 상황과 결과.
  String _test = '아직 측정하지 않음';

  // 10단계 워치 알림 시험의 마지막 결과와 최근 기록.
  String _alert = '아직 보내지 않음';
  List<String> _alertEvents = const [];

  // 작업자 알림 시험의 남은 시간. 11단계 취소 마감과 같은 10초다.
  static const int _workerAlertRemainMs = 10000;

  /// 워치 알림 시험 버튼. [worker]면 남은 초가 있는 작업자 알림, 아니면 관리자 알림을 보낸다.
  Future<void> _sendAlert({required bool worker}) async {
    setState(() {
      _busy = true;
      _alert = '보내는 중...';
    });
    String summary;
    try {
      final r = await WatchLink.instance.watchAlertTest(
        remainMs: worker ? _workerAlertRemainMs : null,
      );
      final ack = r['ackMs'];
      summary = r['sent'] == false
          ? '전송 실패(직접 연결된 워치 없음)'
          : (ack == null ? 'ack 없음(10초)' : 'ack ${ack}ms');
    } catch (e) {
      summary = '오류: $e';
    }
    if (!mounted) return;
    setState(() {
      _busy = false;
      _alert = summary;
    });
    await _refreshAlertEvents();
  }

  // 반복 시험: 측정·휴식 단계에 고루 걸리도록 15초 간격으로 12번(약 3분) 보낸다.
  // 측정 일정(105초 + 휴식 15초)의 휴식에도 몇 번은 걸린다. 화면이 빨리 닫히게 남은 시간은 5초로 한다.
  static const int _repeatCount = 12;
  static const Duration _repeatInterval = Duration(seconds: 15);
  static const int _repeatRemainMs = 5000;

  /// 반복 시험 버튼. 워치 ack까지의 시간을 모아 요약한다. 어느 단계에서 받았는지는 워치 로그로 본다.
  Future<void> _repeatAlerts() async {
    setState(() => _busy = true);
    final acks = <int>[];
    var missing = 0;
    for (var i = 1; i <= _repeatCount; i++) {
      if (!mounted) return;
      setState(() => _alert = '반복 시험 중... $i/$_repeatCount');
      final started = DateTime.now();
      try {
        final r = await WatchLink.instance.watchAlertTest(
          remainMs: _repeatRemainMs,
        );
        final ack = r['ackMs'];
        if (ack is int) {
          acks.add(ack);
        } else {
          missing++;
        }
      } catch (_) {
        missing++;
      }
      // 보낸 시각부터 15초 간격을 맞춘다(마지막 회는 기다리지 않음).
      final left = _repeatInterval - DateTime.now().difference(started);
      if (i < _repeatCount && left > Duration.zero) {
        await Future<void>.delayed(left);
      }
    }
    acks.sort();
    final summary = acks.isEmpty
        ? '반복 시험: ack 없음 $missing회'
        : '반복 시험: ack ${acks.length}/$_repeatCount회, '
              '중앙값 ${acks[acks.length ~/ 2]}ms, 최댓값 ${acks.last}ms, 없음 $missing회';
    if (!mounted) return;
    setState(() {
      _busy = false;
      _alert = summary;
    });
    await _refreshAlertEvents();
  }

  /// 워치 알림 시험 기록을 다시 읽는다(워치에서 누른 취소는 버튼과 상관없이 나중에 오므로).
  Future<void> _refreshAlertEvents() async {
    final events = await WatchLink.instance.watchAlertEvents();
    if (mounted) setState(() => _alertEvents = events);
  }

  /// 연결 확인 버튼. 워치 상태를 물어보고 결과를 화면에 표시한다.
  Future<void> _checkConnection() async {
    setState(() {
      _busy = true;
      _connection = '확인 중...';
    });
    String result;
    try {
      final reachability = await WatchLink.instance.checkConnection();
      result = switch (reachability) {
        WatchReachability.reachable => 'REACHABLE',
        WatchReachability.notResponding => 'NOT_RESPONDING',
        WatchReachability.notPaired => 'NOT_PAIRED',
      };
    } catch (e) {
      result = '오류: $e';
    }
    // 기다리는 동안 화면이 닫혔으면 갱신하지 않는다.
    if (!mounted) return;
    setState(() {
      _busy = false;
      _connection = result;
    });
  }

  /// 왕복 10회 측정 버튼. 지금 워치 상태 그대로 왕복 시간을 잰다.
  Future<void> _measureRoundTrips() async {
    setState(() => _busy = true);
    String summary;
    try {
      summary = await _runRounds();
    } catch (e) {
      summary = '오류: $e';
    }
    if (!mounted) return;
    setState(() {
      _busy = false;
      _test = summary;
    });
  }

  /// 휴식 단계에서 측정 버튼. 워치에 일정을 보내고 측정 단계가 끝나는 때를 기다렸다가 왕복을 잰다.
  Future<void> _measureDuringRest() async {
    setState(() => _busy = true);
    String summary;
    try {
      if (!await WatchLink.instance.sendRestSchedule()) {
        throw StateError('일정 전송 실패');
      }
      // 휴식이 시작될 때까지 1초마다 남은 시간을 표시한다.
      for (var left = _secondsUntilRest; left > 0; left--) {
        if (!mounted) return;
        setState(() => _test = '휴식 단계까지 $left초');
        await Future<void>.delayed(const Duration(seconds: 1));
      }
      // 휴식 15초 안에 끝났는지 알 수 있게 측정에 걸린 시간도 표시한다.
      final stopwatch = Stopwatch()..start();
      final rounds = await _runRounds();
      final seconds = stopwatch.elapsedMilliseconds / 1000;
      summary = '$rounds\n휴식 시작 후 ${seconds.toStringAsFixed(1)}초 동안 측정';
    } catch (e) {
      summary = '오류: $e';
    }
    if (!mounted) return;
    setState(() {
      _busy = false;
      _test = summary;
    });
  }

  /// 테스트 메시지를 [_testRounds]번 차례로 보내고 받은 쪽별 요약 문자열을 만든다.
  Future<String> _runRounds() async {
    final results = <WatchTestResult>[];
    for (var round = 1; round <= _testRounds; round++) {
      if (mounted) setState(() => _test = '측정 중... $round/$_testRounds');
      results.add(await WatchLink.instance.sendTest());
    }
    return [
      _describe('tracking', results.map((r) => r.trackingMs)),
      _describe('listener', results.map((r) => r.listenerMs)),
    ].join('\n');
  }

  /// 한 수신자의 왕복 시간을 "tracking: 10/10회, 중앙값 …" 형식의 문자열로 만든다.
  String _describe(String receiver, Iterable<int?> rttsMs) {
    final summary = WatchRttSummary.from(rttsMs.nonNulls);
    if (summary == null) return '$receiver: 회신 없음';
    return '$receiver: ${summary.count}/$_testRounds회, '
        '중앙값 ${summary.medianMs.toStringAsFixed(1)}ms, 최댓값 ${summary.maxMs}ms';
  }

  /// 연결 확인 영역과 왕복 측정 영역을 위아래로 배치한다.
  @override
  Widget build(BuildContext context) {
    final textTheme = Theme.of(context).textTheme;
    return Scaffold(
      appBar: AppBar(title: const Text('SAFE SHIFT')),
      // 10단계 알림 시험 영역이 늘어 화면을 넘을 수 있으므로 스크롤되게 한다.
      body: ListView(
        padding: const EdgeInsets.all(24),
        children: [
          // 연결 확인 영역.
          Text('워치 연결', style: textTheme.titleMedium),
          const SizedBox(height: 8),
          Text(_connection, style: textTheme.headlineSmall),
          const SizedBox(height: 16),
          FilledButton(
            onPressed: _busy ? null : _checkConnection,
            child: const Text('연결 확인'),
          ),
          const SizedBox(height: 32),
          // 왕복 시간 측정 영역.
          Text('테스트 메시지 왕복 시간', style: textTheme.titleMedium),
          const SizedBox(height: 8),
          Text(_test, style: textTheme.bodyLarge),
          const SizedBox(height: 16),
          FilledButton(
            onPressed: _busy ? null : _measureRoundTrips,
            child: const Text('왕복 $_testRounds회 측정'),
          ),
          const SizedBox(height: 8),
          OutlinedButton(
            onPressed: _busy ? null : _measureDuringRest,
            child: const Text('휴식 단계에서 측정'),
          ),
          const SizedBox(height: 32),
          // 10단계 워치 알림 시험 영역.
          Text('워치 알림 시험(10단계)', style: textTheme.titleMedium),
          const SizedBox(height: 8),
          Text(_alert, style: textTheme.bodyLarge),
          const SizedBox(height: 16),
          FilledButton(
            onPressed: _busy ? null : () => _sendAlert(worker: true),
            child: const Text('작업자 알림(10초) 보내기'),
          ),
          const SizedBox(height: 8),
          OutlinedButton(
            onPressed: _busy ? null : () => _sendAlert(worker: false),
            child: const Text('관리자 알림 보내기'),
          ),
          const SizedBox(height: 8),
          OutlinedButton(
            onPressed: _busy ? null : _repeatAlerts,
            child: const Text('반복 시험(15초 간격 12회)'),
          ),
          const SizedBox(height: 8),
          TextButton(
            onPressed: _refreshAlertEvents,
            child: const Text('기록 새로고침'),
          ),
          for (final line in _alertEvents.reversed)
            Text(line, style: textTheme.bodySmall),
        ],
      ),
    );
  }
}

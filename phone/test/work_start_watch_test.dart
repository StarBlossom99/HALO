import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/worker/work_card.dart';
import 'package:safe_shift/worker/worker_vitals_controller.dart';

/// 근무 시작 전 워치 조건(시안 v6, 2026-11-11 팀 결정)을 검사한다. 네이티브 `StatusRules.watchStartProblem`과 같은 규칙이어야 한다.
/// 잘못 열면 워치 없이 근무가 시작되고, 잘못 막으면 화면이 '연결됨'인데 근무를 시작하지 못한다.
void main() {
  final now = DateTime(2026, 11, 11, 15, 0, 0);

  test('20초 안에 받았고 착용이면 시작할 수 있다', () {
    final vitals = WorkerVitals(worn: true, lastReceivedAt: now.subtract(const Duration(seconds: 20)));
    expect(workStartWatchProblem(vitals, now), isNull);
  });

  test('받은 적이 없거나 20초를 넘기면 연결을 확인하라고 한다', () {
    expect(workStartWatchProblem(const WorkerVitals(worn: true), now), contains('연결'));
    final stale = WorkerVitals(worn: true, lastReceivedAt: now.subtract(const Duration(seconds: 21)));
    expect(workStartWatchProblem(stale, now), contains('연결'));
  });

  test('연결돼 있어도 착용을 모르거나 벗었으면 시작하지 않는다', () {
    final received = now.subtract(const Duration(seconds: 1));
    expect(workStartWatchProblem(WorkerVitals(lastReceivedAt: received), now), contains('아직'));
    expect(workStartWatchProblem(WorkerVitals(worn: false, lastReceivedAt: received), now), contains('착용'));
  });
}

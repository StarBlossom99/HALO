import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/common/watch/watch_link.dart';
import 'package:safe_shift/worker/worker_home_tab.dart';

void main() {
  test('분을 시간·분으로 적는다', () {
    expect(durationLabel(10), '10분');
    expect(durationLabel(60), '1시간');
    expect(durationLabel(90), '1시간 30분');
  });

  test('홈 정상 카드의 시간표 문구', () {
    expect(scheduleLabel(const ShiftPlanView()), '50분 근무 · 10분 휴식');
    expect(scheduleLabel(const ShiftPlanView(workMinutes: 120, breakMinutes: 15)), '2시간 근무 · 15분 휴식');
  });
}

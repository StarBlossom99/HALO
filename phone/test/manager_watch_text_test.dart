import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/manager/manager_api.dart';
import 'package:safe_shift/manager/worker_detail_screen.dart';

// 관리자 화면의 워치 문구를 검사한다. 서버는 근무 밖에도 마지막 배터리 값을 남겨 두므로, 지난 근무 값을 지금 값처럼 보이면 안 된다.
void main() {
  /// 근무 단계가 [phase]이고 배터리 8%(충전 아님)가 서버에 남아 있는 작업자.
  WorkerSummary workerAt(String phase) => WorkerSummary.fromJson({
        'userId': 1,
        'name': '작업자',
        'employeeNo': 'W01',
        'status': 'NORMAL',
        'phase': phase,
        'watchBattery': 8,
        'watchCharging': false,
      });

  test('근무 중과 휴게 중에는 배터리를 보인다', () {
    expect(batteryText(workerAt('WORKING')), '8%');
    expect(batteryText(workerAt('BREAK')), '8%');
  });

  test('근무 밖에는 지난 근무의 배터리를 보이지 않는다', () {
    expect(batteryText(workerAt('OFF_WORK')), '정보 없음');
    expect(batteryText(workerAt('BEFORE_WORK')), '정보 없음');
  });

  test('근무 밖 하트비트에는 연결 여부가 없어 정보 없음이다', () {
    expect(watchText(workerAt('OFF_WORK')), '정보 없음');
  });
}

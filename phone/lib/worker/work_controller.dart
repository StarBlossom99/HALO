import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import '../common/watch/watch_link.dart';

/// 작업자 화면의 근무 단계와 열린 사유(6단계). 판정과 서버 전송은 네이티브 `StatusEngine`이 하고, 여기서는
/// 주기적으로 지금 상태를 읽어 화면에 알리고 근무 버튼을 네이티브로 넘긴다.
class WorkController extends ChangeNotifier {
  WorkController._();

  /// 앱 전체에서 하나만 쓰는 인스턴스.
  static final WorkController instance = WorkController._();

  // 네이티브 상태를 다시 읽는 간격. 엔진 판정 주기(5초)보다 짧게 두어 사유가 열리면 바로 보이게 한다.
  static const Duration _refreshInterval = Duration(seconds: 2);

  WorkState _state = const WorkState();
  Timer? _timer;
  bool _busy = false;

  /// 지금 상태.
  WorkState get state => _state;

  /// 근무 버튼을 처리하는 중인지. 이때는 버튼을 막는다.
  bool get busy => _busy;

  /// 주기적으로 상태를 읽기 시작한다. 작업자 화면에서 부르고, 여러 번 불러도 한 번만 돈다.
  Future<void> start() async {
    if (_timer != null) return;
    // 네이티브가 없으면(위젯 테스트) 주기 조회를 걸지 않는다.
    if (!await refresh()) return;
    _timer ??= Timer.periodic(_refreshInterval, (_) => refresh());
  }

  /// 네이티브 상태를 다시 읽는다. 네이티브가 없으면 false를 돌려준다.
  Future<bool> refresh() async {
    try {
      _state = await WatchLink.instance.workState();
      notifyListeners();
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트에서는 근무 전 상태로 둔다.
      return false;
    } on PlatformException catch (e) {
      debugPrint('상태 엔진 조회 실패: $e');
    }
    return true;
  }

  /// 근무 버튼 [action]을 처리한다. 할 수 없으면 그 이유를, 되면 null을 돌려준다.
  /// 근무 시작은 근무 시작 설문 [survey]와, 했으면 반응 검사 결과 [pvt]를 함께 넘긴다(7단계).
  Future<String?> act(WorkAction action, {Map<String, Object?>? survey, Map<String, Object?>? pvt}) async {
    // 다른 근무 동작을 처리하는 중이면 아무것도 하지 않았다고 알린다. null(성공)로 돌려주면 근무 시작 화면이 설문을 저장하지
    // 않은 채 닫힌다(PR #51 리뷰 7).
    if (_busy) return '이전 동작을 처리하는 중입니다. 잠시 후 다시 눌러 주세요';
    _busy = true;
    notifyListeners();
    try {
      return await WatchLink.instance.workAction(action, survey: survey, pvt: pvt);
    } on PlatformException catch (e) {
      return e.message ?? '기록하지 못했습니다';
    } finally {
      _busy = false;
      await refresh();
    }
  }
}

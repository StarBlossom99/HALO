import 'dart:async';

import 'package:flutter/widgets.dart';

import '../common/api/api_client.dart';
import '../common/auth/me.dart';
import 'manager_api.dart';
import 'manager_push.dart';

/// 관리자 화면(7단계)이 함께 보는 상태. 지금 보는 구역, 현황 숫자, 작업자 목록, 우선 확인할 알림을 든다.
/// 8단계부터 새 알림 푸시를 받으면 바로 다시 읽고(manager_push.dart), 주기 조회는 60초로 늘려 푸시가 없는 변화
/// (근무 단계·사유 닫힘 등은 푸시를 보내지 않음)만 따라잡는다. 앱이 백그라운드로 가면 멈추고 돌아오면 바로 읽는다.
class ManagerController extends ChangeNotifier {
  ManagerController._();

  /// 앱 전체에서 하나만 쓰는 인스턴스.
  static final ManagerController instance = ManagerController._();

  // 자동 새로고침 간격. 7단계는 15초였고, 8단계부터 새 알림은 푸시로 바로 읽으므로 60초로 늘렸다(step-plan 8단계
  // "15초 조회는 푸시를 받으면 즉시 새로고침하는 방식으로 바꾼다"). 근무 단계·사유가 닫히는 변화는 푸시가 없어 이 주기로 본다.
  static const Duration _pollInterval = Duration(seconds: 60);

  // 현황 화면의 '우선 확인할 알림'에 보일 개수.
  static const int _priorityAlertCount = 5;

  final ManagerApi _api = ManagerApi.instance;

  Timer? _timer;
  AppLifecycleListener? _lifecycle;
  bool _loading = false;

  bool _scopeChosen = false;
  int? _scopeZoneId;
  int? _managedZoneId;
  String? _managedZoneName;
  List<Zone> _zones = const [];
  DashboardSummary? _dashboard;
  List<WorkerSummary> _workers = const [];
  List<AlertItem> _priorityAlerts = const [];
  String? _error;
  int _revision = 0;

  // 요청 세대. 새로 읽을 때와 [stop]에서 올리고, 응답이 왔을 때 세대가 바뀌었으면 그 응답을 버린다(PR #51 리뷰 5·6).
  // 구역을 바꾼 직후의 다시 읽기가 진행 중인 15초 갱신에 막히거나, 로그아웃한 관리자의 응답이 다음 관리자 화면을 채우지 않게 한다.
  int _generation = 0;

  /// 지금 보는 구역 번호. null이면 전체다.
  int? get scopeZoneId => _scopeZoneId;

  /// 관리자가 설정 화면에서 고른 담당 구역. 없으면 null이다.
  int? get managedZoneId => _managedZoneId;
  String? get managedZoneName => _managedZoneName;

  /// 꺼진 구역까지 모든 구역(표시 순서).
  List<Zone> get zones => _zones;

  /// 사용 중인 구역만.
  List<Zone> get activeZones => _zones.where((zone) => zone.active).toList();

  DashboardSummary? get dashboard => _dashboard;
  List<WorkerSummary> get workers => _workers;

  /// 확인 필요(OPEN) 알림 중 최신 몇 건.
  List<AlertItem> get priorityAlerts => _priorityAlerts;

  /// 마지막 새로고침이 실패했으면 그 이유. 화면은 앞 값을 그대로 두고 이 문구만 보인다.
  String? get error => _error;

  /// 새로고침할 때마다 1씩 오른다. 알림·근무 기록 탭이 이 값이 바뀌면 자기 목록을 다시 읽는다.
  int get revision => _revision;

  bool get loading => _loading;

  /// 구역 번호의 이름. 모르는 번호면 null이다.
  String? zoneName(int? zoneId) {
    if (zoneId == null) return null;
    for (final zone in _zones) {
      if (zone.id == zoneId) return zone.name;
    }
    return null;
  }

  /// 화면 위에 보일 '지금 보는 구역' 문구. 담당 구역 / 다른 구역 / 전체를 구분한다(step-plan 7단계).
  String get scopeLabel {
    final zoneId = _scopeZoneId;
    if (zoneId == null) return '전체 구역';
    final name = zoneName(zoneId) ?? '구역 $zoneId';
    final off = _zones.any((zone) => zone.id == zoneId && !zone.active) ? ' (사용 안 함)' : '';
    return zoneId == _managedZoneId ? '담당 구역 · $name$off' : '다른 구역 · $name$off';
  }

  /// 관리자 화면이 뜰 때 부른다. 내 정보(담당 구역)와 구역을 읽어 처음 볼 구역을 정하고 주기 조회를 시작한다.
  Future<void> start() async {
    _lifecycle ??= AppLifecycleListener(
      onResume: () {
        _startTimer();
        refresh();
      },
      onPause: _stopTimer,
    );
    _startTimer();
    await refresh();
  }

  /// 로그아웃하거나 관리자 화면을 떠날 때 부른다. 다음 계정이 앞 계정의 값을 보지 않게 비운다.
  void stop() {
    // 진행 중인 갱신의 응답을 버리고, 다음 계정의 start()가 막히지 않게 불러오는 중 표시도 되돌린다.
    _generation++;
    _loading = false;
    _stopTimer();
    _lifecycle?.dispose();
    _lifecycle = null;
    _scopeChosen = false;
    _scopeZoneId = null;
    _managedZoneId = null;
    _managedZoneName = null;
    _zones = const [];
    _dashboard = null;
    _workers = const [];
    _priorityAlerts = const [];
    _error = null;
  }

  void _startTimer() {
    _timer?.cancel();
    _timer = Timer.periodic(_pollInterval, (_) => refresh());
  }

  void _stopTimer() {
    _timer?.cancel();
    _timer = null;
  }

  /// 서버에서 다시 읽는다. 화면을 열 때, 당겨서 새로고침할 때, 15초마다 부른다. 겹쳐 부르면 앞 요청의 응답은 버리고
  /// 마지막 요청의 응답만 쓴다(구역을 바꾼 직후에도 새 구역 값이 바로 들어오게).
  Future<void> refresh() async {
    final generation = ++_generation;
    _loading = true;
    notifyListeners();
    try {
      // 처음 한 번은 담당 구역을 읽어 처음 볼 구역으로 정한다. 그 뒤에는 관리자가 바꾼 구역을 지킨다.
      if (!_scopeChosen) {
        final me = await ApiClient.instance.get('/api/me', Me.fromJson);
        if (generation != _generation) return;
        _managedZoneId = me.managedZoneId;
        _managedZoneName = me.managedZoneName;
        _scopeZoneId = me.managedZoneId;
        _scopeChosen = true;
      }
      final results = await Future.wait([
        _api.allZones(),
        _api.dashboard(zoneId: _scopeZoneId),
        _api.workers(zoneId: _scopeZoneId),
        _api.alerts(state: AlertState.open, size: _priorityAlertCount),
      ]);
      if (generation != _generation) return;
      _zones = results[0] as List<Zone>;
      _dashboard = results[1] as DashboardSummary;
      _workers = results[2] as List<WorkerSummary>;
      _priorityAlerts = (results[3] as AlertPage).items;
      _error = null;
      // PR #139 리뷰: 다른 관리자가 먼저 확인·대응 완료한 SOS가 이 폰·관리자 워치에서 계속 울리거나 알람 음량이 최대로 남지
      // 않게, 울린 SOS를 서버에 다시 물어 정리한다(네이티브가 별도 스레드에서 함).
      unawaited(ManagerPush.instance.checkRingingAlerts());
    } on ApiException catch (e) {
      if (generation == _generation) _error = e.message;
    } finally {
      // 버린 응답이면(새 요청이 이미 진행 중이거나 stop됨) 상태를 건드리지 않는다.
      if (generation == _generation) {
        _loading = false;
        _revision++;
        notifyListeners();
      }
    }
  }

  /// 지금 보는 구역을 바꾼다. null이면 전체다. 저장하지 않으며 다음에 화면을 열면 담당 구역으로 돌아간다.
  Future<void> setScope(int? zoneId) async {
    if (zoneId == _scopeZoneId) return;
    _scopeZoneId = zoneId;
    notifyListeners();
    await refresh();
  }

  /// 담당 구역을 저장한다(설정 화면). 저장하면 지금 보는 구역도 새 담당 구역으로 바꾼다.
  Future<void> setManagedZone(int? zoneId) async {
    await _api.setManagedZone(zoneId);
    _managedZoneId = zoneId;
    _managedZoneName = zoneName(zoneId);
    _scopeZoneId = zoneId;
    notifyListeners();
    await refresh();
  }
}

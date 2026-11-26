import '../common/api/api_client.dart';
import 'manager_push.dart';

// 관리자 화면(7단계)이 부르는 서버 API와 응답 모델. 형식은 docs/guide.md "서버 API"와 같다.
// 서버 시각은 ISO-8601(UTC)로 오므로 화면에 쓰기 전에 폰 시간대로 바꾼다.

/// ISO-8601 문자열을 폰 시간대 시각으로 바꾼다. 없으면 null이다.
DateTime? _time(Object? raw) => raw is String ? DateTime.parse(raw).toLocal() : null;

/// 서버로 보낼 시각. 서버는 UTC ISO-8601을 받는다.
String isoUtc(DateTime time) => time.toUtc().toIso8601String();

/// 상태 사유 코드. 문구는 서버 `ReasonCode`와 같다.
enum Reason {
  sos('SOS', 'SOS 요청'),
  vitalAnomaly('VITAL_ANOMALY', '생체 이상'),
  lowBattery('LOW_BATTERY', '워치 배터리 부족'),
  offWrist('OFF_WRIST', '워치 미착용'),
  watchDisconnected('WATCH_DISCONNECTED', '워치 연결 끊김'),
  measurementPoor('MEASUREMENT_POOR', '측정 불량'),
  phoneOffline('PHONE_OFFLINE', '폰 연결 끊김');

  const Reason(this.code, this.label);

  /// 서버 코드.
  final String code;

  /// 화면에 보이는 문구.
  final String label;

  /// 서버 코드로 찾는다. 모르는 코드면 null이다(서버가 먼저 새 사유를 더한 경우).
  static Reason? of(String code) {
    for (final reason in values) {
      if (reason.code == code) return reason;
    }
    return null;
  }

  /// 워치·폰 같은 기기 문제 사유인지. 현황의 '기기 확인 필요'로 묶는다.
  bool get isDevice => this == lowBattery || this == offWrist || this == watchDisconnected || this == phoneOffline;
}

/// 근무 단계. 값은 서버 `WorkPhase`와 같다.
enum Phase {
  beforeWork('BEFORE_WORK', '근무 전'),
  working('WORKING', '근무 중'),
  onBreak('BREAK', '휴게 중'),
  offWork('OFF_WORK', '근무 종료');

  const Phase(this.code, this.label);

  final String code;
  final String label;

  /// 서버 코드로 찾는다. 모르는 값은 근무 전으로 본다.
  static Phase of(String? code) => values.firstWhere((p) => p.code == code, orElse: () => beforeWork);

  /// 근무 중(휴게 포함)인지.
  bool get isOnDuty => this == working || this == onBreak;
}

/// 알림 처리 상태. 값은 서버 `alerts.alert_status`와 같다.
enum AlertState {
  open('OPEN', '확인 필요'),
  acknowledged('ACKNOWLEDGED', '대응 중'),
  resolved('RESOLVED', '대응 완료'),
  autoCleared('AUTO_CLEARED', '자동 해제'),

  /// 작업자가 SOS를 직접 취소했다(9단계, V8). 관리자가 처리할 수 없다(서버 409).
  cancelled('CANCELLED', '작업자 취소');

  const AlertState(this.code, this.label);

  final String code;
  final String label;

  static AlertState of(String? code) => values.firstWhere((s) => s.code == code, orElse: () => open);

  /// 대응이 끝나 더 처리할 수 없는지.
  bool get isClosed => this == resolved || this == autoCleared || this == cancelled;
}

/// 대응 완료 때 고르는 처리 결과(V6). 값은 서버 `ResolutionResult`와 같다.
enum Resolution {
  restChecked('REST_CHECKED', '휴식 후 상태 확인'),
  handedOver('HANDED_OVER', '추가 지원 인계'),
  falseAlarm('FALSE_ALARM', '오작동·잘못된 요청');

  const Resolution(this.code, this.label);

  final String code;
  final String label;

  static Resolution? of(String? code) {
    for (final value in values) {
      if (value.code == code) return value;
    }
    return null;
  }
}

/// 근무 구역.
class Zone {
  const Zone({required this.id, required this.name, required this.sortOrder, required this.active});

  factory Zone.fromJson(Map<String, dynamic> json) => Zone(
        id: (json['zoneId'] as num).toInt(),
        name: json['zoneName'] as String,
        sortOrder: (json['sortOrder'] as num?)?.toInt() ?? 0,
        active: json['active'] as bool? ?? true,
      );

  final int id;
  final String name;
  final int sortOrder;

  /// 꺼진 구역은 작업자 설문 블록에서 빠지고 관리자 화면에는 '사용 안 함'으로 보인다.
  final bool active;
}

/// 작업자 한 명의 현재 모습(GET /api/manager/workers).
class WorkerSummary {
  const WorkerSummary({
    required this.userId,
    required this.name,
    required this.employeeNo,
    this.birthYear,
    required this.warning,
    required this.reasons,
    required this.phase,
    this.statusChangedAt,
    this.phaseChangedAt,
    this.lastHeartbeatAt,
    this.watchConnected,
    this.watchBattery,
    this.watchCharging,
    this.watchBatteryAt,
    this.watchLastReceivedAt,
    this.zoneId,
    this.zoneName,
    this.shiftStartedAt,
  });

  factory WorkerSummary.fromJson(Map<String, dynamic> json) => WorkerSummary(
        userId: (json['userId'] as num).toInt(),
        name: json['name'] as String? ?? '',
        employeeNo: json['employeeNo'] as String? ?? '',
        birthYear: (json['birthYear'] as num?)?.toInt(),
        warning: json['status'] == 'WARNING',
        reasons: [
          // 모르는 사유 코드(서버가 먼저 더한 사유)는 건너뛴다.
          for (final code in (json['reasons'] as List<dynamic>? ?? const [])) ?Reason.of(code as String),
        ],
        phase: Phase.of(json['phase'] as String?),
        statusChangedAt: _time(json['statusChangedAt']),
        phaseChangedAt: _time(json['phaseChangedAt']),
        lastHeartbeatAt: _time(json['lastHeartbeatAt']),
        watchConnected: json['watchConnected'] as bool?,
        watchBattery: (json['watchBattery'] as num?)?.toInt(),
        watchCharging: json['watchCharging'] as bool?,
        watchBatteryAt: _time(json['watchBatteryAt']),
        watchLastReceivedAt: _time(json['watchLastReceivedAt']),
        zoneId: (json['zoneId'] as num?)?.toInt(),
        zoneName: json['zoneName'] as String?,
        shiftStartedAt: _time(json['shiftStartedAt']),
      );

  final int userId;
  final String name;
  final String employeeNo;

  /// 출생연도. 없으면 null이다.
  final int? birthYear;

  /// 나이(올해 − 출생연도, 작업자 '내 정보'와 같은 셈). 출생연도가 없으면 null이다.
  int? get age => birthYear == null ? null : DateTime.now().year - birthYear!;

  /// 열린 사유가 하나라도 있으면 경고다.
  final bool warning;

  /// 관리자 화면에 '기기 확인'으로 보일지(C-9, 2026-11-26 팀 결정, 시안 v8 wstate). 열린 사유가 모두 기기 사유(배터리·
  /// 미착용·연결 끊김·폰 끊김)일 때다. SOS·생체 이상·측정 불량이 하나라도 함께 있으면 '경고'로 둔다(PR #191 리뷰).
  /// 화면에서만 나누는 표시이고 서버 상태는 그대로 경고다. 웹 `isDeviceCheck`와 같다.
  bool get deviceCheck => reasons.isNotEmpty && reasons.every((r) => r.isDevice);
  final List<Reason> reasons;
  final Phase phase;
  final DateTime? statusChangedAt;
  final DateTime? phaseChangedAt;

  /// 서버가 마지막 하트비트를 받은 시각(서버 시계).
  final DateTime? lastHeartbeatAt;

  /// 마지막 하트비트 때 폰이 알린 워치 연결 여부. 모르면 null이다.
  final bool? watchConnected;

  /// 워치 배터리 %와 충전 여부, 폰이 그 값을 받은 시각(폰 시계).
  final int? watchBattery;
  final bool? watchCharging;
  final DateTime? watchBatteryAt;

  /// 폰이 워치 데이터를 마지막으로 받은 시각(폰 시계, 하트비트 주기만큼 늦음).
  final DateTime? watchLastReceivedAt;

  /// 진행 중인 근무의 구역과 시작 시각. 근무 중이 아니면 null이다.
  final int? zoneId;
  final String? zoneName;
  final DateTime? shiftStartedAt;

  // 워치 데이터가 이 시간보다 오래 없으면 '수신 없음'으로 본다. 폰 연결 끊김 판정(60초)과 같다.
  static const Duration _silentAfter = Duration(seconds: 60);

  /// 근무 중인데 워치 데이터가 끊긴 시각. 끊기지 않았거나 알 수 없으면 null이다.
  ///
  /// 마지막 워치 수신 시각(폰 시계)을 그 값을 실어 온 하트비트를 서버가 받은 시각과 비교한다. 폰은 하트비트를 보낼 때의
  /// 마지막 수신 시각을 넣으므로, 둘의 차이가 60초를 넘으면 그 하트비트 시점에 이미 끊겨 있었다는 뜻이다.
  DateTime? get silentSince {
    final received = watchLastReceivedAt;
    final heartbeat = lastHeartbeatAt;
    if (!phase.isOnDuty || received == null || heartbeat == null) return null;
    return heartbeat.difference(received) > _silentAfter ? received : null;
  }
}

/// 현황 숫자(GET /api/manager/dashboard).
class DashboardSummary {
  const DashboardSummary({
    required this.serverTime,
    required this.totalWorkers,
    required this.phaseCounts,
    required this.onDuty,
    required this.normal,
    required this.warning,
    required this.deviceIssue,
    required this.watchDisconnected,
    required this.offWrist,
    required this.lowBattery,
    required this.openAlerts,
    required this.acknowledgedAlerts,
    required this.reviewNeededWorkers,
  });

  factory DashboardSummary.fromJson(Map<String, dynamic> json) {
    final counts = json['phaseCounts'] as Map<String, dynamic>? ?? const {};
    int number(String key) => (json[key] as num?)?.toInt() ?? 0;
    return DashboardSummary(
      serverTime: _time(json['serverTime']) ?? DateTime.now(),
      totalWorkers: number('totalWorkers'),
      phaseCounts: {for (final phase in Phase.values) phase: (counts[phase.code] as num?)?.toInt() ?? 0},
      onDuty: number('onDuty'),
      normal: number('normal'),
      warning: number('warning'),
      deviceIssue: number('deviceIssue'),
      watchDisconnected: number('watchDisconnected'),
      offWrist: number('offWrist'),
      lowBattery: number('lowBattery'),
      openAlerts: number('openAlerts'),
      acknowledgedAlerts: number('acknowledgedAlerts'),
      reviewNeededWorkers: number('reviewNeededWorkers'),
    );
  }

  final DateTime serverTime;
  final int totalWorkers;
  final Map<Phase, int> phaseCounts;

  /// 근무 중(휴게 포함) 인원과 그중 정상·경고 수.
  final int onDuty;
  final int normal;
  final int warning;

  /// 근무 중인 작업자 중 연결 끊김·미착용·배터리 부족이 하나라도 열린 인원과 사유별 수.
  final int deviceIssue;
  final int watchDisconnected;
  final int offWrist;
  final int lowBattery;

  /// 확인 필요·대응 중 알림 수. 구역과 상관없이 센다.
  final int openAlerts;
  final int acknowledgedAlerts;

  /// 지금 보는 구역의 작업자 중 확인 전 알림이 있는 사람 수(중복 제외). 현황의 '확인 필요'다(시안 v6, 2026-11-11).
  final int reviewNeededWorkers;
}

/// 알림 한 건(GET /api/manager/alerts).
class AlertItem {
  const AlertItem({
    required this.id,
    required this.userId,
    required this.workerName,
    required this.reasonCode,
    required this.message,
    required this.urgent,
    required this.occurredAt,
    required this.receivedAt,
    required this.state,
    this.acknowledgedAt,
    this.acknowledgedByName,
    this.resolvedAt,
    this.resolvedByName,
    this.resolution,
    this.note,
    this.latitude,
    this.longitude,
    this.cancelledAt,
  });

  factory AlertItem.fromJson(Map<String, dynamic> json) => AlertItem(
        id: (json['alertId'] as num).toInt(),
        userId: (json['userId'] as num).toInt(),
        workerName: json['workerName'] as String? ?? '',
        reasonCode: json['reasonCode'] as String? ?? '',
        message: json['message'] as String? ?? '',
        urgent: json['urgent'] as bool? ?? false,
        occurredAt: _time(json['occurredAt'])!,
        receivedAt: _time(json['receivedAt'])!,
        state: AlertState.of(json['alertStatus'] as String?),
        acknowledgedAt: _time(json['acknowledgedAt']),
        acknowledgedByName: json['acknowledgedByName'] as String?,
        resolvedAt: _time(json['resolvedAt']),
        resolvedByName: json['resolvedByName'] as String?,
        resolution: Resolution.of(json['resolutionResult'] as String?),
        note: json['resolutionNote'] as String?,
        latitude: (json['latitude'] as num?)?.toDouble(),
        longitude: (json['longitude'] as num?)?.toDouble(),
        cancelledAt: _time(json['cancelledAt']),
      );

  final int id;
  final int userId;
  final String workerName;
  final String reasonCode;

  /// 사유 문구(서버가 사유 코드로 정함).
  final String message;

  /// 긴급(SOS)이면 참이다.
  final bool urgent;

  /// 폰 기준 발생 시각과 서버 수신 시각.
  final DateTime occurredAt;
  final DateTime receivedAt;
  final AlertState state;
  final DateTime? acknowledgedAt;
  final String? acknowledgedByName;
  final DateTime? resolvedAt;
  final String? resolvedByName;
  final Resolution? resolution;

  /// 관리자 처리 메모.
  final String? note;

  /// SOS를 누른 때의 위치(9단계, V8). SOS가 아니거나 위치를 받지 못했으면 null이다. 위치는 SOS보다 몇 초 늦게 오므로
  /// 알림을 받자마자 열면 비어 있을 수 있다(새로고침하면 보임).
  final double? latitude;
  final double? longitude;

  /// 작업자가 SOS를 취소한 시각(9단계). 취소하지 않았으면 null이다.
  final DateTime? cancelledAt;

  /// 위치가 있는지.
  bool get hasLocation => latitude != null && longitude != null;
}

/// 알림 목록 한 쪽. [nextCursor]가 null이면 마지막 쪽이다.
class AlertPage {
  const AlertPage(this.items, this.nextCursor);

  final List<AlertItem> items;
  final int? nextCursor;
}

/// 근무 기록 한 줄(GET /api/manager/shifts).
class ShiftItem {
  const ShiftItem({
    required this.id,
    required this.userId,
    required this.workerName,
    required this.employeeNo,
    required this.startedAt,
    required this.breakSeconds,
    this.zoneId,
    this.zoneName,
    this.endedAt,
  });

  factory ShiftItem.fromJson(Map<String, dynamic> json) => ShiftItem(
        id: (json['shiftId'] as num).toInt(),
        userId: (json['userId'] as num).toInt(),
        workerName: json['workerName'] as String? ?? '',
        employeeNo: json['employeeNo'] as String? ?? '',
        zoneId: (json['zoneId'] as num?)?.toInt(),
        zoneName: json['zoneName'] as String?,
        startedAt: _time(json['startedAt'])!,
        endedAt: _time(json['endedAt']),
        breakSeconds: (json['breakSeconds'] as num?)?.toInt() ?? 0,
      );

  final int id;
  final int userId;
  final String workerName;
  final String employeeNo;
  final int? zoneId;
  final String? zoneName;
  final DateTime startedAt;

  /// 종료 시각. 진행 중이거나 종료 보고를 못 받은 근무면 null이다.
  final DateTime? endedAt;

  /// 휴게 합계(초).
  final int breakSeconds;
}

/// 근무 기록 한 쪽.
class ShiftPage {
  const ShiftPage(this.items, this.hasNext);

  final List<ShiftItem> items;
  final bool hasNext;
}

/// 관리자 API 호출 모음. 응답 봉투와 토큰 갱신은 [ApiClient]가 처리한다.
/// 날짜만 yyyy-MM-dd로(시간표 API의 날짜).
String ymdDate(DateTime date) =>
    '${date.year}-${date.month.toString().padLeft(2, '0')}-${date.day.toString().padLeft(2, '0')}';

/// 관리자 근무 시간표 한 행(서버 ScheduleService.ManagerScheduleView). [zoneId]가 null이면 전체 값이다.
class ManagerSchedule {
  const ManagerSchedule({
    required this.workDate,
    this.zoneId,
    required this.workMinutes,
    required this.breakMinutes,
    this.createdByName,
  });

  factory ManagerSchedule.fromJson(Map<String, dynamic> json) {
    final parts = (json['workDate'] as String).split('-').map(int.parse).toList();
    return ManagerSchedule(
      workDate: DateTime(parts[0], parts[1], parts[2]),
      zoneId: (json['zoneId'] as num?)?.toInt(),
      workMinutes: (json['workMinutes'] as num).toInt(),
      breakMinutes: (json['breakMinutes'] as num).toInt(),
      createdByName: json['createdByName'] as String?,
    );
  }

  final DateTime workDate;
  final int? zoneId;
  final int workMinutes;
  final int breakMinutes;

  /// 입력한 관리자 이름.
  final String? createdByName;
}

class ManagerApi {
  ManagerApi._();

  static final ManagerApi instance = ManagerApi._();

  final ApiClient _client = ApiClient.instance;

  /// `?a=1&b=2` 형태의 쿼리. 값이 null인 항목은 뺀다.
  static String _query(Map<String, Object?> params) {
    final entries = params.entries.where((e) => e.value != null).toList();
    if (entries.isEmpty) return '';
    return '?${entries.map((e) => '${e.key}=${Uri.encodeQueryComponent('${e.value}')}').join('&')}';
  }

  static List<Map<String, dynamic>> _list(dynamic data) => (data as List<dynamic>).cast<Map<String, dynamic>>();

  /// 현황 숫자. [zoneId]가 있으면 그 구역에서 근무 중인 작업자만 센다.
  Future<DashboardSummary> dashboard({int? zoneId}) => _client.get(
        '/api/manager/dashboard${_query({'zoneId': zoneId})}',
        (data) => DashboardSummary.fromJson(data as Map<String, dynamic>),
      );

  /// 작업자 목록. 경고가 먼저 온다.
  Future<List<WorkerSummary>> workers({int? zoneId}) => _client.get(
        '/api/manager/workers${_query({'zoneId': zoneId})}',
        (data) => _list(data).map(WorkerSummary.fromJson).toList(),
      );

  /// 작업자 상세.
  Future<WorkerSummary> worker(int userId) => _client.get(
        '/api/manager/workers/$userId',
        (data) => WorkerSummary.fromJson(data as Map<String, dynamic>),
      );

  /// 알림 목록(최신순). [cursor]는 앞 쪽의 nextCursor다. 기간은 서버 수신 시각 기준 [from] 이상 [to] 미만이다.
  Future<AlertPage> alerts({
    int? cursor,
    int? size,
    int? userId,
    AlertState? state,
    DateTime? from,
    DateTime? to,
  }) =>
      _client.get(
        '/api/manager/alerts${_query({
              'cursor': cursor,
              'size': size,
              'userId': userId,
              'status': state?.code,
              'from': from == null ? null : isoUtc(from),
              'to': to == null ? null : isoUtc(to),
            })}',
        (data) {
          final json = data as Map<String, dynamic>;
          return AlertPage(
            _list(json['items']).map(AlertItem.fromJson).toList(),
            (json['nextCursor'] as num?)?.toInt(),
          );
        },
      );

  /// 알림 한 건(8단계). 푸시 알림을 눌러 앱을 열었을 때 그 알림 상세를 띄운다.
  Future<AlertItem> alert(int alertId) =>
      _client.get('/api/manager/alerts/$alertId', (data) => AlertItem.fromJson(data as Map<String, dynamic>));

  /// 알림을 확인하거나([state] = acknowledged) 대응 완료한다([state] = resolved, [resolution] 필수).
  /// 서버 반영 결과와 상관없이 이 폰에서 울리던 SOS 알람과 관리자 워치 화면을 닫는다(SOS 2차). 관리자가 이미 알림을 보고
  /// 눌렀으므로, 다른 관리자가 먼저 처리해 409가 나거나 네트워크가 끊겨도 알람이 계속 울리지 않게 한다(PR #139 리뷰).
  Future<AlertItem> updateAlert(int alertId, AlertState state, {Resolution? resolution, String? note}) async {
    try {
      return await _client.patch(
        '/api/manager/alerts/$alertId',
        {
          'alertStatus': state.code,
          'resolutionResult': ?resolution?.code,
          'resolutionNote': ?note,
        },
        (data) => AlertItem.fromJson(data as Map<String, dynamic>),
      );
    } finally {
      await ManagerPush.instance.alertHandled(alertId);
    }
  }

  /// 근무 기록(최신 시작순). [page]는 0부터다. 기간은 근무 시작 시각 기준이다.
  Future<ShiftPage> shifts({int? userId, int? zoneId, DateTime? from, DateTime? to, int page = 0, int? size}) =>
      _client.get(
        '/api/manager/shifts${_query({
              'userId': userId,
              'zoneId': zoneId,
              'from': from == null ? null : isoUtc(from),
              'to': to == null ? null : isoUtc(to),
              'page': page,
              'size': size,
            })}',
        (data) {
          final json = data as Map<String, dynamic>;
          return ShiftPage(_list(json['items']).map(ShiftItem.fromJson).toList(), json['hasNext'] as bool? ?? false);
        },
      );

  /// 꺼진 구역까지 모든 구역(관리자용).
  Future<List<Zone>> allZones() =>
      _client.get('/api/manager/zones', (data) => _list(data).map(Zone.fromJson).toList());

  /// 구역 추가. [sortOrder]를 비우면 맨 뒤에 둔다.
  Future<Zone> createZone(String name, {int? sortOrder}) => _client.post(
        '/api/manager/zones',
        {'zoneName': name, 'sortOrder': ?sortOrder},
        (data) => Zone.fromJson(data as Map<String, dynamic>),
      );

  /// 구역 이름·순서·사용 여부 수정. 비운 값은 바꾸지 않는다.
  Future<Zone> updateZone(int zoneId, {String? name, int? sortOrder, bool? active}) => _client.patch(
        '/api/manager/zones/$zoneId',
        {
          'zoneName': ?name,
          'sortOrder': ?sortOrder,
          'active': ?active,
        },
        (data) => Zone.fromJson(data as Map<String, dynamic>),
      );

  /// 근무 시간표 조회(V9, 2026-11-17 시안 v8 '시간표' 탭): [from]~[to] 날짜의 날짜·구역별 최신 값. [zoneId]를 주면 그 구역 값과
  /// 전체 값만 온다(서버 `GET /api/manager/schedules`).
  Future<List<ManagerSchedule>> schedules({required DateTime from, required DateTime to, int? zoneId}) => _client.get(
        '/api/manager/schedules${_query({'from': ymdDate(from), 'to': ymdDate(to), 'zoneId': zoneId})}',
        (data) => _list(data).map(ManagerSchedule.fromJson).toList(),
      );

  /// 근무 시간표 입력: [date]의 [zoneId] 구역(null이면 전체)에 작업 [workMinutes]분·휴식 [breakMinutes]분을 남긴다.
  /// 오늘·앞으로의 날짜만, 작업 30~110분(10분 단위)·휴식 10~30분(5분 단위)이다(서버 `PUT /api/manager/schedules/{date}`).
  Future<ManagerSchedule> putSchedule(DateTime date, {int? zoneId, required int workMinutes, required int breakMinutes}) =>
      _client.put(
        '/api/manager/schedules/${ymdDate(date)}',
        {'zoneId': zoneId, 'workMinutes': workMinutes, 'breakMinutes': breakMinutes},
        (data) => ManagerSchedule.fromJson(data as Map<String, dynamic>),
      );

  /// 담당 구역을 바꾼다. null이면 담당 구역 없음(처음부터 전체)이다.
  Future<void> setManagedZone(int? zoneId) =>
      _client.patch('/api/manager/me/zone', {'zoneId': zoneId}, (_) {});
}

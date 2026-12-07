import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

/// 워치 연결 확인 결과. 네이티브 `WatchLink.Reachability`와 같은 세 가지다.
enum WatchReachability {
  /// 블루투스로 직접 연결된 워치가 없다.
  notPaired,

  /// 워치는 연결돼 있지만 응답이 없다. 워치 측정이 꺼져 있을 때 나온다.
  notResponding,

  /// 워치 앱이 응답했다.
  reachable,
}

/// 테스트 메시지 1회의 받은 쪽별 왕복 시간(ms). 회신이 없으면 null이다.
class WatchTestResult {
  const WatchTestResult({required this.seq, this.trackingMs, this.listenerMs});

  /// 몇 번째 테스트 메시지인지 나타내는 일련번호.
  final int seq;

  /// 워치 측정 서비스가 회신한 왕복 시간.
  final int? trackingMs;

  /// 워치 매니페스트 리스너가 회신한 왕복 시간.
  final int? listenerMs;
}

/// 왕복 시간 목록의 개수, 중앙값, 최댓값.
class WatchRttSummary {
  const WatchRttSummary({required this.count, required this.medianMs, required this.maxMs});

  /// [rttsMs]로 요약을 계산한다. 비어 있으면 null을 돌려준다.
  static WatchRttSummary? from(Iterable<int> rttsMs) {
    final sorted = rttsMs.toList()..sort();
    if (sorted.isEmpty) return null;
    final middle = sorted.length ~/ 2;
    // 개수가 짝수면 가운데 두 값의 평균을 중앙값으로 쓴다.
    final median = sorted.length.isOdd ? sorted[middle].toDouble() : (sorted[middle - 1] + sorted[middle]) / 2;
    return WatchRttSummary(count: sorted.length, medianMs: median, maxMs: sorted.last);
  }

  /// 회신이 온 횟수.
  final int count;

  /// 왕복 시간 중앙값(ms).
  final double medianMs;

  /// 왕복 시간 최댓값(ms).
  final int maxMs;
}

/// 폰에 직접 연결된 워치 하나.
class ConnectedWatch {
  const ConnectedWatch({required this.nodeId, required this.name});

  /// Wear OS 노드 id. 서버에 등록하는 값이다.
  final String nodeId;

  /// Galaxy Wearable에 보이는 워치 이름.
  final String name;
}

/// CSV 저장 결과.
class CsvExportResult {
  const CsvExportResult({required this.path, required this.lines});

  /// 저장한 위치(예: `Download/HALO_worker03_2026-11-26_0900-1710.csv`). 그날 데이터가 없으면 null이다.
  final String? path;

  /// 헤더를 뺀 데이터 줄 수.
  final int lines;
}

/// 시각별 값 하나. '내 기록' 그래프의 점이다.
class TrendPoint {
  const TrendPoint(this.at, this.value);

  /// 평균을 낸 1분 구간의 시작 시각.
  final DateTime at;

  /// 그 구간의 유효한 값 평균.
  final double value;
}

/// '내 기록' 그래프에 쓸 신호별 1분 평균. 유효한 값(HR status 1, 온도 status 0)만 평균 냈다.
class VitalsTrend {
  const VitalsTrend({required this.hr, required this.temperature});

  /// 삼성 HR(bpm) 1분 평균.
  final List<TrendPoint> hr;

  /// 피부 온도(°C) 1분 평균.
  final List<TrendPoint> temperature;
}

/// '내 기록' 지난 근무의 휴식 하나. 네이티브 `WorkHistory.Rest`(`analysis.db` `recovery_events`)의 한 행이다.
class RestRecord {
  const RestRecord({
    required this.restNo,
    required this.verdict,
    this.clock,
    this.holdReason,
    this.slowReason,
    this.alerted,
    this.alertResult,
    this.alertState,
  });

  factory RestRecord.fromMap(Map<Object?, Object?> map) => RestRecord(
        restNo: (map['restNo'] as num).toInt(),
        verdict: map['verdict'] as String? ?? '',
        clock: map['clock'] as String?,
        holdReason: map['holdReason'] as String?,
        slowReason: map['slowReason'] as String?,
        alerted: map['alerted'] as String?,
        alertResult: map['alertResult'] as String?,
        alertState: map['alertState'] as String?,
      );

  final int restNo;

  /// 휴식 예정 시각 T("HH:mm"). 모르면 null.
  final String? clock;

  /// 분석기 판정(정상·후보·보류·부하 미달·휴식 미확인·학습 중). 기준값이 없어 정상/후보를 정하지 않았으면 빈 글자다.
  final String verdict;

  /// 보류 이유(접촉·박동 불규칙·미착용).
  final String? holdReason;

  /// '후보'가 된 까닭(네이티브 `WorkHistory.slowReason`): hr(1분 회복 분율)·rmssd(RMSSD 회복률)·both·rule(지표 모름)·
  /// trend(추세)·pattern(마할라노비스). 후보가 아니면 null.
  final String? slowReason;

  /// 알림 여부(없음·알림·취소). 취소는 작업자가 '괜찮아요'를 누른 것이다.
  final String? alerted;

  /// 폰이 후보를 알린 결과(RAISED·BLOCKED: 이유·STALE). 알리지 않은 휴식은 null.
  final String? alertResult;

  /// 올린 알림의 지금 상태(PENDING·CANCELLED_BY_WORKER·SENT·EXPIRED, `local_alerts.state`). 알림이 없거나 기록이 없으면 null.
  /// [alerted]는 올린 순간 '알림'으로 적히고 늦게 바뀌므로 화면은 이 값을 먼저 본다.
  final String? alertState;
}

/// '내 기록' 지난 근무 하나의 근무 시작 체크인(`daily_surveys`)과 그때 한 반응 검사 평균.
class ShiftCheckin {
  const ShiftCheckin({
    required this.sleepMinutes,
    required this.fatigue,
    required this.stress,
    required this.symptoms,
    this.zoneName,
    this.symptomNote,
    this.pvtMeanMs,
  });

  factory ShiftCheckin.fromMap(Map<Object?, Object?> map) {
    // 증상 JSON이 깨졌거나 배열이 아니어도 체크인 전체를 버리지 않는다(PR #230 리뷰).
    List<String> symptoms;
    try {
      final decoded = jsonDecode(map['symptoms'] as String? ?? '[]');
      symptoms = decoded is List ? decoded.whereType<String>().toList() : const [];
    } on FormatException {
      symptoms = const [];
    }
    return ShiftCheckin(
      zoneName: map['zoneName'] as String?,
      sleepMinutes: (map['sleepMinutes'] as num).toInt(),
      fatigue: (map['fatigue'] as num).toInt(),
      stress: (map['stress'] as num).toInt(),
      symptoms: symptoms,
      symptomNote: map['symptomNote'] as String?,
      pvtMeanMs: (map['pvtMeanMs'] as num?)?.toInt(),
    );
  }

  final String? zoneName;

  /// 고른 수면 블록의 대표값(분): 180, 300, 420, 540.
  final int sleepMinutes;

  /// 1 낮음, 2 보통, 3 높음.
  final int fatigue;
  final int stress;

  /// 증상 코드(NONE·DIZZINESS·SHORT_OF_BREATH·PAIN·OTHER).
  final List<String> symptoms;
  final String? symptomNote;
  final int? pvtMeanMs;
}

/// '내 기록' 지난 근무 하나. [end]가 없으면 근무 중이거나([ongoing]) 끝 시각을 모르는 근무다.
class ShiftRecord {
  const ShiftRecord({required this.start, required this.ongoing, required this.rests, this.end, this.checkin});

  factory ShiftRecord.fromMap(Map<Object?, Object?> map) {
    final end = (map['endAt'] as num?)?.toInt();
    final checkin = map['checkin'] as Map<Object?, Object?>?;
    return ShiftRecord(
      start: DateTime.fromMillisecondsSinceEpoch((map['startAt'] as num).toInt()),
      end: end == null ? null : DateTime.fromMillisecondsSinceEpoch(end),
      ongoing: map['ongoing'] as bool? ?? false,
      checkin: checkin == null ? null : ShiftCheckin.fromMap(checkin),
      rests: [
        for (final rest in (map['rests'] as List<Object?>? ?? const []).cast<Map<Object?, Object?>>()) RestRecord.fromMap(rest),
      ],
    );
  }

  final DateTime start;
  final DateTime? end;
  final bool ongoing;
  final ShiftCheckin? checkin;
  final List<RestRecord> rests;
}

/// '내 기록' 반응 속도 검사 한 번.
class ReactionRecord {
  const ReactionRecord({required this.at, required this.meanMs});

  final DateTime at;
  final int meanMs;
}

/// '내 기록'의 지난 근무(새것부터)와 반응 속도 검사(새것부터). 모두 이 폰 DB에만 있는 기록이다.
class WorkHistory {
  const WorkHistory({required this.shifts, required this.reactions});

  final List<ShiftRecord> shifts;
  final List<ReactionRecord> reactions;
}

/// '수집 기록' 화면의 블록이나 메모 하나. 네이티브 `CollectLabelStore.kt`의 한 행이다.
class CollectLabel {
  const CollectLabel({required this.id, required this.type, required this.start, this.kind, this.posture, this.note, this.end});

  /// 네이티브 DB의 행 번호. 지울 때 쓴다.
  final int id;

  /// 'block'(활동 블록) 또는 'memo'(메모).
  final String type;

  /// 블록 이름. 메모면 null이다.
  final String? kind;

  /// 블록의 자세(sitting, walking, standing). 없으면 null이다.
  final String? posture;

  /// 메모 내용. 블록이면 null이다.
  final String? note;

  /// 블록 시작 시각 또는 메모를 남긴 시각.
  final DateTime start;

  /// 블록 끝 시각. 진행 중인 블록이나 메모면 null이다.
  final DateTime? end;

  /// 활동 블록이면 true다.
  bool get isBlock => type == 'block';

  /// 끝나지 않은 블록이면 true다.
  bool get isRunning => isBlock && end == null;

  /// 네이티브가 돌려준 Map 한 개를 읽는다.
  factory CollectLabel.fromMap(Map<Object?, Object?> map) => CollectLabel(
        id: (map['id'] as num).toInt(),
        type: map['type'] as String,
        kind: map['kind'] as String?,
        posture: map['posture'] as String?,
        note: map['note'] as String?,
        start: DateTime.fromMillisecondsSinceEpoch((map['start'] as num).toInt()),
        end: map['end'] == null ? null : DateTime.fromMillisecondsSinceEpoch((map['end'] as num).toInt()),
      );
}

/// 화면에 보일 시간표(네이티브 `ShiftSchedule.viewMap`). 근무 전이면 [start]가 null이다.
class ShiftPlanView {
  const ShiftPlanView({
    this.start,
    this.workMinutes = 50,
    this.breakMinutes = 10,
    this.lunchStartMinutes = 240,
    this.lunchMinutes = 60,
  });

  /// 네이티브가 돌려준 Map을 읽는다. 값이 없으면 기본값(50분 / 10분)이다.
  factory ShiftPlanView.fromMap(Map<Object?, Object?> map) {
    int read(String key, int fallback) => (map[key] as num?)?.toInt() ?? fallback;
    final startMs = (map['startMs'] as num?)?.toInt();
    return ShiftPlanView(
      start: startMs == null ? null : DateTime.fromMillisecondsSinceEpoch(startMs),
      workMinutes: read('workMinutes', 50),
      breakMinutes: read('breakMinutes', 10),
      lunchStartMinutes: read('lunchStartMinutes', 240),
      lunchMinutes: read('lunchMinutes', 60),
    );
  }

  /// 진행 중인 근무의 시작 시각.
  final DateTime? start;

  /// 작업 n분, 휴식 m분, 점심 시작(근무 시작 뒤 분)과 길이.
  final int workMinutes;
  final int breakMinutes;
  final int lunchStartMinutes;
  final int lunchMinutes;
}

/// 근무 단계. 네이티브 `WorkPhase`와 서버 `WorkPhase`와 이름이 같다(6단계).
enum WorkPhase {
  /// 근무를 한 번도 시작하지 않았다.
  beforeWork('BEFORE_WORK', '근무 전'),

  /// 근무 중.
  working('WORKING', '근무 중'),

  /// 휴게 중. 근무 중으로 보고 사유를 연다.
  onBreak('BREAK', '휴게 중'),

  /// 근무 종료. 워치 센서를 끄고 사유를 열지 않는다.
  offWork('OFF_WORK', '근무 종료');

  const WorkPhase(this.code, this.label);

  /// 네이티브·서버에서 쓰는 이름.
  final String code;

  /// 화면에 보여 줄 이름.
  final String label;

  /// 네이티브 이름을 읽는다. 모르는 값이면 근무 전으로 본다.
  static WorkPhase fromCode(String? code) => values.firstWhere((p) => p.code == code, orElse: () => beforeWork);
}

/// 근무 버튼 동작. 네이티브 `WorkAction`과 이름이 같다.
enum WorkAction {
  startWork('START_WORK'),
  startBreak('START_BREAK'),
  endBreak('END_BREAK'),
  endWork('END_WORK');

  const WorkAction(this.code);

  /// 네이티브로 보내는 이름.
  final String code;
}

/// 상태 사유 코드의 화면 이름. 코드는 서버 `ReasonCode`, 네이티브 `Reasons`와 같다.
const Map<String, String> reasonLabels = {
  'LOW_BATTERY': '워치 배터리 부족',
  'OFF_WRIST': '워치 미착용',
  'WATCH_DISCONNECTED': '워치 연결 끊김',
  'VITAL_ANOMALY': '생체 이상',
  'MEASUREMENT_POOR': '측정 불량',
  'SOS': 'SOS 요청',
};

/// 작업자 폰이 보는 SOS 진행 단계(9단계). 이름은 네이티브 `SosStage`와 같다.
enum SosStage {
  sending('SENDING', '보내는 중'),
  received('RECEIVED', '서버 접수'),
  acknowledged('ACKNOWLEDGED', '관리자 확인'),
  resolved('RESOLVED', '대응 완료'),
  cancelled('CANCELLED', '취소함');

  const SosStage(this.code, this.label);

  /// 네이티브 이름.
  final String code;

  /// 화면 문구.
  final String label;

  /// 네이티브 이름으로 찾는다. 모르는 값이면 보내는 중으로 본다.
  static SosStage of(String? code) => values.firstWhere((s) => s.code == code, orElse: () => sending);

  /// SOS가 끝났는지(대응 완료·취소).
  bool get closed => this == resolved || this == cancelled;
}

/// SOS 위치를 어디까지 보냈는지(9단계). 이름은 네이티브 `SosLocation`과 같다.
enum SosLocationState {
  locating('LOCATING', '위치 찾는 중'),
  queued('QUEUED', '위치 보냄'),
  unavailable('UNAVAILABLE', '위치 없음');

  const SosLocationState(this.code, this.label);

  final String code;
  final String label;

  static SosLocationState of(String? code) => values.firstWhere((s) => s.code == code, orElse: () => unavailable);
}

/// 이 계정의 마지막 SOS(9단계, 네이티브 `status.db`의 `sos_state`).
class SosInfo {
  const SosInfo({
    required this.clientEventId,
    required this.openedAt,
    required this.stage,
    required this.location,
    required this.changedAt,
    this.sendAttempts,
  });

  /// SOS를 연 보고 번호.
  final String clientEventId;

  /// SOS를 누른 시각과 마지막으로 단계가 바뀐 시각.
  final DateTime openedAt;
  final DateTime changedAt;
  final SosStage stage;
  final SosLocationState location;

  /// 아직 보내지 못한 SOS 보고의 실패 횟수. 0보다 크면 전송이 실패해 다시 시도 중이다.
  final int? sendAttempts;

  /// 서버에 닿지 못해 다시 시도 중인지.
  bool get failing => stage == SosStage.sending && (sendAttempts ?? 0) > 0;

  /// 네이티브가 돌려준 Map을 읽는다. 없으면 null이다.
  static SosInfo? fromMap(Object? raw) {
    if (raw is! Map) return null;
    DateTime time(Object? value) => DateTime.fromMillisecondsSinceEpoch((value as num).toInt());
    return SosInfo(
      clientEventId: raw['clientEventId'] as String,
      openedAt: time(raw['openedAt']),
      changedAt: time(raw['changedAt']),
      stage: SosStage.of(raw['stage'] as String?),
      location: SosLocationState.of(raw['location'] as String?),
      sendAttempts: (raw['sendAttempts'] as num?)?.toInt(),
    );
  }
}

/// 열린 사유 하나.
class ActiveReason {
  const ActiveReason({required this.code, required this.openedAt, required this.forced});

  /// 사유 코드(예: OFF_WRIST).
  final String code;

  /// 사유를 연 시각.
  final DateTime openedAt;

  /// 디버그 메뉴에서 강제로 연 사유인지. 규칙이 닫지 않는다.
  final bool forced;

  /// 화면에 보여 줄 이름.
  String get label => reasonLabels[code] ?? code;
}

/// 근무 버튼 기록 하나(폰 내부 DB `work_events`).
class WorkEvent {
  const WorkEvent({required this.type, required this.at});

  /// WORK_START, BREAK_START, BREAK_END, WORK_END 중 하나.
  final String type;

  /// 버튼을 누른 시각.
  final DateTime at;
}

/// 상태 엔진의 지금 상태. 네이티브 `StatusEngine.state`의 Map을 읽는다.
class WorkState {
  const WorkState({
    this.loggedIn = false,
    this.phase = WorkPhase.beforeWork,
    this.canOpenSos = true,
    this.phaseSince,
    this.consent = false,
    this.reasons = const [],
    this.outboxPending = 0,
    this.lastSend,
    this.workEvents = const [],
    this.sos,
    this.learnedRests,
    this.learningRests,
    this.baselineReady = false,
  });

  /// 작업자로 로그인돼 있는지.
  final bool loggedIn;

  /// 새 SOS를 열 수 있는지(네이티브 `SosRules.canOpen`, 근무 중에만, 2026-11-26). 네이티브가 이 값을 주지 않았으면
  /// (상태를 아직 읽지 못함·읽다 실패함·로그인 안 함) 참으로 두어 화면이 막지 않고 네이티브가 판단하게 한다.
  final bool canOpenSos;

  /// 지금 근무 단계와 그 단계로 바뀐 시각.
  final WorkPhase phase;
  final DateTime? phaseSince;

  /// 수집에 동의했는지. 동의하지 않았으면 근무 시작 버튼을 막는다.
  final bool consent;

  /// 열린 사유. 하나라도 있으면 경고 상태다.
  final List<ActiveReason> reasons;

  /// 서버로 아직 보내지 못한 보고 수.
  final int outboxPending;

  /// 마지막 서버 전송 결과(디버그용, 예: `/api/worker/status SENT`).
  final String? lastSend;

  /// 최근 24시간의 근무 버튼 기록.
  final List<WorkEvent> workEvents;

  /// 마지막 SOS(9단계). 한 번도 누르지 않았으면 null이다.
  final SosInfo? sos;

  /// 기준선 학습 진행(13단계): 판정 가능한 휴식 수와 학습 기간 휴식 수(임시 12번). 분석기를 아직 읽지 않았으면 null이다.
  final int? learnedRests;
  final int? learningRests;

  /// 개인 기준선을 학습했는지.
  final bool baselineReady;

  /// SOS가 진행 중인지(누른 뒤 대응 완료·취소 전).
  bool get sosActive => sos != null && !sos!.stage.closed;

  /// 경고 상태인지.
  bool get warning => reasons.isNotEmpty;

  /// 네이티브가 돌려준 Map을 읽는다.
  factory WorkState.fromMap(Map<Object?, Object?> map) {
    DateTime? time(Object? value) => value == null ? null : DateTime.fromMillisecondsSinceEpoch((value as num).toInt());
    final reasons = (map['reasons'] as List<Object?>? ?? const [])
        .cast<Map<Object?, Object?>>()
        .map((r) => ActiveReason(code: r['reason'] as String, openedAt: time(r['openedAt'])!, forced: r['forced'] == true))
        .toList();
    final events = (map['workEvents'] as List<Object?>? ?? const [])
        .cast<Map<Object?, Object?>>()
        .map((e) => WorkEvent(type: e['type'] as String, at: time(e['at'])!))
        .toList();
    return WorkState(
      loggedIn: map['loggedIn'] == true,
      phase: WorkPhase.fromCode(map['phase'] as String?),
      canOpenSos: map['canOpenSos'] != false,
      phaseSince: time(map['phaseSince']),
      consent: map['consent'] == true,
      reasons: reasons,
      outboxPending: (map['outboxPending'] as num?)?.toInt() ?? 0,
      lastSend: map['lastSend'] as String?,
      workEvents: events,
      sos: SosInfo.fromMap(map['sos']),
      learnedRests: ((map['analysis'] as Map<Object?, Object?>?)?['learnedRests'] as num?)?.toInt(),
      learningRests: ((map['analysis'] as Map<Object?, Object?>?)?['learningRests'] as num?)?.toInt(),
      baselineReady: (map['analysis'] as Map<Object?, Object?>?)?['baselineReady'] == true,
    );
  }
}

/// 워치 통신 MethodChannel 래퍼. 화면은 이 클래스만 부르고, 실제 메시지 처리는 네이티브 `WatchLink`가 맡는다.
class WatchLink {
  const WatchLink._();

  /// 앱 전체에서 하나만 쓰는 인스턴스.
  static final WatchLink instance = WatchLink._();

  /// 네이티브와 연결하는 채널. 이름은 `MainActivity.kt`와 같아야 한다.
  static const MethodChannel _channel = MethodChannel('com.safeshift.app/watch');

  /// 워치 연결 상태를 확인한다. 응답을 기다리느라 최대 5초쯤 걸릴 수 있다.
  Future<WatchReachability> checkConnection() async {
    final result = await _channel.invokeMethod<String>('checkConnection');
    switch (result) {
      case 'REACHABLE':
        return WatchReachability.reachable;
      case 'NOT_RESPONDING':
        return WatchReachability.notResponding;
      case 'NOT_PAIRED':
        return WatchReachability.notPaired;
      default:
        // 모르는 값을 다른 결과로 숨기지 않고 오류로 드러낸다.
        throw StateError('알 수 없는 연결 결과: $result');
    }
  }

  /// 1단계 측정용. 워치에 105초 측정 + 15초 휴식 일정을 보낸다. 일정은 측정 단계부터 다시 시작한다.
  Future<bool> sendRestSchedule() async {
    return await _channel.invokeMethod<bool>('sendRestSchedule') ?? false;
  }

  /// 수신에 필요한 권한을 요청한다. 수신 서비스를 켤 수 있으면 true를 돌려준다.
  Future<bool> requestPermissions() async {
    return await _channel.invokeMethod<bool>('requestPermissions') ?? false;
  }

  /// 작업자 수신 서비스를 켠다. 켜졌으면 true를 돌려준다.
  Future<bool> startVitalsService() async {
    return await _channel.invokeMethod<bool>('startVitalsService') ?? false;
  }

  /// 작업자 수신 서비스를 끈다.
  Future<void> stopVitalsService() async {
    await _channel.invokeMethod<void>('stopVitalsService');
  }

  /// 11단계: 생체 이상 취소 화면을 전체 화면으로 띄울 수 있는지. Android 14부터는 사용자가 설정에서 켜야 한다.
  Future<bool> fullScreenAlertAllowed() async =>
      await _channel.invokeMethod<bool>('fullScreenAlertAllowed') ?? true;

  /// 11단계: 이 앱의 전체 화면 알림 허용 설정 화면을 연다.
  Future<void> openFullScreenAlertSettings() =>
      _channel.invokeMethod<void>('openFullScreenAlertSettings');

  /// 배터리 최적화 제외를 요청한다. 이미 제외돼 있으면 창이 뜨지 않는다.
  Future<void> requestBatteryExemption() async {
    await _channel.invokeMethod<void>('requestBatteryExemption');
  }

  /// [userId] 계정의 수집 동의 여부와 등록 워치를 네이티브에 알린다. 둘 다 맞고, 네이티브 로그인 세션이 같은
  /// 작업자 계정일 때만 네이티브가 워치 데이터를 저장하고 ACK한다. [userId]가 null이면 지운다.
  ///
  /// [consentAskedAt]은 동의 값을 서버에 물은 시각이다. 폰에 저장해 둔 복사본이면 null로 둔다. 네이티브는 응답을 잃은 동의 철회가
  /// 서버에서 됐는지를 서버에 물은 값으로만 판단한다(14단계, PR #145 리뷰).
  Future<void> setWorkerSession({
    required int? userId,
    required bool consent,
    required String? watchNodeId,
    DateTime? consentAskedAt,
  }) async {
    await _channel.invokeMethod<void>('setWorkerSession', {
      'userId': userId,
      'consent': consent,
      'watchNodeId': watchNodeId,
      'consentAskedAt': consentAskedAt?.millisecondsSinceEpoch,
    });
  }

  /// 서버는 철회했는데 폰에서 지우기를 마치지 못한 것이 있으면 마저 지운다(14단계). 다시 동의하기 전에 부른다.
  /// 없거나 다 지웠으면 null, 아직 지우지 못했거나 철회됐는지 모르면 작업자에게 보일 문구다.
  Future<String?> finishPendingWithdraw() => _channel.invokeMethod<String>('finishPendingWithdraw');

  /// [userId] 작업자 계정의 출생연도를 네이티브 분석기에 남긴다(13단계). 서버에 값이 없으면 [birthYear]가 null이다.
  Future<void> setBirthYear({required int userId, required int? birthYear}) async {
    await _channel.invokeMethod<void>('setBirthYear', {'userId': userId, 'birthYear': birthYear});
  }

  /// 블루투스로 직접 연결된 워치. 없으면 null이다.
  Future<ConnectedWatch?> connectedWatch() async {
    final result = await _channel.invokeMapMethod<String, Object?>('connectedWatch');
    if (result == null) return null;
    return ConnectedWatch(nodeId: result['nodeId'] as String, name: result['name'] as String? ?? '');
  }

  /// [day] 하루치 측정값을 휴대폰 `Download/` 폴더에 CSV로 저장한다. [participant]는 CSV 첫 줄에 들어간다.
  /// 저장하지 못하면 [PlatformException]을 던진다.
  Future<CsvExportResult> exportCsv(DateTime day, String participant) async {
    String twoDigits(int number) => number.toString().padLeft(2, '0');
    final dayText = '${day.year}-${twoDigits(day.month)}-${twoDigits(day.day)}';
    final result = await _channel.invokeMapMethod<String, Object?>(
      'exportCsv',
      {'day': dayText, 'participant': participant},
    );
    return CsvExportResult(path: result?['path'] as String?, lines: (result?['lines'] as num?)?.toInt() ?? 0);
  }

  /// [start]부터 [end] 전까지 폰 DB에 저장된 HR·피부 온도의 1분 평균을 읽는다('내 기록' 그래프).
  Future<VitalsTrend> vitalsTrend(DateTime start, DateTime end) async {
    final result = await _channel.invokeMapMethod<String, Object?>(
      'vitalsTrend',
      {'start': start.millisecondsSinceEpoch, 'end': end.millisecondsSinceEpoch},
    );
    // 네이티브는 점마다 [시각(ms), 평균] 두 칸 목록을 돌려준다.
    List<TrendPoint> points(Object? raw) => [
          for (final point in (raw as List<Object?>? ?? const []).cast<List<Object?>>())
            TrendPoint(
              DateTime.fromMillisecondsSinceEpoch((point[0] as num).toInt()),
              (point[1] as num).toDouble(),
            ),
        ];
    return VitalsTrend(hr: points(result?['hr']), temperature: points(result?['temperature']));
  }

  /// '내 기록' 지난 근무(근무 시작 체크인 + 휴식별 회복 판정)와 반응 속도 검사를 읽는다. 폰 DB에서만 읽는다.
  /// 근무 하나의 값이 예상과 다르면(빈 필드 등) 그 근무만 빼고 나머지는 보인다(PR #230 리뷰).
  Future<WorkHistory> workHistory() async {
    final result = await _channel.invokeMapMethod<String, Object?>('workHistory');
    ShiftRecord? readShift(Object? shift) {
      try {
        return ShiftRecord.fromMap(shift as Map<Object?, Object?>);
      } on TypeError catch (e) {
        debugPrint('workHistory: skipped a shift that could not be read: $e');
        return null;
      }
    }

    return WorkHistory(
      shifts: [
        for (final shift in result?['shifts'] as List<Object?>? ?? const []) ?readShift(shift),
      ],
      reactions: [
        for (final r in (result?['reactions'] as List<Object?>? ?? const []).cast<Map<Object?, Object?>>())
          ReactionRecord(
            at: DateTime.fromMillisecondsSinceEpoch((r['at'] as num).toInt()),
            meanMs: (r['meanMs'] as num).toInt(),
          ),
      ],
    );
  }

  /// '수집 기록': [kind] 블록을 [at] 시각(없으면 지금)에 시작한다. 진행 중이던 블록은 같은 시각에 끝난다.
  Future<void> startLabelBlock(String kind, String? posture, {DateTime? at}) async {
    await _channel.invokeMethod<Object?>(
      'labelStartBlock',
      {'kind': kind, 'posture': posture, 'at': at?.millisecondsSinceEpoch},
    );
  }

  /// '수집 기록': 진행 중인 블록을 지금 끝낸다.
  Future<void> endLabelBlock() async {
    await _channel.invokeMethod<Object?>('labelEndBlock');
  }

  /// '수집 기록': [at] 시각(없으면 지금)으로 메모를 남긴다.
  Future<void> addLabelMemo(String note, {DateTime? at}) async {
    await _channel.invokeMethod<void>('labelAddMemo', {'note': note, 'at': at?.millisecondsSinceEpoch});
  }

  /// '수집 기록': 착용 손목('왼쪽'/'오른쪽')을 바꾼다.
  Future<void> setLabelWrist(String wrist) async {
    await _channel.invokeMethod<void>('labelSetWrist', {'wrist': wrist});
  }

  /// '수집 기록': 마지막으로 고른 착용 손목. 없으면 null이다.
  Future<String?> labelWrist() => _channel.invokeMethod<String>('labelWrist');

  /// '수집 기록': 블록이나 메모 하나를 지운다.
  Future<void> deleteLabel(int id) async {
    await _channel.invokeMethod<void>('labelDelete', {'id': id});
  }

  /// '수집 기록': [since] 이후의 블록과 메모, 그 전에 시작해 아직 진행 중인 블록. 최근 것부터 돌려준다.
  Future<List<CollectLabel>> labels(DateTime since) async {
    final raw = await _channel.invokeListMethod<Map<Object?, Object?>>('labelList', {'since': since.millisecondsSinceEpoch});
    return (raw ?? const []).map(CollectLabel.fromMap).toList();
  }

  /// 상태 엔진의 지금 상태(근무 단계, 열린 사유, 남은 보고 수).
  Future<WorkState> workState() async {
    final result = await _channel.invokeMapMethod<Object?, Object?>('workState');
    return result == null ? const WorkState() : WorkState.fromMap(result);
  }

  /// 근무 버튼을 처리한다. 할 수 없으면 그 이유를, 되면 null을 돌려준다.
  /// 7단계부터 근무 시작에는 근무 시작 설문 [survey]를 넘긴다(고른 구역만 서버로 감). 근무 시작 화면에서 반응 검사를
  /// 했으면 [pvt]도 넘겨 그 근무 시작 기록에 잇는다. 값의 키는 MainActivity.kt `parseSurvey`·`parsePvt`와 같다.
  Future<String?> workAction(WorkAction action, {Map<String, Object?>? survey, Map<String, Object?>? pvt}) =>
      _channel.invokeMethod<String>('workAction', {'action': action.code, 'survey': ?survey, 'pvt': ?pvt});

  /// 근무 시작 전 워치 연결·착용 확인(시안 v6, 2026-11-11). 시작할 수 없으면 작업자에게 보일 문구를, 되면 null을 준다.
  /// 워치 값이 오래됐으면 네이티브가 워치에 상태를 물어 최대 5초 기다린다(PR #56 리뷰 1).
  Future<String?> checkWatchForWorkStart() => _channel.invokeMethod<String>('checkWatchForWorkStart');

  /// 마지막으로 받은 근무 구역 목록(JSON). 없으면 null이다. 서버에 닿지 못할 때 설문 블록에 쓴다(7단계).
  /// 화면에 보일 시간표(시안 v8 홈의 회복 리듬 바, 2026-11-17). 근무 중이면 그 근무의 시작 시각과 값, 아니면 마지막으로 받은 값이다.
  Future<ShiftPlanView> shiftPlan() async {
    final map = await _channel.invokeMethod<Map<Object?, Object?>>('shiftPlan');
    return ShiftPlanView.fromMap(map ?? const {});
  }

  Future<String?> zoneCache() => _channel.invokeMethod<String>('zoneCache');

  /// 근무 구역 목록 캐시를 바꾼다.
  Future<void> setZoneCache(String json) => _channel.invokeMethod<void>('setZoneCache', {'json': json});

  /// SOS를 연다(9단계). 되면 null, 안 되면 이유를 돌려준다. 위치는 네이티브가 따로 찾아 보낸다.
  Future<String?> openSos() => _channel.invokeMethod<String>('sosAction', {'open': true});

  /// 진행 중인 SOS를 작업자 취소로 닫는다(9단계). 관리자에게 '작업자가 취소함'이 간다.
  Future<String?> cancelSos() => _channel.invokeMethod<String>('sosAction', {'open': false});

  /// 수집 동의를 철회한다(14단계). 네이티브가 서버에 철회를 보내고, 받으면 이 폰의 생체 데이터를 지운다.
  /// 되면 null, 안 되면 작업자에게 보일 문구를 돌려준다(근무 중, 통신 실패 등). 서버 호출과 지우기를 기다리므로 몇 초 걸릴 수 있다.
  Future<String?> withdrawConsent() => _channel.invokeMethod<String>('withdrawConsent');

  /// 위치를 보내지 못한 마지막 SOS의 위치를 다시 찾아 보낸다(9단계). 되면 null, 안 되면 이유를 돌려준다.
  Future<String?> retrySosLocation() => _channel.invokeMethod<String>('retrySosLocation');

  /// SOS 위치 권한을 요청한다(9단계). 있으면 true다. 거부해도 SOS는 위치 없이 간다.
  Future<bool> requestLocationPermission() async =>
      await _channel.invokeMethod<bool>('requestLocationPermission') ?? false;

  /// [ms]만큼 [amplitude](1~255) 세기로 진동한다(SOS 버튼). 기기 '터치 진동' 설정과 상관없이 울린다.
  Future<void> vibrate({required int ms, required int amplitude}) =>
      _channel.invokeMethod<void>('vibrate', {'ms': ms, 'amplitude': amplitude});

  /// 디버그: 사유 [code]를 강제로 열거나 닫는다. 실패하면 이유를, 되면 null을 돌려준다.
  Future<String?> forceReason(String code, {required bool open}) =>
      _channel.invokeMethod<String>('forceReason', {'reason': code, 'open': open});

  /// 11단계 디버그: 생체 이상 후보를 만들어 10초 취소 흐름을 시작한다. 되면 null, 알릴 수 없으면(근무 밖·대기 중·
  /// 이미 열림·쿨다운) 이유를 돌려준다. [skipCooldown]이면 취소 뒤 3분 쿨다운을 넘긴다(반복 시험용).
  Future<String?> anomalyCandidate({bool skipCooldown = false}) =>
      _channel.invokeMethod<String>('anomalyCandidate', {'skipCooldown': skipCooldown});

  /// 11단계 디버그: 최근 생체 이상 알림(폰 내부 DB `local_alerts`) 10개, 새것부터. 시각은 epoch ms다.
  Future<List<Map<String, Object?>>> recentAnomalyAlerts() async {
    final rows = await _channel.invokeListMethod<Object?>('recentAnomalyAlerts') ?? const [];
    return [for (final row in rows) Map<String, Object?>.from(row as Map)];
  }

  /// 테스트 메시지를 1회 보내고 받은 쪽별 왕복 시간을 돌려준다.
  /// 10단계 워치 알림 시험. [remainMs]가 있으면 작업자 알림(남은 초·'오알림 취소'), 없으면
  /// 관리자 알림('확인')처럼 뜬다. 결과는 `alertId`, `sent`(전송 성공), `ackMs`(워치 ack까지 ms, 없으면 null).
  Future<Map<String, Object?>> watchAlertTest({int? remainMs}) async =>
      await _channel.invokeMapMethod<String, Object?>('watchAlertTest', {
        'remainMs': remainMs,
      }) ??
      const {};

  /// 워치 알림 시험의 최근 기록(보냄·ack·취소·닫기, 오래된 것부터).
  Future<List<String>> watchAlertEvents() async =>
      (await _channel.invokeListMethod<String>('watchAlertEvents')) ?? const [];

  Future<WatchTestResult> sendTest() async {
    final result = await _channel.invokeMapMethod<String, Object?>('sendTest');
    if (result == null) throw StateError('테스트 결과가 비어 있음');
    return WatchTestResult(
      seq: result['seq'] as int,
      trackingMs: (result['tracking'] as num?)?.toInt(),
      listenerMs: (result['listener'] as num?)?.toInt(),
    );
  }
}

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

  /// 저장한 위치(예: `Download/galaxy_watch_full_...csv`). 그날 데이터가 없으면 null이다.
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

/// 워치 통신 MethodChannel 래퍼. 화면은 이 클래스만 부르고, 실제 메시지 처리는 네이티브 `WatchLink`가 맡는다.
class WatchLink {
  WatchLink._();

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

  /// 배터리 최적화 제외를 요청한다. 이미 제외돼 있으면 창이 뜨지 않는다.
  Future<void> requestBatteryExemption() async {
    await _channel.invokeMethod<void>('requestBatteryExemption');
  }

  /// [userId] 계정의 수집 동의 여부와 등록 워치를 네이티브에 알린다. 둘 다 맞고, 네이티브 로그인 세션이 같은
  /// 작업자 계정일 때만 네이티브가 워치 데이터를 저장하고 ACK한다. [userId]가 null이면 지운다.
  Future<void> setWorkerSession({required int? userId, required bool consent, required String? watchNodeId}) async {
    await _channel.invokeMethod<void>(
      'setWorkerSession',
      {'userId': userId, 'consent': consent, 'watchNodeId': watchNodeId},
    );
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

  /// 테스트 메시지를 1회 보내고 받은 쪽별 왕복 시간을 돌려준다.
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

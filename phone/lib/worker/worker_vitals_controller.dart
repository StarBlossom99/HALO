import 'dart:async';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';

import '../common/watch/watch_link.dart';

/// 값 하나와 측정 시각, 유효 여부.
class VitalReading {
  const VitalReading({required this.value, required this.measuredAt, required this.valid});

  /// 측정값.
  final double value;

  /// 워치가 측정한 시각. 폰이 받은 시각이 아니다.
  final DateTime measuredAt;

  /// 상태 코드가 유효한지. 아니면 화면에 값 대신 '신호 약함'을 보여 준다.
  final bool valid;
}

/// 네이티브 `WatchVitals`가 보낸 신호별 최신값 묶음. 저장하지 않고 메모리에만 둔다.
class WorkerVitals {
  const WorkerVitals({
    this.hr,
    this.temperature,
    this.eda,
    this.edaSupported,
    this.batteryPercent,
    this.charging,
    this.worn,
    this.lastReceivedAt,
  });

  /// 네이티브가 보낸 Map을 읽는다. 키는 `WatchVitals.kt`의 `snapshot`과 같아야 한다.
  factory WorkerVitals.fromMap(Map<Object?, Object?> map) {
    return WorkerVitals(
      hr: _reading(map, 'hr'),
      temperature: _reading(map, 'temperature'),
      eda: _reading(map, 'eda'),
      edaSupported: map['edaSupported'] as bool?,
      batteryPercent: (map['battery'] as num?)?.toInt(),
      charging: map['charging'] as bool?,
      worn: map['worn'] as bool?,
      lastReceivedAt: _time(map['lastReceivedAt']),
    );
  }

  /// 신호 [name]의 값·시각·유효 여부를 읽는다. 시각이 없으면 아직 받지 못한 것이다.
  /// 유효한 값을 한 번도 받지 못했으면 값이 없고 무효 표본으로 읽는다.
  static VitalReading? _reading(Map<Object?, Object?> map, String name) {
    final measuredAt = _time(map['${name}At']);
    if (measuredAt == null) return null;
    return VitalReading(
      value: (map[name] as num?)?.toDouble() ?? 0,
      measuredAt: measuredAt,
      valid: map['${name}Valid'] as bool? ?? false,
    );
  }

  /// epoch 밀리초를 시각으로 바꾼다.
  static DateTime? _time(Object? value) {
    final ms = (value as num?)?.toInt();
    return ms == null ? null : DateTime.fromMillisecondsSinceEpoch(ms);
  }

  /// 워치 심박(`hr_device`).
  final VitalReading? hr;

  /// 피부 온도.
  final VitalReading? temperature;

  /// 피부 전도도.
  final VitalReading? eda;

  /// 워치의 EDA 지원 여부. 아직 모르거나 예전 워치 앱이면 null이다.
  final bool? edaSupported;

  /// 워치 배터리(%).
  final int? batteryPercent;

  /// 워치가 충전 중인지.
  final bool? charging;

  /// 워치를 착용했는지.
  final bool? worn;

  /// 워치에서 마지막으로 무언가를 받은 시각.
  final DateTime? lastReceivedAt;
}

/// 작업자 화면의 생체 신호 상태. 수신은 네이티브 서비스가 하고, 여기서는 최신값만 받아 화면에 알린다.
class WorkerVitalsController extends ChangeNotifier {
  WorkerVitalsController._();

  /// 앱 전체에서 하나만 쓰는 인스턴스.
  static final WorkerVitalsController instance = WorkerVitalsController._();

  /// 네이티브와 연결하는 채널. 이름은 `MainActivity.kt`와 같아야 한다.
  static const EventChannel _channel = EventChannel('com.safeshift.app/watch/vitals');

  StreamSubscription<Object?>? _subscription;

  WorkerVitals _vitals = const WorkerVitals();
  bool _permissionMissing = false;

  /// 신호별 최신값.
  WorkerVitals get vitals => _vitals;

  /// 권한이 없어 수신 서비스를 켜지 못했는지.
  bool get permissionMissing => _permissionMissing;

  /// 권한을 받고 수신 서비스를 켠 뒤 최신값을 듣기 시작한다. 작업자 화면에서만 부른다.
  Future<void> start() async {
    _subscription ??= _channel.receiveBroadcastStream().listen(
      (event) => apply(event as Map<Object?, Object?>),
      onError: (Object e) => debugPrint('생체 신호 채널 오류: $e'),
    );
    try {
      final link = WatchLink.instance;
      final started = await link.requestPermissions() && await link.startVitalsService();
      _permissionMissing = !started;
      notifyListeners();
      if (started) await link.requestBatteryExemption();
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트에서는 수신 없이 화면만 그린다.
    }
  }

  /// 네이티브가 보낸 최신값을 반영하고 화면에 알린다.
  @visibleForTesting
  void apply(Map<Object?, Object?> event) {
    _vitals = WorkerVitals.fromMap(event);
    notifyListeners();
  }
}

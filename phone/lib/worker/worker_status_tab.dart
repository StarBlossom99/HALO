import 'package:flutter/material.dart';

import 'setup/watch_register_screen.dart';
import 'worker_vitals_controller.dart';

/// '워치 다시 등록' 화면을 열고, 마치면 연결된 워치를 다시 확인해 경고를 고친다. 계정 메뉴와 경고 버튼에서 쓴다.
Future<void> openWatchReRegister(BuildContext context) async {
  await Navigator.of(context).push(MaterialPageRoute(builder: (_) => const WatchRegisterScreen(reRegister: true)));
  await WorkerVitalsController.instance.checkWatch();
}

/// 측정값이 없을 때 카드에 보여 주는 표시.
const String noValueText = '-';

/// 워치에서 이 시간 동안 아무것도 받지 못하면 끊긴 것으로 표시한다. 5단계 계획대로 20초다(2026-11-09 결정).
/// 측정 휴식 15초에 화면 꺼짐 묶음 지연이 겹치면 잠깐 끊김이 뜰 수 있다. 알림용 60초 유예는 6단계에서 따로 둔다.
const Duration disconnectedAfter = Duration(seconds: 20);

/// 카드 하나에 보여 줄 내용.
class VitalCardText {
  const VitalCardText({required this.value, this.unit, this.detail = '', this.warning = false});

  /// 큰 글씨 값.
  final String value;

  /// 값 옆의 단위.
  final String? unit;

  /// 값 아래의 설명.
  final String detail;

  /// 설명을 경고 색으로 보여 줄지.
  final bool warning;
}

/// 시각을 HH:mm:ss로 적는다.
String _clock(DateTime time) {
  String twoDigits(int number) => number.toString().padLeft(2, '0');
  return '${twoDigits(time.hour)}:${twoDigits(time.minute)}:${twoDigits(time.second)}';
}

/// [vitals]가 [now] 기준으로 끊긴 상태면 그 사유를, 아니면 null을 돌려준다.
String? problemOf(WorkerVitals vitals, DateTime now) {
  final received = vitals.lastReceivedAt;
  if (received == null) return '수신 대기 중';
  if (now.difference(received) > disconnectedAfter) return '연결 끊김';
  if (vitals.worn == false) return '미착용';
  return null;
}

/// 신호 하나의 카드 내용을 정한다. 값이 무효면 값 대신 '신호 약함'을 보여 준다.
VitalCardText readingCard(VitalReading? reading, {required String unit, required int decimals, String? problem}) {
  if (problem != null) return VitalCardText(value: noValueText, detail: problem, warning: true);
  if (reading == null) return const VitalCardText(value: noValueText, detail: '측정 전');
  if (!reading.valid) return const VitalCardText(value: noValueText, detail: '신호 약함', warning: true);
  return VitalCardText(
    value: reading.value.toStringAsFixed(decimals),
    unit: unit,
    detail: '측정 ${_clock(reading.measuredAt)}',
  );
}

/// SpO2 카드 문구. 성공한 값이 없으면 '휴식 때 측정', 있으면 마지막 성공 값과 측정 시각이다.
/// 신호 약함 판단을 하지 않는다(실시간 신호가 아님).
VitalCardText spo2Card(VitalReading? reading) {
  if (reading == null) return const VitalCardText(value: noValueText, detail: '휴식 때 측정');
  return VitalCardText(
    value: reading.value.toStringAsFixed(0),
    unit: '%',
    detail: '마지막 측정 ${_clock(reading.measuredAt)}',
  );
}


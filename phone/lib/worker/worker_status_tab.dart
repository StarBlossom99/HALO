import 'dart:async';

import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import '../common/watch/watch_link.dart';
import 'setup/watch_register_screen.dart';
import 'sos_screen.dart';
import 'work_card.dart';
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

/// 작업자 '내 상태' 탭. 근무 카드(6단계), '내 몸의 신호' 카드, 워치 상태가 있다.
class WorkerStatusTab extends StatefulWidget {
  const WorkerStatusTab({super.key});

  @override
  State<WorkerStatusTab> createState() => _WorkerStatusTabState();
}

class _WorkerStatusTabState extends State<WorkerStatusTab> {
  // 값이 오지 않아도 "몇 초 전 수신"과 끊김 표시가 바뀌도록 주기적으로 다시 그린다.
  late final Timer _ticker;

  @override
  void initState() {
    super.initState();
    _ticker = Timer.periodic(const Duration(seconds: 1), (_) => setState(() {}));
  }

  @override
  void dispose() {
    _ticker.cancel();
    super.dispose();
  }

  /// 제목 오른쪽의 마지막 수신 표시.
  String _lastReceivedText(WorkerVitals vitals, DateTime now) {
    final received = vitals.lastReceivedAt;
    if (received == null) return '수신 대기 중';
    final elapsed = now.difference(received);
    if (elapsed > disconnectedAfter) return '수신 끊김';
    return '${elapsed.inSeconds}초 전 수신';
  }

  /// 워치 연결, 배터리, 착용 상태 한 줄.
  String _watchText(WorkerVitals vitals, DateTime now) {
    final received = vitals.lastReceivedAt;
    final connection = received == null
        ? '연결 확인 중'
        : (now.difference(received) > disconnectedAfter ? '연결 끊김' : '연결됨');
    final battery = vitals.batteryPercent == null ? '확인 중' : '${vitals.batteryPercent}%';
    final charging = vitals.charging == true ? ' 충전 중' : '';
    final worn = switch (vitals.worn) {
      true => '착용',
      false => '미착용',
      null => '확인 중',
    };
    return '워치 $connection · 배터리 $battery$charging · $worn';
  }

  /// 등록하지 않은 워치가 연결돼 있을 때 보여 주는 경고와 '워치 다시 등록' 버튼.
  Widget _unregisteredWarning(ConnectedWatch watch) {
    return Container(
      margin: const EdgeInsets.only(bottom: 16),
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(color: AppColors.errorContainer, borderRadius: BorderRadius.circular(12)),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            '등록되지 않은 워치(${watch.name})가 연결되어 있습니다. 이 워치의 데이터는 받지 않습니다.',
            style: AppTextStyles.bodyMd.copyWith(color: AppColors.onErrorContainer),
          ),
          const SizedBox(height: 8),
          TextButton(onPressed: () => openWatchReRegister(context), child: const Text('이 워치로 다시 등록')),
        ],
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final controller = WorkerVitalsController.instance;
    return ListenableBuilder(
      listenable: controller,
      builder: (context, _) {
        final vitals = controller.vitals;
        final now = DateTime.now();
        final problem = problemOf(vitals, now);
        return ListView(
          // 아래 가운데 SOS 버튼(9단계)이 마지막 줄을 가리지 않게 아래를 더 띄운다.
          padding: const EdgeInsets.fromLTRB(16, 16, 16, sosButtonClearance),
          children: [
            if (controller.unregisteredWatch case final watch?) _unregisteredWarning(watch),
            // 근무 단계·상태와 근무·휴게 버튼(6단계).
            const WorkCard(),
            if (controller.permissionMissing)
              Padding(
                padding: const EdgeInsets.only(bottom: 16),
                child: FilledButton(
                  onPressed: controller.start,
                  child: const Text('워치 수신에 필요한 권한 허용하기'),
                ),
              ),
            // 11단계: 워치가 생체 이상 알림을 못 띄울 때 폰에서 10초 안에 취소하려면 전체 화면 알림 권한이 있어야 한다.
            if (controller.fullScreenMissing)
              Padding(
                padding: const EdgeInsets.only(bottom: 16),
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    const Text(
                      '워치 연결이 끊겼을 때 폰 화면에서 오알림을 취소하려면 전체 화면 알림을 허용해 주세요.',
                      style: AppTextStyles.bodyMd,
                    ),
                    const SizedBox(height: 8),
                    FilledButton(
                      onPressed: WatchLink.instance.openFullScreenAlertSettings,
                      child: const Text('전체 화면 알림 허용하기'),
                    ),
                  ],
                ),
              ),
            Row(
              mainAxisAlignment: MainAxisAlignment.spaceBetween,
              children: [
                const Text('내 몸의 신호', style: AppTextStyles.headlineSm),
                Text(_lastReceivedText(vitals, now), style: AppTextStyles.bodyMd),
              ],
            ),
            const SizedBox(height: 12),
            GridView.count(
              crossAxisCount: 2,
              shrinkWrap: true,
              physics: const NeverScrollableScrollPhysics(),
              mainAxisSpacing: 12,
              crossAxisSpacing: 12,
              childAspectRatio: 1.25,
              children: [
                _VitalCard(
                  title: 'HR 심박수',
                  text: readingCard(vitals.hr, unit: 'bpm', decimals: 0, problem: problem),
                ),
                _VitalCard(
                  title: '피부 온도',
                  text: readingCard(vitals.temperature, unit: '°C', decimals: 1, problem: problem),
                ),
                // EDA 카드 자리(2026-11-09 EDA 제외). 박동마다 바뀌는 마지막 유효 간격을 그대로 보여 준다.
                _VitalCard(
                  title: 'IBI 박동 간격',
                  text: readingCard(vitals.ibi, unit: 'ms', decimals: 0, problem: problem),
                ),
                // SpO2는 휴식마다 한 번 재는 값이라 실시간이 아니다. 마지막 성공 값과 그 시각을 보여 준다(10단계).
                _VitalCard(
                  title: 'SpO₂ 산소포화도',
                  text: spo2Card(vitals.spo2),
                ),
              ],
            ),
            const SizedBox(height: 12),
            Text(_watchText(vitals, now), style: AppTextStyles.bodyMd),
          ],
        );
      },
    );
  }
}

/// '내 몸의 신호' 카드 하나.
class _VitalCard extends StatelessWidget {
  const _VitalCard({required this.title, required this.text});

  final String title;
  final VitalCardText text;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(color: AppColors.surfaceContainer, borderRadius: BorderRadius.circular(16)),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(title, style: AppTextStyles.bodyMd),
          const Spacer(),
          Text.rich(
            TextSpan(
              text: text.value,
              style: AppTextStyles.headlineLg,
              children: [
                if (text.unit != null) TextSpan(text: ' ${text.unit}', style: AppTextStyles.bodyMd),
              ],
            ),
          ),
          const SizedBox(height: 4),
          Text(
            text.detail,
            style: AppTextStyles.bodyMd.copyWith(color: text.warning ? AppColors.secondary : null),
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
          ),
        ],
      ),
    );
  }
}

import 'dart:async';

import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import 'worker_vitals_controller.dart';

/// 측정값이 없을 때 카드에 보여 주는 표시.
const String noValueText = '-';

/// 워치에서 이 시간 동안 아무것도 받지 못하면 끊긴 것으로 표시한다. 측정 휴식 15초와 겹치지 않게 잡았다.
const Duration disconnectedAfter = Duration(seconds: 60);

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

/// EDA 카드 내용을 정한다. 미지원 기기는 측정할 수 없으므로 연결 상태와 상관없이 '-'만 보여 준다.
VitalCardText edaCard(WorkerVitals vitals, String? problem) {
  if (vitals.edaSupported == false) return const VitalCardText(value: noValueText);
  if (vitals.edaSupported == null && vitals.eda == null && problem == null) {
    return const VitalCardText(value: noValueText, detail: '확인 중');
  }
  return readingCard(vitals.eda, unit: 'µS', decimals: 2, problem: problem);
}

/// 작업자 '내 상태' 탭. 3단계에서는 '내 몸의 신호' 카드와 워치 상태만 있다.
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

  /// 워치 배터리와 착용 상태 한 줄.
  String _watchText(WorkerVitals vitals) {
    final battery = vitals.batteryPercent == null ? '확인 중' : '${vitals.batteryPercent}%';
    final charging = vitals.charging == true ? ' 충전 중' : '';
    final worn = switch (vitals.worn) {
      true => '착용',
      false => '미착용',
      null => '확인 중',
    };
    return '워치 배터리 $battery$charging · $worn';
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
          padding: const EdgeInsets.all(16),
          children: [
            if (controller.permissionMissing)
              Padding(
                padding: const EdgeInsets.only(bottom: 16),
                child: FilledButton(
                  onPressed: controller.start,
                  child: const Text('워치 수신에 필요한 권한 허용하기'),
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
                _VitalCard(title: 'EDA 피부전도도', text: edaCard(vitals, problem)),
                // SpO2는 10단계에서 측정을 넣기 전까지 표시만 해 둔다.
                const _VitalCard(
                  title: 'SpO₂ 산소포화도',
                  text: VitalCardText(value: noValueText, detail: '측정 안 함'),
                ),
              ],
            ),
            const SizedBox(height: 12),
            Text(_watchText(vitals), style: AppTextStyles.bodyMd),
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

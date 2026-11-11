import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import 'alert_detail_screen.dart';
import 'manager_api.dart';
import 'manager_controller.dart';
import 'manager_widgets.dart';

/// 관리자 '현장 현황' 탭(7단계). 요약 숫자 4칸, 우선 확인할 알림, 근무 단계별 인원을 보인다.
/// 숫자는 지금 보는 구역 기준이고, 알림 수는 구역과 상관없이 센다.
class DashboardTab extends StatelessWidget {
  const DashboardTab({super.key, required this.onOpenAlerts, required this.onOpenWorkers});

  /// '위험 알림' 탭으로 옮긴다.
  final VoidCallback onOpenAlerts;

  /// '작업자' 탭으로 옮긴다.
  final VoidCallback onOpenWorkers;

  @override
  Widget build(BuildContext context) {
    final controller = ManagerController.instance;
    return Column(
      children: [
        const ZoneScopeBar(),
        Expanded(
          child: ListenableBuilder(
            listenable: controller,
            builder: (context, _) {
              final summary = controller.dashboard;
              return RefreshIndicator(
                onRefresh: controller.refresh,
                child: ListView(
                  padding: const EdgeInsets.all(16),
                  children: [
                    if (controller.error != null) ...[ErrorBanner(controller.error!), const SizedBox(height: 12)],
                    if (summary == null)
                      const EmptyNote('불러오는 중...')
                    else ...[
                      Text('${hm(summary.serverTime.toLocal())} 기준', style: AppTextStyles.labelSm),
                      const SizedBox(height: 8),
                      _KpiGrid(summary: summary, onOpenAlerts: onOpenAlerts, onOpenWorkers: onOpenWorkers),
                      const SizedBox(height: 12),
                      _PriorityAlerts(alerts: controller.priorityAlerts, onOpenAlerts: onOpenAlerts),
                      _PhaseCounts(summary: summary),
                    ],
                  ],
                ),
              );
            },
          ),
        ),
      ],
    );
  }
}

/// 요약 숫자 4칸: 근무 중, 경고, 기기 확인 필요, 확인 필요 알림.
class _KpiGrid extends StatelessWidget {
  const _KpiGrid({required this.summary, required this.onOpenAlerts, required this.onOpenWorkers});

  final DashboardSummary summary;
  final VoidCallback onOpenAlerts;
  final VoidCallback onOpenWorkers;

  @override
  Widget build(BuildContext context) {
    // 기기 사유 내역. 0인 사유는 뺀다.
    final device = [
      if (summary.watchDisconnected > 0) '연결 끊김 ${summary.watchDisconnected}',
      if (summary.offWrist > 0) '미착용 ${summary.offWrist}',
      if (summary.lowBattery > 0) '배터리 ${summary.lowBattery}',
    ].join(' · ');
    return GridView.count(
      crossAxisCount: 2,
      shrinkWrap: true,
      physics: const NeverScrollableScrollPhysics(),
      mainAxisSpacing: 12,
      crossAxisSpacing: 12,
      childAspectRatio: 1.5,
      children: [
        _Kpi(
          label: '근무 중',
          value: summary.onDuty,
          detail: '휴게 ${summary.phaseCounts[Phase.onBreak] ?? 0} 포함 · 전체 ${summary.totalWorkers}명',
          onTap: onOpenWorkers,
        ),
        _Kpi(
          label: '경고',
          value: summary.warning,
          detail: '정상 ${summary.normal}명',
          highlight: summary.warning > 0,
          onTap: onOpenWorkers,
        ),
        _Kpi(
          label: '기기 확인 필요',
          value: summary.deviceIssue,
          detail: device.isEmpty ? '없음' : device,
          highlight: summary.deviceIssue > 0,
          onTap: onOpenWorkers,
        ),
        _Kpi(
          label: '확인 필요 알림',
          value: summary.openAlerts,
          detail: '대응 중 ${summary.acknowledgedAlerts}건 · 전체 구역',
          unit: '건',
          highlight: summary.openAlerts > 0,
          onTap: onOpenAlerts,
        ),
      ],
    );
  }
}

/// 숫자 한 칸.
class _Kpi extends StatelessWidget {
  const _Kpi({
    required this.label,
    required this.value,
    required this.detail,
    required this.onTap,
    this.unit = '명',
    this.highlight = false,
  });

  final String label;
  final int value;
  final String detail;
  final String unit;

  /// 0이 아닐 때 눈에 띄게 할지.
  final bool highlight;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return Material(
      color: highlight ? AppColors.errorContainer : AppColors.surfaceContainer,
      borderRadius: BorderRadius.circular(16),
      child: InkWell(
        borderRadius: BorderRadius.circular(16),
        onTap: onTap,
        child: Padding(
          padding: const EdgeInsets.all(12),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              Text(label, style: AppTextStyles.bodyMd),
              Text.rich(
                TextSpan(children: [
                  TextSpan(text: '$value', style: AppTextStyles.headlineMd),
                  TextSpan(text: unit, style: AppTextStyles.bodyMd),
                ]),
              ),
              Text(detail, style: AppTextStyles.labelSm, maxLines: 1, overflow: TextOverflow.ellipsis),
            ],
          ),
        ),
      ),
    );
  }
}

/// 확인 필요 알림 최신 몇 건. 누르면 알림 상세로 간다.
class _PriorityAlerts extends StatelessWidget {
  const _PriorityAlerts({required this.alerts, required this.onOpenAlerts});

  final List<AlertItem> alerts;
  final VoidCallback onOpenAlerts;

  @override
  Widget build(BuildContext context) {
    return SectionCard(
      title: '우선 확인할 알림',
      trailing: TextButton(onPressed: onOpenAlerts, child: const Text('전체 보기')),
      child: alerts.isEmpty
          ? Text('확인할 알림이 없습니다', style: AppTextStyles.bodyMd.copyWith(color: AppColors.onSurfaceVariant))
          : Column(
              children: [
                for (final alert in alerts)
                  ListTile(
                    contentPadding: EdgeInsets.zero,
                    leading: Icon(
                      alert.urgent ? Icons.sos : Icons.warning_amber_rounded,
                      color: alert.urgent ? AppColors.error : AppColors.secondary,
                    ),
                    title: Text('${alert.workerName} · ${alert.message}'),
                    subtitle: Text('${dayHm(alert.receivedAt)} 수신'),
                    trailing: alertStatePill(alert.state),
                    onTap: () => openAlertDetail(context, alert),
                  ),
              ],
            ),
    );
  }
}

/// 근무 단계별 인원(근무 전·근무 중·휴게·근무 종료).
class _PhaseCounts extends StatelessWidget {
  const _PhaseCounts({required this.summary});

  final DashboardSummary summary;

  @override
  Widget build(BuildContext context) {
    final total = summary.totalWorkers == 0 ? 1 : summary.totalWorkers;
    return SectionCard(
      title: '근무 단계별 인원',
      trailing: Text('${summary.totalWorkers}명', style: AppTextStyles.bodyMd),
      child: Column(
        children: [
          for (final phase in Phase.values)
            Padding(
              padding: const EdgeInsets.symmetric(vertical: 4),
              child: Row(
                children: [
                  SizedBox(width: 72, child: Text(phase.label, style: AppTextStyles.bodyMd)),
                  Expanded(
                    child: ClipRRect(
                      borderRadius: BorderRadius.circular(4),
                      child: LinearProgressIndicator(
                        value: (summary.phaseCounts[phase] ?? 0) / total,
                        minHeight: 8,
                        backgroundColor: AppColors.surfaceContainerHighest,
                        color: phase.isOnDuty ? AppColors.primary : AppColors.outline,
                      ),
                    ),
                  ),
                  SizedBox(
                    width: 40,
                    child: Text('${summary.phaseCounts[phase] ?? 0}명',
                        textAlign: TextAlign.end, style: AppTextStyles.bodyMd),
                  ),
                ],
              ),
            ),
          if (ManagerController.instance.scopeZoneId != null)
            Padding(
              padding: const EdgeInsets.only(top: 8),
              child: Text('구역을 고르면 그 구역에서 근무 중인 작업자만 셉니다. 근무 전·종료 인원은 전체 구역에서 보세요.',
                  style: AppTextStyles.labelSm),
            ),
        ],
      ),
    );
  }
}

import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import 'alert_detail_screen.dart';
import 'manager_api.dart';
import 'manager_controller.dart';
import 'manager_widgets.dart';

/// 관리자 '현장 현황' 탭(7단계). 근무 현황(출근/전체, 근무 중, 휴게 중, 확인 필요), 우선 확인할 알림, 근무 단계별 인원을 보인다.
/// 숫자는 지금 보는 구역 기준이다. 우선 확인할 알림 목록은 구역과 상관없이 보인다.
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

/// 근무 현황(시안 v6, 2026-11-11 팀 결정): 머리에 '출근 N명 / 전체 M명', 아래에 근무 중·휴게 중·확인 필요 3칸.
/// 출근은 근무 중과 휴게 중을 더한 수다. 확인 필요는 확인 전 알림이 있는 작업자 수(중복 제외)이고 지금 보는 구역 안에서 센다.
class _KpiGrid extends StatelessWidget {
  const _KpiGrid({required this.summary, required this.onOpenAlerts, required this.onOpenWorkers});

  final DashboardSummary summary;
  final VoidCallback onOpenAlerts;
  final VoidCallback onOpenWorkers;

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          mainAxisAlignment: MainAxisAlignment.spaceBetween,
          children: [
            const Text('근무 현황', style: AppTextStyles.headlineSm),
            Text('출근 ${summary.onDuty}명 / 전체 ${summary.totalWorkers}명', style: AppTextStyles.bodyMd),
          ],
        ),
        const SizedBox(height: 8),
        GridView.count(
          crossAxisCount: 3,
          shrinkWrap: true,
          physics: const NeverScrollableScrollPhysics(),
          mainAxisSpacing: 12,
          crossAxisSpacing: 12,
          childAspectRatio: 1.1,
          children: [
            _Kpi(label: '근무 중', value: summary.phaseCounts[Phase.working] ?? 0, onTap: onOpenWorkers),
            _Kpi(label: '휴게 중', value: summary.phaseCounts[Phase.onBreak] ?? 0, onTap: onOpenWorkers),
            _Kpi(
              label: '확인 필요',
              value: summary.reviewNeededWorkers,
              highlight: summary.reviewNeededWorkers > 0,
              onTap: onOpenAlerts,
            ),
          ],
        ),
        // '확인 필요'는 지금 보는 구역의 작업자 수인데, 누르면 열리는 알림 목록은 모든 구역이라 숫자가 달라 보일 수 있다.
        // 그 차이를 적어 둔다(PR #56 리뷰). 목록을 구역으로 거르려면 알림 API에 구역 조건이 필요하다.
        const SizedBox(height: 6),
        Text(
          '확인 필요: 지금 보는 구역에서 확인 전 알림이 있는 작업자 수 · 알림 목록은 모든 구역 (확인 전 ${summary.openAlerts}건)',
          style: AppTextStyles.labelSm,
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
    required this.onTap,
    this.highlight = false,
  });

  final String label;
  final int value;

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
                  const TextSpan(text: '명', style: AppTextStyles.bodyMd),
                ]),
              ),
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

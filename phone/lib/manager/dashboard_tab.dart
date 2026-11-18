import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import 'manager_api.dart';
import 'manager_controller.dart';
import 'manager_widgets.dart';

/// 관리자 '현황' 탭(7단계, 2026-11-17 시안 v8 mDash). 구역 칩, 확인이 필요한 작업자 큰 카드, 근무 현황 4칸, 우선 확인할 알림.
/// 숫자는 지금 보는 구역 기준이다. 우선 확인할 알림 목록은 구역과 상관없이 보인다(알림은 모든 관리자가 받음).
class DashboardTab extends StatelessWidget {
  const DashboardTab({super.key, required this.onOpenAlerts, required this.onOpenWorkers});

  /// '알림' 탭으로 옮긴다.
  final VoidCallback onOpenAlerts;

  /// '작업자' 탭으로 옮긴다.
  final VoidCallback onOpenWorkers;

  @override
  Widget build(BuildContext context) {
    final controller = ManagerController.instance;
    return ListenableBuilder(
      listenable: controller,
      builder: (context, _) {
        final summary = controller.dashboard;
        return Column(
          children: [
            SsHeader(
              title: '현장 현황',
              right: summary == null
                  ? null
                  : Text('${hm(summary.serverTime.toLocal())} 기준', style: TextStyle(fontSize: 13, color: AppColors.sub)),
            ),
            Expanded(
              child: RefreshIndicator(
                onRefresh: controller.refresh,
                child: ListView(
                  physics: const AlwaysScrollableScrollPhysics(),
                  padding: const EdgeInsets.fromLTRB(ssPad, 0, ssPad, 24),
                  children: [
                    const ZoneChips(),
                    if (controller.error != null) ErrorBanner(controller.error!),
                    if (summary == null)
                      const Padding(padding: EdgeInsets.all(40), child: Center(child: CircularProgressIndicator()))
                    else ...[
                      _NeedHero(summary: summary, onTap: onOpenAlerts),
                      _DutyCard(summary: summary, onTap: onOpenWorkers),
                      SsSection(
                        '우선 확인할 알림',
                        trailing: GestureDetector(
                          onTap: onOpenAlerts,
                          child: Text('전체 보기',
                              style: TextStyle(fontSize: 13, fontWeight: FontWeight.w700, color: AppColors.brand)),
                        ),
                      ),
                      SsList(children: [
                        if (controller.priorityAlerts.isEmpty)
                          const SsEmpty(icon: Icons.verified_user_outlined, text: '확인할 알림이 없어요')
                        else
                          for (final alert in _sorted(controller.priorityAlerts)) AlertRow(alert: alert),
                      ]),
                    ],
                  ],
                ),
              ),
            ),
          ],
        );
      },
    );
  }

  /// SOS를 먼저, 그다음 최신순(시안 pri).
  static List<AlertItem> _sorted(List<AlertItem> alerts) => [...alerts]
    ..sort((a, b) {
      if (a.urgent != b.urgent) return a.urgent ? -1 : 1;
      return b.receivedAt.compareTo(a.receivedAt);
    });
}

/// 확인이 필요한 작업자 큰 카드(시안 .mhero). SOS가 있으면 빨강, 확인할 작업자가 있으면 주황, 없으면 초록.
class _NeedHero extends StatelessWidget {
  const _NeedHero({required this.summary, required this.onTap});

  final DashboardSummary summary;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final controller = ManagerController.instance;
    final open = controller.priorityAlerts.where((a) => !a.state.isClosed).toList();
    final sos = open.any((a) => a.urgent);
    final need = summary.reviewNeededWorkers;
    // 지금 보는 구역의 작업자 중 확인 전 알림이 있는 사람 이름.
    final inScope = {for (final w in controller.workers) w.userId};
    final names = {
      for (final a in open)
        if (a.state == AlertState.open && inScope.contains(a.userId)) a.workerName,
    }.toList();
    final color = sos ? AppColors.sos : (need > 0 ? AppColors.warn : AppColors.ok);
    return Container(
      margin: const EdgeInsets.only(bottom: 12),
      child: Material(
        color: color,
        borderRadius: BorderRadius.circular(26),
        child: InkWell(
          borderRadius: BorderRadius.circular(26),
          onTap: onTap,
          child: Padding(
            padding: const EdgeInsets.all(22),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(sos ? 'SOS 요청이 있어요' : '확인이 필요한 작업자',
                    style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: AppColors.onStrong)),
                const SizedBox(height: 2),
                Text('$need명',
                    style: TextStyle(
                        fontSize: 40, fontWeight: FontWeight.w800, letterSpacing: -1.2, color: AppColors.onStrong)),
                const SizedBox(height: 4),
                Text(
                  need > 0
                      ? '${names.isEmpty ? '확인 전 알림 ${summary.openAlerts}건' : names.join(', ')} · 눌러서 알림 보기'
                      : '지금 보는 구역은 모두 괜찮아요',
                  style: TextStyle(fontSize: 14, fontWeight: FontWeight.w500, color: AppColors.onStrong),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// 근무 현황 카드(시안 '출근 N명 / 전체 M명'과 근무 전·작업 중·휴식 중·종료 4칸).
class _DutyCard extends StatelessWidget {
  const _DutyCard({required this.summary, required this.onTap});

  final DashboardSummary summary;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final controller = ManagerController.instance;
    final zoneId = controller.scopeZoneId;
    int count(Phase phase) => summary.phaseCounts[phase] ?? 0;
    return SsCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SsCardTitle(
            '근무 현황',
            trailing: Text('출근 ${summary.onDuty}명 / 전체 ${summary.totalWorkers}명',
                style: TextStyle(fontSize: 13, color: AppColors.sub)),
          ),
          const SizedBox(height: 14),
          Row(
            children: [
              for (final (i, (phase, label)) in [
                (Phase.beforeWork, '근무 전'),
                (Phase.working, '작업 중'),
                (Phase.onBreak, '휴식 중'),
                (Phase.offWork, '종료'),
              ].indexed) ...[
                if (i > 0) const SizedBox(width: 8),
                Expanded(child: SsStat(value: '${count(phase)}', label: label, onTap: onTap)),
              ],
            ],
          ),
          const SizedBox(height: 12),
          Text(
            '${zoneId == null ? '모든 구역 기준이에요.' : '${controller.zoneName(zoneId) ?? '구역 $zoneId'} 기준이에요(그 구역에서 근무 중인 작업자).'} '
            '알림 목록은 구역과 상관없이 모두 보여요.',
            style: TextStyle(fontSize: 12, height: 1.5, color: AppColors.sub),
          ),
        ],
      ),
    );
  }
}

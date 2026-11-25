import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import 'manager_api.dart';
import 'manager_controller.dart';
import 'manager_widgets.dart';
import 'worker_detail_screen.dart';

/// 관리자 '작업자' 탭(7단계, 2026-11-17 시안 v8 mWorkers). 이름 검색, 거르기 칩(전체·경고·근무 중·기기 확인), 구역 칩,
/// 작업자 줄(이름·나이, 근무 단계·구역·워치, 상태 알약). 지금 보는 구역의 작업자를 경고 먼저 보인다.
/// 구역을 고르면 그 구역에서 근무 중인 작업자만 보인다(근무 중이 아닌 작업자는 '전체 구역'에서만 보임).
class WorkersTab extends StatefulWidget {
  const WorkersTab({super.key});

  @override
  State<WorkersTab> createState() => _WorkersTabState();
}

/// 작업자 목록 거르기.
enum _WorkerFilter {
  all('전체'),
  warning('경고'),
  onDuty('근무 중'),
  device('기기 확인');

  const _WorkerFilter(this.label);

  final String label;

  bool matches(WorkerSummary worker) => switch (this) {
        all => true,
        warning => worker.warning,
        onDuty => worker.phase.isOnDuty,
        device => worker.phase.isOnDuty && (worker.reasons.any((r) => r.isDevice) || worker.silentSince != null),
      };
}

class _WorkersTabState extends State<WorkersTab> {
  _WorkerFilter _filter = _WorkerFilter.all;
  String _query = '';

  @override
  Widget build(BuildContext context) {
    final controller = ManagerController.instance;
    return Column(
      children: [
        const SsHeader(title: '작업자'),
        Expanded(
          child: ListenableBuilder(
            listenable: controller,
            builder: (context, _) {
              final q = _query.trim().toLowerCase();
              final workers = controller.workers
                  .where(_filter.matches)
                  .where((w) => q.isEmpty || w.name.toLowerCase().contains(q))
                  .toList();
              return RefreshIndicator(
                onRefresh: controller.refresh,
                child: ListView(
                  physics: const AlwaysScrollableScrollPhysics(),
                  padding: const EdgeInsets.fromLTRB(ssPad, 0, ssPad, 24),
                  children: [
                    // 시안 .worker-search: 이름으로 거른다(폰 안에서만, 서버에 묻지 않음).
                    Padding(
                      padding: const EdgeInsets.only(bottom: 12),
                      child: TextField(
                        onChanged: (v) => setState(() => _query = v),
                        style: const TextStyle(fontSize: 14),
                        decoration: InputDecoration(
                          hintText: '작업자 이름 검색',
                          prefixIcon: Icon(Icons.search, size: 20, color: AppColors.faint),
                          contentPadding: EdgeInsets.symmetric(vertical: 12),
                        ),
                      ),
                    ),
                    SsChips<_WorkerFilter>(
                      items: _WorkerFilter.values,
                      selected: _filter,
                      label: (f) => f.label,
                      onSelect: (f) => setState(() => _filter = f),
                    ),
                    const ZoneChips(),
                    if (controller.error != null) ErrorBanner(controller.error!),
                    SsList(children: [
                      if (workers.isEmpty)
                        controller.dashboard == null
                            ? const Padding(padding: EdgeInsets.all(40), child: Center(child: CircularProgressIndicator()))
                            : const SsEmpty(icon: Icons.groups_outlined, text: '해당하는 작업자가 없어요')
                      else
                        for (final worker in workers) _WorkerRow(worker: worker),
                    ]),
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

/// 작업자 한 줄(시안 aligned-worker): 이름·나이, '근무 단계 · 구역 · 워치 연결 배터리', 상태 알약.
class _WorkerRow extends StatelessWidget {
  const _WorkerRow({required this.worker});

  final WorkerSummary worker;

  @override
  Widget build(BuildContext context) {
    // 사유가 있으면 사유를, 없으면 근무 단계·구역·워치를 보인다. 워치는 근무 중에만 값을 보내므로 근무 밖에는 뺀다.
    final detail = worker.reasons.isNotEmpty
        ? worker.reasons.map((reason) => reason.label).join(' · ')
        : [
            worker.phase.label,
            ?worker.zoneName,
            if (worker.phase.isOnDuty) '워치 ${watchText(worker)} ${batteryText(worker)}',
          ].join(' · ');
    return InkWell(
      onTap: () async {
        await openWorkerDetail(context, worker.userId);
        await ManagerController.instance.refresh();
      },
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 16),
        child: Row(
          children: [
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Row(
                    crossAxisAlignment: CrossAxisAlignment.baseline,
                    textBaseline: TextBaseline.alphabetic,
                    children: [
                      Flexible(
                        child: Text(worker.name,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: AppColors.ink)),
                      ),
                      if (worker.age != null) ...[
                        const SizedBox(width: 6),
                        Text('${worker.age}세',
                            style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600, color: AppColors.sub)),
                      ],
                    ],
                  ),
                  const SizedBox(height: 3),
                  Text(
                    detail,
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                    style: TextStyle(
                      fontSize: 12,
                      color: worker.warning || worker.silentSince != null ? AppColors.warnInk : AppColors.sub,
                    ),
                  ),
                ],
              ),
            ),
            const SizedBox(width: 9),
            statusPill(worker, small: true),
          ],
        ),
      ),
    );
  }
}

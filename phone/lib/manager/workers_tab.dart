import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import 'manager_api.dart';
import 'manager_controller.dart';
import 'manager_widgets.dart';
import 'worker_detail_screen.dart';

/// 관리자 '작업자' 탭(7단계). 지금 보는 구역의 작업자를 경고 먼저 보이고, 근무 단계로 거를 수 있다.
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

  @override
  Widget build(BuildContext context) {
    final controller = ManagerController.instance;
    return Column(
      children: [
        const ZoneScopeBar(),
        SingleChildScrollView(
          scrollDirection: Axis.horizontal,
          padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
          child: Row(
            children: [
              for (final filter in _WorkerFilter.values)
                Padding(
                  padding: const EdgeInsets.only(right: 8),
                  child: ChoiceChip(
                    label: Text(filter.label),
                    selected: _filter == filter,
                    onSelected: (_) => setState(() => _filter = filter),
                  ),
                ),
            ],
          ),
        ),
        Expanded(
          child: ListenableBuilder(
            listenable: controller,
            builder: (context, _) {
              final workers = controller.workers.where(_filter.matches).toList();
              return RefreshIndicator(
                onRefresh: controller.refresh,
                child: ListView.separated(
                  padding: const EdgeInsets.symmetric(vertical: 8),
                  itemCount: workers.isEmpty ? 1 : workers.length,
                  separatorBuilder: (_, _) => const Divider(height: 1),
                  itemBuilder: (context, index) {
                    if (workers.isEmpty) {
                      return Column(
                        children: [
                          if (controller.error != null) ErrorBanner(controller.error!),
                          EmptyNote(controller.dashboard == null ? '불러오는 중...' : '해당하는 작업자가 없습니다'),
                        ],
                      );
                    }
                    return _WorkerTile(worker: workers[index]);
                  },
                ),
              );
            },
          ),
        ),
      ],
    );
  }
}

/// 작업자 한 줄: 이름·상태 배지, 근무 단계·구역, 사유 또는 워치 상태.
class _WorkerTile extends StatelessWidget {
  const _WorkerTile({required this.worker});

  final WorkerSummary worker;

  @override
  Widget build(BuildContext context) {
    final where = [worker.phase.label, ?worker.zoneName].join(' · ');
    // 사유가 있으면 사유를, 없으면 워치 연결·배터리를 보인다.
    final detail = worker.reasons.isNotEmpty
        ? worker.reasons.map((reason) => reason.label).join(', ')
        : '워치 ${watchText(worker)} · 배터리 ${batteryText(worker)}';
    return ListTile(
      title: Row(
        children: [
          // 이름 옆에 나이를 붙인다(출생연도가 있을 때만).
          Flexible(
            child: Text(worker.age == null ? worker.name : '${worker.name} · ${worker.age}세',
                overflow: TextOverflow.ellipsis),
          ),
          const SizedBox(width: 8),
          statusPill(worker.warning),
        ],
      ),
      subtitle: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(where),
          Text(
            detail,
            style: AppTextStyles.bodyMd.copyWith(
              color: worker.warning || worker.silentSince != null ? AppColors.error : AppColors.onSurfaceVariant,
            ),
          ),
        ],
      ),
      trailing: const Icon(Icons.chevron_right),
      onTap: () async {
        await openWorkerDetail(context, worker.userId);
        await ManagerController.instance.refresh();
      },
    );
  }
}

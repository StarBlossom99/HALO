import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import '../common/watch/watch_link.dart';
import 'work_controller.dart';
import 'work_start_screen.dart';

/// 시각을 HH:mm으로 적는다.
String _hourMinute(DateTime time) =>
    '${time.hour.toString().padLeft(2, '0')}:${time.minute.toString().padLeft(2, '0')}';

/// '내 상태' 탭 맨 위의 근무 카드(6단계). 근무 단계, 지금 상태(정상·경고와 사유), 근무·휴게 버튼을 보여 준다.
class WorkCard extends StatelessWidget {
  const WorkCard({super.key});

  /// 버튼을 누르면 네이티브에 넘기고, 할 수 없다는 답이면 아래에 알려 준다.
  Future<void> _act(BuildContext context, WorkAction action) async {
    if (action == WorkAction.endWork && !await _confirmEndWork(context)) return;
    final error = await WorkController.instance.act(action);
    if (error != null && context.mounted) {
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(error)));
    }
  }

  /// 근무 종료는 워치 측정을 멈추므로 한 번 더 묻는다.
  Future<bool> _confirmEndWork(BuildContext context) async {
    final answer = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('근무를 종료할까요?'),
        content: const Text('근무를 종료하면 워치 측정이 멈추고, 워치를 벗어도 관리자에게 알리지 않습니다.'),
        actions: [
          TextButton(onPressed: () => Navigator.of(context).pop(false), child: const Text('취소')),
          FilledButton(onPressed: () => Navigator.of(context).pop(true), child: const Text('근무 종료')),
        ],
      ),
    );
    return answer == true;
  }

  /// 근무 단계에 맞는 버튼들.
  List<Widget> _buttons(BuildContext context, WorkState state, bool busy) {
    VoidCallback? on(WorkAction action) => busy ? null : () => _act(context, action);
    switch (state.phase) {
      case WorkPhase.beforeWork:
      case WorkPhase.offWork:
        return [
          Expanded(
            child: FilledButton(
              // 동의 전에는 근무를 시작할 수 없다(2026-11-05 결정, 서버도 거부한다).
              // 7단계부터 바로 시작하지 않고 근무 시작 화면(구역·건강 설문, 선택 반응 검사)을 연다.
              onPressed: state.consent && !busy ? () => openWorkStart(context) : null,
              child: const Text('근무 시작'),
            ),
          ),
        ];
      case WorkPhase.working:
        return [
          Expanded(child: OutlinedButton(onPressed: on(WorkAction.startBreak), child: const Text('휴게 시작'))),
          const SizedBox(width: 12),
          Expanded(child: FilledButton(onPressed: on(WorkAction.endWork), child: const Text('근무 종료'))),
        ];
      case WorkPhase.onBreak:
        return [
          Expanded(child: FilledButton(onPressed: on(WorkAction.endBreak), child: const Text('휴게 종료'))),
          const SizedBox(width: 12),
          Expanded(child: OutlinedButton(onPressed: on(WorkAction.endWork), child: const Text('근무 종료'))),
        ];
    }
  }

  @override
  Widget build(BuildContext context) {
    final controller = WorkController.instance;
    return ListenableBuilder(
      listenable: controller,
      builder: (context, _) {
        final state = controller.state;
        final since = state.phaseSince;
        return Container(
          margin: const EdgeInsets.only(bottom: 16),
          padding: const EdgeInsets.all(16),
          decoration: BoxDecoration(
            color: state.warning ? AppColors.errorContainer : AppColors.surfaceContainer,
            borderRadius: BorderRadius.circular(16),
          ),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                mainAxisAlignment: MainAxisAlignment.spaceBetween,
                children: [
                  Text(state.phase.label, style: AppTextStyles.headlineSm),
                  if (since != null) Text('${_hourMinute(since)}부터', style: AppTextStyles.bodyMd),
                ],
              ),
              const SizedBox(height: 8),
              Text(
                state.warning ? '경고: ${state.reasons.map((r) => r.label).join(', ')}' : '정상',
                style: AppTextStyles.bodyMd.copyWith(color: state.warning ? AppColors.onErrorContainer : null),
              ),
              if (!state.consent && !state.phase.isOnDuty)
                Padding(
                  padding: const EdgeInsets.only(top: 4),
                  child: Text('수집 동의 후 근무를 시작할 수 있습니다', style: AppTextStyles.bodyMd),
                ),
              const SizedBox(height: 12),
              Row(children: _buttons(context, state, controller.busy)),
            ],
          ),
        );
      },
    );
  }
}

/// 근무 중(휴게 포함)인지.
extension on WorkPhase {
  bool get isOnDuty => this == WorkPhase.working || this == WorkPhase.onBreak;
}

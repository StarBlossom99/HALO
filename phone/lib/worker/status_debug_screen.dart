import 'package:flutter/material.dart';

import '../common/theme/app_text_styles.dart';
import '../common/watch/watch_link.dart';
import 'work_controller.dart';

/// 6단계 상태 엔진 디버그 화면. 사유를 강제로 열고 닫아 서버 반영과 알림 생성을 시험하고, 서버로 보내지 못한
/// 보고 수와 오늘 근무 기록을 본다. 작업자 계정 메뉴의 '상태 엔진 디버그'로 들어온다.
class StatusDebugScreen extends StatelessWidget {
  const StatusDebugScreen({super.key});

  /// 사유를 강제로 열거나 닫고 결과를 알려 준다.
  Future<void> _force(BuildContext context, String code, bool open) async {
    final error = await WatchLink.instance.forceReason(code, open: open);
    await WorkController.instance.refresh();
    if (error != null && context.mounted) {
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(error)));
    }
  }

  /// 시각을 HH:mm:ss로 적는다.
  static String _clock(DateTime time) {
    String two(int n) => n.toString().padLeft(2, '0');
    return '${two(time.hour)}:${two(time.minute)}:${two(time.second)}';
  }

  @override
  Widget build(BuildContext context) {
    final controller = WorkController.instance;
    return Scaffold(
      appBar: AppBar(title: const Text('상태 엔진 디버그')),
      body: ListenableBuilder(
        listenable: controller,
        builder: (context, _) {
          final state = controller.state;
          final open = {for (final r in state.reasons) r.code: r};
          return ListView(
            padding: const EdgeInsets.all(16),
            children: [
              Text('근무 단계: ${state.phase.label}', style: AppTextStyles.bodyLg),
              Text('상태: ${state.warning ? 'WARNING' : 'NORMAL'}', style: AppTextStyles.bodyLg),
              Text('보내지 못한 보고: ${state.outboxPending}건', style: AppTextStyles.bodyLg),
              Text('마지막 전송: ${state.lastSend ?? '-'}', style: AppTextStyles.bodyMd),
              const Divider(height: 32),
              const Text('사유 강제 열기·닫기', style: AppTextStyles.headlineSm),
              const Text('강제로 연 사유는 규칙이 닫지 않습니다. 근무 종료 때는 미착용·연결 끊김이 닫힙니다.'),
              // SOS는 강제로 열고 닫지 않는다(9단계). 취소 표시 없이 닫혀 관리자 알림이 열린 채 남기 때문이다. SOS 버튼으로 시험한다.
              for (final entry in reasonLabels.entries.where((e) => e.key != 'SOS'))
                SwitchListTile(
                  title: Text(entry.value),
                  subtitle: Text(switch (open[entry.key]) {
                    null => entry.key,
                    final r => '${entry.key} · ${_clock(r.openedAt)}${r.forced ? ' · 강제' : ' · 규칙'}',
                  }),
                  value: open.containsKey(entry.key),
                  onChanged: (value) => _force(context, entry.key, value),
                ),
              const Divider(height: 32),
              const Text('최근 24시간 근무 기록', style: AppTextStyles.headlineSm),
              if (state.workEvents.isEmpty) const Text('기록 없음'),
              for (final event in state.workEvents.reversed) Text('${_clock(event.at)}  ${event.type}'),
            ],
          );
        },
      ),
    );
  }
}

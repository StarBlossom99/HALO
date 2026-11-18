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
            // 마지막 줄이 시스템 내비게이션 바(홈 버튼 줄)에 가려지지 않게 그 높이만큼 더 띄운다.
            padding: EdgeInsets.fromLTRB(16, 16, 16, 16 + MediaQuery.viewPaddingOf(context).bottom),
            children: [
              Text('근무 단계: ${state.phase.label}', style: AppTextStyles.bodyLg),
              Text('상태: ${state.warning ? 'WARNING' : 'NORMAL'}', style: AppTextStyles.bodyLg),
              Text('보내지 못한 보고: ${state.outboxPending}건', style: AppTextStyles.bodyLg),
              Text('마지막 전송: ${state.lastSend ?? '-'}', style: AppTextStyles.bodyMd),
              const Divider(height: 32),
              Text('사유 강제 열기·닫기', style: AppTextStyles.headlineSm),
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
              const _AnomalyAlertsSection(),
              const Divider(height: 32),
              Text('최근 24시간 근무 기록', style: AppTextStyles.headlineSm),
              if (state.workEvents.isEmpty) const Text('기록 없음'),
              for (final event in state.workEvents.reversed) Text('${_clock(event.at)}  ${event.type}'),
            ],
          );
        },
      ),
    );
  }
}

/// 11단계 생체 이상 10초 취소 시험. 후보를 만들고(분석기 대신), 최근 알림의 결과(취소·전송)와 워치 전달 시각을 본다.
class _AnomalyAlertsSection extends StatefulWidget {
  const _AnomalyAlertsSection();

  @override
  State<_AnomalyAlertsSection> createState() => _AnomalyAlertsSectionState();
}

class _AnomalyAlertsSectionState extends State<_AnomalyAlertsSection> {
  List<Map<String, Object?>> _alerts = const [];
  bool _skipCooldown = false;

  @override
  void initState() {
    super.initState();
    _reload();
  }

  /// 최근 알림 목록을 다시 읽는다.
  Future<void> _reload() async {
    final alerts = await WatchLink.instance.recentAnomalyAlerts();
    if (mounted) setState(() => _alerts = alerts);
  }

  /// 후보를 만든다. 막히면 이유를 보여 주고, 마감(10초)이 지난 뒤 목록을 다시 읽는다.
  Future<void> _raise() async {
    final error = await WatchLink.instance.anomalyCandidate(skipCooldown: _skipCooldown);
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(
      SnackBar(content: Text(error ?? '후보를 만들었습니다. 10초 안에 워치나 폰에서 취소해 보세요.')),
    );
    await _reload();
    await Future<void>.delayed(const Duration(seconds: 11));
    await _reload();
    await WorkController.instance.refresh();
  }

  /// 시각(epoch ms)을 HH:mm:ss.S로 적는다. 없으면 '-'.
  static String _time(Object? ms) {
    if (ms is! int) return '-';
    final t = DateTime.fromMillisecondsSinceEpoch(ms);
    String two(int n) => n.toString().padLeft(2, '0');
    return '${two(t.hour)}:${two(t.minute)}:${two(t.second)}.${t.millisecond ~/ 100}';
  }

  /// 만든 시각부터 [ms]까지 걸린 초. 없으면 '-'.
  static String _after(Map<String, Object?> alert, Object? ms) {
    final created = alert['createdAt'];
    if (ms is! int || created is! int) return '-';
    return '${((ms - created) / 1000).toStringAsFixed(2)}초';
  }

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text('생체 이상 10초 취소 (11단계)', style: AppTextStyles.headlineSm),
        const Text('근무 중에만 만들 수 있습니다. 취소하면 3분 동안 다시 알리지 않습니다(쿨다운).'),
        SwitchListTile(
          title: const Text('쿨다운 무시 (반복 시험)'),
          value: _skipCooldown,
          onChanged: (v) => setState(() => _skipCooldown = v),
        ),
        Row(
          children: [
            FilledButton(onPressed: _raise, child: const Text('생체 이상 후보 만들기')),
            const SizedBox(width: 8),
            OutlinedButton(onPressed: _reload, child: const Text('새로고침')),
          ],
        ),
        const SizedBox(height: 8),
        if (_alerts.isEmpty) const Text('기록 없음'),
        for (final a in _alerts)
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 4),
            child: Text(
              '${_time(a['createdAt'])}  ${a['state']}'
              '${a['cancelSource'] == null ? '' : ' (${a['cancelSource']})'}'
              ' · 끝남 ${_after(a, a['resolvedAt'])}'
              ' · 워치 ${a['watchSent'] == true ? '보냄' : '못 보냄'}, ack ${_after(a, a['watchAckAt'])}'
              ' · 폰 화면 ${_after(a, a['phonePromptAt'])}'
              '${a['lateCancelAt'] == null ? '' : ' · 늦은 취소 ${_after(a, a['lateCancelAt'])}'}',
              style: AppTextStyles.bodyMd,
            ),
          ),
      ],
    );
  }
}

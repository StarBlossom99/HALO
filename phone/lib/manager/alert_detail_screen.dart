import 'package:flutter/material.dart';

import '../common/api/api_client.dart';
import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import 'manager_api.dart';
import 'manager_controller.dart';
import 'manager_widgets.dart';
import 'worker_detail_screen.dart';

/// 알림 상세를 연다. 처리하고 돌아오면 관리자 화면을 다시 읽는다.
Future<void> openAlertDetail(BuildContext context, AlertItem alert) async {
  await Navigator.of(context).push(MaterialPageRoute(builder: (_) => AlertDetailScreen(alert: alert)));
  await ManagerController.instance.refresh();
}

/// 알림 상세(7단계). 사유·작업자·시각과 처리 기록을 보이고, 확인 → 대응 완료(처리 결과·메모)를 한다.
/// 확인·완료는 서버 알림 기록만 닫는다. 작업자의 사유(미착용 등)는 폰이 원인이 풀렸는지 보고 닫는다.
class AlertDetailScreen extends StatefulWidget {
  const AlertDetailScreen({super.key, required this.alert});

  final AlertItem alert;

  @override
  State<AlertDetailScreen> createState() => _AlertDetailScreenState();
}

class _AlertDetailScreenState extends State<AlertDetailScreen> {
  late AlertItem _alert = widget.alert;
  bool _busy = false;

  /// 처리 요청을 보내고 결과로 화면을 바꾼다. 실패하면 이유를 알린다(예: 다른 관리자가 먼저 완료함).
  Future<void> _update(AlertState state, {Resolution? resolution, String? note}) async {
    setState(() => _busy = true);
    try {
      final updated = await ManagerApi.instance.updateAlert(_alert.id, state, resolution: resolution, note: note);
      if (!mounted) return;
      setState(() => _alert = updated);
      ScaffoldMessenger.of(context)
          .showSnackBar(SnackBar(content: Text(state == AlertState.resolved ? '대응 완료로 기록했습니다' : '확인했습니다')));
    } on ApiException catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(e.message)));
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  /// 대응 완료 시트. 처리 결과와 메모를 모두 넣어야 한다(메모 필수는 시안 v6, 2026-11-11 팀 결정. 서버도 거절한다).
  Future<void> _resolve() async {
    final input = await showModalBottomSheet<({Resolution resolution, String note})>(
      context: context,
      isScrollControlled: true,
      backgroundColor: AppColors.surfaceContainer,
      builder: (_) => _ResolveSheet(initialNote: _alert.note ?? ''),
    );
    if (input == null) return;
    await _update(AlertState.resolved, resolution: input.resolution, note: input.note.trim());
  }

  @override
  Widget build(BuildContext context) {
    final alert = _alert;
    return Scaffold(
      appBar: AppBar(title: const Text('알림 상세')),
      body: ListView(
        // 맨 아래 확인·대응 완료 버튼이 시스템 내비게이션 바에 가려지지 않게 그 높이만큼 더 띄운다.
        padding: EdgeInsets.fromLTRB(16, 16, 16, 16 + MediaQuery.paddingOf(context).bottom),
        children: [
          Row(
            children: [
              Icon(alert.urgent ? Icons.sos : Icons.warning_amber_rounded,
                  color: alert.urgent ? AppColors.error : AppColors.secondary, size: 32),
              const SizedBox(width: 12),
              Expanded(child: Text(alert.message, style: AppTextStyles.headlineSm)),
              alertStatePill(alert.state),
            ],
          ),
          const SizedBox(height: 16),
          SectionCard(
            title: '알림 정보',
            trailing: TextButton(
              onPressed: () => openWorkerDetail(context, alert.userId),
              child: const Text('작업자 보기'),
            ),
            child: Column(
              children: [
                InfoRow('작업자', alert.workerName),
                InfoRow('구분', alert.urgent ? '긴급' : '일반'),
                InfoRow('발생', '${dayHm(alert.occurredAt)} (작업자 폰 기준)'),
                InfoRow('수신', '${dayHm(alert.receivedAt)} (서버 기준)'),
              ],
            ),
          ),
          SectionCard(
            title: '처리 기록',
            child: Column(
              children: [
                InfoRow('확인', alert.acknowledgedAt == null
                    ? '아직 확인하지 않음'
                    : '${dayHm(alert.acknowledgedAt!)} · ${alert.acknowledgedByName ?? '-'}'),
                InfoRow('대응 완료', alert.resolvedAt == null
                    ? '-'
                    : '${dayHm(alert.resolvedAt!)} · ${alert.resolvedByName ?? '-'}'),
                InfoRow('처리 결과', alert.resolution?.label ?? '-'),
                InfoRow('메모', (alert.note?.isNotEmpty ?? false) ? alert.note! : '-'),
              ],
            ),
          ),
          Text('확인·대응 완료는 알림 기록만 닫습니다. 작업자의 상태(미착용 등)는 원인이 풀리면 작업자 폰이 정상으로 바꿉니다.',
              style: AppTextStyles.labelSm),
          const SizedBox(height: 16),
          if (!alert.state.isClosed)
            Row(
              children: [
                if (alert.state == AlertState.open) ...[
                  Expanded(
                    child: OutlinedButton(
                      onPressed: _busy ? null : () => _update(AlertState.acknowledged),
                      child: const Text('확인'),
                    ),
                  ),
                  const SizedBox(width: 12),
                ],
                Expanded(
                  child: FilledButton(onPressed: _busy ? null : _resolve, child: const Text('대응 완료')),
                ),
              ],
            ),
        ],
      ),
    );
  }
}

/// 대응 완료 입력 시트: 처리 결과 3개 중 하나와 메모(필수, 255자까지). 둘 다 넣어야 기록 버튼이 켜진다.
/// 시안은 500자지만 서버 열(V6 `resolution_note`)이 255자라 255자로 둔다.
class _ResolveSheet extends StatefulWidget {
  const _ResolveSheet({required this.initialNote});

  final String initialNote;

  @override
  State<_ResolveSheet> createState() => _ResolveSheetState();
}

class _ResolveSheetState extends State<_ResolveSheet> {
  Resolution? _resolution;
  late final TextEditingController _note = TextEditingController(text: widget.initialNote);

  @override
  void dispose() {
    _note.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return SafeArea(
      child: Padding(
        // 키보드가 올라오면 시트도 함께 올린다.
        padding: EdgeInsets.fromLTRB(16, 16, 16, 16 + MediaQuery.of(context).viewInsets.bottom),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text('대응 완료', style: AppTextStyles.headlineSm),
            const SizedBox(height: 8),
            const Text('처리 결과', style: AppTextStyles.bodyMd),
            RadioGroup<Resolution>(
              groupValue: _resolution,
              onChanged: (value) => setState(() => _resolution = value),
              child: Column(
                children: [
                  for (final value in Resolution.values)
                    RadioListTile<Resolution>(value: value, title: Text(value.label), contentPadding: EdgeInsets.zero),
                ],
              ),
            ),
            TextField(
              controller: _note,
              maxLength: 255,
              maxLines: 3,
              // 메모를 쓰는 대로 기록 버튼을 켜고 끈다.
              onChanged: (_) => setState(() {}),
              decoration: const InputDecoration(
                labelText: '대응 완료 메모',
                hintText: '확인한 상황과 조치 내용을 남겨 주세요.',
                border: OutlineInputBorder(),
              ),
            ),
            const SizedBox(height: 8),
            SizedBox(
              width: double.infinity,
              child: FilledButton(
                onPressed: _resolution == null || _note.text.trim().isEmpty
                    ? null
                    : () => Navigator.of(context).pop((resolution: _resolution!, note: _note.text)),
                child: const Text('대응 완료로 기록'),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

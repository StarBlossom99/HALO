import 'package:flutter/material.dart';

import '../common/api/api_client.dart';
import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import 'manager_api.dart';
import 'manager_controller.dart';
import 'manager_widgets.dart';
import 'worker_detail_screen.dart';

/// 알림 상세를 연다. 처리하고 돌아오면 관리자 화면을 다시 읽는다.
Future<void> openAlertDetail(BuildContext context, AlertItem alert) async {
  await Navigator.of(context).push(MaterialPageRoute(builder: (_) => AlertDetailScreen(alert: alert)));
  await ManagerController.instance.refresh();
}

/// 알림 상세(7단계, 2026-11-17 시안 v8 mAlertDetail). 큰 사유 카드, 처리 단계 막대, 작업자·시각·처리 기록, 사유별 안내,
/// '확인했어요'(확인 필요일 때) → '대응 완료로 기록'(대응 중일 때, 처리 결과·메모 필수).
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

  // 다시 읽는 중인지. 겹쳐 부르지 않는다.
  bool _reloading = false;

  @override
  void initState() {
    super.initState();
    // 목록에서 받은 값은 조금 전 것이라 열 때 한 번 다시 읽는다. 관리자 화면이 새로 읽힐 때(푸시가 왔을 때·60초마다)도 다시 읽어,
    // SOS보다 늦게 온 위치와 작업자 취소가 열린 상세에도 보이게 한다(9단계).
    _reload();
    ManagerController.instance.addListener(_reload);
  }

  @override
  void dispose() {
    ManagerController.instance.removeListener(_reload);
    super.dispose();
  }

  /// 이 알림을 서버에서 다시 읽는다. 실패하면 지금 값을 그대로 둔다(다음 새로고침 때 다시 읽음).
  Future<void> _reload() async {
    if (_reloading || _busy) return;
    _reloading = true;
    try {
      final fresh = await ManagerApi.instance.alert(_alert.id);
      if (mounted) setState(() => _alert = fresh);
    } on ApiException {
      // 통신 실패면 지금 값을 둔다.
    } finally {
      _reloading = false;
    }
  }

  /// 처리 요청을 보내고 결과로 화면을 바꾼다. 실패하면 이유를 알린다(예: 다른 관리자가 먼저 완료함).
  Future<void> _update(AlertState state, {Resolution? resolution, String? note}) async {
    setState(() => _busy = true);
    try {
      final updated = await ManagerApi.instance.updateAlert(_alert.id, state, resolution: resolution, note: note);
      if (!mounted) return;
      setState(() => _alert = updated);
      ssToast(context, state == AlertState.resolved ? '대응 완료로 기록했어요' : '확인했어요');
    } on ApiException catch (e) {
      if (mounted) ssToast(context, e.message);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  /// 대응 완료 시트(시안 resolve). 처리 결과와 메모를 모두 넣어야 한다(메모 필수는 2026-11-11 팀 결정, 서버도 거절한다).
  Future<void> _resolve() async {
    final input = await showSsSheet<({Resolution resolution, String note})>(
      context,
      title: '어떻게 처리했나요?',
      builder: (_) => _ResolveSheet(initialNote: _alert.note ?? ''),
    );
    if (input == null) return;
    await _update(AlertState.resolved, resolution: input.resolution, note: input.note.trim());
  }

  @override
  Widget build(BuildContext context) {
    final alert = _alert;
    final isSos = alert.reasonCode == Reason.sos.code;
    final closed = alert.state.isClosed;
    final stageIndex = switch (alert.state) {
      AlertState.open => 0,
      AlertState.acknowledged => 1,
      _ => 2,
    };
    return SsPage(
      scaffold: true,
      header: const SsHeader(title: '알림 상세', back: true),
      children: [
        SsHero(
          tone: closed ? SsTone.mute : (alert.urgent ? SsTone.sos : SsTone.warn),
          icon: reasonIcon(alert.reasonCode),
          title: alert.message,
          subtitle: '${alert.workerName} · ${ago(alert.receivedAt)}',
          badge: SsPill(alert.urgent ? '긴급' : '일반', tone: alert.urgent ? SsTone.sos : SsTone.mute),
        ),
        if (alert.state == AlertState.cancelled)
          const SsInfo(icon: Icons.check, child: Text('작업자가 SOS를 직접 취소했어요. 잘못 누른 요청이라 더 처리하지 않아요.'))
        else if (alert.state == AlertState.autoCleared)
          const SsInfo(icon: Icons.check, child: Text('원인이 풀려서 자동으로 닫혔어요.'))
        else
          SsCard(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                SsCardTitle('처리 단계', trailing: alertStatePill(alert.state)),
                SsSteps(labels: const ['확인 필요', '대응 중', '대응 완료'], reached: stageIndex),
              ],
            ),
          ),
        SsCard(
          padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 4),
          child: SsKvList([
            SsKv('작업자', alert.workerName),
            SsKv('발생', '${dayHm(alert.occurredAt)} (작업자 폰 기준)'),
            SsKv('수신', '${dayHm(alert.receivedAt)} (서버 기준)'),
            if (alert.acknowledgedAt != null)
              SsKv('확인', '${dayHm(alert.acknowledgedAt!)} · ${alert.acknowledgedByName ?? '-'}'),
            if (alert.resolvedAt != null)
              SsKv('대응 완료', '${dayHm(alert.resolvedAt!)} · ${alert.resolvedByName ?? '-'}'),
            if (alert.resolution != null) SsKv('처리 결과', alert.resolution!.label),
            if (alert.note?.isNotEmpty ?? false) SsKv('메모', alert.note!),
            if (alert.cancelledAt != null) SsKv('작업자 취소', dayHm(alert.cancelledAt!)),
          ]),
        ),
        // SOS를 누른 때의 위치(9단계, 위도·경도만). 위치는 SOS보다 늦게 와서 처음엔 비어 있을 수 있다.
        if (isSos)
          SsCard(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const SsCardTitle('SOS 위치', icon: Icons.place_outlined),
                const SizedBox(height: 8),
                Text(
                  alert.hasLocation
                      ? '${alert.latitude!.toStringAsFixed(6)}, ${alert.longitude!.toStringAsFixed(6)}'
                      : '아직 받지 못했어요',
                  style: TextStyle(fontSize: 13, color: AppColors.sub, fontFeatures: [FontFeature.tabularFigures()]),
                ),
              ],
            ),
          ),
        if (alert.reasonCode == Reason.phoneOffline.code)
          const SsInfo(
            icon: Icons.phonelink_erase_outlined,
            child: Text('근무 중인 작업자 폰의 하트비트가 끊겨 서버가 직접 경고로 표시했어요. 폰이 다시 연결되면 폰이 보낸 상태로 바뀌어요.'),
          ),
        SsInfo(
          icon: Icons.info_outline,
          child: Text(
            '확인·대응 완료는 알림 기록만 닫아요. 작업자 상태는 원인이 풀리면 작업자 폰이 정상으로 바꿔요.'
            '${isSos ? ' SOS는 대응 완료를 누르면 작업자 폰에서 해제돼요.' : alert.reasonCode == Reason.vitalAnomaly.code ? ' 생체 이상은 대응 완료를 누르면 작업자 폰에서 닫혀요.' : ''}',
          ),
        ),
        SsButton('작업자 보기', kind: SsButtonKind.ghost, icon: Icons.person_outline,
            onPressed: () => openWorkerDetail(context, alert.userId)),
        const SizedBox(height: 8),
        if (alert.state == AlertState.open)
          SsButton('확인했어요', busy: _busy, onPressed: () => _update(AlertState.acknowledged)),
        if (alert.state == AlertState.acknowledged) SsButton('대응 완료로 기록', busy: _busy, onPressed: _resolve),
      ],
    );
  }
}

/// 대응 완료 입력 시트: 처리 결과 3개 중 하나와 메모(필수, 255자까지). 둘 다 넣어야 버튼이 켜진다.
/// 메모 길이는 서버 열(V6 `resolution_note`)이 255자라 255자다.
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
    final ready = _resolution != null && _note.text.trim().isNotEmpty;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        const SizedBox(height: 4),
        for (final value in Resolution.values)
          SsOption(label: value.label, on: _resolution == value, onTap: () => setState(() => _resolution = value)),
        TextField(
          controller: _note,
          maxLength: 255,
          minLines: 3,
          maxLines: 5,
          // 메모를 쓰는 대로 버튼을 켜고 끈다.
          onChanged: (_) => setState(() {}),
          decoration: InputDecoration(
            hintText: '확인한 상황과 조치 내용을 남겨 주세요 (필수)',
            fillColor: AppColors.soft,
            counterText: '',
          ),
        ),
        Padding(
          padding: const EdgeInsets.only(top: 6, bottom: 10),
          child: Text('메모는 꼭 남겨요 · 255자까지 · ${_note.text.length}/255',
              style: TextStyle(fontSize: 12, color: AppColors.sub)),
        ),
        SsButton(
          '대응 완료',
          onPressed: ready ? () => Navigator.of(context).pop((resolution: _resolution!, note: _note.text)) : null,
        ),
      ],
    );
  }
}

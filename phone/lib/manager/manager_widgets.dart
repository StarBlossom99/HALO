import 'package:flutter/material.dart';

import '../common/api/api_client.dart';
import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import 'alert_detail_screen.dart';
import 'manager_api.dart';
import 'manager_controller.dart';

// 관리자 화면 여러 곳에서 같이 쓰는 표시 도구(2026-11-17 시안 v8): 시각·기간 문구, 상태 알약, 구역 칩 줄, 알림 한 줄, 오류 상자.

String _two(int value) => value.toString().padLeft(2, '0');

/// HH:mm.
String hm(DateTime time) => '${_two(time.hour)}:${_two(time.minute)}';

/// M.d HH:mm. 오늘이면 날짜를 뺀다.
String dayHm(DateTime time) {
  final now = DateTime.now();
  final today = time.year == now.year && time.month == now.month && time.day == now.day;
  return today ? hm(time) : '${time.month}.${time.day} ${hm(time)}';
}

/// yyyy-MM-dd.
String ymd(DateTime time) => '${time.year}-${_two(time.month)}-${_two(time.day)}';

/// 'N시 N분' (예: 12시 26분).
String hourMinuteKo(DateTime time) => '${time.hour}시 ${time.minute}분';

/// 초를 'N시간 N분'·'N분'으로.
String durationKo(int seconds) {
  final minutes = seconds ~/ 60;
  if (minutes < 60) return '$minutes분';
  final rest = minutes % 60;
  return rest == 0 ? '${minutes ~/ 60}시간' : '${minutes ~/ 60}시간 $rest분';
}

/// '방금', 'N분 전', 'N시간 전', 'N일 전'(시안 ago).
String ago(DateTime time) {
  final seconds = DateTime.now().difference(time).inSeconds;
  if (seconds < 60) return '방금';
  final minutes = seconds ~/ 60;
  if (minutes < 60) return '$minutes분 전';
  final hours = minutes ~/ 60;
  if (hours < 24) return '$hours시간 전';
  return '${hours ~/ 24}일 전';
}

/// 작업자 상태 알약(정상·경고·기기 확인). SOS가 열려 있으면 빨간 'SOS'다. 기기 사유뿐이면 '기기 확인'으로 보인다
/// (C-9, 2026-11-26 팀 결정, 시안 v8과 같은 주황).
SsPill statusPill(WorkerSummary worker, {bool small = false}) {
  if (!worker.warning) return SsPill('정상', tone: SsTone.ok, small: small);
  final sos = worker.reasons.contains(Reason.sos);
  if (sos) return SsPill('SOS', tone: SsTone.sos, small: small);
  return SsPill(worker.deviceCheck ? '기기 확인' : '경고', tone: SsTone.warn, small: small);
}

/// 알림 처리 단계 알약(시안 ASTAT: 확인 필요 주황, 대응 중 파랑, 대응 완료 초록, 자동 해제·작업자 취소 회색).
SsPill alertStatePill(AlertState state, {bool small = false}) => SsPill(
      state.label,
      small: small,
      tone: switch (state) {
        AlertState.open => SsTone.warn,
        AlertState.acknowledged => SsTone.brand,
        AlertState.resolved => SsTone.ok,
        AlertState.autoCleared || AlertState.cancelled => SsTone.mute,
      },
    );

/// 사유 아이콘(시안 REASON.ico).
IconData reasonIcon(String code) => switch (code) {
      'SOS' => Icons.warning_amber_rounded,
      'VITAL_ANOMALY' => Icons.favorite_border,
      'LOW_BATTERY' => Icons.battery_alert_outlined,
      'OFF_WRIST' => Icons.watch_off_outlined,
      'WATCH_DISCONNECTED' => Icons.link_off,
      'MEASUREMENT_POOR' => Icons.sensors_off_outlined,
      'PHONE_OFFLINE' => Icons.phonelink_erase_outlined,
      _ => Icons.monitor_heart_outlined,
    };

/// 구역 칩 줄(시안 zoneChips). '전체 구역'과 사용 중인 구역, 담당 구역 앞에는 '담당 · '을 붙인다. 고르면 지금 보는 구역이 바뀐다.
class ZoneChips extends StatelessWidget {
  const ZoneChips({super.key});

  @override
  Widget build(BuildContext context) {
    final controller = ManagerController.instance;
    return ListenableBuilder(
      listenable: controller,
      builder: (context, _) {
        final managed = controller.managedZoneId;
        final items = <int?>[null, for (final zone in controller.activeZones) zone.id];
        return SsChips<int?>(
          items: items,
          selected: controller.scopeZoneId,
          label: (id) => id == null
              ? '전체 구역'
              : '${id == managed ? '담당 · ' : ''}${controller.zoneName(id) ?? '구역 $id'}',
          onSelect: controller.setScope,
        );
      },
    );
  }
}

/// 알림 한 줄(시안 alertRow). 왼쪽에 사유·작업자, 오른쪽에 처리 단계·지난 시간.
/// [swipe]면 '확인 필요' 알림을 왼쪽으로 밀어 바로 확인할 수 있다(시안 bindSwipe, 2026-11-17).
class AlertRow extends StatelessWidget {
  const AlertRow({super.key, required this.alert, this.swipe = true, this.onChanged});

  final AlertItem alert;
  final bool swipe;

  /// 상세에서 돌아오거나 밀어서 확인한 뒤 부른다(목록 다시 읽기).
  final VoidCallback? onChanged;

  /// 밀어서 확인. 실패하면(다른 관리자가 먼저 처리 등) 이유를 알린다. 줄은 지우지 않고 다시 읽는다.
  Future<bool> _ack(BuildContext context) async {
    try {
      await ManagerApi.instance.updateAlert(alert.id, AlertState.acknowledged);
      if (context.mounted) ssToast(context, '${alert.workerName} · ${alert.message} 확인했어요');
    } on ApiException catch (e) {
      if (context.mounted) ssToast(context, e.message);
    }
    await ManagerController.instance.refresh();
    onChanged?.call();
    return false;
  }

  @override
  Widget build(BuildContext context) {
    final row = InkWell(
      onTap: () async {
        await openAlertDetail(context, alert);
        onChanged?.call();
      },
      child: Padding(
        padding: const EdgeInsets.fromLTRB(16, 14, 14, 14),
        child: Row(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            SsAvatar(
              icon: reasonIcon(alert.reasonCode),
              tone: alert.state.isClosed ? SsTone.mute : (alert.urgent ? SsTone.sos : SsTone.warn),
            ),
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(alert.message,
                      style: TextStyle(fontSize: 13.5, fontWeight: FontWeight.w700, color: AppColors.ink)),
                  const SizedBox(height: 2),
                  Text(alert.workerName,
                      style: TextStyle(
                          fontSize: 16.5, fontWeight: FontWeight.w800, letterSpacing: -0.33, color: AppColors.ink)),
                  if (alert.resolution != null)
                    Padding(
                      padding: const EdgeInsets.only(top: 3),
                      child: Text(alert.resolution!.label, style: TextStyle(fontSize: 11, color: AppColors.sub)),
                    ),
                ],
              ),
            ),
            const SizedBox(width: 8),
            Column(
              crossAxisAlignment: CrossAxisAlignment.end,
              children: [
                alertStatePill(alert.state, small: true),
                const SizedBox(height: 6),
                Text(ago(alert.receivedAt), style: TextStyle(fontSize: 11, color: AppColors.sub)),
              ],
            ),
          ],
        ),
      ),
    );
    if (!swipe || alert.state != AlertState.open) return row;
    return Dismissible(
      key: ValueKey('alert-${alert.id}-${alert.state.code}'),
      direction: DismissDirection.endToStart,
      confirmDismiss: (_) => _ack(context),
      // 시안 .swipe .under: 초록 바탕 오른쪽에 '확인'.
      background: Container(
        color: AppColors.ok,
        alignment: Alignment.centerRight,
        padding: const EdgeInsets.only(right: 22),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(Icons.check, size: 16, color: AppColors.onStrong),
            SizedBox(width: 6),
            Text('확인', style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: AppColors.onStrong)),
          ],
        ),
      ),
      child: row,
    );
  }
}

/// 서버에 닿지 못했을 때 목록 위 상자(시안 stateGate의 .err). 앞 값은 그대로 보인다.
class ErrorBanner extends StatelessWidget {
  const ErrorBanner(this.message, {super.key});

  final String message;

  @override
  Widget build(BuildContext context) {
    return SsAlertBox(
      icon: Icons.link_off,
      child: Text.rich(
        TextSpan(
          text: '서버에 연결할 수 없어요.\n',
          children: [
            TextSpan(text: '마지막으로 받은 내용을 보여 드려요 · $message', style: const TextStyle(fontWeight: FontWeight.w500)),
          ],
        ),
      ),
    );
  }
}

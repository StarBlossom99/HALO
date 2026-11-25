import 'dart:async';

import 'package:flutter/material.dart';

import '../common/api/api_client.dart';
import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import 'manager_api.dart';
import 'manager_widgets.dart';

/// 작업자 상세를 연다.
Future<void> openWorkerDetail(BuildContext context, int userId) =>
    Navigator.of(context).push(MaterialPageRoute(builder: (_) => WorkerDetailScreen(userId: userId)));

/// 워치 배터리 문구: '42% · 충전 중' 같은 꼴. 값이 없거나 근무 밖이면 '정보 없음'이다. 워치는 근무 중에만 보내고 서버는 마지막 값을
/// 남겨 두므로, 근무 밖에 보이면 지난 근무의 값이다(2026-11-25).
String batteryText(WorkerSummary worker) {
  final battery = worker.watchBattery;
  if (battery == null || !worker.phase.isOnDuty) return '정보 없음';
  return worker.watchCharging == true ? '$battery% · 충전 중' : '$battery%';
}

/// 워치 연결 문구. 근무 중에 데이터가 60초 넘게 없으면 'N시 N분부터 수신 없음'이다.
String watchText(WorkerSummary worker) {
  final silent = worker.silentSince;
  if (silent != null) return '${hourMinuteKo(silent)}부터 수신 없음';
  return switch (worker.watchConnected) {
    true => '연결됨',
    false => '연결 끊김',
    null => '정보 없음',
  };
}

/// 작업자 상세(7단계, 2026-11-17 시안 v8 mWorker). 큰 상태 카드, 나이·구역·근무 시작·근무 단계, 워치 카드,
/// '생체 수치는 작업자 폰에만' 안내, 최근 알림. 생체 수치는 서버에 없으므로 보이지 않는다. 열려 있는 동안 15초마다 다시 읽는다.
class WorkerDetailScreen extends StatefulWidget {
  const WorkerDetailScreen({super.key, required this.userId});

  final int userId;

  @override
  State<WorkerDetailScreen> createState() => _WorkerDetailScreenState();
}

class _WorkerDetailScreenState extends State<WorkerDetailScreen> {
  // 최근 알림 개수.
  static const int _recentAlertCount = 10;

  WorkerSummary? _worker;
  List<AlertItem> _alerts = const [];
  String? _error;
  Timer? _timer;

  @override
  void initState() {
    super.initState();
    _load();
    _timer = Timer.periodic(const Duration(seconds: 15), (_) => _load());
  }

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }

  /// 작업자와 그 작업자의 최근 알림을 읽는다.
  Future<void> _load() async {
    try {
      final results = await Future.wait([
        ManagerApi.instance.worker(widget.userId),
        ManagerApi.instance.alerts(userId: widget.userId, size: _recentAlertCount),
      ]);
      if (!mounted) return;
      setState(() {
        _worker = results[0] as WorkerSummary;
        _alerts = (results[1] as AlertPage).items;
        _error = null;
      });
    } on ApiException catch (e) {
      if (mounted) setState(() => _error = e.message);
    }
  }

  @override
  Widget build(BuildContext context) {
    final worker = _worker;
    if (worker == null) {
      return SsPage(
        scaffold: true,
        header: const SsHeader(title: '작업자 상세', back: true),
        children: [
          if (_error != null) ErrorBanner(_error!),
          if (_error == null) const Padding(padding: EdgeInsets.all(40), child: Center(child: CircularProgressIndicator())),
        ],
      );
    }
    final sos = worker.reasons.contains(Reason.sos);
    final lowBattery = worker.phase.isOnDuty && (worker.watchBattery ?? 100) <= 10 && worker.watchCharging != true;
    final phoneOff = worker.reasons.contains(Reason.phoneOffline);
    return SsPage(
      scaffold: true,
      header: SsHeader(title: worker.name, back: true),
      children: [
        if (_error != null) ErrorBanner(_error!),
        SsHero(
          tone: !worker.warning ? SsTone.ok : (sos ? SsTone.sos : SsTone.warn),
          icon: worker.warning ? Icons.warning_amber_rounded : Icons.check,
          title: worker.warning ? worker.reasons.map((r) => r.label).join(' · ') : '정상이에요',
          subtitle: [
            if (worker.statusChangedAt != null) '${dayHm(worker.statusChangedAt!)}부터',
            worker.phase.label,
          ].join(' · '),
        ),
        SsCard(
          padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 4),
          child: SsKvList([
            SsKv('사번', worker.employeeNo),
            if (worker.age != null) SsKv('나이', '${worker.age}세'),
            SsKv('작업 구역', worker.zoneName ?? (worker.phase.isOnDuty ? '구역 없음' : '-')),
            SsKv('근무 시작', worker.shiftStartedAt == null ? '-' : dayHm(worker.shiftStartedAt!)),
            SsKv('근무 단계', worker.phase.label),
          ]),
        ),
        SsCard(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const SsCardTitle('워치', icon: Icons.watch_outlined),
              SsKvList([
                SsKv('연결', watchText(worker), valueColor: worker.silentSince != null ? AppColors.warnInk : null),
                SsKv('배터리', batteryText(worker), valueColor: lowBattery ? AppColors.warnInk : null),
                SsKv('마지막 워치 수신', worker.watchLastReceivedAt == null ? '-' : dayHm(worker.watchLastReceivedAt!)),
                SsKv(
                  '마지막 하트비트',
                  worker.lastHeartbeatAt == null
                      ? '-'
                      : '${dayHm(worker.lastHeartbeatAt!)} (서버 기준)${phoneOff ? ' · 폰 연결 끊김' : ''}',
                  valueColor: phoneOff ? AppColors.warnInk : null,
                ),
              ]),
            ],
          ),
        ),
        const SsInfo(
          icon: Icons.lock_outline,
          tone: SsTone.brand,
          child: Text.rich(
            TextSpan(
              children: [
                TextSpan(text: '생체 수치는 작업자 폰에만 있어요.\n', style: TextStyle(fontWeight: FontWeight.w700)),
                TextSpan(text: 'HALO는 심박 같은 값을 서버로 보내지 않아요. 관리자는 상태와 알림 사유로 판단해요. 워치 값은 작업자 폰이 1분마다 보내요.'),
              ],
            ),
          ),
        ),
        const SsSection('최근 알림'),
        SsList(children: [
          if (_alerts.isEmpty)
            const SsEmpty(icon: Icons.notifications_none, text: '알림이 없어요', compact: true)
          else
            for (final alert in _alerts) AlertRow(alert: alert, swipe: false, onChanged: _load),
        ]),
      ],
    );
  }
}

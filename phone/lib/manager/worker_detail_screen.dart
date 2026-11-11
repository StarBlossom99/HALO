import 'dart:async';

import 'package:flutter/material.dart';

import '../common/api/api_client.dart';
import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import 'alert_detail_screen.dart';
import 'manager_api.dart';
import 'manager_widgets.dart';

/// 작업자 상세를 연다.
Future<void> openWorkerDetail(BuildContext context, int userId) =>
    Navigator.of(context).push(MaterialPageRoute(builder: (_) => WorkerDetailScreen(userId: userId)));

/// 워치 배터리 문구: '42% · 충전 중' 같은 꼴. 값이 없으면 '정보 없음'.
String batteryText(WorkerSummary worker) {
  final battery = worker.watchBattery;
  if (battery == null) return '정보 없음';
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

/// 작업자 상세(7단계). 상태·사유·근무 단계·구역·워치 연결·배터리·마지막 수신 시각과 최근 알림을 보인다.
/// 생체 수치는 서버에 없으므로 보이지 않는다. 열려 있는 동안 15초마다 다시 읽는다.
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
    return Scaffold(
      appBar: AppBar(title: Text(worker?.name ?? '작업자 상세')),
      body: RefreshIndicator(
        onRefresh: _load,
        child: ListView(
          // 마지막 카드가 시스템 내비게이션 바에 가려지지 않게 그 높이만큼 더 띄운다.
          padding: EdgeInsets.fromLTRB(16, 16, 16, 16 + MediaQuery.paddingOf(context).bottom),
          children: [
            if (_error != null) ...[ErrorBanner(_error!), const SizedBox(height: 12)],
            if (worker == null)
              const EmptyNote('불러오는 중...')
            else ...[
              _StatusCard(worker: worker),
              SectionCard(
                title: '근무',
                child: Column(
                  children: [
                    InfoRow('근무 단계', worker.phase.label),
                    InfoRow('단계 바뀐 시각', worker.phaseChangedAt == null ? '-' : dayHm(worker.phaseChangedAt!)),
                    InfoRow('작업 구역', worker.zoneName ?? (worker.phase.isOnDuty ? '구역 없음' : '-')),
                    InfoRow('근무 시작', worker.shiftStartedAt == null ? '-' : dayHm(worker.shiftStartedAt!)),
                  ],
                ),
              ),
              SectionCard(
                title: '워치',
                child: Column(
                  children: [
                    InfoRow('연결', watchText(worker),
                        valueColor: worker.silentSince != null ? AppColors.error : null),
                    InfoRow('배터리', batteryText(worker),
                        valueColor: (worker.watchBattery ?? 100) <= 10 && worker.watchCharging != true
                            ? AppColors.error
                            : null),
                    InfoRow('배터리 시각', worker.watchBatteryAt == null ? '-' : dayHm(worker.watchBatteryAt!)),
                    InfoRow('마지막 워치 수신',
                        worker.watchLastReceivedAt == null ? '-' : dayHm(worker.watchLastReceivedAt!)),
                    InfoRow('마지막 하트비트',
                        worker.lastHeartbeatAt == null ? '-' : '${dayHm(worker.lastHeartbeatAt!)} (서버 기준)'),
                  ],
                ),
              ),
              Text('워치 값은 작업자 폰이 1분마다 보내므로 최대 1분 늦게 보입니다. 생체 수치는 서버에 저장하지 않아 보이지 않습니다.',
                  style: AppTextStyles.labelSm),
              const SizedBox(height: 12),
              SectionCard(
                title: '최근 알림',
                child: _alerts.isEmpty
                    ? Text('알림이 없습니다', style: AppTextStyles.bodyMd.copyWith(color: AppColors.onSurfaceVariant))
                    : Column(
                        children: [
                          for (final alert in _alerts)
                            ListTile(
                              contentPadding: EdgeInsets.zero,
                              title: Text(alert.message),
                              subtitle: Text('${dayHm(alert.receivedAt)} 수신'),
                              trailing: alertStatePill(alert.state),
                              onTap: () async {
                                await openAlertDetail(context, alert);
                                await _load();
                              },
                            ),
                        ],
                      ),
              ),
            ],
          ],
        ),
      ),
    );
  }
}

/// 맨 위 상태 카드: 정상·경고와 열린 사유 문구.
class _StatusCard extends StatelessWidget {
  const _StatusCard({required this.worker});

  final WorkerSummary worker;

  @override
  Widget build(BuildContext context) {
    return Container(
      margin: const EdgeInsets.only(bottom: 12),
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: worker.warning ? AppColors.errorContainer : AppColors.surfaceContainer,
        borderRadius: BorderRadius.circular(16),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              // 이름 옆에 사번과 나이를 보인다(나이는 출생연도가 있을 때만).
              Expanded(
                child: Text(
                  '${worker.name} (${[worker.employeeNo, if (worker.age != null) '${worker.age}세'].join(' · ')})',
                  style: AppTextStyles.headlineSm,
                ),
              ),
              statusPill(worker.warning),
            ],
          ),
          const SizedBox(height: 8),
          Text(
            worker.reasons.isEmpty ? '열린 사유 없음' : worker.reasons.map((reason) => reason.label).join(', '),
            style: AppTextStyles.bodyLg.copyWith(color: worker.warning ? AppColors.onErrorContainer : null),
          ),
          if (worker.statusChangedAt != null)
            Text('${dayHm(worker.statusChangedAt!)}부터', style: AppTextStyles.labelSm),
        ],
      ),
    );
  }
}

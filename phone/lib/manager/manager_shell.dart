import 'package:flutter/material.dart';

import '../common/api/api_client.dart';
import '../common/auth/role_shell.dart';
import 'alert_detail_screen.dart';
import 'alerts_tab.dart';
import 'dashboard_tab.dart';
import 'manager_api.dart';
import 'manager_controller.dart';
import 'manager_push.dart';
import 'records_tab.dart';
import 'settings_tab.dart';
import 'workers_tab.dart';

/// 관리자 화면(7단계). 탭 구성은 safe-shift-v5 시안과 같다: 현장 현황, 작업자, 위험 알림, 근무 기록, 설정.
/// 화면이 뜨면 담당 구역을 읽어 처음 볼 구역을 정한다. 8단계부터 새 알림 푸시를 받으면 바로 새로고침하고,
/// 푸시 알림을 누르면 그 알림 상세를 연다(manager_push.dart).
class ManagerShell extends StatefulWidget {
  const ManagerShell({super.key});

  @override
  State<ManagerShell> createState() => _ManagerShellState();
}

class _ManagerShellState extends State<ManagerShell> {
  // 탭 번호. 현황 화면의 숫자 칸을 누르면 해당 탭으로 옮긴다.
  static const int _workersTab = 1;
  static const int _alertsTab = 2;

  final GlobalKey<RoleShellState> _shell = GlobalKey<RoleShellState>();

  @override
  void initState() {
    super.initState();
    ManagerController.instance.start();
    ManagerPush.instance.start(onOpenAlert: _openAlert);
  }

  @override
  void dispose() {
    // 로그아웃·세션 만료로 화면이 사라지면 주기 조회를 멈추고 앞 계정의 값을 지운다.
    ManagerPush.instance.stop();
    ManagerController.instance.stop();
    super.dispose();
  }

  /// 푸시 알림을 눌러 연 알림 [alertId]의 상세를 띄운다. 위험 알림 탭으로 옮긴 뒤 그 위에 연다.
  Future<void> _openAlert(int alertId) async {
    _shell.currentState?.selectTab(_alertsTab);
    try {
      final alert = await ManagerApi.instance.alert(alertId);
      if (!mounted) return;
      await openAlertDetail(context, alert);
    } on ApiException catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('알림을 열지 못했습니다: ${e.message}')));
    }
  }

  @override
  Widget build(BuildContext context) {
    return RoleShell(
      key: _shell,
      tabs: [
        RoleTab(
          '현장 현황',
          Icons.dashboard_outlined,
          child: DashboardTab(
            onOpenAlerts: () => _shell.currentState?.selectTab(_alertsTab),
            onOpenWorkers: () => _shell.currentState?.selectTab(_workersTab),
          ),
        ),
        const RoleTab('작업자', Icons.groups_outlined, child: WorkersTab()),
        const RoleTab('위험 알림', Icons.notifications_outlined, child: AlertsTab()),
        const RoleTab('근무 기록', Icons.history, child: RecordsTab()),
        const RoleTab('설정', Icons.settings_outlined, child: SettingsTab()),
      ],
    );
  }
}

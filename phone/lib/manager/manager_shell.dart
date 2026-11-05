import 'package:flutter/material.dart';

import '../common/auth/role_shell.dart';

/// 관리자 화면. 탭 구성은 safe-shift.html과 같다.
class ManagerShell extends StatelessWidget {
  const ManagerShell({super.key});

  @override
  Widget build(BuildContext context) {
    return const RoleShell(
      tabs: [
        RoleTab('현장 현황', Icons.dashboard_outlined),
        RoleTab('위험 알림', Icons.notifications_outlined),
        RoleTab('작업자', Icons.groups_outlined),
      ],
    );
  }
}

import 'package:flutter/material.dart';

import '../common/auth/role_shell.dart';
import '../common/debug/watch_debug_screen.dart';

/// 작업자 화면. 탭 구성은 safe-shift.html과 같다.
class WorkerShell extends StatelessWidget {
  const WorkerShell({super.key});

  @override
  Widget build(BuildContext context) {
    return RoleShell(
      tabs: const [
        RoleTab('내 상태', Icons.favorite_outline),
        RoleTab('건강 체크', Icons.checklist),
        RoleTab('내 기록', Icons.history),
      ],
      accountItems: [
        // 1단계 워치 통신 확인 화면으로 들어가는 디버그 메뉴.
        ListTile(
          leading: const Icon(Icons.watch_outlined),
          title: const Text('워치 디버그'),
          onTap: () {
            Navigator.of(context).pop();
            Navigator.of(context).push(MaterialPageRoute(builder: (_) => const WatchDebugScreen()));
          },
        ),
      ],
    );
  }
}

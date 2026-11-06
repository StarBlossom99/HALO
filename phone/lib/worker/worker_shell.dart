import 'package:flutter/material.dart';

import '../common/auth/role_shell.dart';
import '../common/debug/watch_debug_screen.dart';
import 'worker_status_tab.dart';
import 'worker_vitals_controller.dart';

/// 작업자 화면. 탭 구성은 safe-shift 시안과 같다. 화면이 뜨면 워치 수신을 시작한다.
class WorkerShell extends StatefulWidget {
  const WorkerShell({super.key});

  @override
  State<WorkerShell> createState() => _WorkerShellState();
}

class _WorkerShellState extends State<WorkerShell> {
  @override
  void initState() {
    super.initState();
    // 수신 서비스는 로그아웃해 로그인 화면으로 돌아갈 때 끈다.
    WorkerVitalsController.instance.start();
  }

  @override
  Widget build(BuildContext context) {
    return RoleShell(
      tabs: const [
        RoleTab('내 상태', Icons.favorite_outline, child: WorkerStatusTab()),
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

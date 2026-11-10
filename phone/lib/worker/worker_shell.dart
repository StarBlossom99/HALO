import 'package:flutter/material.dart';

import '../common/auth/role_shell.dart';
import '../common/debug/watch_debug_screen.dart';
import 'collect_screen.dart';
import 'status_debug_screen.dart';
import 'vitals_export.dart';
import 'work_controller.dart';
import 'worker_records_tab.dart';
import 'worker_status_tab.dart';
import 'worker_vitals_controller.dart';

/// 작업자 화면. safe-shift 시안에서 설문용 '건강 체크' 탭을 뺐다(2026-11-06). 화면이 뜨면 워치 수신을 시작한다.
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
    // 근무 단계와 열린 사유를 주기적으로 읽는다. 판정은 네이티브 상태 엔진이 화면과 상관없이 한다(6단계).
    WorkController.instance.start();
  }

  @override
  Widget build(BuildContext context) {
    return RoleShell(
      tabs: const [
        RoleTab('내 상태', Icons.favorite_outline, child: WorkerStatusTab()),
        RoleTab('내 기록', Icons.history, child: WorkerRecordsTab()),
      ],
      accountItems: [
        // 워치를 바꾸거나 초기화해 노드 id가 바뀌었을 때 쓴다(5단계).
        ListTile(
          leading: const Icon(Icons.watch_outlined),
          title: const Text('워치 다시 등록'),
          onTap: () {
            Navigator.of(context).pop();
            openWatchReRegister(context);
          },
        ),
        // 4단계 디버그용 CSV 내보내기. 팀원이 수집 데이터를 파일로 꺼내 분석 스크립트에 넣을 때 쓴다.
        ListTile(
          leading: const Icon(Icons.download_outlined),
          title: const Text('CSV 내보내기'),
          onTap: () {
            Navigator.of(context).pop();
            exportVitalsCsv(context);
          },
        ),
        // 4단계 디버그용 '수집 기록'. 실험 중 활동 블록의 시작·끝을 남겨 CSV의 label_block 열로 합친다.
        ListTile(
          leading: const Icon(Icons.label_outline),
          title: const Text('수집 기록'),
          onTap: () {
            Navigator.of(context).pop();
            Navigator.of(context).push(MaterialPageRoute(builder: (_) => const CollectScreen()));
          },
        ),
        // 6단계 디버그용 상태 엔진 화면. 사유를 강제로 열고 닫아 서버 반영을 시험한다.
        ListTile(
          leading: const Icon(Icons.rule_outlined),
          title: const Text('상태 엔진 디버그'),
          onTap: () {
            Navigator.of(context).pop();
            Navigator.of(context).push(MaterialPageRoute(builder: (_) => const StatusDebugScreen()));
          },
        ),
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

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/api/api_client.dart';
import '../common/auth/account_setup.dart';
import '../common/auth/role_shell.dart';
import '../common/debug/watch_debug_screen.dart';
import '../common/watch/watch_link.dart';
import 'collect_screen.dart';
import 'sos_screen.dart';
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
  // 동의 화면으로 보내는 확인을 하고 있는지. 2초마다 오는 상태 갱신이 겹쳐 여러 번 보내지 않게 한다.
  bool _checkingConsent = false;

  @override
  void initState() {
    super.initState();
    // 수신 서비스는 로그아웃해 로그인 화면으로 돌아갈 때 끈다. 워치 권한을 다 물은 뒤 SOS 위치 권한을 묻는다(9단계).
    // SOS를 누른 뒤에 물으면 위치를 놓치므로 미리 묻는다. 거부해도 SOS는 위치 없이 가고, SOS 화면에서 다시 허용할 수 있다.
    WorkerVitalsController.instance.start().then((_) => _askLocationPermission());
    // 근무 단계와 열린 사유를 주기적으로 읽는다. 판정은 네이티브 상태 엔진이 화면과 상관없이 한다(6단계).
    WorkController.instance.start();
    WorkController.instance.addListener(_onWorkState);
  }

  /// SOS 위치 권한을 한 번 묻는다. 네이티브가 없는 위젯 테스트에서는 건너뛴다.
  Future<void> _askLocationPermission() async {
    try {
      await WatchLink.instance.requestLocationPermission();
    } on MissingPluginException {
      // 위젯 테스트
    } on PlatformException catch (e) {
      debugPrint('위치 권한 요청 실패: $e');
    }
  }

  @override
  void dispose() {
    WorkController.instance.removeListener(_onWorkState);
    super.dispose();
  }

  /// 앱이 열려 있는 동안 동의가 풀렸으면 동의 화면으로 보낸다(7단계, docs/guide.md "다시 동의 전의 틈" 3).
  ///
  /// 네이티브는 하트비트 응답이나 근무 시작 403으로 동의가 풀린 것을 알고 저장을 멈추지만, 화면은 앱을 켤 때·로그인할 때만
  /// 동의 화면으로 갔다. 그래서 앱이 열려 있으면 다시 동의 알림을 눌러도 동의 화면이 뜨지 않았다(2026-11-11 실기기).
  /// 네이티브 동의가 거짓인데 폰에 저장된 첫 로그인 상태는 참이면, 서버(`/api/me`)에 한 번 더 확인하고 정말 거짓일 때만 보낸다.
  /// 앱을 켤 때 네이티브 값을 잠깐 옛 값으로 읽어도 화면이 깜빡이지 않게 하기 위해서다. 서버에 닿지 못하면 다음 갱신 때 다시 본다.
  Future<void> _onWorkState() async {
    final state = WorkController.instance.state;
    if (_checkingConsent || !state.loggedIn || state.consent || !AccountSetup.instance.consentAgreed) return;
    _checkingConsent = true;
    try {
      await AccountSetup.instance.refresh();
      if (!mounted || AccountSetup.instance.consentAgreed) return;
      goToNextSetupScreen(context);
    } on ApiException {
      // 세션이 끝났으면(401) RoleShell이 로그인 화면으로 보낸다.
    } finally {
      _checkingConsent = false;
    }
  }

  @override
  Widget build(BuildContext context) {
    return RoleShell(
      // 어느 탭에서든 3초 길게 눌러 SOS를 보낸다(9단계).
      centerAction: const SosHoldButton(),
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

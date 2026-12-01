import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/api/api_client.dart';
import '../common/auth/account_setup.dart';
import '../common/auth/role_shell.dart';
import '../common/watch/watch_link.dart';
import 'sos_screen.dart';
import 'work_controller.dart';
import 'worker_home_tab.dart';
import 'worker_me_tab.dart';
import 'worker_records_tab.dart';
import 'worker_vitals_controller.dart';

/// 작업자 화면. 2026-11-17 시안 v8대로 아래 탭은 홈·기록·내 정보 3개다(예전 계정 메뉴 항목은 '내 정보'로 옮김).
/// 화면이 뜨면 워치 수신을 시작한다.
class WorkerShell extends StatefulWidget {
  const WorkerShell({super.key});

  @override
  State<WorkerShell> createState() => _WorkerShellState();
}

class _WorkerShellState extends State<WorkerShell> {
  // 동의 화면으로 보내는 확인을 하고 있는지. 2초마다 오는 상태 갱신이 겹쳐 여러 번 보내지 않게 한다.
  bool _checkingConsent = false;

  // 홈의 이름(날짜 아래)을 눌러 '내 정보' 탭으로 옮길 때 쓴다.
  final GlobalKey<RoleShellState> _shell = GlobalKey<RoleShellState>();

  @override
  void initState() {
    super.initState();
    // 수신 서비스는 로그아웃해 로그인 화면으로 돌아갈 때 끈다. 워치 권한을 다 물은 뒤 SOS 위치 권한을 묻는다(9단계).
    // SOS를 누른 뒤에 물으면 위치를 놓치므로 미리 묻는다. 거부해도 SOS는 위치 없이 가고, SOS 화면에서 다시 허용할 수 있다.
    WorkerVitalsController.instance.start().then((_) => _askLocationPermission());
    // 근무 단계와 열린 사유를 주기적으로 읽는다. 판정은 네이티브 상태 엔진이 화면과 상관없이 한다(6단계).
    WorkController.instance.start();
    WorkController.instance.addListener(_onWorkState);
    // 13단계 분석기의 최소 안전선(180 − 나이)용 출생연도를 네이티브에 남긴다. 실패해도 화면은 그대로 뜬다.
    AccountSetup.instance.syncBirthYear();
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
    // 작업자가 스스로 동의를 철회하는 중이면(14단계) 동의 화면으로 보내지 않는다.
    if (_checkingConsent || AccountSetup.instance.withdrawing) return;
    if (!state.loggedIn || state.consent || !AccountSetup.instance.consentAgreed) return;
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
      key: _shell,
      // SOS 줄(시안 v8 .sosdock)은 모든 탭에서 늘 보인다. 새 SOS는 근무 중에만 보낸다(근무 밖에는 회색, 2026-11-26).
      // 9단계 계획 "어느 탭에서든 길게 누른다"(지금 1.5초)를 따라 시안(홈 아래에만)과 달리 모든 탭에 둔다(PR #91 리뷰).
      // 계획의 "근무 단계와 상관없이 보낼 수 있다"는 2026-11-26에 "근무 중에만"으로 바뀌었다. 줄은 그대로 두어 근무 밖에도
      // 진행 중인 SOS를 열어 보고 취소할 수 있게 한다.
      dock: const SosDock(),
      tabs: [
        RoleTab('홈', Icons.home_outlined, child: WorkerHomeTab(onOpenMe: () => _shell.currentState?.selectTab(2))),
        const RoleTab('기록', Icons.show_chart, child: WorkerRecordsTab()),
        const RoleTab('내 정보', Icons.person_outline, child: WorkerMeTab()),
      ],
    );
  }
}

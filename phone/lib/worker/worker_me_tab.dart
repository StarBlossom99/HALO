import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/api/api_client.dart';
import '../common/auth/auth_service.dart';
import '../common/auth/change_password_screen.dart';
import '../common/auth/me.dart';
import '../common/auth/role_shell.dart';
import '../common/character/halo_character.dart';
import '../common/config/app_config.dart';
import '../common/debug/watch_debug_screen.dart';
import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import '../common/watch/watch_link.dart';
import 'collect_screen.dart';
import 'status_debug_screen.dart';
import 'vitals_export.dart';
import 'work_controller.dart';
import 'worker_home_tab.dart';
import 'worker_sheets.dart';
import 'worker_status_tab.dart';
import 'worker_vitals_controller.dart';

// 작업자 '내 정보' 탭(2026-11-17, 화면 시안 v8 wMe). 예전 계정 메뉴(앱 바 오른쪽)의 항목을 이 탭으로 옮겼다.
//
// - 이름·나이·사번(GET /api/me), 등록된 워치·수집 동의
// - 캐릭터 고르기(2026-12-07), 앱 권한, 수집 동의 관리, 내 데이터는 어디에 있나요?, 비밀번호 변경, 워치 다시 등록, 로그아웃
// - 시험용(팀 내부): CSV 내보내기(4단계), 수집 기록(4단계), 상태 엔진 디버그(6단계), 워치 디버그(1단계).
//   시연판 빌드(`--dart-define=DEMO_BUILD=true`)에서는 숨긴다(C-16, 2026-11-26).

/// 작업자 '내 정보' 탭.
class WorkerMeTab extends StatefulWidget {
  const WorkerMeTab({super.key});

  @override
  State<WorkerMeTab> createState() => _WorkerMeTabState();
}

class _WorkerMeTabState extends State<WorkerMeTab> {
  // 서버의 내 정보. 탭을 처음 그릴 때 읽고, 실패하면 저장된 이름만 보인다.
  late Future<Me> _me = _loadMe();

  Future<Me> _loadMe() => ApiClient.instance.get('/api/me', Me.fromJson);

  /// 새 화면을 연다.
  void _push(Widget screen) => Navigator.of(context).push(MaterialPageRoute(builder: (_) => screen));

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: Listenable.merge([WorkController.instance, WorkerVitalsController.instance]),
      builder: (context, _) {
        final consentText = WorkController.instance.state.consent ? '동의함' : '다시 동의 필요';
        return Column(
          children: [
            SsHeader(
              title: '내 정보',
              right: WatchIndicator(vitals: WorkerVitalsController.instance.vitals, now: DateTime.now()),
            ),
            Expanded(
              child: RefreshIndicator(
                onRefresh: () async {
                  setState(() => _me = _loadMe());
                  await _me.catchError((_) => const Me(name: '', employeeNo: ''));
                },
                child: ListView(
                  padding: const EdgeInsets.fromLTRB(ssPad, 8, ssPad, 24),
                  children: [
                    _ProfileCard(me: _me),
                    SsCard(
                      padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 4),
                      child: SsKvList([
                        WatchRow(unregistered: WorkerVitalsController.instance.unregisteredWatch),
                        SsKv('수집 동의', consentText,
                            valueColor: WorkController.instance.state.consent ? null : AppColors.warnInk),
                      ]),
                    ),
                    SsList(children: [
                      // 캐릭터 고르기(2026-12-07). '내 기록' 휴식 줄에 나오고 이 폰에만 저장한다.
                      ValueListenableBuilder<HaloCharacter>(
                        valueListenable: CharacterStore.instance,
                        builder: (context, character, _) => SsListItem(
                          leading: Image.asset(characterAsset(character, CharacterMood.ok),
                              width: 40, height: 40, excludeFromSemantics: true),
                          title: '캐릭터',
                          subtitle: '${character.label} · 내 기록에 나와요',
                          chevron: true,
                          onTap: () => showCharacterSheet(context),
                        ),
                      ),
                      SsListItem(
                        leading: const SsAvatar(icon: Icons.shield_outlined),
                        title: '앱 권한',
                        subtitle: '알림 · 근처 기기 · 배터리 · 위치',
                        chevron: true,
                        onTap: () => _push(const AppPermissionsScreen()),
                      ),
                      SsListItem(
                        leading: const SsAvatar(icon: Icons.verified_user_outlined),
                        title: '수집 동의 관리',
                        subtitle: '동의 내역 확인 · 동의 철회',
                        chevron: true,
                        onTap: () => showConsentManageSheet(context, consentText: consentText),
                      ),
                      SsListItem(
                        leading: const SsAvatar(icon: Icons.lock_outline),
                        title: '내 데이터는 어디에 있나요?',
                        chevron: true,
                        onTap: () => showPrivacySheet(context, consentText: consentText),
                      ),
                      SsListItem(
                        leading: const SsAvatar(icon: Icons.key_outlined),
                        title: '비밀번호 변경',
                        chevron: true,
                        onTap: () => _push(const ChangePasswordScreen(fromMenu: true)),
                      ),
                      SsListItem(
                        leading: const SsAvatar(icon: Icons.watch_outlined),
                        title: '워치 다시 등록',
                        subtitle: '워치를 바꾸거나 초기화했을 때',
                        chevron: true,
                        // 워치를 바꾸거나 초기화해 노드 id가 바뀌었을 때 쓴다(5단계).
                        onTap: () => openWatchReRegister(context),
                      ),
                      SsListItem(
                        leading: const SsAvatar(icon: Icons.logout),
                        title: '로그아웃',
                        onTap: () => logoutToLogin(context),
                      ),
                    ]),
                    // 시연판 빌드(DEMO_BUILD)에서는 시험용 메뉴를 통째로 숨긴다(C-16).
                    if (!AppConfig.demoBuild) const SsSection('시험용 (팀 내부)'),
                    if (!AppConfig.demoBuild) SsList(children: [
                      // 4단계 디버그용 CSV 내보내기. 팀원이 수집 데이터를 파일로 꺼내 분석 스크립트에 넣을 때 쓴다.
                      SsListItem(
                        leading: const SsAvatar(icon: Icons.download_outlined),
                        title: 'CSV 내보내기',
                        subtitle: '날짜를 골라 측정값을 Download 폴더에 저장',
                        chevron: true,
                        onTap: () => exportVitalsCsv(context),
                      ),
                      // 4단계 디버그용 '수집 기록'. 실험 중 활동 블록의 시작·끝을 남겨 CSV의 label_block 열로 합친다.
                      SsListItem(
                        leading: const SsAvatar(icon: Icons.label_outline),
                        title: '수집 기록',
                        subtitle: '활동 블록 · 메모 · 착용 손목',
                        chevron: true,
                        onTap: () => _push(const CollectScreen()),
                      ),
                      // 6단계 디버그용 상태 엔진 화면. 사유를 강제로 열고 닫아 서버 반영을 시험한다.
                      SsListItem(
                        leading: const SsAvatar(icon: Icons.tune),
                        title: '상태 엔진 디버그',
                        chevron: true,
                        onTap: () => _push(const StatusDebugScreen()),
                      ),
                      // 1단계 워치 통신 확인 화면.
                      SsListItem(
                        leading: const SsAvatar(icon: Icons.watch_outlined),
                        title: '워치 디버그',
                        chevron: true,
                        onTap: () => _push(const WatchDebugScreen()),
                      ),
                    ]),
                  ],
                ),
              ),
            ),
          ],
        );
      },
    );
  }
}

/// 이름·나이·사번 카드. 서버에 닿지 못하면 저장된 이름만 보인다.
class _ProfileCard extends StatelessWidget {
  const _ProfileCard({required this.me});

  final Future<Me> me;

  @override
  Widget build(BuildContext context) {
    return FutureBuilder<Me>(
      future: me,
      builder: (context, snapshot) {
        final info = snapshot.data;
        // 출생연도가 있으면 나이를 보인다. 서버는 나이를 저장하지 않고 폰이 계산한다(올해 − 출생연도, 7단계).
        final birthYear = info?.birthYear;
        final detail = info != null
            ? '사번 ${info.employeeNo}'
            : snapshot.hasError
                ? '서버에 연결할 수 없어요'
                : '불러오는 중…';
        return SsCard(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                crossAxisAlignment: CrossAxisAlignment.baseline,
                textBaseline: TextBaseline.alphabetic,
                children: [
                  Text(info?.name ?? AuthService.instance.name ?? '',
                      style: TextStyle(fontSize: 20, fontWeight: FontWeight.w800, color: AppColors.ink)),
                  if (birthYear != null) ...[
                    const SizedBox(width: 8),
                    Text('${DateTime.now().year - birthYear}세',
                        style: TextStyle(fontSize: 15, fontWeight: FontWeight.w600, color: AppColors.sub)),
                  ],
                ],
              ),
              const SizedBox(height: 4),
              Text(detail, style: TextStyle(fontSize: 13, color: AppColors.sub)),
            ],
          ),
        );
      },
    );
  }
}

/// '등록된 워치' 줄. 지금 연결된 워치가 등록 워치면 그 이름을 보인다.
///
/// 부모가 [WorkerVitalsController]를 듣고 다시 그리며 [unregistered]를 넘긴다. 연결된 워치는 [readConnected]로
/// 읽어 두기만 하고, '등록 안 된 워치 연결됨'인지는 그릴 때마다 [unregistered]로 정한다. 그래서 로그인 직후
/// 등록 워치 id가 비어 있던 틈의 판정이 풀리면 바로 워치 이름으로 바뀐다(이슈 #231).
@visibleForTesting
class WatchRow extends StatefulWidget {
  const WatchRow({super.key, required this.unregistered, this.readConnected});

  /// 컨트롤러가 '등록 안 됨'으로 본 워치. 등록 워치가 연결됐거나 연결된 워치가 없으면 null.
  final ConnectedWatch? unregistered;

  /// 연결된 워치를 읽는 함수. 테스트에서 바꿔 끼우고, 없으면 [WatchLink.connectedWatch]를 쓴다.
  final Future<ConnectedWatch?> Function()? readConnected;

  @override
  State<WatchRow> createState() => _WatchRowState();
}

class _WatchRowState extends State<WatchRow> {
  // 마지막으로 읽은 연결된 워치. 아직 못 읽었으면 [_loaded]가 거짓이다.
  ConnectedWatch? _connected;
  bool _loaded = false;

  // 읽기에 실패했을 때 보일 글자('-' 또는 '확인 못 함'). 성공하면 null.
  String? _error;

  @override
  void initState() {
    super.initState();
    _load();
  }

  @override
  void didUpdateWidget(covariant WatchRow oldWidget) {
    super.didUpdateWidget(oldWidget);
    // 부모는 측정값이 들어올 때마다 다시 그리므로, 등록 판정의 워치가 바뀐 때만 연결된 워치를 다시 읽는다.
    if (oldWidget.unregistered?.nodeId != widget.unregistered?.nodeId) _load();
  }

  /// 연결된 워치를 읽어 둔다.
  Future<void> _load() async {
    ConnectedWatch? watch;
    String? error;
    try {
      watch = await (widget.readConnected ?? WatchLink.instance.connectedWatch)();
    } on MissingPluginException {
      error = '-';
    } on PlatformException {
      error = '확인 못 함';
    }
    if (!mounted) return;
    setState(() {
      _connected = watch;
      _error = error;
      _loaded = true;
    });
  }

  @override
  Widget build(BuildContext context) {
    final String name;
    if (!_loaded) {
      name = '확인 중';
    } else if (_error != null) {
      name = _error!;
    } else if (_connected == null) {
      name = '연결 안 됨';
    } else if (widget.unregistered != null) {
      name = '등록 안 된 워치 연결됨';
    } else {
      name = _connected!.name;
    }
    return SsKv('등록된 워치', name);
  }
}

/// 앱 권한 화면(시안 wPermissions, 4단계 권한 흐름). 버튼을 누르면 Android 권한 창을 띄운다.
/// 권한별 허용 여부를 읽는 네이티브 메서드가 아직 없어 상태 표시 없이 '허용' 버튼만 둔다(허용돼 있으면 창이 뜨지 않음).
class AppPermissionsScreen extends StatelessWidget {
  const AppPermissionsScreen({super.key});

  /// 권한 요청 [request]를 부르고 실패하면 알린다.
  Future<void> _ask(BuildContext context, Future<Object?> Function() request) async {
    try {
      await request();
      await WorkerVitalsController.instance.start();
    } on PlatformException catch (e) {
      if (context.mounted) ssToast(context, e.message ?? '권한을 요청하지 못했어요');
    }
  }

  @override
  Widget build(BuildContext context) {
    final link = WatchLink.instance;
    final items = <(String, String, Future<Object?> Function())>[
      ('알림', '안전 알림과 기기 상태 안내를 받아요.', link.requestPermissions),
      ('근처 기기(블루투스)', '워치와 연결해 측정 데이터를 받아요.', link.requestPermissions),
      ('배터리 최적화 제외', '화면이 꺼져도 수신과 안전 알림을 이어 가요.', link.requestBatteryExemption),
      ('위치', 'SOS를 요청할 때만 현재 위치를 함께 보내요.', link.requestLocationPermission),
    ];
    return SsPage(
      scaffold: true,
      header: const SsHeader(title: '앱 권한', back: true),
      children: [
        Padding(
          padding: EdgeInsets.fromLTRB(0, 4, 0, 18),
          child: Text('안전 모니터링에 필요한 권한을 확인해 주세요.', style: TextStyle(fontSize: 13, color: AppColors.sub)),
        ),
        for (final (title, detail, request) in items)
          SsCard(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Expanded(
                      child: Text(title, style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: AppColors.ink)),
                    ),
                    SsButton('허용', small: true, kind: SsButtonKind.line, onPressed: () => _ask(context, request)),
                  ],
                ),
                const SizedBox(height: 8),
                Text(detail, style: TextStyle(fontSize: 13, height: 1.65, color: AppColors.sub)),
              ],
            ),
          ),
        const SsInfo(
          icon: Icons.place_outlined,
          child: Text('위치 권한이 없어도 SOS를 보낼 수 있어요. 이때는 근무 구역을 기준으로 도움을 요청해요.'),
        ),
      ],
    );
  }
}

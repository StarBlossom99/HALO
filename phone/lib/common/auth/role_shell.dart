import 'dart:async';

import 'package:flutter/material.dart';

import '../api/api_client.dart';
import '../theme/app_colors.dart';
import '../ui/ss.dart';
import 'auth_service.dart';
import 'login_screen.dart';

/// 하단 탭 1개의 이름, 아이콘, 내용.
class RoleTab {
  const RoleTab(this.label, this.icon, {required this.child, this.title, this.ownHeader = true});

  /// 아래 탭 줄의 이름.
  final String label;
  final IconData icon;
  final Widget child;

  /// 화면 머리 제목. 없으면 [label]이다. [ownHeader]가 참이면 쓰지 않는다.
  final String? title;

  /// 탭 내용이 머리([SsHeader])를 직접 그리는지. 거짓이면 뼈대가 [title]로 머리를 그려 준다.
  final bool ownHeader;
}

/// 로그아웃하고 쌓인 화면을 모두 닫은 뒤 로그인 화면으로 간다. 작업자 '내 정보'와 관리자 '더보기'에서 쓴다.
Future<void> logoutToLogin(BuildContext context) async {
  final navigator = Navigator.of(context);
  await AuthService.instance.logout();
  navigator.pushAndRemoveUntil(MaterialPageRoute(builder: (_) => const LoginScreen()), (_) => false);
}

/// 작업자·관리자 화면의 공통 뼈대(시안 v8 .screen + .tabbar). 아래 탭 줄과 세션 만료 처리를 맡는다.
///
/// 2026-11-17 시안 v8에 맞춰 위쪽 앱 바와 계정 메뉴를 없앴다. 계정 메뉴의 항목(로그아웃, 디버그 메뉴 등)은 작업자 '내 정보' 탭과
/// 관리자 '더보기' 탭으로 옮겼다.
class RoleShell extends StatefulWidget {
  const RoleShell({super.key, required this.tabs, this.badges = const {}, this.dock});

  /// 아래 탭 목록.
  final List<RoleTab> tabs;

  /// 탭 번호별 빨간 숫자(관리자 '알림' 탭의 확인 필요 수).
  final Map<int, int> badges;

  /// 모든 탭에서 탭 줄 바로 위에 늘 보이는 줄(작업자 SOS 줄). 없으면 null.
  /// 9단계 계획 "어느 탭에서든 길게 누른다"(지금 1.5초)를 지키려고 탭 안이 아니라 뼈대에 둔다(PR #91 리뷰).
  final Widget? dock;

  @override
  State<RoleShell> createState() => RoleShellState();
}

/// [RoleShell]의 상태. 다른 탭으로 옮겨야 할 때 [selectTab]을 부른다(관리자 현황의 '전체 보기' 등).
class RoleShellState extends State<RoleShell> {
  int _tabIndex = 0;
  late final StreamSubscription<void> _sessionExpired;

  /// [index]번 탭으로 옮긴다.
  void selectTab(int index) {
    if (index < 0 || index >= widget.tabs.length) return;
    setState(() => _tabIndex = index);
  }

  @override
  void initState() {
    super.initState();
    // refresh 토큰까지 만료되면 ApiClient가 세션을 지우고 알려 준다.
    _sessionExpired = ApiClient.instance.onSessionExpired.listen((_) => _goToLogin());
  }

  @override
  void dispose() {
    _sessionExpired.cancel();
    super.dispose();
  }

  /// 쌓인 화면을 모두 닫고 로그인 화면으로 간다.
  void _goToLogin() {
    if (!mounted) return;
    Navigator.of(context).pushAndRemoveUntil(
      MaterialPageRoute(builder: (_) => const LoginScreen()),
      (_) => false,
    );
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      backgroundColor: AppColors.bg,
      body: SafeArea(
        bottom: false,
        child: Column(
          children: [
            Expanded(
              // 탭을 옮겨도 각 탭의 상태가 유지되도록 모두 만들어 둔다.
              child: IndexedStack(
                index: _tabIndex,
                children: [
                  for (final tab in widget.tabs)
                    tab.ownHeader
                        ? tab.child
                        : Column(
                            children: [
                              SsHeader(title: tab.title ?? tab.label),
                              Expanded(child: tab.child),
                            ],
                          ),
                ],
              ),
            ),
            // 탭을 옮겨도 그대로 있는 줄(작업자 SOS).
            if (widget.dock != null) widget.dock!,
          ],
        ),
      ),
      bottomNavigationBar: SsTabBar(
        items: [for (final tab in widget.tabs) (tab.label, tab.icon)],
        index: _tabIndex,
        badges: widget.badges,
        onSelect: selectTab,
      ),
    );
  }
}

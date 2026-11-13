import 'dart:async';

import 'package:flutter/material.dart';

import '../api/api_client.dart';
import '../theme/app_colors.dart';
import '../theme/app_text_styles.dart';
import 'auth_service.dart';
import 'login_screen.dart';
import 'me.dart';

/// 하단 탭 1개의 이름, 아이콘, 내용.
class RoleTab {
  const RoleTab(this.label, this.icon, {this.child});

  final String label;
  final IconData icon;

  /// 탭 내용. 아직 만들지 않은 탭은 null이다.
  final Widget? child;
}

/// 작업자·관리자 화면의 공통 뼈대. 하단 탭, 계정 메뉴, 세션 만료 처리를 맡는다.
class RoleShell extends StatefulWidget {
  const RoleShell({super.key, required this.tabs, this.accountItems = const [], this.centerAction});

  /// 하단 탭 목록. 내용은 이후 단계에서 채운다.
  final List<RoleTab> tabs;

  /// 계정 메뉴의 로그아웃 위에 넣을 항목.
  final List<Widget> accountItems;

  /// 하단 탭 위 가운데에 띄울 버튼. 작업자 화면의 SOS 버튼(9단계, 시안 v6의 하단 가운데 SOS)이고 관리자는 없다.
  /// 어느 탭에서든 바로 누를 수 있게 탭 내용이 아니라 뼈대에 둔다.
  final Widget? centerAction;

  @override
  State<RoleShell> createState() => RoleShellState();
}

/// [RoleShell]의 상태. 관리자 현황 화면의 숫자 칸처럼 다른 탭으로 옮겨야 할 때 [selectTab]을 부른다(7단계).
class RoleShellState extends State<RoleShell> {
  int _tabIndex = 0;

  /// [index]번 탭으로 옮긴다.
  void selectTab(int index) {
    if (index < 0 || index >= widget.tabs.length) return;
    setState(() => _tabIndex = index);
  }
  late final StreamSubscription<void> _sessionExpired;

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

  /// 로그아웃 메뉴.
  Future<void> _logout() async {
    await AuthService.instance.logout();
    _goToLogin();
  }

  /// 계정 메뉴를 연다. 열 때마다 서버에서 내 정보를 읽으므로 토큰 자동 갱신도 이때 일어난다.
  void _openAccountMenu() {
    final me = ApiClient.instance.get('/api/me', Me.fromJson);
    showModalBottomSheet<void>(
      context: context,
      backgroundColor: AppColors.surfaceContainer,
      builder: (sheetContext) => SafeArea(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            _AccountHeader(me: me),
            const Divider(height: 1),
            ...widget.accountItems,
            ListTile(
              leading: const Icon(Icons.logout),
              title: const Text('로그아웃'),
              onTap: () {
                Navigator.of(sheetContext).pop();
                _logout();
              },
            ),
          ],
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: Text(widget.tabs[_tabIndex].label),
        actions: [
          IconButton(
            tooltip: '계정',
            icon: const Icon(Icons.account_circle_outlined),
            onPressed: _openAccountMenu,
          ),
        ],
      ),
      // 탭을 옮겨도 각 탭의 상태가 유지되도록 모두 만들어 둔다.
      body: IndexedStack(
        index: _tabIndex,
        children: [
          for (final tab in widget.tabs)
            tab.child ?? Center(child: Text('${tab.label} 준비 중', style: AppTextStyles.bodyLg)),
        ],
      ),
      floatingActionButton: widget.centerAction,
      floatingActionButtonLocation: FloatingActionButtonLocation.centerFloat,
      bottomNavigationBar: NavigationBar(
        selectedIndex: _tabIndex,
        onDestinationSelected: (index) => setState(() => _tabIndex = index),
        destinations: [
          for (final tab in widget.tabs) NavigationDestination(icon: Icon(tab.icon), label: tab.label),
        ],
      ),
    );
  }
}

/// 계정 메뉴 맨 위의 이름과 사번. 서버에 닿지 못하면 저장된 이름만 보여 준다.
class _AccountHeader extends StatelessWidget {
  const _AccountHeader({required this.me});

  final Future<Me> me;

  @override
  Widget build(BuildContext context) {
    return FutureBuilder<Me>(
      future: me,
      builder: (context, snapshot) {
        final info = snapshot.data;
        final String detail;
        if (info != null) {
          // 출생연도가 있으면(작업자, 7단계) 나이를 함께 보인다. 서버는 나이를 저장하지 않고 폰이 출생연도로 계산한다
          // (13단계 최소 안전선 180 − 나이와 같은 셈: 올해 − 출생연도).
          final birthYear = info.birthYear;
          detail = birthYear == null ? info.employeeNo : '${info.employeeNo} · ${DateTime.now().year - birthYear}세';
        } else if (snapshot.hasError) {
          detail = '서버에 연결할 수 없습니다';
        } else {
          detail = '불러오는 중...';
        }
        return ListTile(
          leading: const Icon(Icons.account_circle),
          title: Text(info?.name ?? AuthService.instance.name ?? ''),
          subtitle: Text(detail),
        );
      },
    );
  }
}

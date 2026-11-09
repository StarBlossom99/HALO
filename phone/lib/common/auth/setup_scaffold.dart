import 'package:flutter/material.dart';

import '../theme/app_text_styles.dart';
import 'auth_service.dart';
import 'login_screen.dart';

/// 첫 로그인 흐름 화면의 공통 뼈대. 마치기 전에는 뒤로 가기로 빠져나갈 수 없고, 로그아웃만 할 수 있다.
class SetupScaffold extends StatelessWidget {
  const SetupScaffold({super.key, required this.title, required this.description, required this.child, this.canLeave = false});

  /// 화면 제목.
  final String title;

  /// 제목 아래 안내 문구.
  final String description;

  /// 화면 내용.
  final Widget child;

  /// 뒤로 가기를 허용할지. '워치 다시 등록'처럼 작업자 화면에서 들어온 경우에만 참이다.
  final bool canLeave;

  @override
  Widget build(BuildContext context) {
    return PopScope(
      canPop: canLeave,
      child: Scaffold(
        appBar: AppBar(
          title: Text(title),
          automaticallyImplyLeading: canLeave,
          actions: [
            if (!canLeave)
              TextButton(
                onPressed: () => logoutToLoginScreen(context),
                child: const Text('로그아웃'),
              ),
          ],
        ),
        body: SafeArea(
          child: ListView(
            padding: const EdgeInsets.all(24),
            children: [
              Text(description, style: AppTextStyles.bodyLg),
              const SizedBox(height: 24),
              child,
            ],
          ),
        ),
      ),
    );
  }
}

/// 로그아웃하고 쌓인 화면을 모두 닫은 뒤 로그인 화면으로 간다. 수신 서비스와 첫 로그인 상태는 로그인 화면이 지운다.
Future<void> logoutToLoginScreen(BuildContext context) async {
  await AuthService.instance.logout();
  if (!context.mounted) return;
  Navigator.of(context).pushAndRemoveUntil(
    MaterialPageRoute(builder: (_) => const LoginScreen()),
    (_) => false,
  );
}

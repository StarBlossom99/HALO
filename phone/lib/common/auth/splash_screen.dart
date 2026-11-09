import 'package:flutter/material.dart';

import '../api/api_client.dart';
import '../theme/app_colors.dart';
import '../theme/app_text_styles.dart';
import 'account_setup.dart';
import 'auth_service.dart';
import 'login_screen.dart';
import 'role_home.dart';

/// 앱 시작 화면. 저장된 세션을 확인해 자동 로그인하거나 로그인 화면으로 보낸다.
class SplashScreen extends StatefulWidget {
  const SplashScreen({super.key});

  @override
  State<SplashScreen> createState() => _SplashScreenState();
}

class _SplashScreenState extends State<SplashScreen> {
  @override
  void initState() {
    super.initState();
    _navigateNext();
  }

  /// 저장된 세션을 확인한다. 들어갈 수 있으면 첫 로그인 흐름의 다음 화면이나 역할별 화면을, 아니면 null을 돌려준다.
  ///
  /// 서버가 토큰을 거절했을 때만 세션을 지운다. 서버가 꺼져 있거나 통신이 안 되면 세션을 유지하고, 첫 로그인
  /// 상태는 폰에 저장된 값으로 정한다. 토큰은 다음 API 호출의 401 처리에서 다시 갱신한다.
  Future<Widget?> _restoredHome() async {
    final auth = AuthService.instance;
    if (!auth.isLoggedIn) return null;
    final outcome = await auth.refreshSession();
    if (outcome == RefreshOutcome.rejected || homeForRole(auth.role) == null) {
      await auth.logout();
      return null;
    }
    final setup = AccountSetup.instance;
    await setup.load();
    try {
      await setup.refresh();
    } on ApiException {
      // 401은 세션이 끝났다는 뜻이다. ApiClient가 이미 세션을 지웠다.
      return null;
    }
    return screenForNextStep();
  }

  /// 다음 화면으로 넘어간다. 확인이 실패하거나 멈춰도 시작 화면에 갇히지 않게 로그인 화면으로 보낸다.
  Future<void> _navigateNext() async {
    Widget? home;
    try {
      home = await _restoredHome().timeout(const Duration(seconds: 15));
    } catch (e) {
      debugPrint('세션 확인 실패, 로그인 화면으로 이동: $e');
    }
    if (!mounted) return;
    Navigator.of(context).pushReplacement(
      MaterialPageRoute(builder: (_) => home ?? const LoginScreen()),
    );
  }

  @override
  Widget build(BuildContext context) {
    return const Scaffold(
      body: Center(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            Text('SAFE SHIFT', style: AppTextStyles.headlineLg),
            SizedBox(height: 24),
            SizedBox(
              width: 24,
              height: 24,
              child: CircularProgressIndicator(strokeWidth: 2, color: AppColors.primary),
            ),
          ],
        ),
      ),
    );
  }
}

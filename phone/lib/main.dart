import 'package:flutter/material.dart';

import 'common/auth/auth_service.dart';
import 'common/auth/splash_screen.dart';
import 'common/theme/app_theme.dart';

/// 저장된 세션을 읽은 뒤 앱을 띄운다. 첫 화면이 세션 유무로 갈리기 때문이다.
Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  await AuthService.instance.restoreSession();
  runApp(const SafeShiftApp());
}

/// 앱 최상위 위젯.
class SafeShiftApp extends StatelessWidget {
  const SafeShiftApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'SAFE SHIFT',
      theme: AppTheme.darkTheme,
      // 스플래시 → 로그인 → 역할별 탭 순서로 이동한다.
      home: const SplashScreen(),
    );
  }
}

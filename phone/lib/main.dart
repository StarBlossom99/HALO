import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'common/auth/auth_service.dart';
import 'common/auth/splash_screen.dart';
import 'common/theme/app_colors.dart';
import 'common/theme/app_theme.dart';

/// 저장된 세션을 읽은 뒤 앱을 띄운다. 첫 화면이 세션 유무로 갈리기 때문이다.
Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  await AuthService.instance.restoreSession();
  runApp(const SafeShiftApp());
}

/// 앱 최상위 위젯. 폰의 밝은·어두운 모드 설정을 따라 색 한 벌을 고른다(2026-11-17, 시안 v8의 :root·.dark).
class SafeShiftApp extends StatefulWidget {
  const SafeShiftApp({super.key});

  @override
  State<SafeShiftApp> createState() => _SafeShiftAppState();
}

class _SafeShiftAppState extends State<SafeShiftApp> with WidgetsBindingObserver {
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _applyPlatformBrightness();
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  /// 폰 설정에서 밝은·어두운 모드를 바꾸면 불린다.
  @override
  void didChangePlatformBrightness() {
    _applyPlatformBrightness();
    setState(() {});
    // 색은 AppColors getter로 읽고 const 위젯은 다시 그려지지 않으므로, 열려 있는 모든 화면을 다시 그리게 한다.
    // 화면 상태(입력 중인 값, 열린 화면)는 그대로 남는다.
    WidgetsBinding.instance.addPostFrameCallback((_) {
      void rebuild(Element element) {
        element.markNeedsBuild();
        element.visitChildren(rebuild);
      }

      WidgetsBinding.instance.rootElement?.visitChildren(rebuild);
    });
  }

  /// 지금 폰 설정으로 색 한 벌과 상태 표시줄 아이콘 색을 정한다.
  void _applyPlatformBrightness() {
    final dark = WidgetsBinding.instance.platformDispatcher.platformBrightness == Brightness.dark;
    AppColors.use(dark ? AppPalette.dark : AppPalette.light);
    SystemChrome.setSystemUIOverlayStyle(
      (dark ? SystemUiOverlayStyle.light : SystemUiOverlayStyle.dark).copyWith(
        statusBarColor: Colors.transparent,
        systemNavigationBarColor: AppColors.card,
        systemNavigationBarIconBrightness: dark ? Brightness.light : Brightness.dark,
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'SAFE SHIFT',
      theme: AppTheme.current,
      // 스플래시 → 로그인 → 역할별 탭 순서로 이동한다.
      home: const SplashScreen(),
    );
  }
}

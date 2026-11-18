import 'package:flutter/material.dart';

import '../theme/app_colors.dart';
import '../theme/app_text_styles.dart';
import '../ui/ss.dart';
import 'auth_service.dart';
import 'login_screen.dart';

/// 첫 로그인 흐름 화면의 공통 뼈대(2026-11-17 시안 v8 wPw·wConsent·wWatch 배치). 마치기 전에는 뒤로 가기로 빠져나갈 수 없고,
/// 오른쪽 위 '로그아웃'만 할 수 있다. [canLeave]면(내 정보에서 연 비밀번호 변경·워치 다시 등록) 왼쪽 위에 '뒤로'를 둔다.
class SetupScaffold extends StatelessWidget {
  const SetupScaffold({
    super.key,
    required this.title,
    required this.description,
    required this.child,
    this.canLeave = false,
    this.eyebrow,
    this.top,
  });

  /// 큰 제목(시안 26px 800). 줄을 바꾸려면 \n을 넣는다.
  final String title;

  /// 제목 아래 안내 문구.
  final String description;

  /// 화면 내용.
  final Widget child;

  /// 뒤로 가기를 허용할지. '워치 다시 등록'처럼 작업자 화면에서 들어온 경우에만 참이다.
  final bool canLeave;

  /// 제목 위 작은 파란 글(예: '처음 오셨네요').
  final String? eyebrow;

  /// 제목 위에 둘 위젯(동의 화면의 방패 아이콘 등).
  final Widget? top;

  @override
  Widget build(BuildContext context) {
    return PopScope(
      canPop: canLeave,
      child: Scaffold(
        backgroundColor: AppColors.bg,
        body: SafeArea(
          child: Column(
            children: [
              Padding(
                padding: const EdgeInsets.fromLTRB(ssPad - 8, 4, ssPad - 4, 0),
                child: Row(
                  children: [
                    if (canLeave)
                      TextButton.icon(
                        onPressed: () => Navigator.of(context).maybePop(),
                        icon: Icon(Icons.chevron_left, color: AppColors.ink),
                        label: Text('뒤로', style: TextStyle(fontSize: 16, color: AppColors.ink)),
                      ),
                    const Spacer(),
                    if (!canLeave)
                      TextButton(
                        onPressed: () => logoutToLoginScreen(context),
                        child: Text('로그아웃', style: TextStyle(color: AppColors.sub)),
                      ),
                  ],
                ),
              ),
              Expanded(
                child: ListView(
                  padding: const EdgeInsets.fromLTRB(ssPad, 14, ssPad, 24),
                  children: [
                    if (top != null) ...[top!, const SizedBox(height: 18)],
                    if (eyebrow != null)
                      Padding(
                        padding: const EdgeInsets.only(bottom: 8),
                        child: Text(
                          eyebrow!,
                          style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: AppColors.brand),
                        ),
                      ),
                    Text(title, style: AppTextStyles.display),
                    const SizedBox(height: 8),
                    Text(description, style: AppTextStyles.caption),
                    const SizedBox(height: 24),
                    child,
                  ],
                ),
              ),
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

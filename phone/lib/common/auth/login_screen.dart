import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../api/api_client.dart';
import '../theme/app_colors.dart';
import '../theme/app_text_styles.dart';
import '../watch/watch_link.dart';
import 'account_setup.dart';
import 'auth_service.dart';
import 'role_home.dart';

/// 로그인 화면. 회원가입은 없고 미리 만든 계정으로만 들어온다.
class LoginScreen extends StatefulWidget {
  const LoginScreen({super.key});

  @override
  State<LoginScreen> createState() => _LoginScreenState();
}

class _LoginScreenState extends State<LoginScreen> {
  // 지난번 아이디를 미리 채운다. 비밀번호는 저장하지 않는다.
  late final _loginIdController = TextEditingController(text: AuthService.instance.loginId ?? '');
  final _passwordController = TextEditingController();
  bool _obscurePassword = true;
  bool _submitting = false;

  // 화면에 보여 주는 오류 문구. 없으면 null이다.
  String? _error;

  @override
  void initState() {
    super.initState();
    _stopWatchReception();
  }

  /// 로그인 화면에 왔다면 세션이 없으므로 작업자 수신 서비스를 끄고 첫 로그인 상태 복사본을 지운다.
  /// 로그아웃, 세션 만료, 시작 시 토큰 거절이 모두 여기로 온다. 네이티브는 이때 동의·등록 워치도 지워
  /// 다음 로그인 전까지 워치 데이터를 저장하지 않는다.
  Future<void> _stopWatchReception() async {
    await AccountSetup.instance.clear();
    try {
      await WatchLink.instance.stopVitalsService();
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트에서는 끌 서비스가 없다.
    }
  }

  @override
  void dispose() {
    _loginIdController.dispose();
    _passwordController.dispose();
    super.dispose();
  }

  /// 로그인 버튼. 성공하면 서버에서 첫 로그인 상태를 읽고, 비밀번호 변경·동의·워치 등록 중 남은 화면이나
  /// 역할별 화면으로 이동한다.
  Future<void> _login() async {
    final loginId = _loginIdController.text.trim();
    final password = _passwordController.text;
    if (loginId.isEmpty || password.isEmpty) {
      setState(() => _error = '아이디와 비밀번호를 입력해 주세요.');
      return;
    }

    setState(() {
      _submitting = true;
      _error = null;
    });
    final result = await AuthService.instance.login(loginId, password);
    if (!mounted) return;

    if (!result.success || homeForRole(AuthService.instance.role) == null) {
      setState(() {
        _submitting = false;
        _error = result.message ?? '이 계정은 앱을 사용할 수 없습니다.';
      });
      return;
    }
    try {
      await AccountSetup.instance.refresh();
    } on ApiException catch (e) {
      if (!mounted) return;
      setState(() {
        _submitting = false;
        _error = e.message;
      });
      return;
    }
    if (!mounted) return;
    goToNextSetupScreen(context);
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: SafeArea(
        child: Center(
          child: SingleChildScrollView(
            padding: const EdgeInsets.all(24),
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 420),
              child: Container(
                padding: const EdgeInsets.all(24),
                decoration: BoxDecoration(
                  color: AppColors.surfaceContainer,
                  borderRadius: BorderRadius.circular(12),
                  border: Border.all(color: AppColors.surfaceContainerHighest),
                ),
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    const Text('SAFE SHIFT', textAlign: TextAlign.center, style: AppTextStyles.headlineMd),
                    const SizedBox(height: 32),
                    _LabeledField(
                      label: '아이디',
                      controller: _loginIdController,
                      icon: Icons.badge_outlined,
                    ),
                    const SizedBox(height: 16),
                    _LabeledField(
                      label: '비밀번호',
                      controller: _passwordController,
                      icon: Icons.lock_outline,
                      obscureText: _obscurePassword,
                      trailing: IconButton(
                        tooltip: _obscurePassword ? '비밀번호 보기' : '비밀번호 숨기기',
                        icon: Icon(
                          _obscurePassword ? Icons.visibility_outlined : Icons.visibility_off_outlined,
                          color: AppColors.outline,
                          size: 20,
                        ),
                        onPressed: () => setState(() => _obscurePassword = !_obscurePassword),
                      ),
                    ),
                    if (_error != null) ...[
                      const SizedBox(height: 16),
                      Text(_error!, style: AppTextStyles.bodyMd.copyWith(color: AppColors.error)),
                    ],
                    const SizedBox(height: 24),
                    FilledButton(
                      onPressed: _submitting ? null : _login,
                      style: FilledButton.styleFrom(
                        padding: const EdgeInsets.symmetric(vertical: 14),
                        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(8)),
                      ),
                      child: _submitting
                          ? const SizedBox(
                              width: 20,
                              height: 20,
                              child: CircularProgressIndicator(strokeWidth: 2),
                            )
                          : const Text('로그인'),
                    ),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

/// 위에 이름표가 붙은 입력칸.
class _LabeledField extends StatelessWidget {
  const _LabeledField({
    required this.label,
    required this.controller,
    required this.icon,
    this.obscureText = false,
    this.trailing,
  });

  final String label;
  final TextEditingController controller;
  final IconData icon;
  final bool obscureText;

  /// 입력칸 오른쪽 버튼.
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text(label, style: AppTextStyles.labelSm),
        const SizedBox(height: 6),
        TextField(
          controller: controller,
          obscureText: obscureText,
          autocorrect: false,
          enableSuggestions: false,
          style: AppTextStyles.bodyMd,
          decoration: InputDecoration(
            prefixIcon: Icon(icon, color: AppColors.outline, size: 20),
            suffixIcon: trailing,
            filled: true,
            fillColor: AppColors.surfaceContainerLow,
            contentPadding: const EdgeInsets.symmetric(vertical: 14),
            border: OutlineInputBorder(borderRadius: BorderRadius.circular(8)),
          ),
        ),
      ],
    );
  }
}

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../api/api_client.dart';
import '../theme/app_colors.dart';
import '../theme/app_text_styles.dart';
import '../ui/ss.dart';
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
    // 시안 v8 wLogin: 로고, 큰 안내 제목, 입력 칸 두 개, 오류 상자, 로그인 버튼, 아래 안내.
    return Scaffold(
      backgroundColor: AppColors.bg,
      body: SafeArea(
        child: Center(
          child: SingleChildScrollView(
            padding: const EdgeInsets.fromLTRB(ssPad, 40, ssPad, 24),
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 420),
              child: AutofillGroup(
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  crossAxisAlignment: CrossAxisAlignment.stretch,
                  children: [
                    // .logo: 파란 방패 칸 + SAFE SHIFT.
                    Row(
                      children: [
                        Container(
                          width: 44,
                          height: 44,
                          decoration: BoxDecoration(color: AppColors.brand, borderRadius: BorderRadius.circular(14)),
                          child: Icon(Icons.verified_user_outlined, color: AppColors.brandInk, size: 26),
                        ),
                        const SizedBox(width: 10),
                        Text(
                          'SAFE SHIFT',
                          style: TextStyle(fontSize: 22, fontWeight: FontWeight.w900, letterSpacing: -0.44, color: AppColors.ink),
                        ),
                      ],
                    ),
                    const SizedBox(height: 28),
                    Text('안전한 근무를 위해\n로그인해 주세요', style: AppTextStyles.display),
                    const SizedBox(height: 8),
                    Text('계정은 회사에서 미리 만들어 드려요.', style: AppTextStyles.caption),
                    const SizedBox(height: 28),
                    TextField(
                      controller: _loginIdController,
                      autocorrect: false,
                      enableSuggestions: false,
                      autofillHints: const [AutofillHints.username],
                      style: const TextStyle(fontSize: 16),
                      decoration: const InputDecoration(hintText: '아이디'),
                    ),
                    const SizedBox(height: 10),
                    TextField(
                      controller: _passwordController,
                      obscureText: _obscurePassword,
                      autocorrect: false,
                      enableSuggestions: false,
                      autofillHints: const [AutofillHints.password],
                      onSubmitted: (_) => _submitting ? null : _login(),
                      style: const TextStyle(fontSize: 16),
                      decoration: InputDecoration(
                        hintText: '비밀번호',
                        suffixIcon: IconButton(
                          tooltip: _obscurePassword ? '비밀번호 보기' : '비밀번호 숨기기',
                          icon: Icon(
                            _obscurePassword ? Icons.visibility_outlined : Icons.visibility_off_outlined,
                            color: AppColors.sub,
                            size: 22,
                          ),
                          onPressed: () => setState(() => _obscurePassword = !_obscurePassword),
                        ),
                      ),
                    ),
                    if (_error != null)
                      Container(
                        margin: const EdgeInsets.only(top: 8),
                        padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
                        decoration: BoxDecoration(color: AppColors.sosBg, borderRadius: BorderRadius.circular(12)),
                        child: Text(_error!, style: TextStyle(fontSize: 13, height: 1.5, color: AppColors.sosInk)),
                      ),
                    const SizedBox(height: 16),
                    SsButton('로그인', busy: _submitting, onPressed: _login),
                    const SizedBox(height: 18),
                    Text(
                      '비밀번호를 잊었다면 관리자에게 문의하세요',
                      textAlign: TextAlign.center,
                      style: AppTextStyles.caption,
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

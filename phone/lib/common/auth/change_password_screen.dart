import 'package:flutter/material.dart';

import '../api/api_client.dart';
import '../theme/app_colors.dart';
import '../theme/app_text_styles.dart';
import 'account_setup.dart';
import 'setup_scaffold.dart';

/// 첫 로그인 때 임시 비밀번호를 바꾸는 화면(5단계). 바꾸기 전에는 다른 화면으로 갈 수 없다. 작업자·관리자 공통이다.
class ChangePasswordScreen extends StatefulWidget {
  const ChangePasswordScreen({super.key});

  @override
  State<ChangePasswordScreen> createState() => _ChangePasswordScreenState();
}

class _ChangePasswordScreenState extends State<ChangePasswordScreen> {
  final _current = TextEditingController();
  final _next = TextEditingController();
  final _confirm = TextEditingController();
  bool _submitting = false;

  // 화면에 보여 주는 오류 문구. 없으면 null이다.
  String? _error;

  @override
  void dispose() {
    _current.dispose();
    _next.dispose();
    _confirm.dispose();
    super.dispose();
  }

  /// 입력을 먼저 폰에서 검사하고 서버로 보낸다. 서버도 같은 규칙으로 다시 검사한다.
  Future<void> _submit() async {
    final current = _current.text;
    final next = _next.text;
    String? error;
    if (current.isEmpty) {
      error = '지금 비밀번호를 입력해 주세요';
    } else if (next != _confirm.text) {
      error = '새 비밀번호가 서로 다릅니다';
    } else if (next == current) {
      error = '지금 비밀번호와 다른 비밀번호를 입력해 주세요';
    } else {
      error = passwordViolation(next);
    }
    if (error != null) {
      setState(() => _error = error);
      return;
    }

    setState(() {
      _submitting = true;
      _error = null;
    });
    try {
      await ApiClient.instance.post('/api/auth/password', {'currentPassword': current, 'newPassword': next}, (_) {});
      await AccountSetup.instance.markPasswordChanged();
      if (mounted) goToNextSetupScreen(context);
    } on ApiException catch (e) {
      if (mounted) {
        setState(() {
          _submitting = false;
          _error = e.message;
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    return SetupScaffold(
      title: '비밀번호 변경',
      description: '처음 받은 비밀번호를 내 비밀번호로 바꿔 주세요. 8자 이상, 영문과 숫자를 모두 넣어야 합니다.',
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          _PasswordField(label: '지금 비밀번호', controller: _current),
          const SizedBox(height: 16),
          _PasswordField(label: '새 비밀번호', controller: _next),
          const SizedBox(height: 16),
          _PasswordField(label: '새 비밀번호 확인', controller: _confirm),
          if (_error != null) ...[
            const SizedBox(height: 16),
            Text(_error!, style: AppTextStyles.bodyMd.copyWith(color: AppColors.error)),
          ],
          const SizedBox(height: 24),
          FilledButton(
            onPressed: _submitting ? null : _submit,
            child: _submitting
                ? const SizedBox(width: 20, height: 20, child: CircularProgressIndicator(strokeWidth: 2))
                : const Text('바꾸기'),
          ),
        ],
      ),
    );
  }
}

/// 이름표가 붙은 비밀번호 입력칸. 입력 내용은 가린다.
class _PasswordField extends StatelessWidget {
  const _PasswordField({required this.label, required this.controller});

  final String label;
  final TextEditingController controller;

  @override
  Widget build(BuildContext context) {
    return TextField(
      controller: controller,
      obscureText: true,
      autocorrect: false,
      enableSuggestions: false,
      style: AppTextStyles.bodyMd,
      decoration: InputDecoration(
        labelText: label,
        filled: true,
        fillColor: AppColors.surfaceContainerLow,
        border: OutlineInputBorder(borderRadius: BorderRadius.circular(8)),
      ),
    );
  }
}

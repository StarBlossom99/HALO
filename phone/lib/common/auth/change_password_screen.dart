import 'package:flutter/material.dart';

import '../api/api_client.dart';
import '../theme/app_colors.dart';
import '../ui/ss.dart';
import 'account_setup.dart';
import 'setup_scaffold.dart';

/// 비밀번호 변경 화면(5단계, 2026-11-17 시안 v8 wPw). 첫 로그인 때 임시 비밀번호를 바꾸고(바꾸기 전에는 다른 화면으로 갈 수 없음),
/// 작업자 '내 정보'의 '비밀번호 변경'에서도 연다([fromMenu]). 작업자·관리자 공통이다.
///
/// 시안처럼 규칙 줄(8~64자, 영문·숫자, 지금과 다르게, 두 번 똑같이)이 입력하는 대로 초록으로 바뀐다. 규칙은 서버와 같고
/// ([passwordViolation]), 서버도 다시 검사한다.
class ChangePasswordScreen extends StatefulWidget {
  const ChangePasswordScreen({super.key, this.fromMenu = false});

  /// 메뉴에서 열었는지. 참이면 뒤로 갈 수 있고 바꾸면 원래 화면으로 돌아간다.
  final bool fromMenu;

  @override
  State<ChangePasswordScreen> createState() => _ChangePasswordScreenState();
}

class _ChangePasswordScreenState extends State<ChangePasswordScreen> {
  final _current = TextEditingController();
  final _next = TextEditingController();
  final _confirm = TextEditingController();
  bool _submitting = false;

  // 화면에 보여 주는 서버 오류 문구. 없으면 null이다.
  String? _error;

  @override
  void dispose() {
    _current.dispose();
    _next.dispose();
    _confirm.dispose();
    super.dispose();
  }

  // 시안 규칙 줄의 판정.
  bool get _lengthOk => _next.text.length >= 8 && _next.text.length <= 64;
  bool get _mixOk => RegExp(r'[A-Za-z]').hasMatch(_next.text) && RegExp(r'[0-9]').hasMatch(_next.text);
  bool get _differentOk => _next.text.isNotEmpty && _next.text != _current.text;
  bool get _sameOk => _next.text.isNotEmpty && _next.text == _confirm.text;
  bool get _ready =>
      _current.text.isNotEmpty && _lengthOk && _mixOk && _differentOk && _sameOk && passwordViolation(_next.text) == null;

  /// 서버로 보낸다. 서버도 같은 규칙으로 다시 검사한다.
  Future<void> _submit() async {
    setState(() {
      _submitting = true;
      _error = null;
    });
    try {
      await ApiClient.instance.post(
        '/api/auth/password',
        {'currentPassword': _current.text, 'newPassword': _next.text},
        (_) {},
      );
      await AccountSetup.instance.markPasswordChanged();
      if (!mounted) return;
      if (widget.fromMenu) {
        ssToast(context, '비밀번호를 바꿨어요');
        Navigator.of(context).pop();
      } else {
        goToNextSetupScreen(context);
      }
    } on ApiException catch (e) {
      if (mounted) {
        setState(() {
          _submitting = false;
          _error = e.message;
        });
      }
    }
  }

  /// 비밀번호 입력 칸(.field).
  Widget _field(String hint, TextEditingController controller) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 10),
      child: TextField(
        controller: controller,
        obscureText: true,
        autocorrect: false,
        enableSuggestions: false,
        onChanged: (_) => setState(() {}),
        style: const TextStyle(fontSize: 16),
        decoration: InputDecoration(hintText: hint),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return SetupScaffold(
      eyebrow: widget.fromMenu ? '비밀번호 변경' : '처음 오셨네요',
      title: widget.fromMenu ? '새 비밀번호로\n바꿔 주세요' : '새 비밀번호를\n만들어 주세요',
      // 메뉴에서 열 때는 첫 로그인 안내가 맞지 않아 따로 둔다(2026-12-01).
      description: widget.fromMenu ? '지금 비밀번호를 넣고 새 비밀번호를 정해 주세요.' : '처음 받은 비밀번호는 내 비밀번호로 바꿔야 해요.',
      canLeave: widget.fromMenu,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          _field('지금 비밀번호', _current),
          _field('새 비밀번호', _next),
          _field('한 번 더 입력', _confirm),
          const SizedBox(height: 4),
          SsRule('8~64자', ok: _lengthOk),
          SsRule('영문과 숫자를 각각 1개 이상', ok: _mixOk),
          SsRule('지금 비밀번호와 다르게', ok: _differentOk),
          SsRule('두 번 똑같이 입력', ok: _sameOk),
          if (_error != null)
            Container(
              margin: const EdgeInsets.only(top: 12),
              padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
              decoration: BoxDecoration(color: AppColors.sosBg, borderRadius: BorderRadius.circular(12)),
              child: Text(_error!, style: TextStyle(fontSize: 13, height: 1.5, color: AppColors.sosInk)),
            ),
          const SizedBox(height: 24),
          SsButton(
            widget.fromMenu ? '비밀번호 변경' : '저장하고 계속',
            busy: _submitting,
            onPressed: _ready ? _submit : null,
          ),
        ],
      ),
    );
  }
}

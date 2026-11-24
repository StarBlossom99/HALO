import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../common/api/api_client.dart';
import '../../common/auth/account_setup.dart';
import '../../common/auth/setup_scaffold.dart';
import '../../common/theme/app_colors.dart';
import '../../common/theme/app_text_styles.dart';
import '../../common/ui/ss.dart';

/// 동의서 본문 파일. 팀이 문구를 고치기 쉽도록 코드가 아니라 에셋 파일 하나에 둔다.
const String consentTextAsset = 'assets/consent/collection_consent.txt';

/// 작업자 첫 로그인의 수집 동의 화면(5단계, 2026-11-17 시안 v8 wConsent). 두 항목 모두 동의해야 넘어가고, 동의하지 않으면
/// 로그아웃한다. 동의하기 전에는 네이티브 수신 서비스가 워치 데이터를 저장하지 않는다.
///
/// 시안은 동의서 전문을 개인정보·민감정보 두 문서로 나누고 이 앱 파일에 없는 항목을 더했지만, 문구를 바꾸려면 다시 동의(새 V 파일)를
/// 받아야 해서 팀이 정할 때까지 '전문 보기'는 두 항목 모두 [consentTextAsset] 전문을 그대로 보여 준다(산출문서 README).
class ConsentScreen extends StatefulWidget {
  const ConsentScreen({super.key});

  @override
  State<ConsentScreen> createState() => _ConsentScreenState();
}

class _ConsentScreenState extends State<ConsentScreen> {
  late final Future<String> _text = rootBundle.loadString(consentTextAsset);
  bool _personal = false;
  bool _sensitive = false;
  bool _submitting = false;

  // 화면에 보여 주는 오류 문구. 없으면 null이다.
  String? _error;

  /// 동의를 서버에 남기고 다음 단계로 간다.
  Future<void> _agree() async {
    setState(() {
      _submitting = true;
      _error = null;
    });
    try {
      // 마치지 못한 동의 철회가 있으면 먼저 지우고, 안 되면 동의하지 않고 이유를 보인다(14단계).
      final problem = await AccountSetup.instance.agreeConsent();
      if (problem != null) {
        if (mounted) {
          setState(() {
            _submitting = false;
            _error = problem;
          });
        }
        return;
      }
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

  /// 동의하지 않으면 확인한 뒤 로그아웃한다. 동의 없이는 근무할 수 없다(2026-11-05 결정).
  Future<void> _decline() async {
    final confirmed = await confirmSsSheet(
      context,
      title: '동의하지 않음',
      message: '동의하지 않으면 생체 신호 기반 안전 모니터링을 쓸 수 없어 로그아웃돼요.',
      confirm: '로그아웃',
    );
    if (confirmed && mounted) await logoutToLoginScreen(context);
  }

  /// 동의서 전문 시트. 끝의 버튼을 누르면 그 항목에 동의한 것으로 체크한다(시안 consentFull).
  Future<void> _openFull(String title, VoidCallback onAgree) async {
    final text = await _text;
    if (!mounted) return;
    await showSsSheet<void>(
      context,
      title: title,
      builder: (sheet) => Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Divider(height: 1, color: AppColors.line),
          const SizedBox(height: 12),
          Text(text, style: TextStyle(fontSize: 13.5, height: 1.75, color: AppColors.ink)),
          const SizedBox(height: 20),
          SsButton('동의', onPressed: () {
            onAgree();
            Navigator.of(sheet).pop();
          }),
        ],
      ),
    );
  }

  /// '전문 보기' 밑줄 글.
  Widget _readLink(String title, VoidCallback onAgree) {
    return GestureDetector(
      onTap: () => _openFull(title, onAgree),
      child: Text(
        '전문 보기',
        style: TextStyle(fontSize: 13, color: AppColors.sub, decoration: TextDecoration.underline),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    return SetupScaffold(
      top: const Align(
        alignment: Alignment.centerLeft,
        child: SsAvatar(icon: Icons.verified_user_outlined, tone: SsTone.ok, size: 56),
      ),
      title: '내 몸의 신호는\n내 폰에만 저장돼요',
      description: '관리자는 상태(정상/경고)와 알림 사유만 볼 수 있어요.\n동의하기 전에는 아무것도 수집하지 않아요.',
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          SsCheck(
            label: '[필수] 개인정보 수집·이용에 동의합니다',
            on: _personal,
            onTap: () => setState(() => _personal = !_personal),
            extra: _readLink('개인정보 수집·이용 동의서', () => setState(() => _personal = true)),
          ),
          SsCheck(
            label: '[필수] 민감정보(생체·건강 정보)\n수집·이용에 동의합니다',
            on: _sensitive,
            onTap: () => setState(() => _sensitive = !_sensitive),
            extra: _readLink('민감정보 수집·이용 동의서', () => setState(() => _sensitive = true)),
          ),
          const SizedBox(height: 8),
          const SsInfo(
            icon: Icons.info_outline,
            child: Text('동의하지 않으면 생체 신호 기반 안전 모니터링을 쓸 수 없어 로그아웃돼요.'),
          ),
          if (_error != null)
            Padding(
              padding: const EdgeInsets.only(bottom: 12),
              child: Text(_error!, style: AppTextStyles.bodyMd.copyWith(color: AppColors.sosInk)),
            ),
          SsButton('동의하고 계속', busy: _submitting, onPressed: _personal && _sensitive ? _agree : null),
          const SizedBox(height: 8),
          SsButton('동의하지 않음', kind: SsButtonKind.ghost, onPressed: _submitting ? null : _decline),
        ],
      ),
    );
  }
}

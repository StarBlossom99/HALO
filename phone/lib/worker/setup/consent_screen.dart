import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../common/api/api_client.dart';
import '../../common/auth/account_setup.dart';
import '../../common/auth/setup_scaffold.dart';
import '../../common/theme/app_colors.dart';
import '../../common/theme/app_text_styles.dart';

/// 동의서 본문 파일. 팀이 문구를 고치기 쉽도록 코드가 아니라 에셋 파일 하나에 둔다.
const String consentTextAsset = 'assets/consent/collection_consent.txt';

/// 작업자 첫 로그인의 수집 동의 화면(5단계). 두 항목 모두 동의해야 넘어가고, 동의하지 않으면 로그아웃한다.
/// 동의하기 전에는 네이티브 수신 서비스가 워치 데이터를 저장하지 않는다.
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
      await ApiClient.instance.post('/api/worker/consent', null, (_) {});
      await AccountSetup.instance.markConsentAgreed();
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
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: const Text('동의하지 않음'),
        content: const Text('동의하지 않으면 생체정보 기반 안전 모니터링을 이용할 수 없어 로그아웃합니다.'),
        actions: [
          TextButton(onPressed: () => Navigator.of(dialogContext).pop(false), child: const Text('취소')),
          TextButton(onPressed: () => Navigator.of(dialogContext).pop(true), child: const Text('로그아웃')),
        ],
      ),
    );
    if (confirmed == true && mounted) await logoutToLoginScreen(context);
  }

  @override
  Widget build(BuildContext context) {
    return SetupScaffold(
      title: '수집 동의',
      description: '동의하기 전에는 생체 데이터를 수집하지 않아요.',
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Container(
            padding: const EdgeInsets.all(16),
            decoration: BoxDecoration(color: AppColors.surfaceContainer, borderRadius: BorderRadius.circular(12)),
            child: FutureBuilder<String>(
              future: _text,
              builder: (context, snapshot) =>
                  Text(snapshot.data ?? '불러오는 중', style: AppTextStyles.bodyMd),
            ),
          ),
          const SizedBox(height: 16),
          CheckboxListTile(
            value: _personal,
            onChanged: (value) => setState(() => _personal = value ?? false),
            title: const Text('[필수] 개인정보 수집·이용에 동의합니다'),
            controlAffinity: ListTileControlAffinity.leading,
          ),
          CheckboxListTile(
            value: _sensitive,
            onChanged: (value) => setState(() => _sensitive = value ?? false),
            title: const Text('[필수] 민감정보(생체·건강 정보) 수집·이용에 동의합니다'),
            controlAffinity: ListTileControlAffinity.leading,
          ),
          if (_error != null) ...[
            const SizedBox(height: 8),
            Text(_error!, style: AppTextStyles.bodyMd.copyWith(color: AppColors.error)),
          ],
          const SizedBox(height: 16),
          FilledButton(
            onPressed: _personal && _sensitive && !_submitting ? _agree : null,
            child: _submitting
                ? const SizedBox(width: 20, height: 20, child: CircularProgressIndicator(strokeWidth: 2))
                : const Text('동의하고 계속'),
          ),
          const SizedBox(height: 8),
          OutlinedButton(onPressed: _submitting ? null : _decline, child: const Text('동의하지 않음')),
        ],
      ),
    );
  }
}

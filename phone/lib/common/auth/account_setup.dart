import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';

import '../../worker/setup/consent_screen.dart';
import '../../worker/setup/watch_register_screen.dart';
import '../api/api_client.dart';
import '../watch/watch_link.dart';
import 'auth_service.dart';
import 'change_password_screen.dart';
import 'me.dart';
import 'role_home.dart';

/// 첫 로그인 흐름의 단계(5단계). 작업자는 비밀번호 변경 → 수집 동의 → 워치 등록, 관리자는 비밀번호 변경만 한다.
enum SetupStep { changePassword, consent, registerWatch, done }

/// [role]과 계정 상태로 다음 단계를 정한다.
SetupStep nextSetupStep({
  required String? role,
  required bool mustChangePassword,
  required bool consentAgreed,
  required String? watchNodeId,
}) {
  if (mustChangePassword) return SetupStep.changePassword;
  if (role != 'WORKER') return SetupStep.done;
  if (!consentAgreed) return SetupStep.consent;
  if (watchNodeId == null) return SetupStep.registerWatch;
  return SetupStep.done;
}

/// 새 비밀번호 규칙. 서버 `PasswordPolicy`와 같다. 어기면 이유를, 지키면 null을 돌려준다.
String? passwordViolation(String password) {
  if (password.length < 8) return '비밀번호는 8자 이상이어야 합니다';
  if (password.length > 64) return '비밀번호는 64자 이하여야 합니다';
  final hasLetter = RegExp(r'[A-Za-z]').hasMatch(password);
  final hasDigit = RegExp(r'[0-9]').hasMatch(password);
  if (!hasLetter || !hasDigit) return '비밀번호에 영문과 숫자를 모두 넣어 주세요';
  return null;
}

/// 계정의 첫 로그인 상태(비밀번호 변경, 수집 동의, 등록 워치)를 들고 있다.
///
/// 서버 `GET /api/me`가 원본이고, 서버에 닿지 못하는 시작 화면에서도 같은 판단을 하도록 폰에 복사본을 둔다.
/// 동의와 등록 워치는 네이티브 수신 서비스에도 알린다. 네이티브는 둘 다 맞을 때만 워치 데이터를 받는다.
class AccountSetup {
  AccountSetup._();

  /// 앱 전체에서 하나만 쓰는 인스턴스.
  static final AccountSetup instance = AccountSetup._();

  static const _storage = FlutterSecureStorage();
  static const _keyMustChange = 'setup_must_change_password';
  static const _keyConsent = 'setup_consent_agreed';
  static const _keyWatch = 'setup_watch_node_id';

  // 저장된 값이 없으면 아직 아무것도 마치지 않은 것으로 본다.
  bool _mustChangePassword = true;
  bool _consentAgreed = false;
  String? _watchNodeId;

  /// 계정에 등록한 워치의 노드 id. 등록 전이면 null이다.
  String? get watchNodeId => _watchNodeId;

  /// 수집 동의를 했는지.
  bool get consentAgreed => _consentAgreed;

  /// 지금 계정의 다음 단계.
  SetupStep get nextStep => nextSetupStep(
        role: AuthService.instance.role,
        mustChangePassword: _mustChangePassword,
        consentAgreed: _consentAgreed,
        watchNodeId: _watchNodeId,
      );

  /// 폰에 저장된 복사본을 읽는다.
  Future<void> load() async {
    try {
      final values = await Future.wait([
        _storage.read(key: _keyMustChange),
        _storage.read(key: _keyConsent),
        _storage.read(key: _keyWatch),
      ]).timeout(const Duration(seconds: 5));
      _mustChangePassword = values[0] != 'false';
      _consentAgreed = values[1] == 'true';
      _watchNodeId = values[2];
    } catch (_) {
      // 읽지 못하면 처음 상태로 둔다. 서버 값으로 곧 덮어쓴다.
    }
  }

  /// 서버에서 내 정보를 다시 읽어 복사본을 고친다. 서버에 닿지 못하면 저장된 값을 그대로 쓴다.
  /// 세션이 끝났으면(401) [ApiException]을 던진다.
  Future<void> refresh() async {
    // 물은 시각은 요청을 보내기 전 시각이다. 답이 늦게 와도 그 뒤의 일로 잘못 보지 않는다.
    final askedAt = DateTime.now();
    try {
      final me = await ApiClient.instance.get('/api/me', Me.fromJson);
      await _save(
        mustChangePassword: me.mustChangePassword,
        consentAgreed: me.consentAgreed,
        watchNodeId: me.watchNodeId,
        consentAskedAt: askedAt,
      );
    } on ApiException catch (e) {
      if (e.statusCode == 401) rethrow;
    }
  }

  /// 비밀번호를 바꿨다.
  Future<void> markPasswordChanged() =>
      _save(mustChangePassword: false, consentAgreed: _consentAgreed, watchNodeId: _watchNodeId);

  /// 수집 동의를 했다. 서버가 동의를 받은 뒤에 부른다.
  Future<void> markConsentAgreed() => _save(
        mustChangePassword: _mustChangePassword,
        consentAgreed: true,
        watchNodeId: _watchNodeId,
        consentAskedAt: DateTime.now(),
      );

  /// 서버에 수집 동의를 남긴다. 마치지 못한 동의 철회가 있으면 먼저 지우고, 지우지 못하면 동의하지 않고 보일 문구를 돌려준다.
  /// 되면 null이다. 서버가 거절하거나 닿지 못하면 [ApiException]을 던진다.
  Future<String?> agreeConsent() async {
    final problem = await finishWithdrawBeforeAgree();
    if (problem != null) return problem;
    await ApiClient.instance.post('/api/worker/consent', null, (_) {});
    await markConsentAgreed();
    return null;
  }

  /// 다시 동의하기 전에 마치지 못한 동의 철회를 정리한다(14단계, PR #145 리뷰). 동의해도 되면 null, 아니면 보일 문구다.
  ///
  /// 다시 동의한 뒤 늦게 지우면 새로 동의한 뒤의 측정값과 근무 기록까지 지워지므로 먼저 끝낸다. 서버가 철회했는지 아직 모르면
  /// 서버에 한 번 물어 정한 뒤 다시 본다.
  Future<String?> finishWithdrawBeforeAgree() async {
    try {
      if (await WatchLink.instance.finishPendingWithdraw() == null) return null;
      await refresh();
      return await WatchLink.instance.finishPendingWithdraw();
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트에는 정리할 철회가 없다.
      return null;
    }
  }

  /// 동의 철회 중인지(14단계). 네이티브가 동의를 거짓으로 바꾼 뒤 데이터를 지우는 동안, 작업자 화면이 이를 '동의가 풀림'으로 보고
  /// 동의 화면으로 보내지 않게 한다(`WorkerShell._onWorkState`). 철회가 끝나면 [markConsentWithdrawn]이나 실패 처리에서 내린다.
  bool withdrawing = false;

  /// 수집 동의를 철회했다(14단계). 복사본을 거짓으로 둔다. 다시 동의하기 전에는 근무를 시작할 수 없다.
  Future<void> markConsentWithdrawn() =>
      _save(mustChangePassword: _mustChangePassword, consentAgreed: false, watchNodeId: _watchNodeId);

  /// 워치를 등록했다.
  Future<void> markWatchRegistered(String nodeId) =>
      _save(mustChangePassword: _mustChangePassword, consentAgreed: _consentAgreed, watchNodeId: nodeId);

  /// 로그아웃할 때 복사본을 지운다.
  Future<void> clear() async {
    _mustChangePassword = true;
    _consentAgreed = false;
    _watchNodeId = null;
    await Future.wait([
      _storage.delete(key: _keyMustChange),
      _storage.delete(key: _keyConsent),
      _storage.delete(key: _keyWatch),
    ]);
  }

  /// 동의와 등록 워치를 네이티브 수신 서비스에 알린다. 작업자 화면을 띄울 때마다 부른다. [consentAskedAt]은 동의 값을 서버에 물은
  /// 시각이고, 저장해 둔 복사본을 알릴 때는 null이다.
  Future<void> syncNative({DateTime? consentAskedAt}) async {
    try {
      await WatchLink.instance.setWorkerSession(
        userId: AuthService.instance.userId,
        consent: _consentAgreed,
        watchNodeId: _watchNodeId,
        consentAskedAt: consentAskedAt,
      );
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트에서는 알릴 곳이 없다.
    }
  }

  /// 서버의 출생연도를 네이티브 분석기에 알린다(13단계). 분석기는 이 값으로 최소 안전선(180 − 나이)을 정하고,
  /// 서버에 닿지 못해도 쓰도록 네이티브가 보관한다. 작업자 화면을 띄울 때 부른다. 서버에 닿지 못하면 저장된 값을 그대로 둔다.
  Future<void> syncBirthYear() async {
    final userId = AuthService.instance.userId;
    if (userId == null || AuthService.instance.role != 'WORKER') return;
    try {
      final me = await ApiClient.instance.get('/api/me', Me.fromJson);
      await WatchLink.instance.setBirthYear(userId: userId, birthYear: me.birthYear);
    } on ApiException {
      // 다음에 작업자 화면을 띄울 때 다시 받는다. 세션이 끝났으면(401) RoleShell이 로그인 화면으로 보낸다.
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트에서는 알릴 곳이 없다.
    }
  }

  /// 값을 메모리와 secure storage에 저장하고 네이티브에도 알린다.
  Future<void> _save({
    required bool mustChangePassword,
    required bool consentAgreed,
    required String? watchNodeId,
    DateTime? consentAskedAt,
  }) async {
    _mustChangePassword = mustChangePassword;
    _consentAgreed = consentAgreed;
    _watchNodeId = watchNodeId;
    await Future.wait([
      _storage.write(key: _keyMustChange, value: mustChangePassword.toString()),
      _storage.write(key: _keyConsent, value: consentAgreed.toString()),
      if (watchNodeId == null) _storage.delete(key: _keyWatch) else _storage.write(key: _keyWatch, value: watchNodeId),
    ]);
    await syncNative(consentAskedAt: consentAskedAt);
  }
}

/// 지금 계정이 다음에 볼 화면. 첫 로그인 흐름을 마쳤으면 역할별 화면이고, 모르는 역할이면 null이다.
Widget? screenForNextStep() {
  return switch (AccountSetup.instance.nextStep) {
    SetupStep.changePassword => const ChangePasswordScreen(),
    SetupStep.consent => const ConsentScreen(),
    SetupStep.registerWatch => const WatchRegisterScreen(),
    SetupStep.done => homeForRole(AuthService.instance.role),
  };
}

/// 첫 로그인 흐름의 다음 화면으로 바꾼다. 뒤로 가기로 앞 단계에 돌아가지 못하게 쌓인 화면을 모두 닫는다.
void goToNextSetupScreen(BuildContext context) {
  final next = screenForNextStep();
  if (next == null) return;
  Navigator.of(context).pushAndRemoveUntil(MaterialPageRoute(builder: (_) => next), (_) => false);
}

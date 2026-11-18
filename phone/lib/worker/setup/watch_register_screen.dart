import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../../common/api/api_client.dart';
import '../../common/auth/account_setup.dart';
import '../../common/auth/setup_scaffold.dart';
import '../../common/theme/app_colors.dart';
import '../../common/theme/app_text_styles.dart';
import '../../common/ui/ss.dart';
import '../../common/watch/watch_link.dart';

/// 폰에 페어링된 워치를 계정에 등록하는 화면(5단계, 2026-11-17 시안 v8 wWatch 배치). 첫 로그인의 마지막 단계이고, 계정 메뉴의
/// '워치 다시 등록'에서도 연다. 페어링 자체는 Galaxy Wearable 앱이 하고, 여기서는 그 워치의 노드 id를 서버에 남긴다.
class WatchRegisterScreen extends StatefulWidget {
  const WatchRegisterScreen({super.key, this.reRegister = false});

  /// 작업자 화면에서 '워치 다시 등록'으로 들어왔는지. 참이면 뒤로 갈 수 있고 마치면 원래 화면으로 돌아간다.
  final bool reRegister;

  @override
  State<WatchRegisterScreen> createState() => _WatchRegisterScreenState();
}

/// 등록 화면의 진행 상태.
enum _Stage { checking, needPermission, noWatch, notResponding, ready, registering }

class _WatchRegisterScreenState extends State<WatchRegisterScreen> {
  _Stage _stage = _Stage.checking;
  ConnectedWatch? _watch;

  // 화면에 보여 주는 오류 문구. 없으면 null이다.
  String? _error;

  @override
  void initState() {
    super.initState();
    _check();
  }

  /// 권한을 받고, 직접 연결된 워치를 찾고, 워치 앱이 응답하는지 확인한다.
  Future<void> _check() async {
    setState(() {
      _stage = _Stage.checking;
      _error = null;
    });
    final link = WatchLink.instance;
    try {
      if (!await link.requestPermissions()) {
        if (mounted) setState(() => _stage = _Stage.needPermission);
        return;
      }
      final watch = await link.connectedWatch();
      if (watch == null) {
        if (mounted) setState(() => _stage = _Stage.noWatch);
        return;
      }
      // 워치 앱 측정 서비스가 돌아야 데이터를 받으므로 PING 응답까지 확인한다.
      final reachability = await link.checkConnection();
      if (!mounted) return;
      setState(() {
        _watch = watch;
        _stage = reachability == WatchReachability.reachable ? _Stage.ready : _Stage.notResponding;
      });
    } on PlatformException catch (e) {
      if (mounted) {
        setState(() {
          _stage = _Stage.noWatch;
          _error = e.message;
        });
      }
    }
  }

  /// 찾은 워치를 서버에 등록하고 다음 단계로 간다.
  Future<void> _register() async {
    final watch = _watch;
    if (watch == null) return;
    setState(() {
      _stage = _Stage.registering;
      _error = null;
    });
    try {
      await ApiClient.instance.post('/api/worker/devices', {'nodeId': watch.nodeId}, (_) {});
      await AccountSetup.instance.markWatchRegistered(watch.nodeId);
      if (!mounted) return;
      if (widget.reRegister) {
        Navigator.of(context).pop(true);
      } else {
        goToNextSetupScreen(context);
      }
    } on ApiException catch (e) {
      if (mounted) {
        setState(() {
          _stage = _Stage.ready;
          _error = e.message;
        });
      }
    }
  }

  /// 단계별 안내 문구.
  String get _message => switch (_stage) {
        _Stage.checking => '연결된 워치를 찾고 있어요',
        _Stage.needPermission => '워치와 통신하려면 근처 기기와 알림 권한이 필요해요',
        _Stage.noWatch => '연결된 워치가 없어요. Galaxy Wearable 앱에서 워치를 먼저 연결해 주세요',
        _Stage.notResponding => '워치가 응답하지 않아요. 워치에서 SAFE SHIFT 앱을 열어 주세요',
        _Stage.ready || _Stage.registering => '지금 이 폰과 연결되어 있어요',
      };

  @override
  Widget build(BuildContext context) {
    final busy = _stage == _Stage.checking || _stage == _Stage.registering;
    final found = _stage == _Stage.ready || _stage == _Stage.registering || _stage == _Stage.notResponding;
    return SetupScaffold(
      title: widget.reRegister ? '워치를\n다시 등록할게요' : '내가 차는 워치를\n등록할게요',
      description: widget.reRegister ? '새로 등록하면 이전 워치의 연결은 해제돼요.' : '등록한 워치의 데이터만 받아요.',
      canLeave: widget.reRegister,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          // 찾은 워치 카드(시안: 파란 원 안 워치 아이콘, 워치 이름, '지금 이 폰과 연결되어 있어요').
          SsCard(
            padding: const EdgeInsets.all(28),
            child: Column(
              children: [
                Container(
                  width: 88,
                  height: 88,
                  decoration: BoxDecoration(color: AppColors.brandSoft, shape: BoxShape.circle),
                  child: busy && !found
                      ? const Padding(padding: EdgeInsets.all(30), child: CircularProgressIndicator(strokeWidth: 3))
                      : Icon(Icons.watch_outlined, size: 36, color: AppColors.brand),
                ),
                const SizedBox(height: 14),
                Text(
                  found ? (_watch?.name ?? '워치') : '워치 찾기',
                  textAlign: TextAlign.center,
                  style: TextStyle(fontSize: 18, fontWeight: FontWeight.w700, color: AppColors.ink),
                ),
                const SizedBox(height: 4),
                Text(_message, textAlign: TextAlign.center, style: AppTextStyles.caption),
              ],
            ),
          ),
          const SsInfo(
            icon: Icons.notifications_none,
            child: Text('워치와 통신하려면 근처 기기와 알림 권한이 필요해요.'),
          ),
          if (_error != null)
            Padding(
              padding: const EdgeInsets.only(bottom: 12),
              child: Text(_error!, style: AppTextStyles.bodyMd.copyWith(color: AppColors.sosInk)),
            ),
          if (_stage == _Stage.ready || _stage == _Stage.registering) ...[
            SsButton(widget.reRegister ? '이 워치로 다시 등록' : '이 워치 등록', busy: _stage == _Stage.registering, onPressed: _register),
            const SizedBox(height: 8),
            SsButton('다시 찾기', kind: SsButtonKind.ghost, onPressed: busy ? null : _check),
          ] else
            SsButton(
              _stage == _Stage.needPermission ? '권한 허용하기' : '다시 찾기',
              busy: _stage == _Stage.checking,
              onPressed: _check,
            ),
        ],
      ),
    );
  }
}

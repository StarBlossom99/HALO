import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/haptics.dart';
import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import '../common/watch/watch_link.dart';
import 'work_controller.dart';

// SOS 화면(9단계). 예전 앱 `screens/sos_screen.dart`의 길게 누르기 버튼(누르는 동안 테두리가 차오름, 누를 때·보낼 때 진동)을
// 옮기고, 진행 단계와 취소를 새 흐름(docs/step-plan.md 9단계)에 맞췄다. UI는 기능 확인용이며 프론트 담당이 다시 그린다.
//
// - SOS를 보내고 받는 일은 모두 네이티브 `StatusEngine`이 한다. 화면은 2초마다 읽은 상태([WorkController])를 보여 준다.
// - 길게 누르는 시간은 시안 v6대로 3초다(예전 앱은 0.9초). 통보 지연은 누르기를 마친 때부터 잰다.

/// SOS를 보내려면 이만큼 눌러야 한다(시안 v6).
const Duration sosHoldDuration = Duration(seconds: 3);

/// 작업자 탭 내용이 아래 가운데 SOS 버튼에 가리지 않게 목록 아래에 두는 여백(버튼 84 + 띄움).
const double sosButtonClearance = 112;

/// 시각을 HH:mm:ss로 적는다.
String _clock(DateTime time) {
  String two(int n) => n.toString().padLeft(2, '0');
  return '${two(time.hour)}:${two(time.minute)}:${two(time.second)}';
}

/// SOS를 보내고 SOS 화면을 연다. 보내지 못하면(로그인 안 됨 등) 이유를 알린다.
Future<void> sendSos(BuildContext context) async {
  final messenger = ScaffoldMessenger.of(context);
  final navigator = Navigator.of(context);
  String? error;
  try {
    error = await WatchLink.instance.openSos();
  } on PlatformException catch (e) {
    error = e.message ?? 'SOS를 기록하지 못했습니다';
  }
  await WorkController.instance.refresh();
  if (error != null) {
    messenger.showSnackBar(SnackBar(content: Text(error)));
    return;
  }
  await Haptics.heavy();
  await navigator.push(MaterialPageRoute(builder: (_) => const SosScreen()));
}

/// SOS 화면을 연다(진행 중인 SOS를 다시 볼 때).
Future<void> openSosScreen(BuildContext context) =>
    Navigator.of(context).push(MaterialPageRoute(builder: (_) => const SosScreen()));

/// 작업자 화면 아래 가운데의 SOS 버튼. 3초 길게 누르면 SOS를 보낸다. SOS가 진행 중이면 한 번 눌러 SOS 화면을 연다.
class SosHoldButton extends StatefulWidget {
  const SosHoldButton({super.key});

  @override
  State<SosHoldButton> createState() => _SosHoldButtonState();
}

class _SosHoldButtonState extends State<SosHoldButton> with SingleTickerProviderStateMixin {
  // 누르는 동안 0 → 1로 차오른다. 1이 되면 SOS를 보낸다(예전 앱과 같은 방식).
  late final AnimationController _hold = AnimationController(vsync: this, duration: sosHoldDuration)
    ..addStatusListener(_onHoldStatus);

  // SOS를 보내는 중인지. 그동안 다시 보내지 않는다.
  bool _sending = false;

  // 누르기 시작할 때 SOS가 이미 진행 중이었는지. 그러면 손을 뗄 때 SOS 화면을 연다. 손을 떼는 시점의 상태로 보면 3초를 다 눌러
  // 방금 SOS가 열린 경우에도 화면을 한 번 더 열기 때문에 누르기 시작할 때 정한다.
  bool _openOnUp = false;

  @override
  void dispose() {
    _hold.dispose();
    super.dispose();
  }

  /// 다 눌렀으면 SOS를 보내고 테두리를 잠깐 보인 뒤 비운다.
  Future<void> _onHoldStatus(AnimationStatus status) async {
    if (status != AnimationStatus.completed || _sending) return;
    setState(() => _sending = true);
    try {
      await sendSos(context);
    } finally {
      if (mounted) {
        setState(() => _sending = false);
        _hold.value = 0;
      }
    }
  }

  /// 누르기 시작: 가볍게 진동하고 테두리를 채운다. 진행 중인 SOS가 있으면 채우지 않는다(누르면 화면을 연다).
  void _onDown() {
    _openOnUp = WorkController.instance.state.sosActive;
    if (_sending || _openOnUp) return;
    Haptics.light();
    _hold.forward(from: 0);
  }

  /// 손을 뗐다: 다 누르기 전이면 되돌리고, 거의 누르지 않았으면 길게 누르라고 알린다.
  void _onUp() {
    if (_openOnUp) {
      _openOnUp = false;
      openSosScreen(context);
      return;
    }
    if (_hold.status == AnimationStatus.completed || _sending) return;
    final barelyTouched = _hold.value < 0.05;
    _hold.reverse();
    if (barelyTouched) {
      ScaffoldMessenger.of(context).showSnackBar(const SnackBar(content: Text('SOS 버튼을 3초 동안 길게 눌러 주세요')));
    }
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: WorkController.instance,
      builder: (context, _) {
        final active = WorkController.instance.state.sosActive;
        return Semantics(
          button: true,
          label: active ? 'SOS 진행 중, 눌러서 보기' : 'SOS, 3초 동안 길게 눌러 요청',
          child: GestureDetector(
            behavior: HitTestBehavior.opaque,
            onTapDown: (_) => _onDown(),
            onTapUp: (_) => _onUp(),
            // 손가락이 버튼 밖으로 나가면 화면을 열지 않고 채우던 것만 되돌린다.
            onTapCancel: () {
              _openOnUp = false;
              _onUp();
            },
            child: SizedBox(
              width: 84,
              height: 84,
              child: AnimatedBuilder(
                animation: _hold,
                builder: (context, child) => Transform.scale(
                  // 누를수록 조금 들어가 눌리고 있다는 느낌을 준다(예전 앱).
                  scale: 1 - _hold.value * 0.06,
                  child: Stack(
                    alignment: Alignment.center,
                    children: [
                      SizedBox(
                        width: 84,
                        height: 84,
                        child: CircularProgressIndicator(
                          value: _hold.value,
                          strokeWidth: 5,
                          backgroundColor: Colors.transparent,
                          valueColor: const AlwaysStoppedAnimation(AppColors.error),
                        ),
                      ),
                      child!,
                    ],
                  ),
                ),
                child: Container(
                  width: 70,
                  height: 70,
                  decoration: BoxDecoration(
                    color: AppColors.errorContainer,
                    shape: BoxShape.circle,
                    border: Border.all(color: AppColors.error, width: 3),
                  ),
                  alignment: Alignment.center,
                  child: _sending
                      ? const SizedBox(width: 24, height: 24, child: CircularProgressIndicator(color: AppColors.onErrorContainer))
                      : Column(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Text('SOS', style: AppTextStyles.headlineSm.copyWith(color: AppColors.onErrorContainer, letterSpacing: 2)),
                            if (active) Text('진행 중', style: AppTextStyles.labelSm.copyWith(color: AppColors.onErrorContainer)),
                          ],
                        ),
                ),
              ),
            ),
          ),
        );
      },
    );
  }
}

/// SOS 진행 화면. 보내는 중 → 서버 접수 → 관리자 확인 → 대응 완료를 보여 주고, 진행 중이면 작업자 취소 버튼을 둔다.
class SosScreen extends StatefulWidget {
  const SosScreen({super.key});

  @override
  State<SosScreen> createState() => _SosScreenState();
}

class _SosScreenState extends State<SosScreen> {
  bool _busy = false;

  /// 취소: 한 번 더 묻고, 취소하면 SOS 사유를 닫아 서버와 관리자에게 알린다.
  Future<void> _cancel() async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: const Text('SOS 요청을 취소할까요?'),
        content: const Text('관리자에게 \'작업자가 취소함\'으로 알리고 기록에 남깁니다. 실제로 도움이 필요하면 취소하지 마세요.'),
        actions: [
          TextButton(onPressed: () => Navigator.of(context).pop(false), child: const Text('계속 요청')),
          FilledButton(onPressed: () => Navigator.of(context).pop(true), child: const Text('SOS 취소')),
        ],
      ),
    );
    if (ok != true) return;
    await _run(WatchLink.instance.cancelSos, done: 'SOS를 취소했습니다');
  }

  /// 위치를 다시 찾는다. 권한이 없으면 먼저 요청한다.
  Future<void> _retryLocation() async {
    try {
      if (!await WatchLink.instance.requestLocationPermission()) {
        if (mounted) {
          ScaffoldMessenger.of(context).showSnackBar(const SnackBar(content: Text('위치 권한이 없어 위치를 보낼 수 없습니다')));
        }
        return;
      }
    } on PlatformException catch (e) {
      if (mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(e.message ?? '권한을 요청하지 못했습니다')));
      return;
    }
    await _run(WatchLink.instance.retrySosLocation, done: '위치를 다시 찾고 있습니다');
  }

  /// 네이티브 동작 [action]을 부르고 결과를 알린다.
  Future<void> _run(Future<String?> Function() action, {required String done}) async {
    setState(() => _busy = true);
    String? error;
    try {
      error = await action();
    } on PlatformException catch (e) {
      error = e.message ?? '기록하지 못했습니다';
    }
    await WorkController.instance.refresh();
    if (!mounted) return;
    setState(() => _busy = false);
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(error ?? done)));
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('긴급 도움 요청')),
      body: ListenableBuilder(
        listenable: WorkController.instance,
        builder: (context, _) {
          final sos = WorkController.instance.state.sos;
          if (sos == null) return const Center(child: Text('보낸 SOS가 없습니다'));
          return ListView(
            padding: EdgeInsets.fromLTRB(16, 16, 16, 16 + MediaQuery.paddingOf(context).bottom),
            children: [
              if (sos.failing) _FailingBanner(attempts: sos.sendAttempts!),
              _StageCard(sos: sos),
              const SizedBox(height: 16),
              _InfoCard(sos: sos, busy: _busy, onRetryLocation: _retryLocation),
              const SizedBox(height: 16),
              if (!sos.stage.closed) ...[
                OutlinedButton(
                  onPressed: _busy ? null : _cancel,
                  style: OutlinedButton.styleFrom(
                    foregroundColor: AppColors.error,
                    side: const BorderSide(color: AppColors.error),
                    minimumSize: const Size.fromHeight(48),
                  ),
                  child: const Text('잘못 눌렀어요 · SOS 취소'),
                ),
                const SizedBox(height: 8),
                const Text('관리자가 대응을 완료하면 SOS가 자동으로 해제됩니다. 안전한 곳에서 기다려 주세요.',
                    style: AppTextStyles.labelSm),
              ] else
                FilledButton(
                  onPressed: () => Navigator.of(context).pop(),
                  style: FilledButton.styleFrom(minimumSize: const Size.fromHeight(48)),
                  child: const Text('내 상태로 돌아가기'),
                ),
            ],
          );
        },
      ),
    );
  }
}

/// 서버에 닿지 못해 다시 시도 중일 때의 큰 경고(step-plan 9단계 "전송 실패: 화면에 크게 경고하고 계속 재시도").
class _FailingBanner extends StatelessWidget {
  const _FailingBanner({required this.attempts});

  final int attempts;

  @override
  Widget build(BuildContext context) {
    return Container(
      margin: const EdgeInsets.only(bottom: 16),
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: AppColors.errorContainer,
        border: Border.all(color: AppColors.error, width: 2),
        borderRadius: BorderRadius.circular(16),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text('SOS를 아직 보내지 못했습니다', style: AppTextStyles.headlineSm.copyWith(color: AppColors.onErrorContainer)),
          const SizedBox(height: 6),
          Text(
            '서버에 연결되지 않아 계속 다시 보내고 있습니다($attempts회 실패). 통신이 돌아오면 바로 보냅니다. '
            '가능하면 주변에 직접 도움을 요청하세요.',
            style: AppTextStyles.bodyMd.copyWith(color: AppColors.onErrorContainer),
          ),
        ],
      ),
    );
  }
}

/// 진행 단계 표시. 취소했으면 취소만 보여 준다.
class _StageCard extends StatelessWidget {
  const _StageCard({required this.sos});

  final SosInfo sos;

  @override
  Widget build(BuildContext context) {
    final stage = sos.stage;
    final String title = switch (stage) {
      SosStage.sending => sos.failing ? '전송 실패 · 다시 시도 중' : 'SOS를 보내는 중입니다',
      SosStage.received => '서버가 SOS를 받았습니다',
      SosStage.acknowledged => '관리자가 확인했습니다',
      SosStage.resolved => '관리자가 대응을 완료했습니다',
      SosStage.cancelled => 'SOS 요청을 취소했습니다',
    };
    final steps = [SosStage.sending, SosStage.received, SosStage.acknowledged, SosStage.resolved];
    final reached = steps.indexOf(stage);
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: stage.closed ? AppColors.surfaceContainer : AppColors.surfaceContainerHigh,
        borderRadius: BorderRadius.circular(16),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(title, style: AppTextStyles.headlineSm),
          const SizedBox(height: 4),
          Text('${_clock(sos.changedAt)} 기준', style: AppTextStyles.labelSm),
          if (stage != SosStage.cancelled) ...[
            const SizedBox(height: 12),
            for (final (index, step) in steps.indexed)
              Padding(
                padding: const EdgeInsets.symmetric(vertical: 4),
                child: Row(
                  children: [
                    Icon(
                      index <= reached ? Icons.check_circle : Icons.radio_button_unchecked,
                      color: index <= reached ? AppColors.error : AppColors.outline,
                      size: 20,
                    ),
                    const SizedBox(width: 8),
                    Text(step.label, style: AppTextStyles.bodyMd),
                  ],
                ),
              ),
          ],
        ],
      ),
    );
  }
}

/// 누른 시각과 위치 상태.
class _InfoCard extends StatelessWidget {
  const _InfoCard({required this.sos, required this.busy, required this.onRetryLocation});

  final SosInfo sos;
  final bool busy;
  final VoidCallback onRetryLocation;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(color: AppColors.surfaceContainer, borderRadius: BorderRadius.circular(16)),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text('누른 시각 ${_clock(sos.openedAt)}', style: AppTextStyles.bodyMd),
          const SizedBox(height: 4),
          // 위치는 관리자 알림 기록에만 남는다(위도·경도, 2026-11-12 팀 결정).
          Text('위치: ${sos.location.label}', style: AppTextStyles.bodyMd),
          if (sos.location == SosLocationState.unavailable)
            Align(
              alignment: Alignment.centerLeft,
              child: TextButton(onPressed: busy ? null : onRetryLocation, child: const Text('위치 다시 보내기')),
            ),
        ],
      ),
    );
  }
}

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/haptics.dart';
import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import '../common/watch/watch_link.dart';
import 'work_controller.dart';

// SOS(9단계). 2026-11-17 화면 시안 v8대로 다시 그렸다: 홈 아래 넓은 '길게 눌러 도움 요청' 줄(.sosdock)과
// SOS 진행 화면(ovSos: 큰 빨간 카드, 진행 단계 막대, 위치 카드, 취소 버튼).
//
// - SOS를 보내고 받는 일은 모두 네이티브 `StatusEngine`이 한다. 화면은 2초마다 읽은 상태([WorkController])를 보여 준다.
// - 길게 누르는 시간은 1.5초다(시안 v6의 3초를 2026-11-20 앱 파트 결정으로 줄임, 워치와 같음). 통보 지연은 누르기를 마친 때부터 잰다.
// - 시안의 위치 지도는 그림이라 넣지 않고 위도·경도 대신 보낸 상태만 보인다(위치 값은 관리자 알림 기록에만 남김, 9단계 결정).

/// SOS를 보내려면 이만큼 눌러야 한다(2026-11-20 3초 → 1.5초, 워치 SOS와 같은 시간).
const Duration sosHoldDuration = Duration(milliseconds: 1500);

/// 시각을 HH:mm으로 적는다.
String _hm(DateTime time) => '${time.hour.toString().padLeft(2, '0')}:${time.minute.toString().padLeft(2, '0')}';

/// SOS를 보내고 SOS 화면을 연다. 보내지 못하면(로그인 안 됨 등) 이유를 알린다.
Future<void> sendSos(BuildContext context) async {
  final messenger = ScaffoldMessenger.of(context);
  final navigator = Navigator.of(context);
  String? error;
  try {
    error = await WatchLink.instance.openSos();
  } on PlatformException catch (e) {
    error = e.message ?? 'SOS를 기록하지 못했어요';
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

/// 화면이 새 SOS를 막는지. 근무 중(휴게·점심 포함)에만 보낸다(2026-11-26 변경). 기준은 네이티브 `SosRules.canOpen` 한 곳이고
/// 화면은 그 결과([WorkState.canOpenSos])만 쓴다(PR #192 리뷰 5). 앱을 막 열어 아직 읽지 못했으면 막지 않고 네이티브에 맡긴다.
bool sosBlockedOffDuty(WorkState state) => !state.canOpenSos;

/// 홈 아래 SOS 줄(.sosdock/.sosbtn). 1.5초 길게 누르면 왼쪽부터 빨갛게 차오르고 SOS를 보낸다.
/// SOS가 진행 중이면 한 번 눌러 SOS 화면을 연다. 근무 밖에는 회색으로 보이고 누르면 근무 중에만 된다고 알린다
/// (근무를 끝낸 뒤에도 진행 중인 SOS는 그대로 보고 취소할 수 있다).
class SosDock extends StatefulWidget {
  const SosDock({super.key});

  @override
  State<SosDock> createState() => _SosDockState();
}

class _SosDockState extends State<SosDock> with SingleTickerProviderStateMixin {
  // 누르는 동안 0 → 1로 차오른다. 1이 되면 SOS를 보낸다.
  late final AnimationController _hold = AnimationController(vsync: this, duration: sosHoldDuration)
    ..addStatusListener(_onHoldStatus);

  // SOS를 보내는 중인지. 그동안 다시 보내지 않는다.
  bool _sending = false;

  // 누르기 시작할 때 SOS가 이미 진행 중이었는지. 그러면 손을 뗄 때 SOS 화면을 연다(1.5초를 다 눌러 방금 열린 SOS와 구분).
  bool _openOnUp = false;

  @override
  void dispose() {
    _hold.dispose();
    super.dispose();
  }

  /// 다 눌렀으면 SOS를 보내고 채움을 비운다.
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

  /// 누르기 시작: 가볍게 진동하고 채운다. 진행 중인 SOS가 있으면 채우지 않는다(누르면 화면을 연다).
  void _onDown() {
    final state = WorkController.instance.state;
    _openOnUp = state.sosActive;
    if (_sending || _openOnUp || sosBlockedOffDuty(state)) return;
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
    if (sosBlockedOffDuty(WorkController.instance.state)) {
      ssToast(context, '근무 중에만 SOS를 보낼 수 있어요');
      return;
    }
    // 0.5초도 안 누르고 뗐으면 길게 누르라고 알린다. 비율(0.05)로 두면 1.5초에서 75ms라 거의 뜨지 않았다(PR #127 리뷰).
    final barelyTouched = _hold.value * sosHoldDuration.inMilliseconds < 500;
    _hold.reverse();
    if (barelyTouched) ssToast(context, 'SOS 버튼을 1.5초 동안 길게 눌러 주세요');
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: WorkController.instance,
      builder: (context, _) {
        final state = WorkController.instance.state;
        final active = state.sosActive;
        // 근무 밖이고 진행 중인 SOS도 없으면 꺼진 모양으로 둔다.
        final disabled = !active && !_sending && sosBlockedOffDuty(state);
        final label = _sending
            ? '보내는 중…'
            : active
                ? 'SOS 진행 중 · 눌러서 보기'
                : disabled
                    // 바로 앞에 'SOS' 표시가 있어 'SOS를'은 뺀다. 넣으면 1.0배에서도 두 줄로 꺾였다(2026-12-01).
                    ? '근무 중에만 보낼 수 있어요'
                    // '동안'을 뺐다. 넣으면 글자 1.0배에서도 '도움 요 / 청'으로 꺾였다(2026-12-01, 1486e30 APK).
                    // 근무 밖 문구 '근무 중에만 보낼 수 있어요'보다 짧아 1.0배에서 한 줄이다.
                    : '1.5초 길게 눌러 도움 요청';
        return Container(
          color: AppColors.bg,
          padding: const EdgeInsets.fromLTRB(ssPad, 10, ssPad, 12),
          child: Semantics(
            button: true,
            enabled: !disabled,
            label: active
                ? 'SOS 진행 중, 눌러서 보기'
                : disabled
                    ? 'SOS, 근무 중에만 보낼 수 있음'
                    : 'SOS, 1.5초 동안 길게 눌러 요청',
            child: GestureDetector(
              behavior: HitTestBehavior.opaque,
              onTapDown: (_) => _onDown(),
              onTapUp: (_) => _onUp(),
              // 손가락이 버튼 밖으로 나가면 화면을 열지 않고 채우던 것만 되돌린다.
              onTapCancel: () {
                _openOnUp = false;
                _onUp();
              },
              child: ClipRRect(
                borderRadius: BorderRadius.circular(18),
                child: SizedBox(
                  height: 60,
                  child: AnimatedBuilder(
                    animation: _hold,
                    builder: (context, _) {
                      final pressing = _hold.value > 0 || active;
                      return Stack(
                        fit: StackFit.expand,
                        children: [
                          Container(color: active ? AppColors.sos : disabled ? AppColors.soft : AppColors.sosBg),
                          // .sosbtn .fill: 왼쪽부터 차오르는 빨간 칸.
                          FractionallySizedBox(
                            alignment: Alignment.centerLeft,
                            widthFactor: _hold.value,
                            child: Container(color: AppColors.sos),
                          ),
                          Row(
                            mainAxisAlignment: MainAxisAlignment.center,
                            children: [
                              const SizedBox(width: 14),
                              Container(
                                padding: const EdgeInsets.symmetric(horizontal: 7, vertical: 2),
                                decoration: BoxDecoration(
                                  color: active ? AppColors.onStrong : disabled ? AppColors.faint : AppColors.sos,
                                  borderRadius: BorderRadius.circular(8),
                                ),
                                child: Text(
                                  'SOS',
                                  style: TextStyle(
                                    fontSize: 13,
                                    fontWeight: FontWeight.w800,
                                    letterSpacing: 0.5,
                                    color: active ? AppColors.sos : AppColors.onStrong,
                                  ),
                                ),
                              ),
                              const SizedBox(width: 10),
                              // 글자를 키운 폰에서 줄 밖으로 넘치지 않게 두 줄까지 쓴다(2026-12-01, 글자 1.3배. 한 줄로 끝을
                              // 줄이면 '근무 중에만 SOS를 …'처럼 뜻이 잘렸다). 버튼 높이 60에 1.3배 두 줄이 들어간다.
                              Flexible(
                                child: Text(
                                  label,
                                  maxLines: 2,
                                  overflow: TextOverflow.ellipsis,
                                  textAlign: TextAlign.center,
                                  style: TextStyle(
                                    fontSize: 16,
                                    height: 1.15,
                                    fontWeight: FontWeight.w800,
                                    color: pressing ? AppColors.onStrong : disabled ? AppColors.sub : AppColors.sosInk,
                                  ),
                                ),
                              ),
                              const SizedBox(width: 14),
                            ],
                          ),
                        ],
                      );
                    },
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

/// SOS 진행 화면(시안 ovSos). 보내는 중 → 서버 접수 → 관리자 확인 → 대응 완료를 보여 주고, 진행 중이면 작업자 취소 버튼을 둔다.
class SosScreen extends StatefulWidget {
  const SosScreen({super.key});

  @override
  State<SosScreen> createState() => _SosScreenState();
}

class _SosScreenState extends State<SosScreen> {
  bool _busy = false;

  /// 취소: 한 번 더 묻고, 취소하면 SOS 사유를 닫아 서버와 관리자에게 알린다.
  Future<void> _cancel() async {
    final ok = await confirmSsSheet(
      context,
      title: 'SOS 요청을 취소할까요?',
      message: '관리자에게 "작업자 취소"로 알리고 기록에 남겨요. 실제로 도움이 필요하면 취소하지 마세요.',
      cancel: '계속 요청',
      confirm: 'SOS 취소',
      confirmKind: SsButtonKind.sos,
    );
    if (!ok) return;
    await _run(WatchLink.instance.cancelSos, done: 'SOS를 취소했어요');
  }

  /// 위치를 다시 찾는다. 권한이 없으면 먼저 요청한다.
  Future<void> _retryLocation() async {
    try {
      if (!await WatchLink.instance.requestLocationPermission()) {
        if (mounted) ssToast(context, '위치 권한이 없어 위치를 보낼 수 없어요');
        return;
      }
    } on PlatformException catch (e) {
      if (mounted) ssToast(context, e.message ?? '권한을 요청하지 못했어요');
      return;
    }
    await _run(WatchLink.instance.retrySosLocation, done: '위치를 다시 찾고 있어요');
  }

  /// 네이티브 동작 [action]을 부르고 결과를 알린다.
  Future<void> _run(Future<String?> Function() action, {required String done}) async {
    setState(() => _busy = true);
    String? error;
    try {
      error = await action();
    } on PlatformException catch (e) {
      error = e.message ?? '기록하지 못했어요';
    }
    await WorkController.instance.refresh();
    if (!mounted) return;
    setState(() => _busy = false);
    ssToast(context, error ?? done);
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: WorkController.instance,
      builder: (context, _) {
        final sos = WorkController.instance.state.sos;
        if (sos == null) {
          return const SsPage(
            scaffold: true,
            header: SsHeader(title: '긴급 도움 요청', back: true),
            children: [SsEmpty(icon: Icons.sos_outlined, text: '보낸 SOS가 없어요')],
          );
        }
        final stage = sos.stage;
        final cancelled = stage == SosStage.cancelled;
        final steps = [SosStage.sending, SosStage.received, SosStage.acknowledged, SosStage.resolved];
        final message = switch (stage) {
          SosStage.sending => '관리자에게 보내고 있어요.',
          SosStage.received => '관리자에게 진동 알림이 갔어요. 안전한 곳에서 기다려 주세요.',
          SosStage.acknowledged => '관리자가 확인했어요. 곧 도착하거나 연락할 거예요.',
          SosStage.resolved => '관리자가 대응을 완료해서 SOS가 자동으로 해제됐어요.',
          SosStage.cancelled => 'SOS 요청을 취소했어요. 관리자에게 "작업자 취소"로 알렸어요.',
        };
        return SsPage(
          scaffold: true,
          header: const SsHeader(title: '긴급 도움 요청', back: true),
          children: [
            SsHero(
              tone: stage.closed ? SsTone.mute : SsTone.sos,
              icon: stage.closed ? Icons.check : Icons.warning_amber_rounded,
              title: stage == SosStage.resolved
                  ? '대응이 끝났어요'
                  : cancelled
                      ? 'SOS를 취소했어요'
                      : '긴급 도움 요청',
              subtitle: '누른 시각 ${_hm(sos.openedAt)}',
            ),
            SsCard(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  const SsCardTitle('진행 상황'),
                  if (!cancelled)
                    SsSteps(
                      labels: const ['보내는 중', '서버가 받음', '관리자 확인', '대응 완료'],
                      reached: steps.indexOf(stage),
                      color: AppColors.sos,
                    ),
                  // 서버에 닿지 못해 다시 시도 중일 때(step-plan 9단계 "전송 실패: 화면에 크게 경고하고 계속 재시도").
                  if (sos.failing)
                    Padding(
                      padding: const EdgeInsets.only(top: 12),
                      child: SsAlertBox(
                        icon: Icons.link_off,
                        child: Text.rich(
                          TextSpan(
                            text: '서버에 연결되지 않아 계속 다시 보내고 있어요 (${sos.sendAttempts}회 실패)\n',
                            children: const [
                              TextSpan(
                                text: '가능하면 주변에 직접 도움을 요청하세요.',
                                style: TextStyle(fontWeight: FontWeight.w500),
                              ),
                            ],
                          ),
                        ),
                      ),
                    ),
                  Padding(
                    padding: const EdgeInsets.only(top: 10),
                    child: Text(message, style: TextStyle(fontSize: 13, height: 1.5, color: AppColors.sub)),
                  ),
                ],
              ),
            ),
            // 위치는 관리자 알림 기록에만 남는다(위도·경도, 2026-11-12 팀 결정). 화면에는 보낸 상태만 보인다.
            SsCard(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  SsCardTitle(
                    '위치',
                    icon: Icons.place_outlined,
                    trailing: SsPill(
                      sos.location == SosLocationState.queued ? '첨부됨' : sos.location.label,
                      tone: switch (sos.location) {
                        SosLocationState.queued => SsTone.ok,
                        SosLocationState.locating => SsTone.mute,
                        SosLocationState.unavailable => SsTone.warn,
                      },
                    ),
                  ),
                  const SizedBox(height: 8),
                  Text(
                    sos.location == SosLocationState.unavailable
                        ? '위치를 보내지 못했어요. 관리자는 근무 구역을 기준으로 찾아가요.'
                        : 'SOS를 누른 때의 위치(위도·경도)를 관리자에게 함께 보내요.',
                    style: TextStyle(fontSize: 13, height: 1.5, color: AppColors.sub),
                  ),
                  if (sos.location == SosLocationState.unavailable) ...[
                    const SizedBox(height: 12),
                    SsButton('위치 다시 보내기', kind: SsButtonKind.line, small: true, onPressed: _busy ? null : _retryLocation),
                  ],
                ],
              ),
            ),
            if (!stage.closed)
              SsButton('잘못 눌렀어요 · SOS 취소', kind: SsButtonKind.ghost, onPressed: _busy ? null : _cancel)
            else
              SsButton('내 상태로 돌아가기', onPressed: () => Navigator.of(context).pop()),
          ],
        );
      },
    );
  }
}

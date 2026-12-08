import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/auth/account_setup.dart';
import '../common/auth/auth_service.dart';
import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import '../common/watch/watch_link.dart';
import 'day_segments.dart';
import 'sos_screen.dart';
import 'work_controller.dart';
import 'work_start_screen.dart';
import 'worker_sheets.dart';
import 'worker_status_tab.dart';
import 'worker_vitals_controller.dart';

// 작업자 '홈' 탭(2026-11-17, 화면 시안 v8 wHome). 6단계 근무 카드와 3단계 '내 몸의 신호'를 시안 배치로 다시 그렸다.
//
// - 위: 날짜·이름(누르면 내 정보), 워치 표시(연결·배터리)
// - 큰 상태 카드: 근무 전·정상·확인 필요(사유)·SOS·점심·근무 끝
// - 경고 상자: 다시 동의, 등록되지 않은 워치, 권한·전체 화면 알림
// - 근무 시작 체크인 버튼(근무 전), 내 몸의 신호 카드, 기준선 학습 카드(13단계), 근무 종료 버튼
// - 아래: SOS 줄(늘 보이고, 새 SOS는 근무 중에만 보냄)
//
// 휴게 버튼은 없다: 폰이 시간표대로 휴식·점심을 자동 기록한다(2026-11-25). 당분간 남겼던 임시 휴게 버튼은 2026-12-01에 뺐다.
// 시안의 홈 반응 검사 카드는 팀 결정 전이라 넣지 않았다(산출문서 README "시안과 다르게 구현하는 점").

/// 요일 이름(월요일 = 1).
const List<String> _weekdays = ['월', '화', '수', '목', '금', '토', '일'];

/// 시각을 HH:mm으로 적는다.
String _hm(DateTime time) => '${time.hour.toString().padLeft(2, '0')}:${time.minute.toString().padLeft(2, '0')}';

/// 분을 '50분', '2시간', '1시간 30분'처럼 적는다.
String durationLabel(int minutes) {
  final h = minutes ~/ 60;
  final m = minutes % 60;
  if (h == 0) return '$m분';
  return m == 0 ? '$h시간' : '$h시간 $m분';
}

/// 오늘 시간표 한 줄(정상 카드 오른쪽 위). 예: '50분 근무 · 10분 휴식'.
String scheduleLabel(ShiftPlanView plan) => '${durationLabel(plan.workMinutes)} 근무 · ${durationLabel(plan.breakMinutes)} 휴식';

/// 작업자 홈 탭. [onOpenMe]는 날짜 아래 이름을 눌렀을 때 '내 정보' 탭으로 옮긴다.
class WorkerHomeTab extends StatefulWidget {
  const WorkerHomeTab({super.key, this.onOpenMe});

  final VoidCallback? onOpenMe;

  @override
  State<WorkerHomeTab> createState() => _WorkerHomeTabState();
}

class _WorkerHomeTabState extends State<WorkerHomeTab> {
  // 값이 오지 않아도 끊김 표시와 지금 시간표 칸이 바뀌도록 주기적으로 다시 그린다.
  late final Timer _ticker;

  // 오늘 시간표(근무 중이면 그 근무의 시작 시각 포함). 근무 단계가 바뀔 때 다시 읽는다.
  ShiftPlanView? _plan;
  WorkPhase? _planPhase;

  // 근무 시작 전 워치 확인 중인지. 확인은 최대 5초 걸릴 수 있어 그사이 여러 번 눌러도 한 번만 묻게 한다.
  bool _checkingWatch = false;

  @override
  void initState() {
    super.initState();
    _ticker = Timer.periodic(const Duration(seconds: 1), (_) {
      if (mounted) setState(() {});
    });
    WorkController.instance.addListener(_onWork);
    _onWork();
  }

  @override
  void dispose() {
    _ticker.cancel();
    WorkController.instance.removeListener(_onWork);
    super.dispose();
  }

  /// 근무 단계가 바뀌면 시간표를 다시 읽는다(근무 시작 때 시작 시각이 생기고, 종료 때 사라짐).
  Future<void> _onWork() async {
    final phase = WorkController.instance.state.phase;
    if (phase == _planPhase && _plan != null) return;
    _planPhase = phase;
    try {
      final plan = await WatchLink.instance.shiftPlan();
      if (mounted) setState(() => _plan = plan);
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트
    } on PlatformException catch (e) {
      debugPrint('시간표 조회 실패: $e');
    }
  }

  /// 지금 시간표 칸(근무 중일 때). 점심이면 홈 카드를 '점심시간'으로 보인다.
  DaySegmentType? _segmentNow() {
    final plan = _plan;
    final start = plan?.start;
    if (plan == null || start == null) return null;
    return segmentAt(daySegments(plan), DateTime.now().difference(start).inMinutes);
  }

  /// 근무 시작: 워치가 연결·착용돼 있으면 근무 시작 체크인(구역·설문)을 열고, 아니면 이유를 알려 준다(시안 v6).
  /// 판정은 네이티브(`StatusEngine.checkWatchForWorkStart`)가 하고, 워치 값이 오래됐으면 최대 5초 물어본다(PR #56 리뷰 1).
  Future<void> _startCheckin() async {
    if (_checkingWatch) return;
    setState(() => _checkingWatch = true);
    String? problem;
    try {
      problem = await WatchLink.instance.checkWatchForWorkStart();
    } on PlatformException catch (e) {
      problem = '워치 상태를 확인하지 못했어요. 잠시 뒤 다시 눌러 주세요 (${e.message ?? e.code})';
    } finally {
      if (mounted) setState(() => _checkingWatch = false);
    }
    if (!mounted) return;
    if (problem != null) {
      await _showWatchNeed(problem);
      return;
    }
    await openWorkStart(context);
  }

  /// 근무를 시작할 수 없는 이유(시안 watchNeed 시트).
  Future<void> _showWatchNeed(String problem) {
    return showSsSheet<void>(
      context,
      title: '워치를 확인해 주세요',
      builder: (sheet) => Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            '근무를 시작하려면 등록한 워치가 연결되고 손목에 차여 있어야 해요.',
            style: TextStyle(fontSize: 13, height: 1.5, color: AppColors.sub),
          ),
          const SizedBox(height: 12),
          SsInfo(icon: Icons.watch_outlined, child: Text(problem)),
          const SizedBox(height: 4),
          SsButton('확인', onPressed: () => Navigator.of(sheet).pop()),
        ],
      ),
    );
  }

  /// 근무 종료(시안 endWork 시트). 워치 측정을 멈추므로 한 번 더 묻는다.
  Future<void> _endWork() async {
    final ok = await confirmSsSheet(
      context,
      title: '근무를 종료할까요?',
      message: '근무를 종료하면 워치 측정이 멈추고, 워치를 벗어도 관리자에게 알리지 않아요.',
      confirm: '종료',
    );
    if (!ok) return;
    await _act(WorkAction.endWork);
  }

  /// 근무 동작을 네이티브에 넘기고, 할 수 없다는 답이면 알려 준다.
  Future<void> _act(WorkAction action) async {
    final error = await WorkController.instance.act(action);
    if (error != null && mounted) ssToast(context, error);
  }

  @override
  Widget build(BuildContext context) {
    return ListenableBuilder(
      listenable: Listenable.merge([WorkController.instance, WorkerVitalsController.instance]),
      builder: (context, _) {
        final work = WorkController.instance.state;
        final vitalsController = WorkerVitalsController.instance;
        final vitals = vitalsController.vitals;
        final now = DateTime.now();
        final onDuty = work.phase == WorkPhase.working || work.phase == WorkPhase.onBreak;
        return Column(
          children: [
            Expanded(
              child: ListView(
                padding: const EdgeInsets.fromLTRB(ssPad, 8, ssPad, 24),
                children: [
                  _HomeHeader(now: now, vitals: vitals, onOpenMe: widget.onOpenMe),
                  _hero(work),
                  ..._warnings(work, vitalsController),
                  if (!onDuty)
                    Padding(
                      padding: const EdgeInsets.only(bottom: 12),
                      child: SsButton(
                        _checkingWatch ? '워치 상태를 확인하고 있어요' : '근무 시작 체크인 · 약 30초',
                        icon: Icons.wb_sunny_outlined,
                        busy: _checkingWatch,
                        // 동의 전에는 근무를 시작할 수 없다(2026-11-05 결정, 서버도 거부한다).
                        onPressed: work.consent && !WorkController.instance.busy ? _startCheckin : null,
                      ),
                    ),
                  _SignalsCard(vitals: vitals, now: now),
                  _BaselineCard(onTap: () => showBaselineSheet(context)),
                  if (onDuty) SsButton('근무 종료', onPressed: WorkController.instance.busy ? null : _endWork),
                ],
              ),
            ),
            // SOS 줄은 작업자 탭 공통 뼈대(WorkerShell)에 있다.
          ],
        );
      },
    );
  }

  /// 큰 상태 카드(시안 wHome의 hero).
  Widget _hero(WorkState work) {
    final segment = _segmentNow();
    // 폰이 점심을 휴게(BREAK)로 자동 기록하므로, 휴게 중이어도 시간표가 점심이면 점심으로 보인다.
    final phaseText = switch (work.phase) {
      WorkPhase.onBreak => segment == DaySegmentType.lunch ? '점심' : '휴식 중',
      WorkPhase.working => segment == DaySegmentType.lunch
          ? '점심'
          : segment == DaySegmentType.rest
              ? '휴식 중'
              : '작업 중',
      _ => null,
    };
    if (work.sosActive) {
      return SsHero(
        tone: SsTone.sos,
        icon: Icons.warning_amber_rounded,
        title: 'SOS 요청 중',
        subtitle: switch (work.sos!.stage) {
          SosStage.sending => work.sos!.failing ? '보내지 못해 다시 보내는 중' : '보내는 중',
          SosStage.received => '관리자에게 전달됨',
          SosStage.acknowledged => '관리자가 확인했어요',
          _ => '',
        },
        badge: phaseText == null ? null : SsPill(phaseText, tone: SsTone.sos),
        onTap: () => openSosScreen(context),
      );
    }
    if (work.reasons.isNotEmpty) {
      return SsHero(
        tone: SsTone.warn,
        icon: Icons.warning_amber_rounded,
        title: '확인이 필요해요',
        subtitle: work.reasons.map((r) => r.label).join(' · '),
        badge: phaseText == null ? null : SsPill(phaseText, tone: SsTone.warn),
      );
    }
    switch (work.phase) {
      case WorkPhase.beforeWork:
        return const SsHero(
          tone: SsTone.mute,
          icon: Icons.wb_sunny_outlined,
          title: '근무 전이에요',
          subtitle: '근무 시작 체크인을 하면 근무가 시작돼요',
        );
      case WorkPhase.offWork:
        return const SsHero(
          tone: SsTone.mute,
          icon: Icons.nightlight_outlined,
          title: '오늘 근무 끝!',
          subtitle: '수고하셨어요. 워치는 벗어도 돼요',
        );
      case WorkPhase.working:
      case WorkPhase.onBreak:
        if (segment == DaySegmentType.lunch) {
          return const SsHero(
            tone: SsTone.mute,
            icon: Icons.coffee_outlined,
            title: '점심시간이에요',
            subtitle: '점심시간 · 워치를 벗거나 충전할 수 있어요',
            badge: SsPill('점심', tone: SsTone.mute),
          );
        }
        final start = _plan?.start ?? work.phaseSince;
        final plan = _plan;
        // 오른쪽 위: 지금 단계 알약, 그 아래 오늘 시간표(n 근무 · m 휴식).
        return SsHero(
          tone: SsTone.ok,
          icon: Icons.check,
          title: '정상이에요',
          subtitle: start == null ? null : '${_hm(start)} 시작',
          badge: phaseText == null && plan == null
              ? null
              : Column(
                  crossAxisAlignment: CrossAxisAlignment.end,
                  children: [
                    if (phaseText != null) SsPill(phaseText, tone: SsTone.ok),
                    if (plan != null)
                      Padding(
                        padding: EdgeInsets.only(top: phaseText == null ? 0 : 6),
                        child: Text(
                          scheduleLabel(plan),
                          style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: SsTone.ok.ink),
                        ),
                      ),
                  ],
                ),
        );
    }
  }

  /// 상태 카드 아래 경고 상자들(다시 동의, 등록되지 않은 워치, 권한, 전체 화면 알림).
  List<Widget> _warnings(WorkState work, WorkerVitalsController controller) {
    return [
      // 동의가 없을 때. 동의서가 바뀌었으면(7단계) WorkerShell이 동의 화면으로 보내지만 서버에 닿지 못하면 여기 남고,
      // 작업자가 스스로 철회했으면(14단계) 동의 화면으로 보내지 않고 여기서 다시 동의할 수 있게 한다. 두 경우를 함께 말하는 문구다.
      if (work.loggedIn && !work.consent)
        SsAlertBox(
          icon: Icons.shield_outlined,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Text('수집 동의가 필요해요. 동의할 때까지 워치 데이터를 저장하지 않고, 근무를 시작할 수 없어요.'),
              const SizedBox(height: 10),
              SsButton('다시 동의하기', small: true, onPressed: () => goToNextSetupScreen(context)),
            ],
          ),
        ),
      if (controller.unregisteredWatch case final watch?)
        SsAlertBox(
          icon: Icons.watch_outlined,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text('등록되지 않은 워치가 연결돼 있어요 (${watch.name}). 등록한 워치의 데이터만 받아요.'),
              const SizedBox(height: 10),
              SsButton('이 워치로 다시 등록', small: true, onPressed: () => openWatchReRegister(context)),
            ],
          ),
        ),
      if (controller.permissionMissing)
        SsInfo(
          icon: Icons.notifications_none,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Text('워치와 통신하려면 근처 기기와 알림 권한이 필요해요.'),
              const SizedBox(height: 10),
              SsButton('권한 허용하기', small: true, onPressed: controller.start),
            ],
          ),
        ),
      // 11단계: 워치가 생체 이상 알림을 못 띄울 때 폰에서 10초 안에 취소하려면 전체 화면 알림 권한이 있어야 한다.
      if (controller.fullScreenMissing)
        SsInfo(
          icon: Icons.fullscreen,
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Text('워치 연결이 끊겼을 때 폰 화면에서 오알림을 취소하려면 전체 화면 알림을 허용해 주세요.'),
              const SizedBox(height: 10),
              SsButton('전체 화면 알림 허용', small: true, onPressed: WatchLink.instance.openFullScreenAlertSettings),
            ],
          ),
        ),
    ];
  }
}

/// 홈 맨 위 줄: 날짜·이름, 워치 표시, 내 정보 단추.
class _HomeHeader extends StatelessWidget {
  const _HomeHeader({required this.now, required this.vitals, this.onOpenMe});

  final DateTime now;
  final WorkerVitals vitals;
  final VoidCallback? onOpenMe;

  @override
  Widget build(BuildContext context) {
    final name = AuthService.instance.name ?? '';
    return Padding(
      padding: const EdgeInsets.fromLTRB(2, 6, 2, 0),
      child: Row(
        children: [
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text('${now.month}월 ${now.day}일 ${_weekdays[now.weekday - 1]}요일',
                    style: TextStyle(fontSize: 13, color: AppColors.sub)),
                // 이름을 누르면 '내 정보'로 간다. 오른쪽 위 이름 첫 글자 칸은 뺐다(2026-12-01 요청).
                Semantics(
                  button: true,
                  label: '$name님, 내 정보 열기',
                  excludeSemantics: true,
                  child: GestureDetector(
                    behavior: HitTestBehavior.opaque,
                    onTap: onOpenMe,
                    // 누르는 범위를 최소 48로 넓힌다(PR #221 리뷰: 글자 높이 약 31). 글자는 위에 붙이고 넓힌 몫은 아래 여백으로
                    // 쓰므로(바깥 아래 여백 14 → 0) 보이는 위치는 전과 같다.
                    child: ConstrainedBox(
                      constraints: const BoxConstraints(minHeight: 48),
                      child: Align(
                        alignment: Alignment.topLeft,
                        widthFactor: 1,
                        child: Padding(
                          padding: const EdgeInsets.only(top: 2),
                          child: Text('$name님', style: TextStyle(fontSize: 20, fontWeight: FontWeight.w800, color: AppColors.ink)),
                        ),
                      ),
                    ),
                  ),
                ),
              ],
            ),
          ),
          WatchIndicator(vitals: vitals, now: now),
        ],
      ),
    );
  }
}

/// 지금 근무 중(휴게 포함)인지. 근무 밖에는 워치가 아무것도 보내지 않아 '연결 끊김'을 보이지 않는다(2026-11-25).
bool get _onDuty {
  final phase = WorkController.instance.state.phase;
  return phase == WorkPhase.working || phase == WorkPhase.onBreak;
}

/// 워치 연결·배터리 표시(시안 .watch-indicator). 끊기면 회색, 배터리 10% 이하면 빨강. 근무 밖이면 값 없이 회색이다.
class WatchIndicator extends StatelessWidget {
  const WatchIndicator({super.key, required this.vitals, required this.now});

  final WorkerVitals vitals;
  final DateTime now;

  @override
  Widget build(BuildContext context) {
    final received = vitals.lastReceivedAt;
    final onDuty = _onDuty;
    final connected = onDuty && received != null && now.difference(received) <= disconnectedAfter;
    final battery = vitals.batteryPercent;
    final charging = vitals.charging == true;
    final low = connected && battery != null && battery <= 10 && !charging;
    final (Color bg, Color border, Color fg, Color dot) = !connected
        ? (AppColors.soft, AppColors.line, AppColors.sub, AppColors.faint)
        : low
            ? (AppColors.sosBg, AppColors.sosInk, AppColors.sosInk, const Color(0xFF00B881))
            // 연결됨: 밝은 모드 민트, 어두운 모드는 시안 .dark .watch-indicator 값.
            : AppColors.isDark
                ? (const Color(0xFF193E37), const Color(0xFF71CABA), const Color(0xFFB7F5E2), const Color(0xFF00B881))
                : (const Color(0xFFEEFBF7), const Color(0xFF71CDC0), const Color(0xFF123F4B), const Color(0xFF00B881));
    final text = connected && battery != null ? '$battery%${charging ? ' ⚡' : ''}' : '—%';
    return Semantics(
      label: !onDuty ? '근무 중에만 워치 수신' : (connected ? '워치 연결됨, 배터리 $text' : '워치 연결 끊김'),
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 7),
        decoration: BoxDecoration(color: bg, border: Border.all(color: border), borderRadius: BorderRadius.circular(999)),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Icon(Icons.watch_outlined, size: 14, color: fg),
            const SizedBox(width: 5),
            Container(width: 7, height: 7, decoration: BoxDecoration(color: dot, shape: BoxShape.circle)),
            const SizedBox(width: 5),
            Icon(Icons.battery_std, size: 14, color: fg),
            const SizedBox(width: 3),
            Text(text, style: TextStyle(fontSize: 12, fontWeight: FontWeight.w700, color: fg)),
          ],
        ),
      ),
    );
  }
}

/// '내 몸의 신호' 카드(시안 wHome의 card): 워치 상태 알약 3개와 신호 칸 4개(심박, 박동 간격, 피부 온도, 산소포화도).
class _SignalsCard extends StatelessWidget {
  const _SignalsCard({required this.vitals, required this.now});

  final WorkerVitals vitals;
  final DateTime now;

  @override
  Widget build(BuildContext context) {
    final onDuty = _onDuty;
    // 근무 밖에는 지난 값과 '연결 끊김'을 보이지 않고 '근무 중에만 측정해요'만 보인다.
    final problem = onDuty ? problemOf(vitals, now) : null;
    final received = vitals.lastReceivedAt;
    final connected = received != null && now.difference(received) <= disconnectedAfter;
    final battery = vitals.batteryPercent;
    final work = WorkController.instance.state;
    final consentText = work.consent ? '동의함' : '다시 동의 필요';
    return SsCard(
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SsCardTitle(
            '내 몸의 신호',
            // 시안 .lockb: 눌러서 '내 데이터는 어디에 있나요?'를 연다(14단계 개인정보 화면).
            trailing: GestureDetector(
              onTap: () => showPrivacySheet(context, consentText: consentText),
              child: Container(
                padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 4),
                decoration: BoxDecoration(color: AppColors.soft, borderRadius: BorderRadius.circular(999)),
                child: Row(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Icon(Icons.lock_outline, size: 14, color: AppColors.sub),
                    SizedBox(width: 4),
                    Text('내 폰에만 저장', style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: AppColors.sub)),
                  ],
                ),
              ),
            ),
          ),
          const SizedBox(height: 12),
          Wrap(
            spacing: 8,
            runSpacing: 8,
            children: [
              if (!onDuty)
                const SsPill('근무 중에만 측정해요', tone: SsTone.mute)
              else ...[
                SsPill(
                  received == null ? '연결 확인 중' : (connected ? '연결됨' : '연결 끊김'),
                  tone: connected ? SsTone.ok : SsTone.warn,
                ),
                SsPill(
                  switch (vitals.worn) {
                    true => '착용',
                    false => '미착용',
                    null => '착용 확인 중',
                  },
                  tone: vitals.worn == false ? SsTone.warn : (vitals.worn == true ? SsTone.ok : SsTone.mute),
                ),
                SsPill(
                  battery == null ? '배터리 확인 중' : '배터리 $battery%${vitals.charging == true ? ' · 충전 중' : ''}',
                  tone: battery != null && battery <= 10 && vitals.charging != true ? SsTone.warn : SsTone.mute,
                ),
              ],
            ],
          ),
          const SizedBox(height: 14),
          Row(
            children: [
              Expanded(
                child: _Signal(
                  icon: Icons.favorite_border,
                  label: '심박',
                  text: readingCard(onDuty ? vitals.hr : null, unit: 'bpm', decimals: 0, problem: problem),
                ),
              ),
              const SizedBox(width: 10),
              Expanded(
                child: _Signal(
                  icon: Icons.monitor_heart_outlined,
                  label: '박동 간격',
                  text: readingCard(onDuty ? vitals.ibi : null, unit: 'ms', decimals: 0, problem: problem),
                ),
              ),
            ],
          ),
          const SizedBox(height: 10),
          Row(
            children: [
              Expanded(
                child: _Signal(
                  icon: Icons.thermostat_outlined,
                  label: '피부 온도',
                  text: readingCard(onDuty ? vitals.temperature : null, unit: '°C', decimals: 1, problem: problem),
                ),
              ),
              const SizedBox(width: 10),
              // SpO2는 휴식마다 한 번 재는 값이라 실시간이 아니다. 마지막 성공 값과 그 시각을 보여 준다(10단계).
              // 근무 밖에는 다른 칸처럼 지난 값을 보이지 않는다.
              Expanded(
                child: _Signal(icon: Icons.water_drop_outlined, label: '산소포화도', text: spo2Card(onDuty ? vitals.spo2 : null)),
              ),
            ],
          ),
        ],
      ),
    );
  }
}

/// 신호 칸 하나(시안 .sig).
class _Signal extends StatelessWidget {
  const _Signal({required this.icon, required this.label, required this.text});

  final IconData icon;
  final String label;
  final VitalCardText text;

  @override
  Widget build(BuildContext context) {
    final hasValue = text.value != noValueText;
    return Container(
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(color: AppColors.soft, borderRadius: BorderRadius.circular(16)),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(icon, size: 16, color: AppColors.sub),
              const SizedBox(width: 5),
              // 글자를 키운 폰에서 '산소포화도'가 칸을 넘치지 않게, 넓으면 글자를 줄여 한 줄에 다 보인다(2026-12-01).
              Flexible(
                child: FittedBox(
                  fit: BoxFit.scaleDown,
                  alignment: Alignment.centerLeft,
                  child: Text(label, maxLines: 1, style: TextStyle(fontSize: 12.5, fontWeight: FontWeight.w600, color: AppColors.sub)),
                ),
              ),
            ],
          ),
          const SizedBox(height: 6),
          Text.rich(
            TextSpan(
              text: hasValue ? text.value : '–',
              style: TextStyle(
                fontSize: 24,
                fontWeight: FontWeight.w800,
                letterSpacing: -0.48,
                color: hasValue ? AppColors.ink : AppColors.faint,
              ),
              children: [
                if (hasValue && text.unit != null)
                  TextSpan(
                    text: ' ${text.unit}',
                    style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: AppColors.sub),
                  ),
              ],
            ),
          ),
          const SizedBox(height: 2),
          Text(
            text.detail,
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: TextStyle(fontSize: 11.5, color: text.warning ? AppColors.warnInk : AppColors.faint),
          ),
        ],
      ),
    );
  }
}

/// 기준선 학습 카드(시안 baseline 버튼, 13단계). 판정 가능한 휴식 수는 네이티브 분석기가 센 값이다.
class _BaselineCard extends StatelessWidget {
  const _BaselineCard({required this.onTap});

  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final count = baselineRestCount();
    final learning = baselineLearning();
    return SsCard(
      onTap: onTap,
      child: Row(
        children: [
          SsRing(
            value: (count / baselineLearnRests).clamp(0.0, 1.0),
            size: 64,
            stroke: 8,
            color: AppColors.brand,
            track: AppColors.brandSoft,
            child: Text(
              learning ? '$count/$baselineLearnRests' : '완료',
              style: TextStyle(fontSize: 14, fontWeight: FontWeight.w800, color: AppColors.ink),
            ),
          ),
          const SizedBox(width: 16),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  children: [
                    Icon(Icons.auto_awesome_outlined, size: 16, color: AppColors.ink),
                    const SizedBox(width: 6),
                    Text(learning ? '기준선 학습 중' : '내 몸 기준으로 판단해요',
                        style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: AppColors.ink)),
                  ],
                ),
                const SizedBox(height: 4),
                Text(
                  '${learning ? '학습 중에는 휴식 회복으로 알리지 않고 기본 안전 감시만 해요.' : '쌓인 기록으로 회복을 판정해요.'} '
                  '판정 가능한 휴식 $count번',
                  style: TextStyle(fontSize: 13, height: 1.5, color: AppColors.sub),
                ),
              ],
            ),
          ),
          Icon(Icons.chevron_right, size: 18, color: AppColors.sub),
        ],
      ),
    );
  }
}

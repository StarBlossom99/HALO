import 'dart:async';

import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import '../common/watch/watch_link.dart';
import 'reaction_test_screen.dart';
import 'work_controller.dart';
import 'work_zones.dart';

/// 근무 시작 체크인을 연다. 설문을 내고 근무를 시작했으면 true다. 시작하면 이어서 '2분 숨 고르기' 화면을 띄운다.
Future<bool> openWorkStart(BuildContext context) async {
  final navigator = Navigator.of(context);
  final started = await navigator.push<bool>(MaterialPageRoute(builder: (_) => const WorkStartScreen()));
  if (started == true) await navigator.push<void>(MaterialPageRoute(builder: (_) => const BreathScreen()));
  return started == true;
}

/// 수면 시간 블록과 저장할 대표값(분). guide.md "근무 시작 설문" 표와 같다.
const List<(String, int)> _sleepOptions = [
  ('4시간 미만', 180),
  ('4–6시간', 300),
  ('6–8시간', 420),
  ('8시간 이상', 540),
];

/// 피로도·스트레스 블록(1 낮음, 2 보통, 3 높음).
const List<(String, int)> _levelOptions = [('낮음', 1), ('보통', 2), ('높음', 3)];

/// 증상 블록과 코드. 'NONE'(없음)은 다른 증상과 함께 고를 수 없다.
const List<(String, String)> _symptomOptions = [
  ('없음', 'NONE'),
  ('어지러움', 'DIZZINESS'),
  ('숨이 참', 'SHORT_OF_BREATH'),
  ('통증', 'PAIN'),
  ('기타', 'OTHER'),
];

/// 체크인 단계(시안 ckSteps 순서).
enum _Step { zone, sleep, fatigue, stress, symptoms, reaction, done }

/// 근무 시작 체크인(7단계 근무 시작 설문, 2026-11-17 시안 v8 wCheckin). 한 화면에 한 문항씩 큰 블록으로 고른다:
/// 근무 구역 → 수면 → 피로 → 스트레스 → 증상(여러 개) → 반응 검사(선택) → 요약 → 근무 시작.
///
/// 제출하면 네이티브가 근무 시작 기록·설문·서버 보고를 한 트랜잭션으로 남긴다. 서버에는 구역만 가고 설문 값과 반응 검사는
/// 이 휴대폰에만 남는다(관리자는 보지 않음, docs/guide.md "근무 시작 설문").
class WorkStartScreen extends StatefulWidget {
  const WorkStartScreen({super.key});

  @override
  State<WorkStartScreen> createState() => _WorkStartScreenState();
}

class _WorkStartScreenState extends State<WorkStartScreen> {
  WorkZoneList? _zones;
  WorkZone? _zone;
  int? _sleep;
  int? _fatigue;
  int? _stress;
  final Set<String> _symptoms = {};
  final TextEditingController _note = TextEditingController();
  ReactionResult? _reaction;
  bool _submitting = false;
  _Step _step = _Step.zone;

  @override
  void initState() {
    super.initState();
    _loadZones();
  }

  @override
  void dispose() {
    _note.dispose();
    super.dispose();
  }

  /// 구역 목록을 읽는다(서버, 실패하면 캐시).
  Future<void> _loadZones() async {
    final zones = await loadWorkZones();
    if (mounted) setState(() => _zones = zones);
  }

  /// 다음 단계로. 잠깐 뒤에 넘겨 고른 블록이 파랗게 바뀌는 것을 보이게 한다.
  void _next() {
    if (_step == _Step.done) return;
    setState(() => _step = _Step.values[_step.index + 1]);
  }

  /// 블록 하나를 골랐을 때: 값을 두고 다음으로.
  void _pick(VoidCallback set) {
    setState(set);
    Timer(const Duration(milliseconds: 180), () {
      if (mounted) _next();
    });
  }

  /// 뒤로: 앞 단계로, 첫 단계면 닫는다.
  void _back() {
    if (_step == _Step.zone) {
      Navigator.of(context).pop(false);
    } else {
      setState(() => _step = _Step.values[_step.index - 1]);
    }
  }

  /// 증상 블록을 누를 때. '없음'은 혼자만 고를 수 있다.
  void _toggleSymptom(String code) {
    setState(() {
      if (_symptoms.contains(code)) {
        _symptoms.remove(code);
      } else if (code == 'NONE') {
        _symptoms
          ..clear()
          ..add('NONE');
      } else {
        _symptoms
          ..remove('NONE')
          ..add(code);
      }
    });
  }

  /// 증상을 다 골랐는지. '기타'를 골랐으면 내용도 있어야 한다.
  bool get _symptomsDone => _symptoms.isNotEmpty && (!_symptoms.contains('OTHER') || _note.text.trim().isNotEmpty);

  /// 설문을 내고 근무를 시작한다. 네이티브가 할 수 없다고 하면(동의 없음 등) 이유를 보이고 화면에 남는다.
  Future<void> _submit() async {
    setState(() => _submitting = true);
    final survey = <String, Object?>{
      'zoneId': _zone?.id,
      'zoneName': _zone?.name,
      'sleepMinutes': _sleep,
      'fatigue': _fatigue,
      'stress': _stress,
      // 저장 순서를 블록 순서로 맞춘다.
      'symptoms': [for (final (_, code) in _symptomOptions) if (_symptoms.contains(code)) code],
      'symptomNote': _symptoms.contains('OTHER') ? _note.text.trim() : null,
    };
    final error = await WorkController.instance.act(WorkAction.startWork, survey: survey, pvt: _reaction?.toMap());
    if (!mounted) return;
    setState(() => _submitting = false);
    if (error != null) {
      ssToast(context, error);
      return;
    }
    Navigator.of(context).pop(true);
  }

  /// 단계 제목.
  String get _question => switch (_step) {
        _Step.zone => '오늘 어디서 일하세요?',
        _Step.sleep => '지난밤 얼마나 잤나요?',
        _Step.fatigue => '지금 얼마나 피곤하세요?',
        _Step.stress => '지금 스트레스는 어때요?',
        _Step.symptoms => '불편한 곳이 있나요?',
        _Step.reaction => '반응 속도 검사 (선택)',
        _Step.done => '오늘도 안전하게 시작해요',
      };

  @override
  Widget build(BuildContext context) {
    final total = _Step.values.length - 1;
    final progress = _step == _Step.done ? 1.0 : _step.index / total;
    final private = _step != _Step.zone && _step != _Step.done;
    return PopScope(
      canPop: _step == _Step.zone,
      onPopInvokedWithResult: (didPop, _) {
        if (!didPop) _back();
      },
      child: Scaffold(
        backgroundColor: AppColors.bg,
        body: SafeArea(
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              // 머리: 뒤로, '근무 시작 체크인 · 약 30초', 닫기.
              Padding(
                padding: const EdgeInsets.fromLTRB(8, 4, 8, 6),
                child: Row(
                  children: [
                    IconButton(onPressed: _back, icon: Icon(Icons.chevron_left, color: AppColors.ink)),
                    Expanded(
                      child: Text(
                        '근무 시작 체크인 · 약 30초',
                        textAlign: TextAlign.center,
                        style: TextStyle(fontSize: 13, fontWeight: FontWeight.w600, color: AppColors.sub),
                      ),
                    ),
                    IconButton(
                      onPressed: () => Navigator.of(context).pop(false),
                      icon: Icon(Icons.close, color: AppColors.sub),
                    ),
                  ],
                ),
              ),
              // 진행 막대(.prog).
              Padding(
                padding: const EdgeInsets.symmetric(horizontal: ssPad),
                child: ClipRRect(
                  borderRadius: BorderRadius.circular(3),
                  child: LinearProgressIndicator(
                    value: progress,
                    minHeight: 6,
                    color: AppColors.brand,
                    backgroundColor: AppColors.soft,
                  ),
                ),
              ),
              Expanded(
                child: ListView(
                  padding: const EdgeInsets.fromLTRB(ssPad, 28, ssPad, 24),
                  children: [
                    Text(
                      _step == _Step.done ? '준비 완료' : '${_step.index + 1} / $total',
                      style: TextStyle(fontSize: 14, fontWeight: FontWeight.w700, color: AppColors.brand),
                    ),
                    const SizedBox(height: 8),
                    Text(
                      _question,
                      style: TextStyle(
                        fontSize: 26,
                        fontWeight: FontWeight.w800,
                        letterSpacing: -0.78,
                        height: 1.3,
                        color: AppColors.ink,
                      ),
                    ),
                    const SizedBox(height: 8),
                    if (private)
                      Row(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Padding(
                            padding: const EdgeInsets.only(top: 2),
                            child: Icon(Icons.lock_outline, size: 14, color: AppColors.sub),
                          ),
                          SizedBox(width: 4),
                          // 글자를 키운 폰에서 넘치지 않게 줄을 바꾼다(2026-12-01).
                          Expanded(
                            child: Text('이 폰에만 저장 · 관리자에게 공유되지 않아요', style: TextStyle(fontSize: 13, color: AppColors.sub)),
                          ),
                        ],
                      )
                    else if (_step == _Step.zone)
                      Text('고른 구역은 관리자에게 공유돼요', style: TextStyle(fontSize: 13, color: AppColors.sub)),
                    const SizedBox(height: 24),
                    ..._body(),
                  ],
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }

  /// 단계별 내용.
  List<Widget> _body() {
    switch (_step) {
      case _Step.zone:
        final zones = _zones;
        if (zones == null) return const [Center(child: CircularProgressIndicator())];
        if (zones.zones.isEmpty) {
          // 서버·캐시 모두 없으면 구역 없이 시작할 수 있다(7단계).
          return [
            const SsInfo(icon: Icons.info_outline, child: Text('구역 목록을 받지 못했어요. 구역 없이 근무를 시작해요.')),
            SsButton('다음', onPressed: _next),
          ];
        }
        return [
          if (zones.fromCache)
            const SsInfo(icon: Icons.link_off, child: Text('서버에 연결할 수 없어 저장해 둔 구역 목록을 보여 줘요.')),
          _grid([
            for (final zone in zones.zones)
              SsBlock(label: zone.name, on: _zone?.id == zone.id, onTap: () => _pick(() => _zone = zone)),
          ], two: zones.zones.length > 3),
        ];
      case _Step.sleep:
        return [
          _grid([
            for (final (label, value) in _sleepOptions)
              SsBlock(label: label, on: _sleep == value, onTap: () => _pick(() => _sleep = value)),
          ], two: true),
        ];
      case _Step.fatigue:
        return [
          _grid([
            for (final (label, value) in _levelOptions)
              SsBlock(label: label, on: _fatigue == value, onTap: () => _pick(() => _fatigue = value)),
          ]),
        ];
      case _Step.stress:
        return [
          _grid([
            for (final (label, value) in _levelOptions)
              SsBlock(label: label, on: _stress == value, onTap: () => _pick(() => _stress = value)),
          ]),
        ];
      case _Step.symptoms:
        return [
          _grid([
            for (final (label, code) in _symptomOptions)
              SsBlock(label: label, on: _symptoms.contains(code), onTap: () => _toggleSymptom(code)),
          ], two: true),
          if (_symptoms.contains('OTHER'))
            Padding(
              padding: const EdgeInsets.only(bottom: 12),
              child: TextField(
                controller: _note,
                maxLength: 100,
                onChanged: (_) => setState(() {}),
                decoration: const InputDecoration(hintText: '기타 증상'),
              ),
            ),
          SsButton('다음', onPressed: _symptomsDone ? _next : null),
        ];
      case _Step.reaction:
        return [
          ReactionPad(
            onSkip: _next,
            onDone: (result) {
              setState(() => _reaction = result);
              _next();
            },
          ),
        ];
      case _Step.done:
        final sleep = _sleepOptions.where((o) => o.$2 == _sleep).map((o) => o.$1).firstOrNull;
        String level(int? v) => _levelOptions.where((o) => o.$2 == v).map((o) => o.$1).firstOrNull ?? '-';
        final symptoms = [for (final (label, code) in _symptomOptions) if (_symptoms.contains(code)) label].join(', ');
        return [
          SsCard(
            flat: true,
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 4),
            child: SsKvList([
              SsKv('근무 구역', _zone?.name ?? '-',
                  valueWidget: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      // 값 자리가 최대 55%라(SsKv) 좁은 폰에서 긴 구역 이름이 넘치지 않게 줄을 바꾼다(PR #217 리뷰).
                      Flexible(
                        child: Text(
                          _zone?.name ?? '-',
                          textAlign: TextAlign.right,
                          style: const TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600),
                        ),
                      ),
                      const SizedBox(width: 6),
                      const SsPill('관리자 공유', tone: SsTone.brand),
                    ],
                  )),
              SsKv('수면', sleep ?? '-'),
              SsKv('피로도', level(_fatigue)),
              SsKv('스트레스', level(_stress)),
              SsKv('증상', symptoms.isEmpty ? '-' : symptoms),
              SsKv('반응 속도', _reaction == null ? '하지 않음' : '${_reaction!.meanMs}ms'),
            ]),
          ),
          const SsInfo(icon: Icons.lock_outline, child: Text('근무 구역만 관리자에게 공유돼요. 나머지는 이 폰에만 저장해요.')),
          // 다른 근무 동작을 처리하는 중(WorkController.busy)에도 막는다(PR #51 리뷰 7).
          ListenableBuilder(
            listenable: WorkController.instance,
            builder: (context, _) => SsButton(
              '근무 시작',
              busy: _submitting,
              onPressed: WorkController.instance.busy ? null : _submit,
            ),
          ),
        ];
    }
  }

  /// 블록 묶음(.blocks). [two]면 두 칸씩.
  Widget _grid(List<Widget> blocks, {bool two = false}) {
    if (!two) {
      return Column(
        children: [for (final b in blocks) Padding(padding: const EdgeInsets.only(bottom: 10), child: b)],
      );
    }
    return Padding(
      padding: const EdgeInsets.only(bottom: 4),
      child: GridView.count(
        crossAxisCount: 2,
        shrinkWrap: true,
        physics: const NeverScrollableScrollPhysics(),
        mainAxisSpacing: 10,
        crossAxisSpacing: 10,
        childAspectRatio: 2.3,
        children: blocks,
      ),
    );
  }
}

/// 근무 시작 직후 '앉아서 2분 숨 고르기' 화면(시안 v8 wBreath, 13단계 시작 기준선 2분).
///
/// 시작 기준선은 근무 시작 때 워치에 보낸 하루 시간표의 첫 2분(baseline 구간)에 워치가 원시 PPG로 잰다(10단계). 이 화면은
/// 그동안 앉아 있으라는 안내와 남은 시간만 보여 주고, 측정 자체는 화면과 상관없이 돈다. 건너뛰어도 측정은 이어진다.
/// 남은 시간은 근무 시작 시각(네이티브 시간표)부터 센다. 기준선 값을 쓰는 판정은 13단계 분석기에서 연결한다.
class BreathScreen extends StatefulWidget {
  const BreathScreen({super.key});

  @override
  State<BreathScreen> createState() => _BreathScreenState();
}

class _BreathScreenState extends State<BreathScreen> {
  static const Duration _length = Duration(minutes: 2);

  Timer? _timer;
  DateTime _start = DateTime.now();

  @override
  void initState() {
    super.initState();
    _loadStart();
    _timer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (!mounted) return;
      if (DateTime.now().difference(_start) >= _length) {
        _timer?.cancel();
        ssToast(context, '근무를 시작했어요 · 오늘도 안전하게');
        Navigator.of(context).pop();
      } else {
        setState(() {});
      }
    });
  }

  /// 근무 시작 시각(시작 기준선의 시작)을 읽는다. 못 읽으면 화면을 연 때부터 센다.
  Future<void> _loadStart() async {
    try {
      final plan = await WatchLink.instance.shiftPlan();
      if (plan.start != null && mounted) setState(() => _start = plan.start!);
    } on Exception {
      // 그대로 화면을 연 때부터 센다.
    }
  }

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final left = _length - DateTime.now().difference(_start);
    final seconds = left.inSeconds.clamp(0, _length.inSeconds);
    return Scaffold(
      backgroundColor: AppColors.bg,
      body: SafeArea(
        child: ListView(
          padding: const EdgeInsets.fromLTRB(ssPad, 70, ssPad, 24),
          children: [
            Text(
              '근무 시작 · 시작 기준 재기',
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 13, fontWeight: FontWeight.w700, color: AppColors.brand),
            ),
            const SizedBox(height: 10),
            Text(
              '앉아서 2분\n숨 고르기',
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 28, fontWeight: FontWeight.w800, letterSpacing: -0.84, color: AppColors.ink),
            ),
            const SizedBox(height: 40),
            Center(
              child: SsRing(
                value: seconds / _length.inSeconds,
                size: 240,
                stroke: 14,
                color: AppColors.brand,
                track: AppColors.brandSoft,
                child: Column(
                  mainAxisSize: MainAxisSize.min,
                  children: [
                    Text(
                      '${seconds ~/ 60}:${(seconds % 60).toString().padLeft(2, '0')}',
                      style: TextStyle(
                        fontSize: 52,
                        fontWeight: FontWeight.w800,
                        color: AppColors.ink,
                        fontFeatures: [FontFeature.tabularFigures()],
                      ),
                    ),
                    Text('편하게 앉아 계세요', style: TextStyle(fontSize: 13, color: AppColors.sub)),
                  ],
                ),
              ),
            ),
            const SizedBox(height: 36),
            Text(
              '오늘 내 몸의 출발점을 재요. 이 값으로 휴식 때 회복을 비교해요.',
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 13, height: 1.5, color: AppColors.sub),
            ),
            const SizedBox(height: 28),
            SsButton('건너뛰기', kind: SsButtonKind.ghost, onPressed: () => Navigator.of(context).pop()),
          ],
        ),
      ),
    );
  }
}

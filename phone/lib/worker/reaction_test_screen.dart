import 'dart:async';
import 'dart:math';

import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';

/// 반응 검사(PVT-B) 한 번의 결과. 회차별 반응 시간(ms)과 잰 시각.
class ReactionResult {
  const ReactionResult(this.takenAt, this.reactionMs);

  final DateTime takenAt;
  final List<int> reactionMs;

  /// 평균 반응 시간(ms).
  int get meanMs => reactionMs.isEmpty ? 0 : (reactionMs.reduce((a, b) => a + b) / reactionMs.length).round();

  /// 네이티브로 넘길 값. 키는 MainActivity.kt `parsePvt`와 같다. 평균은 화면과 같은 값이 저장되도록 여기서 계산해 넘긴다.
  Map<String, Object?> toMap() =>
      {'takenAt': takenAt.millisecondsSinceEpoch, 'reactionMs': reactionMs, 'meanMs': meanMs};
}

/// 반응 검사 판(시안 v8 reactionBody, 2026-11-17). 근무 시작 체크인의 한 단계로 넣고([WorkStartScreen]), 따로 연 화면
/// ([ReactionTestScreen])에서도 쓴다. 안전한 곳에서 멈춘 상태로 '터치!' 신호에 반응한 시간을 3회 잰다(7단계, docs/guide.md
/// "반응 검사"). 표준 PVT-B(3분)가 아니라 참고용 기록이며 판정·분석에 쓰지 않고 서버로 보내지 않는다.
class ReactionPad extends StatefulWidget {
  const ReactionPad({super.key, required this.onDone, this.onSkip, this.skipLabel = '건너뛰기', this.doneLabel = '다음'});

  /// 3회를 마치고 아래 버튼을 눌렀을 때.
  final ValueChanged<ReactionResult> onDone;

  /// 시작 전 아래 버튼(건너뛰기·돌아가기). null이면 버튼이 없다.
  final VoidCallback? onSkip;
  final String skipLabel;
  final String doneLabel;

  @override
  State<ReactionPad> createState() => _ReactionPadState();
}

/// 검사 진행 단계.
enum _Stage { ready, waiting, signal, tooEarly, done }

class _ReactionPadState extends State<ReactionPad> {
  // 시안대로 3회 잰다(2026-11-10).
  static const int _trials = 3;

  // 신호가 나오기 전 기다리는 시간(무작위). 신호 시각을 예측하지 못하게 한다.
  static const int _minDelayMs = 2000;
  static const int _maxDelayMs = 5000;

  final Random _random = Random();
  final Stopwatch _stopwatch = Stopwatch();
  final List<int> _times = [];
  _Stage _stage = _Stage.ready;
  Timer? _timer;
  DateTime? _startedAt;

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }

  /// 다음 회차를 시작한다. 무작위로 기다린 뒤 신호를 띄운다.
  void _startTrial() {
    _startedAt ??= DateTime.now();
    setState(() => _stage = _Stage.waiting);
    _timer?.cancel();
    _timer = Timer(Duration(milliseconds: _minDelayMs + _random.nextInt(_maxDelayMs - _minDelayMs)), () {
      if (!mounted) return;
      _stopwatch
        ..reset()
        ..start();
      setState(() => _stage = _Stage.signal);
    });
  }

  /// 판을 누를 때. 신호 전에 누르면 그 회차를 다시 하고(앞 회차는 유지), 신호 뒤면 반응 시간을 남긴다.
  void _onTap() {
    switch (_stage) {
      case _Stage.ready:
      case _Stage.tooEarly:
        _startTrial();
      case _Stage.waiting:
        _timer?.cancel();
        setState(() => _stage = _Stage.tooEarly);
      case _Stage.signal:
        _stopwatch.stop();
        _times.add(_stopwatch.elapsedMilliseconds);
        if (_times.length >= _trials) {
          setState(() => _stage = _Stage.done);
        } else {
          _startTrial();
        }
      case _Stage.done:
        break;
    }
  }

  /// 처음부터 다시 잰다.
  void _again() {
    _timer?.cancel();
    setState(() {
      _times.clear();
      _startedAt = null;
      _stage = _Stage.ready;
    });
  }

  @override
  Widget build(BuildContext context) {
    if (_stage == _Stage.done) {
      final result = ReactionResult(_startedAt!, List.unmodifiable(_times));
      return Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          _Pad(
            color: AppColors.brandSoft,
            child: Column(
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                Text('${result.meanMs}ms',
                    style: TextStyle(fontSize: 30, fontWeight: FontWeight.w800, color: AppColors.brand)),
                const SizedBox(height: 8),
                Text('평균 반응 속도 · ${result.reactionMs.join(' / ')}ms',
                    style: TextStyle(fontSize: 13, color: AppColors.sub)),
                const SizedBox(height: 12),
                Text('결과는 상태 판정에 반영하지 않아요.', style: TextStyle(fontSize: 13, color: AppColors.sub)),
              ],
            ),
          ),
          SsButton('다시 검사하기', kind: SsButtonKind.ghost, onPressed: _again),
          const SizedBox(height: 10),
          SsButton(widget.doneLabel, onPressed: () => widget.onDone(result)),
        ],
      );
    }
    final (Color bg, Widget body) = switch (_stage) {
      _Stage.ready => (
          AppColors.brandSoft,
          Column(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              Icon(Icons.monitor_heart_outlined, size: 28, color: AppColors.brand),
              SizedBox(height: 12),
              Text('화면을 눌러 시작', style: TextStyle(fontSize: 20, fontWeight: FontWeight.w800, color: AppColors.brand)),
              SizedBox(height: 8),
              Text("'터치!'가 나오면 바로 누르세요 · 3회",
                  style: TextStyle(fontSize: 13, fontWeight: FontWeight.w500, color: AppColors.sub)),
            ],
          ),
        ),
      _Stage.waiting => (
          AppColors.soft,
          Column(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              Text('기다려 주세요…', style: TextStyle(fontSize: 20, fontWeight: FontWeight.w800, color: AppColors.sub)),
              const SizedBox(height: 8),
              Text('${_times.length + 1} / $_trials회', style: TextStyle(fontSize: 13, color: AppColors.sub)),
            ],
          ),
        ),
      _Stage.signal => (
          AppColors.ok,
          Text('터치!', style: TextStyle(fontSize: 44, fontWeight: FontWeight.w800, color: AppColors.onStrong)),
        ),
      _Stage.tooEarly => (
          AppColors.soft,
          Column(
            mainAxisAlignment: MainAxisAlignment.center,
            children: [
              Text('너무 빨랐어요', style: TextStyle(fontSize: 20, fontWeight: FontWeight.w800, color: AppColors.sub)),
              Text('다시 눌러 주세요', style: TextStyle(fontSize: 15, fontWeight: FontWeight.w800, color: AppColors.sub)),
            ],
          ),
        ),
      _Stage.done => (AppColors.soft, const SizedBox()),
    };
    final feedback = switch (_stage) {
      _Stage.tooEarly => '기존 회차는 유지돼요. 신호가 나오면 눌러 주세요.',
      _Stage.signal => '지금 화면을 눌러 주세요.',
      _Stage.waiting => '신호가 나오기 전에는 누르지 마세요.',
      _ => '',
    };
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        GestureDetector(
          behavior: HitTestBehavior.opaque,
          // 손가락이 닿는 순간 재도록 탭이 아니라 누름 시작에 반응한다.
          onTapDown: (_) => _onTap(),
          child: _Pad(color: bg, child: body),
        ),
        if (feedback.isNotEmpty)
          Padding(
            padding: const EdgeInsets.only(bottom: 12),
            child: Text(feedback, textAlign: TextAlign.center, style: TextStyle(fontSize: 13, color: AppColors.sub)),
          ),
        if (_stage == _Stage.ready && widget.onSkip != null)
          SsButton(widget.skipLabel, kind: SsButtonKind.ghost, onPressed: widget.onSkip),
      ],
    );
  }
}

/// 검사 판 모양(.rt: 높이 280, 모서리 26).
class _Pad extends StatelessWidget {
  const _Pad({required this.color, required this.child});

  final Color color;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    return Container(
      height: 280,
      margin: const EdgeInsets.only(bottom: 12),
      padding: const EdgeInsets.all(20),
      decoration: BoxDecoration(color: color, borderRadius: BorderRadius.circular(26)),
      alignment: Alignment.center,
      child: child,
    );
  }
}

/// 따로 연 반응 검사 화면(시안 wReaction). 다 재면 [ReactionResult]를 돌려주며 닫고, 중간에 나가면 null이다.
class ReactionTestScreen extends StatelessWidget {
  const ReactionTestScreen({super.key});

  @override
  Widget build(BuildContext context) {
    return SsPage(
      scaffold: true,
      header: const SsHeader(title: '반응 속도 검사', back: true, right: SsPill('선택')),
      children: [
        Padding(
          padding: EdgeInsets.only(bottom: 12),
          child: Text(
            "안전한 곳에서 작업을 멈추고 진행해 주세요.\n'터치!' 신호가 나타나면 화면을 눌러 주세요.\n3회 측정 · 결과는 상태 판정에 반영하지 않아요.",
            style: TextStyle(fontSize: 13, height: 1.7, color: AppColors.sub),
          ),
        ),
        ReactionPad(
          doneLabel: '결과 저장하고 돌아가기',
          skipLabel: '돌아가기',
          onSkip: () => Navigator.of(context).pop(),
          onDone: (result) => Navigator.of(context).pop(result),
        ),
      ],
    );
  }
}

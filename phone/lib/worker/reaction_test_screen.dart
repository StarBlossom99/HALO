import 'dart:async';
import 'dart:math';

import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';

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

/// 반응 검사 화면(7단계, docs/guide.md "반응 검사"). 근무 시작 화면의 선택 검사로, 안전한 곳에서 멈춘 상태로 '터치!' 신호에
/// 반응한 시간을 3회 잰다(시안대로). 표준 PVT-B(3분)가 아니라 참고용 기록이며 판정·분석에 쓰지 않고 서버로 보내지 않는다.
/// 다 재면 [ReactionResult]를 돌려주며 닫고, 중간에 나가면 null이다.
class ReactionTestScreen extends StatefulWidget {
  const ReactionTestScreen({super.key});

  @override
  State<ReactionTestScreen> createState() => _ReactionTestScreenState();
}

/// 검사 진행 단계.
enum _Stage { ready, waiting, signal, tooEarly, done }

class _ReactionTestScreenState extends State<ReactionTestScreen> {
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

  /// 화면을 누를 때. 신호 전에 누르면 그 회차를 다시 하고, 신호 뒤면 반응 시간을 남긴다.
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

  /// 단계별 안내 문구.
  String get _message => switch (_stage) {
        _Stage.ready => '안전한 곳에서 작업을 멈추고 진행하세요.\n화면에 "터치!"가 나오면 바로 누르세요.\n\n화면을 눌러 시작',
        _Stage.waiting => '기다리세요...',
        _Stage.signal => '터치!',
        _Stage.tooEarly => '너무 빨리 눌렀어요.\n화면을 눌러 이 회차를 다시 하세요.',
        _Stage.done => '검사를 마쳤어요',
      };

  @override
  Widget build(BuildContext context) {
    final result = _startedAt == null ? null : ReactionResult(_startedAt!, List.unmodifiable(_times));
    return Scaffold(
      appBar: AppBar(title: const Text('반응 검사 (선택)')),
      body: _stage == _Stage.done
          // 결과 화면의 '확인' 버튼이 시스템 내비게이션 바에 가려지지 않게 한다.
          ? SafeArea(top: false, child: _DoneView(result: result!))
          : GestureDetector(
              behavior: HitTestBehavior.opaque,
              // 손가락이 닿는 순간 재도록 탭이 아니라 누름 시작에 반응한다.
              onTapDown: (_) => _onTap(),
              child: Container(
                color: _stage == _Stage.signal ? AppColors.primaryContainer : AppColors.surface,
                alignment: Alignment.center,
                padding: const EdgeInsets.all(24),
                child: Column(
                  mainAxisAlignment: MainAxisAlignment.center,
                  children: [
                    // 지금 재는 회차(1부터).
                    Text('${min(_times.length + 1, _trials)} / $_trials회', style: AppTextStyles.bodyMd),
                    const SizedBox(height: 16),
                    Text(
                      _message,
                      textAlign: TextAlign.center,
                      style: _stage == _Stage.signal ? AppTextStyles.headlineLg : AppTextStyles.bodyLg,
                    ),
                    if (_times.isNotEmpty) ...[
                      const SizedBox(height: 24),
                      Text('지난 회차: ${_times.last}ms', style: AppTextStyles.bodyMd),
                    ],
                  ],
                ),
              ),
            ),
    );
  }
}

/// 3회를 마친 결과. 결과는 참고용이며 판정·분석에 쓰지 않는다고 함께 알린다.
class _DoneView extends StatelessWidget {
  const _DoneView({required this.result});

  final ReactionResult result;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.all(24),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          const SizedBox(height: 24),
          Text('평균 ${result.meanMs}ms', textAlign: TextAlign.center, style: AppTextStyles.headlineLg),
          const SizedBox(height: 8),
          Text('회차별 ${result.reactionMs.map((ms) => '${ms}ms').join(' · ')}',
              textAlign: TextAlign.center, style: AppTextStyles.bodyMd),
          const SizedBox(height: 24),
          Text('결과는 이 휴대폰에만 저장하고, 상태 판정이나 분석에는 쓰지 않아요.',
              textAlign: TextAlign.center, style: AppTextStyles.labelSm),
          const Spacer(),
          FilledButton(onPressed: () => Navigator.of(context).pop(result), child: const Text('확인')),
        ],
      ),
    );
  }
}

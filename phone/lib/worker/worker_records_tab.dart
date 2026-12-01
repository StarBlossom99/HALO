import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import '../common/ui/ss.dart';
import '../common/watch/watch_link.dart';
import 'day_segments.dart';
import 'shift_detail_screen.dart';
import 'worker_home_tab.dart';
import 'work_controller.dart';
import 'worker_vitals_controller.dart';

/// 그래프에서 점 사이가 이보다 멀면 선을 끊고 그 사이를 '측정 제외'(빗금)로 칠한다. 미착용·연결 끊김·신호 약함 구간을 이어 그려
/// 값이 있던 것처럼 보이지 않게 한다. 피부 온도는 약 2분마다 오므로 그보다 넉넉하게 둔다.
const Duration trendGap = Duration(minutes: 5);

// 그래프 색(시안 .signal-history-card의 --graph-* 값).
// 어두운 모드는 시안 .dark .signal-history-card 값이다.
Color get _graphLine => AppColors.isDark ? const Color(0xFF5AE1C5) : const Color(0xFF009E8D);
Color get _graphGrid => AppColors.isDark ? const Color(0xFF536781) : const Color(0xFFD6E1ED);
Color get _graphRest => AppColors.isDark ? const Color(0xFF3A4B62) : const Color(0xFFE6E9EE);
Color get _graphHatch => AppColors.isDark ? const Color(0xFFA7B7CE) : const Color(0xFFB1BFD1);
Color get _graphBorder => AppColors.isDark ? AppColors.line : const Color(0xFFCBD8E8);

/// 시각을 HH:mm으로 적는다.
String _hm(DateTime time) => '${time.hour.toString().padLeft(2, '0')}:${time.minute.toString().padLeft(2, '0')}';

/// 작업자 '기록' 탭(4단계, 2026-11-17 시안 v8 wRecords). 폰 DB에 저장된 오늘 심박·피부 온도를 1분 평균 그래프로 보여 준다.
///
/// 앱을 다시 켜도 DB에서 읽으므로 오늘 추이가 그대로 나온다. 탭은 계속 만들어진 채로 있으므로 1분마다 다시 읽고,
/// 당겨서 새로고침할 수도 있다. 근무 중이면 시간표의 휴게·점심 구간을 회색으로 칠한다.
///
/// 아래에는 '지난 근무'(근무마다 체크인 수면·피로와 휴식별 회복 판정 점, 누르면 [ShiftDetailScreen])와 '반응 속도 검사' 기록을
/// 둔다(2026-12-01 시안 `docs/산출문서/worker-records-history.html` '바꾸면 · 기록 탭'). 모두 폰 DB에서 읽고 관리자는 보지 않는다.
class WorkerRecordsTab extends StatefulWidget {
  const WorkerRecordsTab({super.key});

  @override
  State<WorkerRecordsTab> createState() => _WorkerRecordsTabState();
}

class _WorkerRecordsTabState extends State<WorkerRecordsTab> {
  // 1분 평균이 새로 생기는 간격에 맞춰 다시 읽는다.
  static const Duration _refreshInterval = Duration(minutes: 1);

  // 마지막으로 읽은 추이. 처음 읽기 전에는 null이다.
  VitalsTrend? _trend;

  // 근무 중이면 오늘 시간표(휴게 구간 칠하기). 근무 전·종료 뒤면 시작 시각이 없다.
  ShiftPlanView? _plan;

  // 읽기 실패 문구. 성공하면 null이다.
  String? _error;

  // 지난 근무와 반응 속도 검사. 처음 읽기 전에는 null이다.
  WorkHistory? _history;

  // 지난 근무 읽기 실패 문구. 그래프와 따로 둔다(한쪽이 실패해도 다른 쪽은 보이게).
  String? _historyError;

  // 주기적으로 다시 읽는 타이머.
  Timer? _timer;

  @override
  void initState() {
    super.initState();
    _load();
    _timer = Timer.periodic(_refreshInterval, (_) => _load());
  }

  @override
  void dispose() {
    _timer?.cancel();
    super.dispose();
  }

  /// 오늘 0시부터 지금까지의 추이와 시간표, 지난 근무를 읽는다.
  Future<void> _load() async {
    await Future.wait([_loadTrend(), _loadHistory()]);
  }

  /// 지난 근무(체크인 + 휴식별 판정)와 반응 속도 검사를 읽는다.
  Future<void> _loadHistory() async {
    try {
      final history = await WatchLink.instance.workHistory();
      if (!mounted) return;
      setState(() {
        _history = history;
        _historyError = null;
      });
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() => _historyError = '지난 근무를 불러오지 못했어요: ${e.message ?? e.code}');
    } catch (e) {
      // 기록 값이 예상과 달라 읽다가 실패해도 칸이 끝없이 도는 대신 오류를 보인다(PR #230 리뷰).
      debugPrint('workHistory failed: $e');
      if (!mounted) return;
      setState(() => _historyError = '지난 근무를 불러오지 못했어요');
    }
  }

  /// 오늘 0시부터 지금까지의 추이와 시간표를 읽는다.
  Future<void> _loadTrend() async {
    final now = DateTime.now();
    try {
      final trend = await WatchLink.instance.vitalsTrend(DateTime(now.year, now.month, now.day), now);
      ShiftPlanView? plan;
      try {
        plan = await WatchLink.instance.shiftPlan();
      } on PlatformException {
        plan = null;
      }
      if (!mounted) return;
      setState(() {
        _trend = trend;
        _plan = plan;
        _error = null;
      });
    } on MissingPluginException {
      // 네이티브가 없는 위젯 테스트
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() => _error = '기록을 불러오지 못했어요: ${e.message ?? e.code}');
    }
  }

  /// '지난 근무'와 '반응 속도 검사' 칸.
  List<Widget> _historySections(BuildContext context) {
    final history = _history;
    final error = _historyError;
    final shifts = history?.shifts ?? const <ShiftRecord>[];
    final reactions = history?.reactions ?? const <ReactionRecord>[];
    return [
      const SsSection('지난 근무'),
      if (error != null)
        SsAlertBox(icon: Icons.error_outline, child: Text(error))
      else if (history == null)
        const Padding(padding: EdgeInsets.all(24), child: Center(child: CircularProgressIndicator()))
      else if (shifts.isEmpty)
        const SsList(children: [
          SsEmpty(icon: Icons.event_note_outlined, text: '근무를 시작하면 휴식마다 회복 결과가 여기에 쌓여요', compact: true),
        ])
      else ...[
        SsList(children: [
          for (final shift in shifts)
            _ShiftRow(
              shift: shift,
              onTap: () => Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => ShiftDetailScreen(shift: shift))),
            ),
        ]),
        Padding(
          padding: const EdgeInsets.fromLTRB(4, 0, 4, 4),
          child: Wrap(
            spacing: 14,
            runSpacing: 6,
            children: [
              for (final kind in const [RestKind.ok, RestKind.slow, RestKind.notJudged, RestKind.learning])
                Row(mainAxisSize: MainAxisSize.min, children: [
                  RestDot(kind, size: 10),
                  const SizedBox(width: 5),
                  Text(restKindLabel(kind), style: TextStyle(fontSize: 12, color: AppColors.sub)),
                ]),
            ],
          ),
        ),
        Padding(
          padding: const EdgeInsets.fromLTRB(4, 4, 4, 0),
          child: Text(
            '점 하나가 휴식 한 번이에요. 근무 시작 때 고른 수면·피로를 함께 보여 줘요.',
            style: TextStyle(fontSize: 12, color: AppColors.sub),
          ),
        ),
      ],
      const SsSection('반응 속도 검사'),
      SsList(children: [
        if (history != null && reactions.isEmpty)
          const SsEmpty(icon: Icons.bolt_outlined, text: '근무 시작 체크인에서 반응 검사를 하면 여기에 남아요', compact: true),
        for (final r in reactions)
          SsListItem(
            // 같은 날 여러 번 한 검사를 가르도록 시각도 붙인다(PR #230 리뷰).
            title: '${shiftDateLabel(r.at)} ${hmLabel(r.at)}',
            trailing: Text(
              '${r.meanMs}ms',
              style: TextStyle(
                fontSize: 15,
                fontWeight: FontWeight.w700,
                color: AppColors.ink,
                fontFeatures: const [FontFeature.tabularFigures()],
              ),
            ),
          ),
      ]),
    ];
  }

  /// 오늘 근무의 휴게·점심 구간(시각). 근무 중이 아니면 빈 목록이다.
  List<(DateTime, DateTime, bool)> _breaks() {
    final plan = _plan;
    final start = plan?.start;
    if (plan == null || start == null) return const [];
    return [
      for (final s in daySegments(plan))
        if (s.type != DaySegmentType.work)
          (start.add(Duration(minutes: s.start)), start.add(Duration(minutes: s.end)), s.type == DaySegmentType.lunch),
    ];
  }

  @override
  Widget build(BuildContext context) {
    final trend = _trend;
    return Column(
      children: [
        SsHeader(
          title: '내 기록',
          right: ListenableBuilder(
            // 근무 시작·종료로도 표시가 바뀌므로 근무 상태도 함께 듣는다.
            listenable: Listenable.merge([WorkController.instance, WorkerVitalsController.instance]),
            builder: (context, _) => WatchIndicator(vitals: WorkerVitalsController.instance.vitals, now: DateTime.now()),
          ),
        ),
        Expanded(
          child: RefreshIndicator(
            onRefresh: _load,
            child: ListView(
              // 내용이 짧아도 당겨서 새로고침이 되도록 항상 스크롤되게 한다.
              physics: const AlwaysScrollableScrollPhysics(),
              padding: const EdgeInsets.fromLTRB(ssPad, 0, ssPad, 24),
              children: [
                Padding(
                  padding: EdgeInsets.fromLTRB(2, 0, 2, 12),
                  child: Text('오늘 생체 신호 · 이 폰에만 저장된 기록', style: TextStyle(fontSize: 12, color: AppColors.sub)),
                ),
                if (_error case final error?)
                  SsAlertBox(icon: Icons.error_outline, child: Text(error))
                else if (trend == null)
                  const Padding(padding: EdgeInsets.all(40), child: Center(child: CircularProgressIndicator()))
                else ...[
                  _SignalChartCard(title: '심박', unit: 'bpm', decimals: 0, points: trend.hr, breaks: _breaks(),
                      defaultLow: 50, defaultHigh: 150),
                  _SignalChartCard(title: '피부 온도', unit: '°C', decimals: 1, points: trend.temperature, breaks: _breaks(),
                      defaultLow: 32.5, defaultHigh: 34.5),
                ],
                ..._historySections(context),
              ],
            ),
          ),
        ),
      ],
    );
  }
}

/// '지난 근무' 한 줄: 날짜, 수면·피로, 휴식별 판정 점, 오른쪽 요약 알약. 누르면 근무 상세를 연다.
class _ShiftRow extends StatelessWidget {
  const _ShiftRow({required this.shift, required this.onTap});

  final ShiftRecord shift;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final (summary, tone) = shiftSummary(shift);
    final kinds = [for (final r in shift.rests) restKindOf(r)];
    return Semantics(
      button: true,
      label: '${shiftDateLabel(shift.start)} 근무, $summary',
      child: InkWell(
        onTap: onTap,
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 15),
          child: Row(
            children: [
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(shiftDateLabel(shift.start), style: AppTextStyles.listTitle),
                    Padding(
                      padding: const EdgeInsets.only(top: 3),
                      child: Text(shiftSubtitle(shift), style: AppTextStyles.listSub, maxLines: 1, overflow: TextOverflow.ellipsis),
                    ),
                    if (kinds.isNotEmpty)
                      Padding(
                        padding: const EdgeInsets.only(top: 9),
                        child: Wrap(spacing: 5, runSpacing: 5, children: [for (final k in kinds) RestDot(k)]),
                      ),
                  ],
                ),
              ),
              const SizedBox(width: 10),
              SsPill(summary, tone: tone),
              Padding(
                padding: const EdgeInsets.only(left: 6),
                child: Icon(Icons.chevron_right, size: 18, color: AppColors.sub),
              ),
            ],
          ),
        ),
      ),
    );
  }
}

/// 신호 하나의 1분 평균 그래프 카드(시안 signalChartCard). 제목·기간, 단위, 그래프(누르거나 끌면 그 시각의 값), 범례, 표로 보기.
class _SignalChartCard extends StatefulWidget {
  const _SignalChartCard({
    required this.title,
    required this.unit,
    required this.decimals,
    required this.points,
    required this.breaks,
    required this.defaultLow,
    required this.defaultHigh,
  });

  final String title;
  final String unit;
  final int decimals;
  final List<TrendPoint> points;

  /// 휴게·점심 구간(시작, 끝, 점심인지).
  final List<(DateTime, DateTime, bool)> breaks;

  /// 값 축 기본 범위. 값이 범위를 벗어나면 넓힌다.
  final double defaultLow;
  final double defaultHigh;

  @override
  State<_SignalChartCard> createState() => _SignalChartCardState();
}

class _SignalChartCardState extends State<_SignalChartCard> {
  // 그래프에서 고른 시각. 없으면 안내 문구를 보인다.
  DateTime? _cursor;
  bool _showTable = false;

  /// 고른 시각에 가장 가까운 점(2분 안). 없으면 측정 제외.
  TrendPoint? _pointAt(DateTime at) {
    TrendPoint? best;
    for (final p in widget.points) {
      final d = p.at.difference(at).abs();
      if (d <= const Duration(minutes: 2) && (best == null || d < best.at.difference(at).abs())) best = p;
    }
    return best;
  }

  @override
  Widget build(BuildContext context) {
    final points = widget.points;
    final now = DateTime.now();
    final first = points.isEmpty ? now.subtract(const Duration(hours: 1)) : points.first.at;
    final last = points.isEmpty ? now : (points.last.at.isAfter(now) ? points.last.at : now);
    final cursor = _cursor;
    final readout = cursor == null
        ? '그래프를 누르면 시각과 값을 확인할 수 있어요.'
        : switch (_pointAt(cursor)) {
            final p? => '${_hm(cursor)} · ${p.value.toStringAsFixed(widget.decimals)} ${widget.unit}',
            null => '${_hm(cursor)} · 측정 제외',
          };
    return Container(
      margin: const EdgeInsets.only(bottom: 12),
      padding: const EdgeInsets.fromLTRB(16, 18, 16, 18),
      decoration: BoxDecoration(
        color: AppColors.card,
        borderRadius: BorderRadius.circular(22),
        border: Border.all(color: _graphBorder),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Row(
            children: [
              Expanded(
                child: Text('${widget.title} · 1분 평균',
                    style: TextStyle(fontSize: 16, fontWeight: FontWeight.w800, color: AppColors.ink)),
              ),
              if (points.isNotEmpty)
                Text('${_hm(first)}–${_hm(points.last.at)}', style: TextStyle(fontSize: 10, color: AppColors.sub)),
            ],
          ),
          const SizedBox(height: 12),
          Text(widget.unit, style: TextStyle(fontSize: 11, color: AppColors.sub)),
          if (points.isEmpty)
            SizedBox(
              height: 120,
              child: Center(child: Text('오늘 저장된 값이 없어요', style: TextStyle(fontSize: 13, color: AppColors.sub))),
            )
          else
            LayoutBuilder(
              builder: (context, box) {
                final painter = SignalChartPainter(
                  points: points,
                  from: first,
                  to: last,
                  breaks: widget.breaks,
                  defaultLow: widget.defaultLow,
                  defaultHigh: widget.defaultHigh,
                  cursor: cursor,
                );
                // 누른 x 위치를 시각으로 바꾼다.
                void pick(Offset local) {
                  final at = painter.timeAt(local.dx, box.maxWidth);
                  if (at != null) setState(() => _cursor = at);
                }

                return GestureDetector(
                  onTapDown: (d) => pick(d.localPosition),
                  onHorizontalDragUpdate: (d) => pick(d.localPosition),
                  child: SizedBox(height: 214, width: box.maxWidth, child: CustomPaint(painter: painter)),
                );
              },
            ),
          Padding(
            padding: const EdgeInsets.only(top: 2),
            child: Text(readout, style: TextStyle(fontSize: 11, height: 1.5, color: AppColors.sub)),
          ),
          const SizedBox(height: 7),
          // 범례(.signal-legend).
          Wrap(
            spacing: 11,
            runSpacing: 4,
            children: [
              _Legend(swatch: Container(width: 18, height: 3, color: _graphLine), label: widget.title),
              _Legend(swatch: CustomPaint(size: const Size(18, 10), painter: _HatchSwatch()), label: '측정 제외'),
              _Legend(swatch: Container(width: 18, height: 10, color: _graphRest), label: '휴게'),
            ],
          ),
          const SizedBox(height: 12),
          Text('신호가 약하거나 워치를 벗은 구간은 비어 있어요.', style: TextStyle(fontSize: 11, height: 1.6, color: AppColors.sub)),
          if (points.isNotEmpty) ...[
            const SizedBox(height: 14),
            Divider(height: 1, color: _graphGrid),
            TextButton(
              onPressed: () => setState(() => _showTable = !_showTable),
              child: Text(_showTable ? '표 닫기' : '표로 보기',
                  style: TextStyle(fontSize: 13, fontWeight: FontWeight.w700, color: _graphLine)),
            ),
            if (_showTable) _Table(points: points, unit: widget.unit, decimals: widget.decimals),
          ],
        ],
      ),
    );
  }
}

/// 범례 한 칸.
class _Legend extends StatelessWidget {
  const _Legend({required this.swatch, required this.label});

  final Widget swatch;
  final String label;

  @override
  Widget build(BuildContext context) {
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [swatch, const SizedBox(width: 5), Text(label, style: TextStyle(fontSize: 10, color: AppColors.sub))],
    );
  }
}

/// 범례의 빗금 칸. 만들 때 색을 받아 두어, 폰 모드가 바뀌면 새 색으로 다시 그린다(PR #91 리뷰).
class _HatchSwatch extends CustomPainter {
  _HatchSwatch() : color = _graphHatch;

  // 빗금 색(밝은·어두운 모드별).
  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    final paint = Paint()
      ..color = color
      ..strokeWidth = 1;
    // 칸 밖으로 그리지 않는다. 자르지 않으면 빗금 끝이 옆 범례 글자('심박')에 붙었다(2026-12-01).
    canvas.clipRect(Offset.zero & size);
    for (double x = -size.height; x < size.width; x += 4) {
      canvas.drawLine(Offset(x, size.height), Offset(x + size.height, 0), paint);
    }
  }

  @override
  bool shouldRepaint(covariant _HatchSwatch oldDelegate) => oldDelegate.color != color;
}

/// 30분마다의 평균 표(시안 '표로 보기').
class _Table extends StatelessWidget {
  const _Table({required this.points, required this.unit, required this.decimals});

  final List<TrendPoint> points;
  final String unit;
  final int decimals;

  @override
  Widget build(BuildContext context) {
    final start = points.first.at;
    final rows = <(DateTime, double?, int)>[];
    for (var t = DateTime(start.year, start.month, start.day, start.hour, start.minute < 30 ? 0 : 30);
        !t.isAfter(points.last.at);
        t = t.add(const Duration(minutes: 30))) {
      final end = t.add(const Duration(minutes: 30));
      final inside = points.where((p) => !p.at.isBefore(t) && p.at.isBefore(end)).toList();
      final avg = inside.isEmpty ? null : inside.map((p) => p.value).reduce((a, b) => a + b) / inside.length;
      rows.add((t, avg, 30 - inside.length));
    }
    final head = TextStyle(fontSize: 10, fontWeight: FontWeight.w700, color: AppColors.ink);
    final cell = TextStyle(fontSize: 10, color: AppColors.ink);
    return ConstrainedBox(
      constraints: const BoxConstraints(maxHeight: 240),
      child: SingleChildScrollView(
        child: Table(
          border: TableBorder(horizontalInside: BorderSide(color: AppColors.line)),
          children: [
            TableRow(children: [
              Padding(padding: EdgeInsets.all(8), child: Text('시각', style: head)),
              Padding(padding: EdgeInsets.all(8), child: Text('평균', style: head)),
              Padding(padding: EdgeInsets.all(8), child: Text('측정 제외', style: head)),
            ]),
            for (final (at, avg, missing) in rows)
              TableRow(children: [
                Padding(padding: const EdgeInsets.all(8), child: Text(_hm(at), style: cell)),
                Padding(
                  padding: const EdgeInsets.all(8),
                  child: Text(avg == null ? '—' : '${avg.toStringAsFixed(decimals)} $unit', style: cell),
                ),
                Padding(padding: const EdgeInsets.all(8), child: Text('${missing.clamp(0, 30)}분', style: cell)),
              ]),
          ],
        ),
      ),
    );
  }
}

/// 1분 평균 그래프(시안 signal-plot). 왼쪽에 값 눈금, 아래에 시각 눈금, 회색 휴게 칸, 빗금 측정 제외 칸, 초록 선, 고른 시각의 점선.
/// [trendGap]보다 먼 점 사이는 선을 끊고 빗금을 친다.
class SignalChartPainter extends CustomPainter {
  SignalChartPainter({
    required this.points,
    required this.from,
    required this.to,
    required this.breaks,
    required this.defaultLow,
    required this.defaultHigh,
    this.cursor,
  });

  final List<TrendPoint> points;
  final DateTime from;
  final DateTime to;
  final List<(DateTime, DateTime, bool)> breaks;
  final double defaultLow;
  final double defaultHigh;
  final DateTime? cursor;

  // 만들 때의 밝은·어두운 모드. 모드가 바뀌면 다시 그린다(색은 그릴 때 AppColors에서 읽음).
  final bool dark = AppColors.isDark;

  // 그림 안쪽 여백(시안 viewBox 350×214에서 x 42~336, y 24~174).
  static const double _left = 36;
  static const double _right = 8;
  static const double _top = 24;
  static const double _bottom = 40;

  /// x 위치를 시각으로 바꾼다. 그림 밖이면 null이다.
  DateTime? timeAt(double x, double width) {
    final plotW = width - _left - _right;
    if (plotW <= 0) return null;
    final f = ((x - _left) / plotW).clamp(0.0, 1.0);
    final span = to.difference(from).inMilliseconds;
    return from.add(Duration(milliseconds: (span * f).round()));
  }

  @override
  void paint(Canvas canvas, Size size) {
    final plot = Rect.fromLTRB(_left, _top, size.width - _right, size.height - _bottom);
    final spanMs = math.max(1, to.difference(from).inMilliseconds);
    double xOf(DateTime t) => plot.left + plot.width * (t.difference(from).inMilliseconds / spanMs).clamp(0.0, 1.0);

    // 값 축 범위: 기본 범위에 값을 모두 담고, 눈금 4개로 나눈다.
    final values = points.map((p) => p.value);
    var low = math.min(defaultLow, values.reduce(math.min));
    var high = math.max(defaultHigh, values.reduce(math.max));
    if (high - low < 1e-6) high = low + 1;
    double yOf(double v) => plot.bottom - plot.height * (v - low) / (high - low);

    final textStyle = TextStyle(fontSize: 10, color: AppColors.sub);
    void label(String text, Offset at, {TextAlign align = TextAlign.center, double fontSize = 10}) {
      final tp = TextPainter(
        text: TextSpan(text: text, style: textStyle.copyWith(fontSize: fontSize)),
        textDirection: TextDirection.ltr,
        textAlign: align,
      )..layout();
      final dx = switch (align) {
        TextAlign.right => at.dx - tp.width,
        TextAlign.center => at.dx - tp.width / 2,
        _ => at.dx,
      };
      tp.paint(canvas, Offset(dx, at.dy - tp.height / 2));
    }

    // 휴게·점심 칸.
    final restPaint = Paint()..color = _graphRest;
    for (final (start, end, lunch) in breaks) {
      if (end.isBefore(from) || start.isAfter(to)) continue;
      final r = Rect.fromLTRB(xOf(start), plot.top, xOf(end), plot.bottom);
      canvas.drawRect(r, restPaint);
      label(lunch ? '점심' : '휴게', Offset(r.center.dx, plot.top + 8), fontSize: 8);
    }

    // 가로 눈금선과 값.
    final gridPaint = Paint()
      ..color = _graphGrid
      ..strokeWidth = 1;
    for (var i = 0; i <= 3; i++) {
      final v = low + (high - low) * (i + 0.5) / 4;
      final y = yOf(v);
      canvas.drawLine(Offset(plot.left, y), Offset(plot.right, y), gridPaint);
      label(v.toStringAsFixed(high - low < 5 ? 1 : 0), Offset(plot.left - 6, y), align: TextAlign.right);
    }

    // 측정 제외(점 사이가 trendGap보다 먼 구간) 빗금.
    final hatch = Paint()
      ..color = _graphHatch
      ..strokeWidth = 1.5;
    for (var i = 1; i < points.length; i++) {
      if (points[i].at.difference(points[i - 1].at) <= trendGap) continue;
      final r = Rect.fromLTRB(xOf(points[i - 1].at), plot.top, xOf(points[i].at), plot.bottom);
      canvas.save();
      canvas.clipRect(r);
      for (double x = r.left - plot.height; x < r.right; x += 6) {
        canvas.drawLine(Offset(x, plot.bottom), Offset(x + plot.height * 0.84, plot.top), hatch);
      }
      canvas.restore();
    }

    // 시각 눈금(정시마다, 많으면 2·3시간마다).
    final hours = to.difference(from).inMinutes / 60;
    final step = hours > 9 ? 3 : (hours > 4 ? 2 : 1);
    var tick = DateTime(from.year, from.month, from.day, from.hour + 1);
    while (!tick.isAfter(to)) {
      if (tick.hour % step == 0) label('${tick.hour}시', Offset(xOf(tick), plot.bottom + 18));
      tick = tick.add(const Duration(hours: 1));
    }

    // 선.
    final linePaint = Paint()
      ..color = _graphLine
      ..strokeWidth = 1.8
      ..style = PaintingStyle.stroke
      ..strokeJoin = StrokeJoin.round
      ..strokeCap = StrokeCap.round;
    final path = Path();
    TrendPoint? previous;
    for (final p in points) {
      final o = Offset(xOf(p.at), yOf(p.value));
      if (previous != null && p.at.difference(previous.at) <= trendGap) {
        path.lineTo(o.dx, o.dy);
      } else {
        path.moveTo(o.dx, o.dy);
        // 앞뒤로 이어지지 않는 점도 보이도록 작은 점을 찍는다.
        canvas.drawCircle(o, 1.5, Paint()..color = _graphLine);
      }
      previous = p;
    }
    canvas.save();
    canvas.clipRect(plot);
    canvas.drawPath(path, linePaint);
    canvas.restore();

    // 고른 시각의 점선.
    if (cursor case final c?) {
      final x = xOf(c);
      final dash = Paint()
        ..color = AppColors.sub
        ..strokeWidth = 1;
      for (double y = plot.top; y < plot.bottom; y += 6) {
        canvas.drawLine(Offset(x, y), Offset(x, math.min(y + 3, plot.bottom)), dash);
      }
    }
  }

  @override
  bool shouldRepaint(covariant SignalChartPainter old) =>
      old.points != points || old.cursor != cursor || old.breaks != breaks || old.to != to || old.dark != dark;
}

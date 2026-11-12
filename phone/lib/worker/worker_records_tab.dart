import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import '../common/watch/watch_link.dart';
import 'sos_screen.dart';

/// 그래프에서 점 사이가 이보다 멀면 선을 끊는다. 미착용·연결 끊김 구간을 이어 그려 값이 있던 것처럼 보이지 않게 한다.
/// 피부 온도는 약 2분마다 오므로 그보다 넉넉하게 둔다.
const Duration trendGap = Duration(minutes: 5);

/// 작업자 '내 기록' 탭(4단계). 폰 DB에 저장된 오늘 HR·피부 온도를 1분 평균 추이 그래프로 보여 준다.
///
/// 앱을 다시 켜도 DB에서 읽으므로 오늘 추이가 그대로 나온다. 탭은 계속 만들어진 채로 있으므로 1분마다 다시 읽고,
/// 당겨서 새로고침할 수도 있다.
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

  // 읽기 실패 문구. 성공하면 null이다.
  String? _error;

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

  /// 오늘 0시부터 지금까지의 추이를 읽는다.
  Future<void> _load() async {
    final now = DateTime.now();
    try {
      final trend = await WatchLink.instance.vitalsTrend(DateTime(now.year, now.month, now.day), now);
      if (!mounted) return;
      setState(() {
        _trend = trend;
        _error = null;
      });
    } on PlatformException catch (e) {
      if (!mounted) return;
      setState(() => _error = '기록을 불러오지 못했습니다: ${e.message ?? e.code}');
    }
  }

  @override
  Widget build(BuildContext context) {
    final trend = _trend;
    return RefreshIndicator(
      onRefresh: _load,
      child: ListView(
        // 내용이 짧아도 당겨서 새로고침이 되도록 항상 스크롤되게 한다.
        physics: const AlwaysScrollableScrollPhysics(),
        // 아래 가운데 SOS 버튼(9단계)이 마지막 줄을 가리지 않게 아래를 더 띄운다.
        padding: const EdgeInsets.fromLTRB(16, 16, 16, sosButtonClearance),
        children: [
          const Text('오늘 기록', style: AppTextStyles.headlineSm),
          const SizedBox(height: 4),
          Text(
            '1분 평균입니다. 신호가 약하거나 워치를 벗은 구간은 비어 있습니다.',
            style: AppTextStyles.bodyMd.copyWith(color: AppColors.onSurfaceVariant),
          ),
          const SizedBox(height: 16),
          if (_error case final error?)
            Text(error, style: AppTextStyles.bodyMd.copyWith(color: AppColors.error))
          else if (trend == null)
            const Center(child: CircularProgressIndicator())
          else ...[
            _TrendCard(title: 'HR 심박수', unit: 'bpm', decimals: 0, points: trend.hr, color: AppColors.tertiary),
            const SizedBox(height: 12),
            _TrendCard(title: '피부 온도', unit: '°C', decimals: 1, points: trend.temperature, color: AppColors.secondary),
          ],
        ],
      ),
    );
  }
}

/// 신호 하나의 추이 카드. 제목, 최솟값·최댓값·마지막 값, 그래프와 시간축 글자를 보여 준다.
class _TrendCard extends StatelessWidget {
  const _TrendCard({
    required this.title,
    required this.unit,
    required this.decimals,
    required this.points,
    required this.color,
  });

  final String title;
  final String unit;
  final int decimals;
  final List<TrendPoint> points;
  final Color color;

  /// 시각을 HH:mm으로 적는다.
  static String _hm(DateTime time) =>
      '${time.hour.toString().padLeft(2, '0')}:${time.minute.toString().padLeft(2, '0')}';

  @override
  Widget build(BuildContext context) {
    final values = points.map((point) => point.value);
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(color: AppColors.surfaceContainer, borderRadius: BorderRadius.circular(16)),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              Text(title, style: AppTextStyles.bodyLg),
              if (points.isNotEmpty)
                Text('마지막 ${points.last.value.toStringAsFixed(decimals)} $unit (${_hm(points.last.at)})', style: AppTextStyles.bodyMd),
            ],
          ),
          const SizedBox(height: 12),
          if (points.isEmpty)
            SizedBox(
              height: 80,
              child: Center(
                child: Text('오늘 저장된 값이 없습니다', style: AppTextStyles.bodyMd.copyWith(color: AppColors.onSurfaceVariant)),
              ),
            )
          else ...[
            Text(
              '최저 ${values.reduce(math.min).toStringAsFixed(decimals)} · 최고 ${values.reduce(math.max).toStringAsFixed(decimals)} $unit',
              style: AppTextStyles.labelSm,
            ),
            const SizedBox(height: 8),
            SizedBox(
              height: 140,
              width: double.infinity,
              child: CustomPaint(painter: TrendPainter(points, color)),
            ),
            const SizedBox(height: 4),
            Row(
              mainAxisAlignment: MainAxisAlignment.spaceBetween,
              children: [
                Text(_hm(points.first.at), style: AppTextStyles.labelSm),
                Text(_hm(points.last.at), style: AppTextStyles.labelSm),
              ],
            ),
          ],
        ],
      ),
    );
  }
}

/// 추이 선 그래프. x는 첫 점부터 마지막 점까지의 시각, y는 최솟값~최댓값이다. [trendGap]보다 먼 점 사이는 선을 끊는다.
class TrendPainter extends CustomPainter {
  TrendPainter(this.points, this.color);

  final List<TrendPoint> points;
  final Color color;

  @override
  void paint(Canvas canvas, Size size) {
    // 배경 가로줄 4개. 값을 읽는 눈금이 아니라 높낮이를 보기 쉽게 하는 선이다.
    final gridPaint = Paint()
      ..color = AppColors.outlineVariant
      ..strokeWidth = 1;
    for (var i = 0; i <= 3; i++) {
      final y = size.height * i / 3;
      canvas.drawLine(Offset(0, y), Offset(size.width, y), gridPaint);
    }
    if (points.isEmpty) return;

    final firstMs = points.first.at.millisecondsSinceEpoch;
    final spanMs = math.max(1, points.last.at.millisecondsSinceEpoch - firstMs);
    var low = points.map((point) => point.value).reduce(math.min);
    var high = points.map((point) => point.value).reduce(math.max);
    // 값이 하나뿐이거나 모두 같으면 위아래로 조금 넓혀 가운데에 그린다.
    if (high - low < 1e-6) {
      low -= 1;
      high += 1;
    }
    // 위아래 끝에 선이 붙지 않게 범위를 5%씩 넓힌다.
    final pad = (high - low) * 0.05;
    low -= pad;
    high += pad;

    // 점 하나의 화면 위치.
    Offset offsetOf(TrendPoint point) => Offset(
          size.width * (point.at.millisecondsSinceEpoch - firstMs) / spanMs,
          size.height * (1 - (point.value - low) / (high - low)),
        );

    final linePaint = Paint()
      ..color = color
      ..strokeWidth = 2
      ..style = PaintingStyle.stroke
      ..strokeJoin = StrokeJoin.round
      ..strokeCap = StrokeCap.round;
    final dotPaint = Paint()..color = color;
    final path = Path();
    TrendPoint? previous;
    for (final point in points) {
      final offset = offsetOf(point);
      final connected = previous != null && point.at.difference(previous.at) <= trendGap;
      if (connected) {
        path.lineTo(offset.dx, offset.dy);
      } else {
        path.moveTo(offset.dx, offset.dy);
        // 앞뒤로 이어지지 않는 점도 보이도록 작은 점을 찍는다.
        canvas.drawCircle(offset, 1.5, dotPaint);
      }
      previous = point;
    }
    canvas.drawPath(path, linePaint);
  }

  @override
  bool shouldRepaint(covariant TrendPainter oldDelegate) => oldDelegate.points != points || oldDelegate.color != color;
}

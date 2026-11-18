import 'package:flutter/material.dart';

import '../common/api/api_client.dart';
import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import 'manager_api.dart';
import 'manager_controller.dart';

/// 관리자 '시간표' 탭(2026-11-17 시안 v8 mSched). 날짜(오늘부터 7일)와 구역(전체·구역별)을 골라 작업 n분·휴식 m분을 입력한다.
///
/// 서버는 10단계에 앞당겨 만든 V9 `work_schedules`와 `GET/PUT /api/manager/schedules`를 그대로 쓴다(계획상 입력 화면은 13단계).
/// 값 고르는 규칙은 서버 ScheduleService와 같다: 그날 이전 가장 최근 날짜에서 구역 값이 있으면 구역 값, 없으면 전체 값,
/// 하나도 없으면 기본값(50분 / 10분). 작업 30~110분(10분 단위), 휴식 10~30분. 휴식 조절 단위는 계획이 정하지 않아
/// 시안대로 5분씩 둔다(산출문서 README "시안과 다르게 구현하는 점").
class ScheduleTab extends StatefulWidget {
  const ScheduleTab({super.key});

  @override
  State<ScheduleTab> createState() => _ScheduleTabState();
}

/// 시간표 값이 어디서 왔는지(서버 Source와 같은 뜻).
enum _Source { set, carried, allValue, defaults }

class _ScheduleTabState extends State<ScheduleTab> {
  // 서버 ScheduleService와 같은 값.
  static const int _defaultWork = 50;
  static const int _defaultBreak = 10;
  static const int _minWork = 30;
  static const int _maxWork = 110;
  static const int _minBreak = 10;
  static const int _maxBreak = 30;

  // '직전 날짜 값'을 찾으려고 이만큼 앞 날짜까지 읽는다. 서버 한도(from~to 사이 366일 미만)에 맞춰 최대로 잡는다:
  // 359 + 앞으로 6일 = 365일. 이보다 오래된 값은 화면에 기본값으로 보일 수 있다(PR #91 리뷰, 전에는 120일).
  static const int _lookBackDays = 359;

  late final DateTime _today = _dateOnly(DateTime.now());
  int _dayIndex = 0;
  int? _zoneId;
  List<ManagerSchedule> _rows = const [];
  bool _loading = true;
  bool _saving = false;
  String? _error;

  // 화면에서 고치는 중인 값. 날짜·구역을 바꾸면 서버 값으로 다시 맞춘다.
  int _work = _defaultWork;
  int _break = _defaultBreak;

  static DateTime _dateOnly(DateTime t) => DateTime(t.year, t.month, t.day);

  DateTime get _date => _today.add(Duration(days: _dayIndex));

  @override
  void initState() {
    super.initState();
    _load();
  }

  /// 앞 [_lookBackDays]일부터 7일 뒤까지 모든 구역의 값을 읽는다.
  Future<void> _load() async {
    setState(() => _loading = true);
    try {
      final rows = await ManagerApi.instance.schedules(
        from: _today.subtract(const Duration(days: _lookBackDays)),
        to: _today.add(const Duration(days: 6)),
      );
      if (!mounted) return;
      setState(() {
        _rows = rows;
        _error = null;
      });
      _applyEffective();
    } on ApiException catch (e) {
      if (mounted) setState(() => _error = e.message);
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  /// 고른 날짜·구역에 실제로 쓰일 값과 그 출처.
  (int, int, _Source) _effective() {
    ManagerSchedule? pick(int? zoneId) {
      ManagerSchedule? best;
      for (final r in _rows) {
        if (r.zoneId != zoneId || r.workDate.isAfter(_date)) continue;
        if (best == null || r.workDate.isAfter(best.workDate)) best = r;
      }
      return best;
    }

    // 구역을 골랐으면 구역 값과 전체 값 중 더 최근 날짜를, 같은 날이면 구역 값을 쓴다(서버 forWorker와 같은 결과).
    final zone = _zoneId == null ? null : pick(_zoneId);
    final all = pick(null);
    final chosen = switch ((zone, all)) {
      (final z?, final a?) => a.workDate.isAfter(z.workDate) ? a : z,
      (final z?, null) => z,
      (null, final a?) => a,
      _ => null,
    };
    if (chosen == null) return (_defaultWork, _defaultBreak, _Source.defaults);
    // 구역을 골랐는데 전체 값을 쓰면 '전체 값'으로 보인다.
    final source = chosen.zoneId != _zoneId
        ? _Source.allValue
        : (chosen.workDate == _date ? _Source.set : _Source.carried);
    return (chosen.workMinutes, chosen.breakMinutes, source);
  }

  /// 화면 값을 고른 날짜·구역의 실제 값으로 맞춘다.
  void _applyEffective() {
    final (work, brk, _) = _effective();
    setState(() {
      _work = work;
      _break = brk;
    });
  }

  /// 저장: 고른 날짜·구역에 새 값을 남긴다.
  Future<void> _save() async {
    setState(() => _saving = true);
    try {
      await ManagerApi.instance.putSchedule(_date, zoneId: _zoneId, workMinutes: _work, breakMinutes: _break);
      await _load();
      if (mounted) ssToast(context, '시간표를 저장했어요 · 근무 중인 작업자는 다음 근무부터 써요');
    } on ApiException catch (e) {
      if (mounted) ssToast(context, e.message);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  /// 분을 'N시간 N분'으로.
  static String _dur(int minutes) {
    final h = minutes ~/ 60;
    final m = minutes % 60;
    if (h == 0) return '$m분';
    return m == 0 ? '$h시간' : '$h시간 $m분';
  }

  @override
  Widget build(BuildContext context) {
    final controller = ManagerController.instance;
    final (_, _, source) = _effective();
    final (sourceText, sourceTone) = switch (source) {
      _Source.set => ('직접 입력함', SsTone.brand),
      _Source.carried => ('직전 날짜 값', SsTone.mute),
      _Source.allValue => ('전체 값', SsTone.mute),
      _Source.defaults => ('기본값', SsTone.mute),
    };
    const weekdays = ['월', '화', '수', '목', '금', '토', '일'];
    return Column(
      children: [
        const SsHeader(title: '근무 시간표'),
        Expanded(
          child: RefreshIndicator(
            onRefresh: _load,
            child: ListView(
              physics: const AlwaysScrollableScrollPhysics(),
              padding: const EdgeInsets.fromLTRB(ssPad, 0, ssPad, 24),
              children: [
                const SsInfo(
                  icon: Icons.schedule,
                  child: Text.rich(
                    TextSpan(
                      text: '아무것도 입력하지 않았을 때의 초기값 · ',
                      children: [
                        TextSpan(text: '50분 근무 / 10분 휴식', style: TextStyle(fontWeight: FontWeight.w700)),
                        TextSpan(text: '\n점심은 근무 시작 4시간 뒤부터 1시간이고, 근무 종료를 누를 때까지 작업·휴식을 반복해요.'),
                      ],
                    ),
                  ),
                ),
                // 날짜 칩(오늘부터 7일).
                SingleChildScrollView(
                  scrollDirection: Axis.horizontal,
                  padding: const EdgeInsets.only(bottom: 10),
                  child: Row(
                    children: [
                      for (var i = 0; i < 7; i++)
                        Padding(
                          padding: const EdgeInsets.only(right: 8),
                          child: _DayChip(
                            label: i == 0 ? '오늘' : weekdays[_today.add(Duration(days: i)).weekday - 1],
                            day: _today.add(Duration(days: i)).day,
                            on: i == _dayIndex,
                            onTap: () {
                              setState(() => _dayIndex = i);
                              _applyEffective();
                            },
                          ),
                        ),
                    ],
                  ),
                ),
                SsChips<int?>(
                  items: [null, for (final z in controller.activeZones) z.id],
                  selected: _zoneId,
                  label: (id) => id == null ? '전체' : (controller.zoneName(id) ?? '구역 $id'),
                  onSelect: (id) {
                    setState(() => _zoneId = id);
                    _applyEffective();
                  },
                ),
                if (_error != null) SsAlertBox(icon: Icons.link_off, child: Text('시간표를 불러오지 못했어요 · $_error')),
                if (_loading && _rows.isEmpty)
                  const Padding(padding: EdgeInsets.all(30), child: Center(child: CircularProgressIndicator()))
                else
                  SsCard(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.stretch,
                      children: [
                        SsCardTitle('작업 시간', trailing: SsPill(sourceText, tone: sourceTone)),
                        Padding(
                          padding: EdgeInsets.fromLTRB(0, 4, 0, 12),
                          child: Text('30분~1시간 50분 · 버튼으로 10분씩 조정', style: TextStyle(fontSize: 13, color: AppColors.sub)),
                        ),
                        SsStepper(
                          value: _dur(_work),
                          onMinus: _work > _minWork ? () => setState(() => _work -= 10) : null,
                          onPlus: _work < _maxWork ? () => setState(() => _work += 10) : null,
                        ),
                        const SizedBox(height: 18),
                        const SsCardTitle('휴식 시간'),
                        Padding(
                          padding: EdgeInsets.fromLTRB(0, 4, 0, 12),
                          child: Text('10~30분', style: TextStyle(fontSize: 13, color: AppColors.sub)),
                        ),
                        SsStepper(
                          value: '$_break분',
                          onMinus: _break > _minBreak ? () => setState(() => _break = (_break - 5).clamp(_minBreak, _maxBreak)) : null,
                          onPlus: _break < _maxBreak ? () => setState(() => _break = (_break + 5).clamp(_minBreak, _maxBreak)) : null,
                        ),
                      ],
                    ),
                  ),
                const SsInfo(
                  icon: Icons.schedule,
                  child: Text('근무 중인 작업자는 다음 근무 시작부터 바뀐 시간표를 써요. 입력하지 않은 날은 직전 날짜 값을 써요.'),
                ),
                SsButton('저장', busy: _saving, onPressed: _loading ? null : _save),
              ],
            ),
          ),
        ),
      ],
    );
  }
}

/// 날짜 칩(요일 위, 날짜 아래).
class _DayChip extends StatelessWidget {
  const _DayChip({required this.label, required this.day, required this.on, required this.onTap});

  final String label;
  final int day;
  final bool on;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final fg = on ? AppColors.card : AppColors.sub;
    return Material(
      color: on ? AppColors.ink : AppColors.soft,
      borderRadius: BorderRadius.circular(16),
      child: InkWell(
        borderRadius: BorderRadius.circular(16),
        onTap: onTap,
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
          child: Column(
            children: [
              Text(label, style: TextStyle(fontSize: 11, fontWeight: FontWeight.w600, color: fg)),
              Text('$day', style: TextStyle(fontSize: 16, fontWeight: FontWeight.w800, color: fg)),
            ],
          ),
        ),
      ),
    );
  }
}

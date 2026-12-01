import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/api/api_client.dart';
import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import 'manager_api.dart';
import 'manager_controller.dart';
import 'manager_csv.dart';
import 'manager_widgets.dart';

/// 관리자 '근무 기록' 화면(7단계, 2026-11-17 시안 v8 mRecords, '더보기'에서 연다). 근무 이력·알림 처리 이력을 나눠 보고,
/// 기간(오늘·최근 7일·최근 30일), 작업자, 구역(근무 이력만)으로 거른 뒤 CSV로 저장한다. 거르기는 CSV에도 같이 적용된다.
class RecordsScreen extends StatefulWidget {
  const RecordsScreen({super.key});

  @override
  State<RecordsScreen> createState() => _RecordsScreenState();
}

/// 보는 기록 종류.
enum _RecordKind { shifts, alerts }

/// 기간 칩.
enum _Period {
  today('오늘', 1),
  week('최근 7일', 7),
  month('최근 30일', 30);

  const _Period(this.label, this.days);

  final String label;
  final int days;
}

class _RecordsScreenState extends State<RecordsScreen> {
  static const int _pageSize = 30;

  _RecordKind _kind = _RecordKind.shifts;
  _Period _period = _Period.week;
  int? _userId;
  int? _zoneId;

  List<ShiftItem> _shifts = const [];
  int _shiftPage = 0;
  bool _shiftHasNext = false;
  List<AlertItem> _alerts = const [];
  int? _alertCursor;
  bool _loading = false;
  bool _saving = false;
  String? _error;

  // 요청 세대. 기록 종류·기간·거르기를 바꿔 다시 읽으면 올리고, 앞 요청의 응답은 버린다(PR #51 리뷰 4).
  int _generation = 0;

  /// 기간 [from, to). 오늘 0시 기준으로 [_Period.days]일.
  (DateTime, DateTime) get _range {
    final now = DateTime.now();
    final to = DateTime(now.year, now.month, now.day).add(const Duration(days: 1));
    return (to.subtract(Duration(days: _period.days)), to);
  }

  @override
  void initState() {
    super.initState();
    _reload();
  }

  Future<void> _reload() => _load(reset: true);

  /// [reset]이면 첫 쪽부터, 아니면 다음 쪽을 읽어 붙인다.
  Future<void> _load({required bool reset}) async {
    if (_loading && !reset) return;
    final generation = ++_generation;
    final (from, to) = _range;
    // 다시 읽기는 앞 결과를 비우고 시작해, 새 거르기 아래 이전 기록이 남지 않게 한다.
    setState(() {
      _loading = true;
      if (reset) {
        _shifts = const [];
        _alerts = const [];
        _shiftHasNext = false;
        _alertCursor = null;
      }
    });
    try {
      if (_kind == _RecordKind.shifts) {
        final page = reset ? 0 : _shiftPage + 1;
        final result = await ManagerApi.instance
            .shifts(from: from, to: to, zoneId: _zoneId, userId: _userId, page: page, size: _pageSize);
        if (!mounted || generation != _generation) return;
        setState(() {
          _shifts = reset ? result.items : [..._shifts, ...result.items];
          _shiftPage = page;
          _shiftHasNext = result.hasNext;
        });
      } else {
        final result = await ManagerApi.instance
            .alerts(from: from, to: to, userId: _userId, cursor: reset ? null : _alertCursor, size: _pageSize);
        if (!mounted || generation != _generation) return;
        setState(() {
          _alerts = reset ? result.items : [..._alerts, ...result.items];
          _alertCursor = result.nextCursor;
        });
      }
      if (mounted && generation == _generation) setState(() => _error = null);
    } on ApiException catch (e) {
      if (mounted && generation == _generation) setState(() => _error = e.message);
    } finally {
      if (mounted && generation == _generation) setState(() => _loading = false);
    }
  }

  /// 거르기를 바꾸고 다시 읽는다.
  void _change(VoidCallback set) {
    setState(set);
    _reload();
  }

  /// 보고 있는 기록을 같은 거르기로 CSV 저장한다(시안 csv 시트: 건수와 운영 규칙을 먼저 보인다).
  Future<void> _saveCsv() async {
    final shifts = _kind == _RecordKind.shifts;
    final ok = await showSsSheet<bool>(
      context,
      title: 'CSV로 저장할까요?',
      builder: (sheet) => Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(
            '${_period.label} · ${shifts ? '근무 기록' : '알림 처리 기록'}을 휴대폰 Download 폴더에 저장해요.',
            style: TextStyle(fontSize: 13, height: 1.5, color: AppColors.sub),
          ),
          const SizedBox(height: 14),
          const SsAlertBox(icon: Icons.warning_amber_rounded, child: Text(csvRetentionRule)),
          Row(
            children: [
              Expanded(child: SsButton('취소', kind: SsButtonKind.ghost, onPressed: () => Navigator.of(sheet).pop(false))),
              const SizedBox(width: 8),
              Expanded(child: SsButton('저장', onPressed: () => Navigator.of(sheet).pop(true))),
            ],
          ),
        ],
      ),
    );
    if (ok != true || !mounted) return;
    setState(() => _saving = true);
    final (from, to) = _range;
    String message;
    try {
      final path = shifts
          ? await saveShiftsCsv(from: from, to: to, zoneId: _zoneId, userId: _userId)
          : await saveAlertsCsv(from: from, to: to, userId: _userId);
      message = '$path에 저장했어요';
    } on ApiException catch (e) {
      message = '기록을 받지 못했어요: ${e.message}';
    } on PlatformException catch (e) {
      message = '저장하지 못했어요: ${e.message ?? e.code}';
    }
    if (!mounted) return;
    setState(() => _saving = false);
    ssToast(context, message);
  }

  @override
  Widget build(BuildContext context) {
    final controller = ManagerController.instance;
    final isShifts = _kind == _RecordKind.shifts;
    final count = isShifts ? _shifts.length : _alerts.length;
    final hasMore = isShifts ? _shiftHasNext : _alertCursor != null;
    final workers = [...controller.workers]..sort((a, b) => a.name.compareTo(b.name));
    return Scaffold(
      backgroundColor: AppColors.bg,
      body: SafeArea(
        child: Column(
          children: [
            const SsHeader(title: '근무 기록', back: true),
            Expanded(
              child: RefreshIndicator(
                onRefresh: _reload,
                child: ListView(
                  physics: const AlwaysScrollableScrollPhysics(),
                  padding: const EdgeInsets.fromLTRB(ssPad, 8, ssPad, 24),
                  children: [
                    SsSegmented<_RecordKind>(
                      items: _RecordKind.values,
                      selected: _kind,
                      label: (k) => k == _RecordKind.shifts ? '근무 이력' : '알림 처리 이력',
                      onSelect: (k) => _change(() => _kind = k),
                    ),
                    SsChips<_Period>(
                      items: _Period.values,
                      selected: _period,
                      label: (p) => p.label,
                      onSelect: (p) => _change(() => _period = p),
                    ),
                    SsChips<int?>(
                      items: [null, for (final w in workers) w.userId],
                      selected: _userId,
                      label: (id) => id == null ? '전체 작업자' : workers.firstWhere((w) => w.userId == id).name,
                      onSelect: (id) => _change(() => _userId = id),
                    ),
                    if (isShifts)
                      SsChips<int?>(
                        items: [null, for (final z in controller.zones) z.id],
                        selected: _zoneId,
                        label: (id) => id == null ? '전체 구역' : (controller.zoneName(id) ?? '구역 $id'),
                        onSelect: (id) => _change(() => _zoneId = id),
                      ),
                    if (_error != null) ErrorBanner(_error!),
                    SsList(children: [
                      if (count == 0)
                        _loading
                            ? const Padding(padding: EdgeInsets.all(40), child: Center(child: CircularProgressIndicator()))
                            : const SsEmpty(icon: Icons.calendar_today_outlined, text: '조건에 맞는 기록이 없어요')
                      else if (isShifts)
                        for (final shift in _shifts) _ShiftRow(shift: shift)
                      else
                        for (final alert in _alerts) AlertRow(alert: alert, swipe: false, onChanged: _reload),
                    ]),
                    if (hasMore) ...[
                      SsButton('더 보기', kind: SsButtonKind.ghost, onPressed: _loading ? null : () => _load(reset: false)),
                      const SizedBox(height: 8),
                    ],
                    SsButton(
                      '${isShifts ? '근무 기록' : '알림 처리 기록'} CSV 저장',
                      kind: SsButtonKind.ghost,
                      icon: Icons.download_outlined,
                      busy: _saving,
                      onPressed: _saveCsv,
                    ),
                  ],
                ),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// 근무 한 줄(시안): 이름 첫 글자 칸, '이름 · 구역', '날짜 시작 ~ 종료 · 휴게 N분', 진행 중 알약.
class _ShiftRow extends StatelessWidget {
  const _ShiftRow({required this.shift});

  final ShiftItem shift;

  @override
  Widget build(BuildContext context) {
    final end = shift.endedAt;
    final span = end == null ? '${dayHm(shift.startedAt)} ~ 진행 중' : '${dayHm(shift.startedAt)} ~ ${dayHm(end)}';
    return SsListItem(
      leading: SsAvatar(text: shift.workerName.isEmpty ? '' : shift.workerName.characters.first),
      title: '${shift.workerName} · ${shift.zoneName ?? '구역 없음'}',
      // 글자를 키운 폰에서 이름·구역이 '시험 작업자…'로 잘려 누구의 근무인지 알 수 없었다(2026-12-01, 글자 1.3배).
      titleMaxLines: 2,
      subtitle: '$span · 휴게 ${durationKo(shift.breakSeconds)}',
      trailing: end == null ? const SsPill('진행 중', tone: SsTone.ok) : null,
    );
  }
}

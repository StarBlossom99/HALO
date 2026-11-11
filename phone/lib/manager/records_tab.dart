import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/api/api_client.dart';
import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import 'alert_detail_screen.dart';
import 'manager_api.dart';
import 'manager_controller.dart';
import 'manager_csv.dart';
import 'manager_widgets.dart';

/// 관리자 '근무 기록' 탭(7단계). 기간을 골라 근무 이력(구역·시작·종료·휴게 합계)과 알림 처리 이력을 보고, CSV로 저장한다.
/// 근무 이력은 지금 보는 구역으로 거르고(지난 근무의 구역 기준), 알림 처리 이력은 구역과 상관없이 보인다.
class RecordsTab extends StatefulWidget {
  const RecordsTab({super.key});

  @override
  State<RecordsTab> createState() => _RecordsTabState();
}

/// 보는 기록 종류.
enum _RecordKind { shifts, alerts }

class _RecordsTabState extends State<RecordsTab> {
  static const int _pageSize = 30;

  final ManagerController _controller = ManagerController.instance;
  _RecordKind _kind = _RecordKind.shifts;

  // 기간은 [from, to) 이다. 처음은 오늘 하루다.
  late DateTime _from = _startOfDay(DateTime.now());
  late DateTime _to = _from.add(const Duration(days: 1));

  List<ShiftItem> _shifts = const [];
  int _shiftPage = 0;
  bool _shiftHasNext = false;
  List<AlertItem> _alerts = const [];
  int? _alertCursor;
  bool _loading = false;
  bool _saving = false;
  String? _error;
  int? _loadedScope;

  // 요청 세대. 기록 종류·기간·구역을 바꿔 다시 읽으면 올리고, 앞 요청의 응답은 버린다(PR #51 리뷰 4).
  int _generation = 0;

  static DateTime _startOfDay(DateTime time) => DateTime(time.year, time.month, time.day);

  @override
  void initState() {
    super.initState();
    _loadedScope = _controller.scopeZoneId;
    _controller.addListener(_onControllerChanged);
    _reload();
  }

  @override
  void dispose() {
    _controller.removeListener(_onControllerChanged);
    super.dispose();
  }

  /// 보는 구역이 바뀌면 근무 이력을 다시 읽는다.
  void _onControllerChanged() {
    if (_controller.scopeZoneId == _loadedScope) return;
    _loadedScope = _controller.scopeZoneId;
    if (_kind == _RecordKind.shifts) _reload();
  }

  Future<void> _reload() => _load(reset: true);

  /// [reset]이면 첫 쪽부터, 아니면 다음 쪽을 읽어 붙인다.
  Future<void> _load({required bool reset}) async {
    if (_loading && !reset) return;
    final generation = ++_generation;
    // 다시 읽기는 앞 결과를 비우고 시작해, 새 종류·기간 문구 아래 이전 기록이 남지 않게 한다.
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
            .shifts(from: _from, to: _to, zoneId: _controller.scopeZoneId, page: page, size: _pageSize);
        if (!mounted || generation != _generation) return;
        setState(() {
          _shifts = reset ? result.items : [..._shifts, ...result.items];
          _shiftPage = page;
          _shiftHasNext = result.hasNext;
        });
      } else {
        final result = await ManagerApi.instance
            .alerts(from: _from, to: _to, cursor: reset ? null : _alertCursor, size: _pageSize);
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

  /// 기간을 고른다. 끝 날은 그날 하루를 포함한다.
  Future<void> _pickRange() async {
    final today = DateTime.now();
    final picked = await showDateRangePicker(
      context: context,
      firstDate: DateTime(2026, 1, 1),
      lastDate: today,
      initialDateRange: DateTimeRange(start: _from, end: _to.subtract(const Duration(days: 1))),
      helpText: '조회 기간',
      cancelText: '취소',
      confirmText: '확인',
      saveText: '확인',
    );
    if (picked == null) return;
    setState(() {
      _from = _startOfDay(picked.start);
      _to = _startOfDay(picked.end).add(const Duration(days: 1));
    });
    await _reload();
  }

  /// 보고 있는 기록을 고른 기간으로 CSV 저장한다. 저장 전에 운영 규칙을 한 번 보여 준다.
  Future<void> _saveCsv() async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(_kind == _RecordKind.shifts ? '근무 기록 CSV 저장' : '알림 처리 기록 CSV 저장'),
        content: Text('${_rangeText()} 기록을 휴대폰 Download 폴더에 저장합니다.\n\n$csvRetentionRule'),
        actions: [
          TextButton(onPressed: () => Navigator.of(context).pop(false), child: const Text('취소')),
          FilledButton(onPressed: () => Navigator.of(context).pop(true), child: const Text('저장')),
        ],
      ),
    );
    if (ok != true || !mounted) return;
    setState(() => _saving = true);
    String message;
    try {
      final path = _kind == _RecordKind.shifts
          ? await saveShiftsCsv(from: _from, to: _to, zoneId: _controller.scopeZoneId)
          : await saveAlertsCsv(from: _from, to: _to);
      message = '$path에 저장했습니다';
    } on ApiException catch (e) {
      message = '기록을 받지 못했습니다: ${e.message}';
    } on PlatformException catch (e) {
      message = '저장하지 못했습니다: ${e.message ?? e.code}';
    }
    if (!mounted) return;
    setState(() => _saving = false);
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(message), duration: const Duration(seconds: 6)));
  }

  /// 'M.d ~ M.d' 기간 문구. 하루면 날짜 하나.
  String _rangeText() {
    final last = _to.subtract(const Duration(days: 1));
    return _from == last ? ymd(_from) : '${ymd(_from)} ~ ${ymd(last)}';
  }

  @override
  Widget build(BuildContext context) {
    final isShifts = _kind == _RecordKind.shifts;
    final count = isShifts ? _shifts.length : _alerts.length;
    final hasMore = isShifts ? _shiftHasNext : _alertCursor != null;
    return Column(
      children: [
        if (isShifts) const ZoneScopeBar(),
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
          child: Row(
            children: [
              ChoiceChip(
                label: const Text('근무 이력'),
                selected: isShifts,
                onSelected: (_) {
                  setState(() => _kind = _RecordKind.shifts);
                  _reload();
                },
              ),
              const SizedBox(width: 8),
              ChoiceChip(
                label: const Text('알림 처리 이력'),
                selected: !isShifts,
                onSelected: (_) {
                  setState(() => _kind = _RecordKind.alerts);
                  _reload();
                },
              ),
            ],
          ),
        ),
        Padding(
          padding: const EdgeInsets.fromLTRB(8, 4, 8, 0),
          child: Row(
            children: [
              TextButton.icon(
                onPressed: _pickRange,
                icon: const Icon(Icons.date_range),
                label: Text(_rangeText()),
              ),
              const Spacer(),
              FilledButton.tonalIcon(
                onPressed: _saving ? null : _saveCsv,
                icon: _saving
                    ? const SizedBox(width: 16, height: 16, child: CircularProgressIndicator(strokeWidth: 2))
                    : const Icon(Icons.download_outlined),
                label: const Text('CSV 저장'),
              ),
            ],
          ),
        ),
        if (_error != null) ErrorBanner(_error!),
        Expanded(
          child: RefreshIndicator(
            onRefresh: _reload,
            child: ListView.separated(
              padding: const EdgeInsets.symmetric(vertical: 8),
              itemCount: count == 0 ? 1 : count + 1,
              separatorBuilder: (_, _) => const Divider(height: 1),
              itemBuilder: (context, index) {
                if (count == 0) return EmptyNote(_loading ? '불러오는 중...' : '이 기간의 기록이 없습니다');
                if (index == count) {
                  return hasMore
                      ? Center(
                          child: TextButton(
                            onPressed: _loading ? null : () => _load(reset: false),
                            child: const Text('더 보기'),
                          ),
                        )
                      : const SizedBox(height: 24);
                }
                return isShifts ? _ShiftTile(shift: _shifts[index]) : _AlertRecordTile(alert: _alerts[index]);
              },
            ),
          ),
        ),
      ],
    );
  }
}

/// 근무 한 줄: 작업자·구역, 시작~종료, 휴게 합계.
class _ShiftTile extends StatelessWidget {
  const _ShiftTile({required this.shift});

  final ShiftItem shift;

  @override
  Widget build(BuildContext context) {
    final end = shift.endedAt;
    final span = end == null ? '${dayHm(shift.startedAt)} ~ 진행 중' : '${dayHm(shift.startedAt)} ~ ${dayHm(end)}';
    final worked = end == null ? '' : ' · 근무 ${durationKo(end.difference(shift.startedAt).inSeconds)}';
    return ListTile(
      title: Text('${shift.workerName} · ${shift.zoneName ?? '구역 없음'}'),
      subtitle: Text('$span$worked · 휴게 ${durationKo(shift.breakSeconds)}'),
      trailing: end == null ? const Pill('진행 중', color: AppColors.primary) : null,
    );
  }
}

/// 알림 처리 한 줄: 작업자·사유, 수신 시각, 처리 결과·처리자.
class _AlertRecordTile extends StatelessWidget {
  const _AlertRecordTile({required this.alert});

  final AlertItem alert;

  @override
  Widget build(BuildContext context) {
    final handled = [
      if (alert.resolution != null) alert.resolution!.label,
      if (alert.resolvedByName != null) alert.resolvedByName!,
    ].join(' · ');
    return ListTile(
      title: Text('${alert.workerName} · ${alert.message}'),
      subtitle: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text('${dayHm(alert.receivedAt)} 수신${handled.isEmpty ? '' : ' · $handled'}'),
          if (alert.note?.isNotEmpty ?? false)
            Text(alert.note!, style: AppTextStyles.bodyMd.copyWith(color: AppColors.onSurfaceVariant)),
        ],
      ),
      trailing: alertStatePill(alert.state),
      onTap: () async {
        await openAlertDetail(context, alert);
      },
    );
  }
}

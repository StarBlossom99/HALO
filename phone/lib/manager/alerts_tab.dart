import 'package:flutter/material.dart';

import '../common/api/api_client.dart';
import '../common/theme/app_colors.dart';
import 'alert_detail_screen.dart';
import 'manager_api.dart';
import 'manager_controller.dart';
import 'manager_widgets.dart';

/// 관리자 '위험 알림' 탭(7단계). 최신순 목록과 처리 단계 배지를 보이고, 처리 단계로 거를 수 있다.
/// 알림은 구역과 상관없이 모든 관리자가 본다. 15초마다 첫 쪽을 다시 읽고, 더 보기로 이전 알림을 이어 읽는다.
class AlertsTab extends StatefulWidget {
  const AlertsTab({super.key});

  @override
  State<AlertsTab> createState() => _AlertsTabState();
}

class _AlertsTabState extends State<AlertsTab> {
  // 한 번에 읽는 개수.
  static const int _pageSize = 30;

  final ManagerController _controller = ManagerController.instance;
  AlertState? _filter;
  List<AlertItem> _items = const [];
  int? _nextCursor;
  bool _loading = false;
  String? _error;
  int _seenRevision = -1;

  // 요청 세대. 새로 읽을 때마다 올리고, 응답이 왔을 때 세대가 바뀌었으면(필터를 바꿨거나 다시 읽음) 그 응답을 버린다
  // (PR #51 리뷰 3). 예전에는 읽는 중이면 새 요청을 버려 이전 필터의 결과가 새 필터 화면에 보였다.
  int _generation = 0;

  @override
  void initState() {
    super.initState();
    _controller.addListener(_onControllerChanged);
    _reload();
  }

  @override
  void dispose() {
    _controller.removeListener(_onControllerChanged);
    super.dispose();
  }

  /// 관리자 화면이 새로고침될 때(15초마다 등) 첫 쪽만 보고 있으면 같이 다시 읽는다.
  /// 이전 알림을 더 읽어 둔 상태면 목록이 갑자기 줄지 않게 그대로 둔다.
  void _onControllerChanged() {
    if (_controller.revision == _seenRevision || _controller.loading) return;
    _seenRevision = _controller.revision;
    if (_items.length <= _pageSize) _reload();
  }

  /// 첫 쪽을 다시 읽는다.
  Future<void> _reload() async {
    await _load(reset: true);
  }

  /// [reset]이면 첫 쪽부터, 아니면 다음 쪽을 읽어 붙인다. 다시 읽기(reset)는 읽는 중이어도 새로 시작하고 앞 요청의 응답은
  /// 버린다. 더 보기는 읽는 중이면 하지 않는다.
  Future<void> _load({required bool reset}) async {
    if (_loading && !reset) return;
    final generation = ++_generation;
    setState(() => _loading = true);
    try {
      final page = await ManagerApi.instance
          .alerts(cursor: reset ? null : _nextCursor, size: _pageSize, state: _filter);
      if (!mounted || generation != _generation) return;
      setState(() {
        _items = reset ? page.items : [..._items, ...page.items];
        _nextCursor = page.nextCursor;
        _error = null;
      });
    } on ApiException catch (e) {
      if (mounted && generation == _generation) setState(() => _error = e.message);
    } finally {
      if (mounted && generation == _generation) setState(() => _loading = false);
    }
  }

  /// 처리 단계 거르기를 바꾼다. null이면 전체다.
  void _setFilter(AlertState? filter) {
    if (filter == _filter) return;
    setState(() {
      _filter = filter;
      _items = const [];
      _nextCursor = null;
    });
    _reload();
  }

  @override
  Widget build(BuildContext context) {
    final filters = <(String, AlertState?)>[
      ('전체', null),
      ('확인 필요', AlertState.open),
      ('대응 중', AlertState.acknowledged),
      ('대응 완료', AlertState.resolved),
      // 작업자가 직접 취소한 SOS(9단계).
      ('작업자 취소', AlertState.cancelled),
    ];
    return Column(
      children: [
        SingleChildScrollView(
          scrollDirection: Axis.horizontal,
          padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
          child: Row(
            children: [
              for (final (label, value) in filters)
                Padding(
                  padding: const EdgeInsets.only(right: 8),
                  child: ChoiceChip(
                    label: Text(label),
                    selected: _filter == value,
                    onSelected: (_) => _setFilter(value),
                  ),
                ),
            ],
          ),
        ),
        if (_error != null) Padding(padding: const EdgeInsets.only(top: 8), child: ErrorBanner(_error!)),
        Expanded(
          child: RefreshIndicator(
            onRefresh: () async {
              await _controller.refresh();
              await _reload();
            },
            child: ListView.separated(
              padding: const EdgeInsets.symmetric(vertical: 8),
              itemCount: _items.isEmpty ? 1 : _items.length + 1,
              separatorBuilder: (_, _) => const Divider(height: 1),
              itemBuilder: (context, index) {
                if (_items.isEmpty) {
                  return EmptyNote(_loading ? '불러오는 중...' : '알림이 없습니다');
                }
                if (index == _items.length) {
                  return _nextCursor == null
                      ? const SizedBox(height: 24)
                      : Center(
                          child: TextButton(
                            onPressed: _loading ? null : () => _load(reset: false),
                            child: const Text('이전 알림 더 보기'),
                          ),
                        );
                }
                final alert = _items[index];
                return ListTile(
                  leading: Icon(
                    alert.urgent ? Icons.sos : Icons.warning_amber_rounded,
                    color: alert.urgent ? AppColors.error : AppColors.secondary,
                  ),
                  title: Text('${alert.workerName} · ${alert.message}'),
                  subtitle: Text([
                    '${dayHm(alert.receivedAt)} 수신',
                    if (alert.resolution != null) alert.resolution!.label,
                  ].join(' · ')),
                  trailing: alertStatePill(alert.state),
                  onTap: () async {
                    await openAlertDetail(context, alert);
                    await _reload();
                  },
                );
              },
            ),
          ),
        ),
      ],
    );
  }
}

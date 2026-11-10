import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import '../common/watch/watch_link.dart';

/// 블록 버튼 목록: (블록 이름, 자세). 기존 앱 '수집 기록'의 기본 블록과 같은 이름이다.
///
/// 이름을 바꾸지 않는다. `Analysis/resilience/config.py`가 '안정 앉음'(기준선), '선 채 팔 작업'·'기타'(부하),
/// '휴식'(회복)을 이 글자 그대로 찾는다. 회복탄력성 수집 프로토콜은 `docs/분석관련문서/수집계획.md`에 있다.
const List<(String, String?)> collectBlocks = [
  ('안정 앉음', 'sitting'),
  ('걷기', 'walking'),
  ('선 채 팔 작업', 'standing'),
  ('휴식', 'sitting'),
  ('키보드·손동작', 'sitting'),
  ('미착용', null),
  ('충전', null),
  ('기타', null),
];

/// 디버그 메뉴 '수집 기록' 화면(4단계). 실험 중 활동 블록의 시작·끝을 버튼으로 초 단위로 남긴다.
///
/// 기록은 이 폰의 네이티브 DB(`CollectLabelStore.kt`)에만 저장되고, 'CSV 내보내기' 때 `label_block`,
/// `label_posture`, `memo`, `wrist` 열로 합쳐진다. 기존 앱 화면에서 설문·반응검사·블록 고치기·서버 업로드를 뺐다.
class CollectScreen extends StatefulWidget {
  const CollectScreen({super.key});

  @override
  State<CollectScreen> createState() => _CollectScreenState();
}

class _CollectScreenState extends State<CollectScreen> {
  // 오늘 남긴 블록과 메모. 최근 것부터다.
  List<CollectLabel> _labels = const [];

  // 마지막으로 고른 착용 손목. 고르지 않았으면 null이다.
  String? _wrist;

  // 진행 중인 블록의 경과 시간을 1초마다 다시 그린다.
  Timer? _ticker;

  // 버튼을 연달아 눌러 같은 블록이 두 번 시작되지 않게, 저장이 끝날 때까지 버튼을 막는다.
  bool _busy = false;

  /// 진행 중인 블록. 없으면 null이다.
  CollectLabel? get _running => _labels.where((label) => label.isRunning).firstOrNull;

  @override
  void initState() {
    super.initState();
    _load();
    _ticker = Timer.periodic(const Duration(seconds: 1), (_) {
      if (_running != null && mounted) setState(() {});
    });
  }

  @override
  void dispose() {
    _ticker?.cancel();
    super.dispose();
  }

  /// 오늘 0시 이후의 기록과 착용 손목을 다시 읽는다.
  Future<void> _load() async {
    final now = DateTime.now();
    try {
      final labels = await WatchLink.instance.labels(DateTime(now.year, now.month, now.day));
      final wrist = await WatchLink.instance.labelWrist();
      if (!mounted) return;
      setState(() {
        _labels = labels;
        _wrist = wrist;
      });
    } on PlatformException catch (e) {
      _toast('기록을 불러오지 못했습니다: ${e.message ?? e.code}');
    }
  }

  /// 저장 작업 [work]를 하고 기록을 다시 읽는다. 성공하면 [done] 문구를 띄운다.
  Future<void> _save(Future<void> Function() work, String Function() done) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      await work();
      _toast(done());
    } on PlatformException catch (e) {
      _toast('저장하지 못했습니다: ${e.message ?? e.code}');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
    await _load();
  }

  /// [kind] 블록을 지금 시작한다. '기타'는 그것만으로 뜻을 알 수 없으므로 바로 메모를 묻는다.
  Future<void> _startBlock(String kind, String? posture) async {
    await _save(() => WatchLink.instance.startLabelBlock(kind, posture), () => '$kind 시작 ${_hms(DateTime.now())}');
    if (kind == '기타' && mounted) await _addMemo();
  }

  /// 진행 중인 블록을 지금 끝낸다.
  Future<void> _endBlock() async {
    final running = _running;
    if (running == null) return;
    await _save(WatchLink.instance.endLabelBlock, () => '${running.kind} 끝 ${_hms(DateTime.now())}');
  }

  /// 메모를 입력받아 지금 시각으로 남긴다.
  Future<void> _addMemo() async {
    final controller = TextEditingController();
    final note = await showDialog<String>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: const Text('메모·이상'),
        content: TextField(
          controller: controller,
          autofocus: true,
          decoration: const InputDecoration(hintText: '예: 앱 꺼짐, 밴드 다시 조임', helperText: '이름·전화번호를 쓰지 마세요'),
        ),
        actions: [
          TextButton(onPressed: () => Navigator.of(dialogContext).pop(), child: const Text('취소')),
          TextButton(onPressed: () => Navigator.of(dialogContext).pop(controller.text.trim()), child: const Text('저장')),
        ],
      ),
    );
    controller.dispose();
    if (note == null || note.isEmpty) return;
    await _save(() => WatchLink.instance.addLabelMemo(note), () => '메모를 남겼습니다');
  }

  /// 착용 손목을 바꾼다.
  Future<void> _setWrist(String wrist) async {
    await _save(() => WatchLink.instance.setLabelWrist(wrist), () => '손목: $wrist');
  }

  /// 확인을 받고 기록 하나를 지운다.
  Future<void> _delete(CollectLabel label) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (dialogContext) => AlertDialog(
        title: const Text('이 기록을 지울까요?'),
        content: Text(_describe(label)),
        actions: [
          TextButton(onPressed: () => Navigator.of(dialogContext).pop(false), child: const Text('취소')),
          TextButton(onPressed: () => Navigator.of(dialogContext).pop(true), child: const Text('지우기')),
        ],
      ),
    );
    if (ok != true) return;
    await _save(() => WatchLink.instance.deleteLabel(label.id), () => '지웠습니다');
  }

  /// 화면 아래에 짧은 안내를 띄운다.
  void _toast(String message) {
    if (!mounted) return;
    ScaffoldMessenger.of(context)
      ..hideCurrentSnackBar()
      ..showSnackBar(SnackBar(content: Text(message), duration: const Duration(seconds: 2)));
  }

  /// 숫자를 두 자리로 적는다.
  static String _two(int number) => number.toString().padLeft(2, '0');

  /// 시각을 HH:mm:ss로 적는다.
  static String _hms(DateTime time) => '${_two(time.hour)}:${_two(time.minute)}:${_two(time.second)}';

  /// 목록 한 줄의 글. 블록은 시작~끝과 이름, 메모는 시각과 내용이다.
  String _describe(CollectLabel label) => label.isBlock
      ? '${_hms(label.start)}~${label.end == null ? '진행 중' : _hms(label.end!)} ${label.kind}'
      : '${_hms(label.start)} 메모: ${label.note}';

  @override
  Widget build(BuildContext context) {
    final running = _running;
    return Scaffold(
      appBar: AppBar(title: const Text('수집 기록')),
      body: ListView(
        padding: const EdgeInsets.fromLTRB(16, 8, 16, 32),
        children: [
          Text(
            '버튼을 누른 순간의 시각이 자동으로 남습니다. 기록은 이 폰에만 저장되고 CSV 내보내기 때 함께 들어갑니다.',
            style: AppTextStyles.bodyMd.copyWith(color: AppColors.onSurfaceVariant),
          ),
          const SizedBox(height: 16),
          _wristCard(),
          const SizedBox(height: 12),
          _runningCard(running),
          const SizedBox(height: 12),
          _blockCard(running),
          const SizedBox(height: 12),
          SizedBox(
            width: double.infinity,
            child: OutlinedButton(onPressed: _busy ? null : _addMemo, child: const Text('메모·이상 남기기')),
          ),
          const SizedBox(height: 12),
          _listCard(),
        ],
      ),
    );
  }

  /// 카드 공통 모양.
  Widget _card(Widget child) => Container(
        padding: const EdgeInsets.all(16),
        decoration: BoxDecoration(color: AppColors.surfaceContainer, borderRadius: BorderRadius.circular(12)),
        child: child,
      );

  /// 착용 손목 선택.
  Widget _wristCard() => _card(
        Row(
          children: [
            const Expanded(child: Text('착용 손목', style: AppTextStyles.bodyLg)),
            for (final side in const ['왼쪽', '오른쪽'])
              Padding(
                padding: const EdgeInsets.only(left: 8),
                child: ChoiceChip(
                  label: Text(side),
                  selected: _wrist == side,
                  onSelected: _busy ? null : (_) => _setWrist(side),
                ),
              ),
          ],
        ),
      );

  /// 지금 진행 중인 블록과 경과 시간, '이 블록 끝내기' 버튼. 블록 유무와 상관없이 높이가 같아 아래 버튼이 밀리지 않는다.
  Widget _runningCard(CollectLabel? running) {
    final elapsed = running == null ? null : DateTime.now().difference(running.start);
    return Container(
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: running == null ? AppColors.surfaceContainer : AppColors.primaryContainer,
        borderRadius: BorderRadius.circular(12),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          const Text('지금 블록', style: AppTextStyles.labelSm),
          const SizedBox(height: 4),
          Text(
            running?.kind ?? '진행 중인 블록 없음',
            maxLines: 1,
            overflow: TextOverflow.ellipsis,
            style: AppTextStyles.headlineMd,
          ),
          Text(
            running == null
                ? '아래에서 블록을 누르면 시작합니다'
                : '${_hms(running.start)} 시작 · ${elapsed!.inMinutes}분 ${_two(elapsed.inSeconds % 60)}초 지남',
            style: AppTextStyles.bodyMd,
          ),
          const SizedBox(height: 10),
          SizedBox(
            width: double.infinity,
            child: OutlinedButton(
              onPressed: running == null || _busy ? null : _endBlock,
              child: const Text('이 블록 끝내기'),
            ),
          ),
        ],
      ),
    );
  }

  /// 블록 시작 버튼들. 진행 중인 블록의 버튼은 색을 칠한다.
  Widget _blockCard(CollectLabel? running) => _card(
        Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text('블록 시작', style: AppTextStyles.bodyLg),
            const SizedBox(height: 4),
            Text(
              '누르면 지금 시각에 시작합니다. 다른 블록을 누르면 앞 블록은 그 시각에 자동으로 끝납니다.',
              style: AppTextStyles.bodyMd.copyWith(color: AppColors.onSurfaceVariant),
            ),
            const SizedBox(height: 10),
            GridView.count(
              crossAxisCount: 2,
              shrinkWrap: true,
              physics: const NeverScrollableScrollPhysics(),
              mainAxisSpacing: 8,
              crossAxisSpacing: 8,
              childAspectRatio: 3,
              children: [
                for (final (kind, posture) in collectBlocks)
                  OutlinedButton(
                    onPressed: _busy ? null : () => _startBlock(kind, posture),
                    style: running?.kind == kind
                        ? OutlinedButton.styleFrom(backgroundColor: AppColors.primaryContainer)
                        : null,
                    child: Text(kind, textAlign: TextAlign.center),
                  ),
              ],
            ),
          ],
        ),
      );

  /// 오늘 남긴 기록 목록. 잘못 누른 기록은 지울 수 있다.
  Widget _listCard() => _card(
        Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text('오늘 기록 (${_labels.length}개)', style: AppTextStyles.bodyLg),
            const SizedBox(height: 8),
            if (_labels.isEmpty)
              Text('아직 기록이 없습니다', style: AppTextStyles.bodyMd.copyWith(color: AppColors.onSurfaceVariant)),
            for (final label in _labels)
              Container(
                padding: const EdgeInsets.symmetric(vertical: 4),
                decoration: const BoxDecoration(border: Border(bottom: BorderSide(color: AppColors.outlineVariant))),
                child: Row(
                  children: [
                    Expanded(child: Text(_describe(label), style: AppTextStyles.bodyMd)),
                    TextButton(onPressed: _busy ? null : () => _delete(label), child: const Text('지우기')),
                  ],
                ),
              ),
          ],
        ),
      );
}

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
  // 오늘 남긴 블록과 메모, 그리고 어제 이전에 시작해 아직 진행 중인 블록. 최근 것부터다.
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

  /// 오늘 0시 이후의 기록(자정을 넘긴 진행 중 블록 포함)과 착용 손목을 다시 읽는다.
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

  /// [kind] 블록을 지금 시작한다.
  ///
  /// '기타'는 그것만으로 뜻을 알 수 없으므로 메모를 먼저 받는다. 취소하면 시작하지 않아 잘못 누른 '기타'가 남지 않고,
  /// 비워 두고 저장하면 메모를 '기타'로 남기고 시작한다(급할 때 입력 없이 기록). 분석은 '기타'를 메모가 아니라 앞뒤
  /// 블록(안정 앉음·휴식)으로 세트인지 판단하므로 메모 내용은 결과에 영향을 주지 않는다. 시작 시각은 버튼을 누른 때다.
  Future<void> _startBlock(String kind, String? posture) async {
    if (kind != '기타') {
      await _save(() => WatchLink.instance.startLabelBlock(kind, posture), () => '$kind 시작 ${_hms(DateTime.now())}');
      return;
    }
    final pressedAt = DateTime.now();
    final note = await _askMemo(title: "'기타'에서 무엇을 하나요?", emptyAs: '기타', hintText: "비워 두고 저장하면 '기타'로 남습니다");
    if (!mounted) return;
    if (note == null) {
      _toast("취소해서 '기타'를 시작하지 않았습니다");
      return;
    }
    await _save(() async {
      await WatchLink.instance.startLabelBlock(kind, posture, at: pressedAt);
      await WatchLink.instance.addLabelMemo(note, at: pressedAt);
    }, () => '$kind 시작 ${_hms(pressedAt)}');
  }

  /// 진행 중인 블록을 지금 끝낸다.
  Future<void> _endBlock() async {
    final running = _running;
    if (running == null) return;
    await _save(WatchLink.instance.endLabelBlock, () => '${running.kind} 끝 ${_hms(DateTime.now())}');
  }

  /// 메모 입력 창을 띄운다. 입력한 글을, 취소하면 null을 돌려준다. 빈칸으로 저장하면 [emptyAs]를(없으면 null을) 돌려준다.
  Future<String?> _askMemo({String title = '메모·이상', String? emptyAs, String? hintText}) async {
    final note = await showDialog<String>(context: context, builder: (_) => _MemoDialog(title: title, hintText: hintText));
    if (note == null) return null;
    return note.isEmpty ? emptyAs : note;
  }

  /// 메모를 입력받아 지금 시각으로 남긴다.
  Future<void> _addMemo() async {
    final note = await _askMemo();
    if (note == null) return;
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

  /// 시각을 HH:mm:ss로 적되, 오늘이 아니면 M/d를 앞에 붙인다. 자정을 넘긴 진행 중 블록의 시작 시각용이다.
  static String _when(DateTime time) {
    final now = DateTime.now();
    final today = time.year == now.year && time.month == now.month && time.day == now.day;
    return today ? _hms(time) : '${time.month}/${time.day} ${_hms(time)}';
  }

  /// 목록 한 줄의 글. 블록은 시작~끝과 이름, 메모는 시각과 내용이다.
  String _describe(CollectLabel label) => label.isBlock
      ? '${_when(label.start)}~${label.end == null ? '진행 중' : _hms(label.end!)} ${label.kind}'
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
            Expanded(child: Text('착용 손목', style: AppTextStyles.bodyLg)),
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
          Text('지금 블록', style: AppTextStyles.labelSm),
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
                : '${_when(running.start)} 시작 · ${elapsed!.inMinutes}분 ${_two(elapsed.inSeconds % 60)}초 지남',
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
            Text('블록 시작', style: AppTextStyles.bodyLg),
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
                    // 기본 좌우 여백(24)이 커서 '선 채 팔 작업'이 '선 채 팔 작 / 업'으로 꺾였다. 여백을 줄이고 한 줄로 두되,
                    // 그래도 넓으면 글자를 줄인다(2026-12-01).
                    style: OutlinedButton.styleFrom(
                      padding: const EdgeInsets.symmetric(horizontal: 8),
                      backgroundColor: running?.kind == kind ? AppColors.primaryContainer : null,
                    ),
                    child: FittedBox(fit: BoxFit.scaleDown, child: Text(kind, maxLines: 1)),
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
                decoration: BoxDecoration(border: Border(bottom: BorderSide(color: AppColors.outlineVariant))),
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

/// 메모 입력 창. 입력한 글(앞뒤 공백 제거)을, 취소하면 null을 돌려준다.
///
/// 입력칸 컨트롤러를 이 위젯이 들고 창이 화면에서 완전히 사라질 때 정리한다. 창을 닫자마자 부른 쪽에서 정리하면
/// 닫히는 애니메이션 동안 입력칸이 정리된 컨트롤러를 써서 `_dependents.isEmpty` 오류 화면이 뜬다(2026-11-10 실기기).
class _MemoDialog extends StatefulWidget {
  const _MemoDialog({required this.title, this.hintText});

  /// 창 제목.
  final String title;

  /// 입력칸의 안내 글. 없으면 메모 예시를 보여 준다.
  final String? hintText;

  @override
  State<_MemoDialog> createState() => _MemoDialogState();
}

class _MemoDialogState extends State<_MemoDialog> {
  // 메모 입력칸의 글.
  final TextEditingController _controller = TextEditingController();

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: Text(widget.title),
      content: TextField(
        controller: _controller,
        autofocus: true,
        decoration: InputDecoration(
          hintText: widget.hintText ?? '예: 앱 꺼짐, 밴드 다시 조임',
          helperText: '이름·전화번호를 쓰지 마세요',
        ),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(context).pop(), child: const Text('취소')),
        TextButton(onPressed: () => Navigator.of(context).pop(_controller.text.trim()), child: const Text('저장')),
      ],
    );
  }
}

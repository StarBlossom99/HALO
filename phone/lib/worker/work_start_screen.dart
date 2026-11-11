import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import '../common/watch/watch_link.dart';
import 'reaction_test_screen.dart';
import 'work_controller.dart';
import 'work_zones.dart';

/// 근무 시작 화면을 연다. 설문을 내고 근무를 시작했으면 true다.
Future<bool> openWorkStart(BuildContext context) async {
  final started = await Navigator.of(context).push<bool>(MaterialPageRoute(builder: (_) => const WorkStartScreen()));
  return started == true;
}

/// 수면 시간 블록과 저장할 대표값(분). guide.md "근무 시작 설문" 표와 같다.
const List<(String, int)> _sleepOptions = [
  ('4시간 미만', 180),
  ('4–6시간', 300),
  ('6–8시간', 420),
  ('8시간 이상', 540),
];

/// 피로도·스트레스 블록(1 낮음, 2 보통, 3 높음).
const List<(String, int)> _levelOptions = [('낮음', 1), ('보통', 2), ('높음', 3)];

/// 증상 블록과 코드. 'NONE'(없음)은 다른 증상과 함께 고를 수 없다.
const List<(String, String)> _symptomOptions = [
  ('없음', 'NONE'),
  ('어지러움', 'DIZZINESS'),
  ('숨이 참', 'SHORT_OF_BREATH'),
  ('통증', 'PAIN'),
  ('기타', 'OTHER'),
];

/// 근무 시작 화면(7단계, docs/guide.md "근무 시작 설문"). 근무 구역과 건강 설문 4문항(수면·피로·스트레스·증상)을 블록으로
/// 고르고, 선택 검사로 반응 검사를 할 수 있다. 제출하면 네이티브가 근무 시작 기록·설문·서버 보고를 한 트랜잭션으로 남긴다.
/// 서버에는 구역만 가고 설문 값과 반응 검사는 이 휴대폰에만 남는다(관리자는 보지 않음).
class WorkStartScreen extends StatefulWidget {
  const WorkStartScreen({super.key});

  @override
  State<WorkStartScreen> createState() => _WorkStartScreenState();
}

class _WorkStartScreenState extends State<WorkStartScreen> {
  WorkZoneList? _zones;
  WorkZone? _zone;
  int? _sleep;
  int? _fatigue;
  int? _stress;
  final Set<String> _symptoms = {};
  final TextEditingController _note = TextEditingController();
  ReactionResult? _reaction;
  bool _submitting = false;

  @override
  void initState() {
    super.initState();
    _loadZones();
  }

  @override
  void dispose() {
    _note.dispose();
    super.dispose();
  }

  /// 구역 목록을 읽는다(서버, 실패하면 캐시).
  Future<void> _loadZones() async {
    final zones = await loadWorkZones();
    if (mounted) setState(() => _zones = zones);
  }

  /// 구역 목록이 있으면 구역도 골라야 한다. 목록이 아예 없으면(서버·캐시 모두 없음) 구역 없이 시작할 수 있다.
  bool get _zoneRequired => (_zones?.zones.isNotEmpty ?? false);

  /// 모든 문항에 답했는지. '기타'를 골랐으면 내용도 있어야 한다.
  bool get _complete =>
      _zones != null &&
      (!_zoneRequired || _zone != null) &&
      _sleep != null &&
      _fatigue != null &&
      _stress != null &&
      _symptoms.isNotEmpty &&
      (!_symptoms.contains('OTHER') || _note.text.trim().isNotEmpty);

  /// 증상 블록을 누를 때. '없음'은 혼자만 고를 수 있다.
  void _toggleSymptom(String code) {
    setState(() {
      if (_symptoms.contains(code)) {
        _symptoms.remove(code);
      } else if (code == 'NONE') {
        _symptoms
          ..clear()
          ..add('NONE');
      } else {
        _symptoms
          ..remove('NONE')
          ..add(code);
      }
    });
  }

  /// 반응 검사를 하고 결과를 둔다. 결과는 근무 시작과 함께 저장한다.
  Future<void> _runReaction() async {
    final result = await Navigator.of(context)
        .push<ReactionResult>(MaterialPageRoute(builder: (_) => const ReactionTestScreen()));
    if (result != null && mounted) setState(() => _reaction = result);
  }

  /// 설문을 내고 근무를 시작한다. 네이티브가 할 수 없다고 하면(동의 없음 등) 이유를 보이고 화면에 남는다.
  Future<void> _submit() async {
    setState(() => _submitting = true);
    final survey = <String, Object?>{
      'zoneId': _zone?.id,
      'zoneName': _zone?.name,
      'sleepMinutes': _sleep,
      'fatigue': _fatigue,
      'stress': _stress,
      // 저장 순서를 블록 순서로 맞춘다.
      'symptoms': [for (final (_, code) in _symptomOptions) if (_symptoms.contains(code)) code],
      'symptomNote': _symptoms.contains('OTHER') ? _note.text.trim() : null,
    };
    final error = await WorkController.instance.act(WorkAction.startWork, survey: survey, pvt: _reaction?.toMap());
    if (!mounted) return;
    setState(() => _submitting = false);
    if (error != null) {
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(error)));
      return;
    }
    Navigator.of(context).pop(true);
  }

  @override
  Widget build(BuildContext context) {
    final zones = _zones;
    return Scaffold(
      appBar: AppBar(title: const Text('근무 시작')),
      body: ListView(
        // 화면이 시스템 내비게이션 바 밑까지 그려지므로, 맨 아래 '제출하고 근무 시작' 버튼이 가려지지 않게 그 높이만큼 더 띄운다.
        padding: EdgeInsets.fromLTRB(16, 16, 16, 16 + MediaQuery.paddingOf(context).bottom),
        children: [
          _Section(
            title: '오늘의 근무 구역',
            note: '선택한 근무 구역은 관리자에게 공유돼요.',
            child: zones == null
                ? const Padding(padding: EdgeInsets.all(8), child: LinearProgressIndicator())
                : zones.zones.isEmpty
                    ? Text('구역 목록을 받지 못했어요. 구역 없이 근무를 시작합니다.', style: AppTextStyles.bodyMd)
                    : Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          if (zones.fromCache)
                            Padding(
                              padding: const EdgeInsets.only(bottom: 8),
                              child: Text('서버에 연결할 수 없어 저장해 둔 구역 목록을 보여 줘요.', style: AppTextStyles.labelSm),
                            ),
                          _Blocks<WorkZone>(
                            options: [for (final zone in zones.zones) (zone.name, zone)],
                            isSelected: (zone) => _zone?.id == zone.id,
                            onTap: (zone) => setState(() => _zone = zone),
                          ),
                        ],
                      ),
          ),
          _Section(
            title: '건강 설문',
            note: '이 휴대폰에만 저장 · 관리자에게 공유되지 않아요.',
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                const _Question('지난밤 수면 시간'),
                _Blocks<int>(
                  options: _sleepOptions,
                  isSelected: (value) => _sleep == value,
                  onTap: (value) => setState(() => _sleep = value),
                ),
                const _Question('지금 피로도'),
                _Blocks<int>(
                  options: _levelOptions,
                  isSelected: (value) => _fatigue == value,
                  onTap: (value) => setState(() => _fatigue = value),
                ),
                const _Question('지금 스트레스'),
                _Blocks<int>(
                  options: _levelOptions,
                  isSelected: (value) => _stress == value,
                  onTap: (value) => setState(() => _stress = value),
                ),
                const _Question('불편한 증상이 있나요? (여러 개 선택)'),
                _Blocks<String>(
                  options: _symptomOptions,
                  isSelected: _symptoms.contains,
                  onTap: _toggleSymptom,
                ),
                if (_symptoms.contains('OTHER'))
                  Padding(
                    padding: const EdgeInsets.only(top: 8),
                    child: TextField(
                      controller: _note,
                      maxLength: 100,
                      onChanged: (_) => setState(() {}),
                      decoration: const InputDecoration(labelText: '기타 증상', border: OutlineInputBorder()),
                    ),
                  ),
              ],
            ),
          ),
          _Section(
            title: '반응 검사 (선택)',
            note: '안전한 장소에서 작업을 멈추고 진행하세요. 3회 · 결과는 분석이나 상태 판정에 쓰지 않아요.',
            child: Row(
              children: [
                Expanded(
                  child: Text(_reaction == null ? '하지 않음' : '평균 ${_reaction!.meanMs}ms',
                      style: AppTextStyles.bodyMd),
                ),
                OutlinedButton(
                  onPressed: _submitting ? null : _runReaction,
                  child: Text(_reaction == null ? '검사하기' : '다시 하기'),
                ),
              ],
            ),
          ),
          const SizedBox(height: 8),
          // 다른 근무 동작을 처리하는 중(WorkController.busy)에도 막는다(PR #51 리뷰 7).
          ListenableBuilder(
            listenable: WorkController.instance,
            builder: (context, _) => FilledButton(
              onPressed: _complete && !_submitting && !WorkController.instance.busy ? _submit : null,
              child: Text(_submitting ? '기록하는 중...' : '제출하고 근무 시작'),
            ),
          ),
          if (!_complete)
            Padding(
              padding: const EdgeInsets.only(top: 8),
              child: Text('모든 항목을 골라야 근무를 시작할 수 있어요.',
                  textAlign: TextAlign.center, style: AppTextStyles.labelSm),
            ),
        ],
      ),
    );
  }
}

/// 제목·안내와 내용을 묶은 카드.
class _Section extends StatelessWidget {
  const _Section({required this.title, required this.note, required this.child});

  final String title;
  final String note;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    return Container(
      margin: const EdgeInsets.only(bottom: 12),
      padding: const EdgeInsets.all(16),
      decoration: BoxDecoration(color: AppColors.surfaceContainer, borderRadius: BorderRadius.circular(16)),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(title, style: AppTextStyles.bodyLg.copyWith(fontWeight: FontWeight.w600)),
          const SizedBox(height: 2),
          Text(note, style: AppTextStyles.labelSm),
          const SizedBox(height: 12),
          child,
        ],
      ),
    );
  }
}

/// 문항 제목.
class _Question extends StatelessWidget {
  const _Question(this.text);

  final String text;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.only(top: 12, bottom: 6),
      child: Text(text, style: AppTextStyles.bodyMd),
    );
  }
}

/// 고르는 블록 묶음. [options]는 (보이는 글, 값) 목록이다.
class _Blocks<T> extends StatelessWidget {
  const _Blocks({required this.options, required this.isSelected, required this.onTap});

  final List<(String, T)> options;
  final bool Function(T value) isSelected;
  final void Function(T value) onTap;

  @override
  Widget build(BuildContext context) {
    return Wrap(
      spacing: 8,
      runSpacing: 8,
      children: [
        for (final (label, value) in options)
          ChoiceChip(label: Text(label), selected: isSelected(value), onSelected: (_) => onTap(value)),
      ],
    );
  }
}

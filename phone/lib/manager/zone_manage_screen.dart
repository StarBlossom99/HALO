import 'package:flutter/material.dart';

import '../common/api/api_client.dart';
import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import 'manager_api.dart';
import 'manager_controller.dart';
import 'manager_widgets.dart';

/// 구역 관리(7단계, 2026-11-17 시안 v8 mZones). 구역을 추가하고 이름을 고치며 사용을 끄고 켠다. 지우는 기능은 없다(지난 근무 기록이 구역을 가리킴).
/// 끈 구역은 작업자 근무 시작 설문 블록에서만 사라지고 지난 근무 기록에는 이름이 남는다.
class ZoneManageScreen extends StatefulWidget {
  const ZoneManageScreen({super.key});

  @override
  State<ZoneManageScreen> createState() => _ZoneManageScreenState();
}

class _ZoneManageScreenState extends State<ZoneManageScreen> {
  List<Zone> _zones = const [];
  bool _loading = true;
  String? _error;

  @override
  void initState() {
    super.initState();
    _load();
  }

  /// 꺼진 구역까지 모두 읽는다.
  Future<void> _load() async {
    try {
      final zones = await ManagerApi.instance.allZones();
      if (mounted) setState(() => (_zones = zones, _error = null));
    } on ApiException catch (e) {
      if (mounted) setState(() => _error = e.message);
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  /// 서버 요청 [action]을 하고 목록·관리자 화면을 다시 읽는다. 실패하면 이유(예: 같은 이름)를 알린다.
  Future<void> _run(Future<void> Function() action, String done) async {
    try {
      await action();
      await _load();
      await ManagerController.instance.refresh();
      if (mounted) ssToast(context, done);
    } on ApiException catch (e) {
      if (mounted) ssToast(context, e.message);
    }
  }

  /// 이름 입력 창. 취소하면 null이다. 입력칸 컨트롤러는 창([_ZoneNameDialog])이 직접 만들고 버린다.
  Future<String?> _askName({required String title, String initial = ''}) {
    return showDialog<String>(
      context: context,
      builder: (_) => _ZoneNameDialog(title: title, initial: initial),
    );
  }

  Future<void> _add() async {
    final name = await _askName(title: '구역 추가');
    if (name == null) return;
    await _run(() => ManagerApi.instance.createZone(name), '구역을 추가했습니다');
  }

  Future<void> _rename(Zone zone) async {
    final name = await _askName(title: '구역 이름 수정', initial: zone.name);
    if (name == null || name == zone.name) return;
    await _run(() => ManagerApi.instance.updateZone(zone.id, name: name), '이름을 바꿨습니다');
  }

  Future<void> _toggle(Zone zone, bool active) =>
      _run(() => ManagerApi.instance.updateZone(zone.id, active: active), active ? '구역을 켰습니다' : '구역을 껐습니다');

  @override
  Widget build(BuildContext context) {
    // 시안: 구역마다 이름(누르면 수정)·사용 여부·켜고 끄기, 아래에 새 구역 이름 칸과 '추가', 안내.
    return SsPage(
      scaffold: true,
      header: const SsHeader(title: '구역 관리', back: true),
      children: [
        if (_error != null) ErrorBanner(_error!),
        SsList(children: [
          if (_zones.isEmpty)
            _loading
                ? const Padding(padding: EdgeInsets.all(30), child: Center(child: CircularProgressIndicator()))
                : const SsEmpty(icon: Icons.map_outlined, text: '구역이 없어요', compact: true)
          else
            for (final zone in _zones)
              SsListItem(
                title: zone.name,
                titleStyle: TextStyle(
                  fontSize: 15.5,
                  fontWeight: FontWeight.w700,
                  color: zone.active ? AppColors.ink : AppColors.sub,
                ),
                subtitle: zone.active ? '사용 중 · 눌러서 이름 수정' : '사용 안 함 · 근무 시작 체크인에서 숨김',
                onTap: () => _rename(zone),
                trailing: Switch(value: zone.active, onChanged: (value) => _toggle(zone, value)),
              ),
        ]),
        SsButton('구역 추가', kind: SsButtonKind.ghost, icon: Icons.add, onPressed: _add),
        const SizedBox(height: 12),
        const SsInfo(
          icon: Icons.info_outline,
          child: Text('끈 구역은 작업자의 근무 시작 체크인에서만 사라져요. 지난 근무 기록에는 이름이 그대로 남고, '
              '이름을 고치면 지난 기록에 보이는 이름도 함께 바뀌어요.'),
        ),
      ],
    );
  }
}

/// 구역 이름 입력 창. 입력칸 컨트롤러를 이 위젯이 가지고 위젯이 사라질 때 버린다. 예전처럼 창을 연 쪽이 창이 닫히자마자
/// 버리면, 닫히는 애니메이션 동안 입력칸이 버린 컨트롤러를 계속 써서 Flutter 단언 오류(_dependents.isEmpty)가 났다.
class _ZoneNameDialog extends StatefulWidget {
  const _ZoneNameDialog({required this.title, required this.initial});

  final String title;
  final String initial;

  @override
  State<_ZoneNameDialog> createState() => _ZoneNameDialogState();
}

class _ZoneNameDialogState extends State<_ZoneNameDialog> {
  late final TextEditingController _controller = TextEditingController(text: widget.initial);

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  /// 빈 이름이 아니면 앞뒤 공백을 지운 이름으로 닫는다.
  void _save() {
    final name = _controller.text.trim();
    if (name.isNotEmpty) Navigator.of(context).pop(name);
  }

  @override
  Widget build(BuildContext context) {
    return AlertDialog(
      title: Text(widget.title),
      content: TextField(
        controller: _controller,
        autofocus: true,
        maxLength: 50,
        onSubmitted: (_) => _save(),
        decoration: const InputDecoration(labelText: '구역 이름', hintText: '예: A동 상차'),
      ),
      actions: [
        TextButton(onPressed: () => Navigator.of(context).pop(), child: const Text('취소')),
        FilledButton(onPressed: _save, child: const Text('저장')),
      ],
    );
  }
}

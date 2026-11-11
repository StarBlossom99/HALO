import 'package:flutter/material.dart';

import '../common/api/api_client.dart';
import '../common/auth/auth_service.dart';
import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import 'manager_controller.dart';
import 'manager_csv.dart';
import 'manager_widgets.dart';
import 'zone_manage_screen.dart';

/// 관리자 '설정' 탭(7단계). 담당 구역을 고르고 구역 관리로 들어간다.
/// 담당 구역은 다음에 관리자 화면을 열 때 처음 보이는 구역이다. 알림은 담당 구역과 상관없이 모두 받는다.
class SettingsTab extends StatelessWidget {
  const SettingsTab({super.key});

  /// 담당 구역 고르기. 사용 중인 구역과 '없음(처음부터 전체)'만 고를 수 있다.
  Future<void> _pickManagedZone(BuildContext context) async {
    final controller = ManagerController.instance;
    final picked = await showModalBottomSheet<({int? zoneId})>(
      context: context,
      backgroundColor: AppColors.surfaceContainer,
      builder: (sheetContext) => SafeArea(
        child: RadioGroup<int>(
          groupValue: controller.managedZoneId ?? -1,
          // -1은 '없음'이다. 시트에서 고른 값을 감싸 돌려준다.
          onChanged: (value) => Navigator.of(sheetContext).pop((zoneId: value == -1 ? null : value)),
          child: ListView(
            shrinkWrap: true,
            children: [
              const ListTile(title: Text('담당 구역', style: AppTextStyles.headlineSm)),
              const RadioListTile<int>(value: -1, title: Text('없음 (처음부터 전체 구역)')),
              for (final zone in controller.activeZones) RadioListTile<int>(value: zone.id, title: Text(zone.name)),
            ],
          ),
        ),
      ),
    );
    if (picked == null || picked.zoneId == controller.managedZoneId) return;
    try {
      await controller.setManagedZone(picked.zoneId);
      if (context.mounted) {
        ScaffoldMessenger.of(context).showSnackBar(const SnackBar(content: Text('담당 구역을 저장했습니다')));
      }
    } on ApiException catch (e) {
      if (context.mounted) ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(e.message)));
    }
  }

  @override
  Widget build(BuildContext context) {
    final controller = ManagerController.instance;
    return ListenableBuilder(
      listenable: controller,
      builder: (context, _) {
        final managedId = controller.managedZoneId;
        final managedOff = controller.zones.any((zone) => zone.id == managedId && !zone.active);
        final managedText = managedId == null
            ? '없음 (처음부터 전체 구역)'
            : '${controller.zoneName(managedId) ?? controller.managedZoneName ?? '구역 $managedId'}'
                '${managedOff ? ' (사용 안 함)' : ''}';
        return ListView(
          padding: const EdgeInsets.all(16),
          children: [
            SectionCard(
              title: '내 정보',
              child: Column(
                children: [
                  InfoRow('이름', AuthService.instance.name ?? '-'),
                  InfoRow('아이디', AuthService.instance.loginId ?? '-'),
                ],
              ),
            ),
            Material(
              color: AppColors.surfaceContainer,
              borderRadius: BorderRadius.circular(16),
              clipBehavior: Clip.antiAlias,
              child: Column(
                children: [
                  ListTile(
                    leading: const Icon(Icons.star_outline),
                    title: const Text('담당 구역'),
                    subtitle: Text(managedText),
                    trailing: const Icon(Icons.chevron_right),
                    onTap: () => _pickManagedZone(context),
                  ),
                  const Divider(height: 1),
                  ListTile(
                    leading: const Icon(Icons.map_outlined),
                    title: const Text('구역 관리'),
                    subtitle: Text('구역 ${controller.zones.length}개 · 사용 중 ${controller.activeZones.length}개'),
                    trailing: const Icon(Icons.chevron_right),
                    onTap: () => Navigator.of(context)
                        .push(MaterialPageRoute(builder: (_) => const ZoneManageScreen())),
                  ),
                ],
              ),
            ),
            const SizedBox(height: 12),
            Text('담당 구역은 관리자 화면을 열 때 처음 보이는 구역입니다. 알림은 구역과 상관없이 모든 관리자가 받습니다.',
                style: AppTextStyles.labelSm),
            const SizedBox(height: 8),
            Text(csvRetentionRule, style: AppTextStyles.labelSm),
          ],
        );
      },
    );
  }
}

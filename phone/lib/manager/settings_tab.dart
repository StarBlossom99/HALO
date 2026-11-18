import 'package:flutter/material.dart';

import '../common/api/api_client.dart';
import '../common/auth/auth_service.dart';
import '../common/auth/change_password_screen.dart';
import '../common/auth/role_shell.dart';
import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import 'manager_controller.dart';
import 'records_tab.dart';
import 'zone_manage_screen.dart';

/// 관리자 '더보기' 탭(7단계 설정 탭, 2026-11-17 시안 v8 mMore). 이름·아이디·담당 구역, 근무 기록, 구역 관리, 담당 구역,
/// 비밀번호 변경, 로그아웃. 근무 기록은 예전 탭에서 이 메뉴 안의 화면으로 옮겼다(시안).
/// 담당 구역은 다음에 관리자 화면을 열 때 처음 보이는 구역이다. 알림은 담당 구역과 상관없이 모두 받는다.
class SettingsTab extends StatelessWidget {
  const SettingsTab({super.key});

  /// 담당 구역 고르기 시트(시안 managedZone). 사용 중인 구역과 '없음(전체 구역)'만 고를 수 있다.
  Future<void> _pickManagedZone(BuildContext context) async {
    final controller = ManagerController.instance;
    final picked = await showSsSheet<({int? zoneId})>(
      context,
      title: '담당 구역',
      builder: (sheet) => Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Padding(
            padding: EdgeInsets.only(bottom: 14),
            child: Text('관리자 화면을 열 때 처음 보이는 구역이에요.', style: TextStyle(fontSize: 13, color: AppColors.sub)),
          ),
          SsOption(
            label: '없음 (전체 구역)',
            on: controller.managedZoneId == null,
            onTap: () => Navigator.of(sheet).pop((zoneId: null)),
          ),
          for (final zone in controller.activeZones)
            SsOption(
              label: zone.name,
              on: controller.managedZoneId == zone.id,
              onTap: () => Navigator.of(sheet).pop((zoneId: zone.id)),
            ),
        ],
      ),
    );
    if (picked == null || picked.zoneId == controller.managedZoneId) return;
    try {
      await controller.setManagedZone(picked.zoneId);
      if (context.mounted) ssToast(context, '담당 구역을 저장했어요');
    } on ApiException catch (e) {
      if (context.mounted) ssToast(context, e.message);
    }
  }

  /// 카드 제목: '이름 관리자'.
  static String _title(String name) => name.endsWith('관리자') ? name : '$name 관리자';

  /// 새 화면을 연다.
  void _push(BuildContext context, Widget screen) =>
      Navigator.of(context).push(MaterialPageRoute(builder: (_) => screen));

  @override
  Widget build(BuildContext context) {
    final controller = ManagerController.instance;
    return ListenableBuilder(
      listenable: controller,
      builder: (context, _) {
        final managedId = controller.managedZoneId;
        final managedOff = controller.zones.any((zone) => zone.id == managedId && !zone.active);
        final managedText = managedId == null
            ? '없음 (전체 구역)'
            : '${controller.zoneName(managedId) ?? controller.managedZoneName ?? '구역 $managedId'}'
                '${managedOff ? ' (사용 안 함)' : ''}';
        return Column(
          children: [
            const SsHeader(title: '더보기'),
            Expanded(
              child: ListView(
                padding: const EdgeInsets.fromLTRB(ssPad, 0, ssPad, 24),
                children: [
                  SsCard(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        // 시안은 '이름 관리자'다. 이름이 이미 '관리자'로 끝나면(시험 계정) 겹쳐 붙이지 않는다.
                        Text(_title(AuthService.instance.name ?? ''),
                            style: TextStyle(fontSize: 19, fontWeight: FontWeight.w800, color: AppColors.ink)),
                        const SizedBox(height: 2),
                        Text('${AuthService.instance.loginId ?? '-'} · 담당 구역 $managedText',
                            style: TextStyle(fontSize: 13, color: AppColors.sub)),
                      ],
                    ),
                  ),
                  SsList(children: [
                    SsListItem(
                      leading: const SsAvatar(icon: Icons.show_chart),
                      title: '근무 기록',
                      subtitle: '근무 이력 · 알림 처리 이력 · CSV 저장',
                      chevron: true,
                      onTap: () => _push(context, const RecordsScreen()),
                    ),
                    SsListItem(
                      leading: const SsAvatar(icon: Icons.map_outlined),
                      title: '구역 관리',
                      subtitle: '구역 ${controller.zones.length}개 · 사용 중 ${controller.activeZones.length}개',
                      chevron: true,
                      onTap: () => _push(context, const ZoneManageScreen()),
                    ),
                    SsListItem(
                      leading: const SsAvatar(icon: Icons.place_outlined),
                      title: '담당 구역',
                      subtitle: '$managedText · 화면을 열면 처음 보이는 구역',
                      chevron: true,
                      onTap: () => _pickManagedZone(context),
                    ),
                    SsListItem(
                      leading: const SsAvatar(icon: Icons.key_outlined),
                      title: '비밀번호 변경',
                      chevron: true,
                      onTap: () => _push(context, const ChangePasswordScreen(fromMenu: true)),
                    ),
                  ]),
                  const SsInfo(icon: Icons.notifications_none, child: Text('알림은 담당 구역과 상관없이\n모든 관리자가 받아요.')),
                  SsList(children: [
                    SsListItem(
                      leading: const SsAvatar(icon: Icons.logout),
                      title: '로그아웃',
                      onTap: () => logoutToLogin(context),
                    ),
                  ]),
                ],
              ),
            ),
          ],
        );
      },
    );
  }
}

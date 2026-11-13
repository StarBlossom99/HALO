import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/theme/app_text_styles.dart';
import 'manager_api.dart';
import 'manager_controller.dart';

// 관리자 화면 여러 곳에서 같이 쓰는 표시 도구: 시각·기간 문구, 상태 배지, 지금 보는 구역 막대, 빈 화면·오류 문구.

String _two(int value) => value.toString().padLeft(2, '0');

/// HH:mm.
String hm(DateTime time) => '${_two(time.hour)}:${_two(time.minute)}';

/// M.d HH:mm. 오늘이면 날짜를 뺀다.
String dayHm(DateTime time) {
  final now = DateTime.now();
  final today = time.year == now.year && time.month == now.month && time.day == now.day;
  return today ? hm(time) : '${time.month}.${time.day} ${hm(time)}';
}

/// yyyy-MM-dd.
String ymd(DateTime time) => '${time.year}-${_two(time.month)}-${_two(time.day)}';

/// 'N시 N분' (예: 12시 26분).
String hourMinuteKo(DateTime time) => '${time.hour}시 ${time.minute}분';

/// 초를 'N시간 N분'·'N분'으로.
String durationKo(int seconds) {
  final minutes = seconds ~/ 60;
  if (minutes < 60) return '$minutes분';
  final rest = minutes % 60;
  return rest == 0 ? '${minutes ~/ 60}시간' : '${minutes ~/ 60}시간 $rest분';
}

/// 작은 색 배지. 상태·처리 단계·긴급 표시에 쓴다.
class Pill extends StatelessWidget {
  const Pill(this.text, {super.key, required this.color, this.onColor});

  final String text;
  final Color color;
  final Color? onColor;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 2),
      decoration: BoxDecoration(color: color, borderRadius: BorderRadius.circular(999)),
      child: Text(text, style: AppTextStyles.labelSm.copyWith(color: onColor ?? AppColors.surface)),
    );
  }
}

/// 작업자 상태 배지(정상·경고).
Pill statusPill(bool warning) =>
    warning ? const Pill('경고', color: AppColors.error) : const Pill('정상', color: AppColors.primary);

/// 알림 처리 단계 배지(확인 필요 / 대응 중 / 대응 완료 / 작업자 취소).
Pill alertStatePill(AlertState state) => switch (state) {
  AlertState.open => Pill(state.label, color: AppColors.error),
  AlertState.acknowledged => Pill(state.label, color: AppColors.secondary),
  AlertState.resolved || AlertState.autoCleared || AlertState.cancelled => Pill(state.label, color: AppColors.outline),
};

/// 화면 위의 '지금 보는 구역' 막대. 누르면 담당 구역·전체·다른 구역 중에서 고른다(step-plan 7단계).
class ZoneScopeBar extends StatelessWidget {
  const ZoneScopeBar({super.key});

  /// 구역 고르기 시트. 담당 구역, 전체, 사용 중인 다른 구역 순으로 보인다.
  Future<void> _pick(BuildContext context) async {
    final controller = ManagerController.instance;
    final managed = controller.managedZoneId;
    // 고른 값을 감싸서 '전체(null)'와 '닫음(시트가 null 반환)'을 구분한다.
    final picked = await showModalBottomSheet<({int? zoneId})>(
      context: context,
      backgroundColor: AppColors.surfaceContainer,
      builder: (sheetContext) => SafeArea(
        child: ListView(
          shrinkWrap: true,
          children: [
            const ListTile(title: Text('볼 구역', style: AppTextStyles.headlineSm)),
            if (managed != null)
              ListTile(
                leading: const Icon(Icons.star_outline),
                title: Text('담당 구역 · ${controller.zoneName(managed) ?? '구역 $managed'}'),
                onTap: () => Navigator.of(sheetContext).pop((zoneId: managed)),
              ),
            ListTile(
              leading: const Icon(Icons.public),
              title: const Text('전체 구역'),
              onTap: () => Navigator.of(sheetContext).pop((zoneId: null)),
            ),
            for (final zone in controller.activeZones)
              if (zone.id != managed)
                ListTile(
                  leading: const Icon(Icons.place_outlined),
                  title: Text(zone.name),
                  onTap: () => Navigator.of(sheetContext).pop((zoneId: zone.id)),
                ),
          ],
        ),
      ),
    );
    if (picked != null) await controller.setScope(picked.zoneId);
  }

  @override
  Widget build(BuildContext context) {
    final controller = ManagerController.instance;
    return ListenableBuilder(
      listenable: controller,
      builder: (context, _) => Material(
        color: AppColors.surfaceContainerLow,
        child: InkWell(
          onTap: () => _pick(context),
          child: Padding(
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 10),
            child: Row(
              children: [
                const Icon(Icons.place_outlined, size: 18, color: AppColors.primary),
                const SizedBox(width: 8),
                Expanded(child: Text(controller.scopeLabel, style: AppTextStyles.bodyMd)),
                if (controller.loading)
                  const SizedBox(width: 14, height: 14, child: CircularProgressIndicator(strokeWidth: 2))
                else
                  const Icon(Icons.expand_more, size: 20),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// 새로고침이 실패했을 때 목록 위에 보이는 한 줄. 앞 값은 그대로 보인다.
class ErrorBanner extends StatelessWidget {
  const ErrorBanner(this.message, {super.key});

  final String message;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: double.infinity,
      color: AppColors.errorContainer,
      padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
      child: Text('새로고침 실패: $message', style: AppTextStyles.bodyMd.copyWith(color: AppColors.onErrorContainer)),
    );
  }
}

/// 목록이 비었을 때의 안내. 당겨서 새로고침이 되도록 스크롤 가능한 영역 안에 둔다.
class EmptyNote extends StatelessWidget {
  const EmptyNote(this.text, {super.key});

  final String text;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 48),
      child: Center(
        child: Text(text, style: AppTextStyles.bodyMd.copyWith(color: AppColors.onSurfaceVariant)),
      ),
    );
  }
}

/// 카드 모양 묶음. 현황·상세 화면의 구역 나눔에 쓴다.
class SectionCard extends StatelessWidget {
  const SectionCard({super.key, required this.title, required this.child, this.trailing});

  final String title;
  final Widget child;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    // 안에 ListTile이 들어가므로 누를 때 물결이 보이게 Material로 칠한다.
    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: Material(
        color: AppColors.surfaceContainer,
        borderRadius: BorderRadius.circular(16),
        child: Padding(
          padding: const EdgeInsets.all(16),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Row(
                children: [
                  Expanded(
                    child: Text(title, style: AppTextStyles.bodyLg.copyWith(fontWeight: FontWeight.w600)),
                  ),
                  ?trailing,
                ],
              ),
              const SizedBox(height: 12),
              child,
            ],
          ),
        ),
      ),
    );
  }
}

/// 이름 - 값 한 줄. 상세 화면에서 쓴다.
class InfoRow extends StatelessWidget {
  const InfoRow(this.label, this.value, {super.key, this.valueColor});

  final String label;
  final String value;
  final Color? valueColor;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 4),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          SizedBox(
            width: 110,
            child: Text(label, style: AppTextStyles.bodyMd.copyWith(color: AppColors.onSurfaceVariant)),
          ),
          Expanded(
            child: Text(value, style: AppTextStyles.bodyMd.copyWith(color: valueColor)),
          ),
        ],
      ),
    );
  }
}

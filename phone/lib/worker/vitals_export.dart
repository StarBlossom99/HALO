import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../common/auth/auth_service.dart';
import '../common/watch/watch_link.dart';

/// 날짜를 골라 그날 저장된 측정값을 CSV로 내보내는 흐름. 작업자 계정 메뉴의 'CSV 내보내기'에서 부른다.
///
/// 파일은 휴대폰 `Download/`에 저장되고, 형식은 `Analysis/` 분석 스크립트가 읽는 기존 앱 Galaxy 형식이다.
Future<void> exportVitalsCsv(BuildContext context) async {
  final today = DateTime.now();
  final day = await showDatePicker(
    context: context,
    initialDate: today,
    // 폰 DB 보관 기간(3일)보다 넉넉하게 고를 수 있게 둔다. 지워진 날은 '데이터 없음'으로 나온다.
    firstDate: today.subtract(const Duration(days: 30)),
    lastDate: today,
    helpText: '내보낼 날짜',
    cancelText: '취소',
    confirmText: '내보내기',
    // 한국어 제목('12월 1일 (화)')이 기본 글씨(32)로는 글자를 키운 폰에서 '12월 1일 …'로 잘렸다. 조금 줄인다(2026-12-01).
    builder: (context, child) {
      final theme = Theme.of(context);
      return Theme(
        data: theme.copyWith(
          datePickerTheme: theme.datePickerTheme.copyWith(
            headerHeadlineStyle: const TextStyle(fontSize: 24, fontWeight: FontWeight.w700),
          ),
        ),
        child: child!,
      );
    },
  );
  if (day == null || !context.mounted) return;

  // 하루치는 수십만 줄이라 시간이 걸린다. 저장이 끝날 때까지 닫을 수 없는 진행 창을 띄운다.
  showDialog<void>(
    context: context,
    barrierDismissible: false,
    builder: (_) => const PopScope(
      canPop: false,
      child: AlertDialog(
        content: Row(
          children: [
            CircularProgressIndicator(),
            SizedBox(width: 20),
            Expanded(child: Text('CSV를 만드는 중입니다')),
          ],
        ),
      ),
    ),
  );

  String message;
  try {
    final result = await WatchLink.instance.exportCsv(day, AuthService.instance.loginId ?? 'unknown');
    message = result.path == null ? '그날 저장된 데이터가 없습니다' : '${result.path}에 저장했습니다 (${result.lines}줄)';
  } on PlatformException catch (e) {
    message = '저장하지 못했습니다: ${e.message ?? e.code}';
  }
  if (!context.mounted) return;
  Navigator.of(context).pop();
  ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(message), duration: const Duration(seconds: 6)));
}

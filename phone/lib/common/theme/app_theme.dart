import 'package:flutter/material.dart';

import 'app_colors.dart';
import 'app_text_styles.dart';

/// 앱 전체 테마(2026-11-17, 화면 시안 safe-shift-v8). 폰의 밝은·어두운 모드를 따라 시안의 밝은 테마(:root)나
/// 어두운 테마(.dark)를 쓴다. 지금 고른 색 한 벌([AppColors.palette])로 만든다.
class AppTheme {
  const AppTheme._();

  /// 밝은 테마([AppPalette.light]). 위젯 테스트처럼 폰 설정 없이 띄울 때 쓴다.
  static ThemeData get light {
    AppColors.use(AppPalette.light);
    return current;
  }

  /// 지금 색 한 벌([AppColors.palette])로 만든 테마.
  static ThemeData get current {
    final dark = AppColors.isDark;
    final colorScheme = ColorScheme.fromSeed(
      seedColor: AppColors.brand,
      brightness: dark ? Brightness.dark : Brightness.light,
    ).copyWith(
      surface: AppColors.bg,
      onSurface: AppColors.ink,
      onSurfaceVariant: AppColors.sub,
      primary: AppColors.brand,
      onPrimary: AppColors.brandInk,
      primaryContainer: AppColors.brandSoft,
      onPrimaryContainer: AppColors.brand,
      secondary: AppColors.warn,
      onSecondary: AppColors.onStrong,
      secondaryContainer: AppColors.warnBg,
      onSecondaryContainer: AppColors.warnInk,
      tertiary: AppColors.ok,
      error: AppColors.sos,
      onError: AppColors.onStrong,
      errorContainer: AppColors.sosBg,
      onErrorContainer: AppColors.sosInk,
      outline: AppColors.faint,
      outlineVariant: AppColors.line,
      inverseSurface: AppColors.ink,
      onInverseSurface: AppColors.card,
      surfaceContainerLowest: AppColors.card,
      surfaceContainerLow: AppColors.card,
      surfaceContainer: AppColors.card,
      surfaceContainerHigh: AppColors.card,
      surfaceContainerHighest: AppColors.soft,
    );

    // 시안 버튼(.btn): 높이 58, 모서리 16, 17px 700. 기본 버튼의 최소 크기는 가로를 정하지 않는다(64 × 52).
    // 가로 전체(Size.fromHeight)로 두면 버튼을 가로 줄(Row)에 둔 화면(상태 엔진 디버그 등)이 너비 무한대로 그려지지 않는다
    // (2026-11-17 실기기에서 빈 화면). 가로 전체 버튼은 SsButton을 쓴다.
    final buttonShape = RoundedRectangleBorder(borderRadius: BorderRadius.circular(16));
    const buttonText = TextStyle(fontSize: 17, fontWeight: FontWeight.w700);

    return ThemeData(
      useMaterial3: true,
      brightness: dark ? Brightness.dark : Brightness.light,
      colorScheme: colorScheme,
      scaffoldBackgroundColor: AppColors.bg,
      canvasColor: AppColors.bg,
      textTheme: TextTheme(
        headlineLarge: AppTextStyles.headlineLg,
        headlineMedium: AppTextStyles.headlineMd,
        headlineSmall: AppTextStyles.headlineSm,
        bodyLarge: AppTextStyles.bodyLg,
        bodyMedium: AppTextStyles.bodyMd,
        labelSmall: AppTextStyles.labelSm,
      ),
      dividerColor: AppColors.line,
      dividerTheme: DividerThemeData(color: AppColors.line, space: 1, thickness: 1),
      // 시안 화면 머리(.hdr): 바탕과 같은 색, 그림자 없음, 22px 800 제목.
      appBarTheme: AppBarTheme(
        backgroundColor: AppColors.bg,
        foregroundColor: AppColors.ink,
        surfaceTintColor: Colors.transparent,
        elevation: 0,
        scrolledUnderElevation: 0,
        centerTitle: false,
        titleTextStyle: AppTextStyles.title,
      ),
      filledButtonTheme: FilledButtonThemeData(
        style: FilledButton.styleFrom(
          backgroundColor: AppColors.brand,
          foregroundColor: AppColors.brandInk,
          disabledBackgroundColor: AppColors.brand.withValues(alpha: 0.4),
          disabledForegroundColor: AppColors.brandInk,
          minimumSize: const Size(64, 52),
          shape: buttonShape,
          textStyle: buttonText,
        ),
      ),
      outlinedButtonTheme: OutlinedButtonThemeData(
        style: OutlinedButton.styleFrom(
          foregroundColor: AppColors.ink,
          side: BorderSide(color: AppColors.line, width: 1.5),
          minimumSize: const Size(64, 52),
          shape: buttonShape,
          textStyle: buttonText,
        ),
      ),
      textButtonTheme: TextButtonThemeData(
        style: TextButton.styleFrom(foregroundColor: AppColors.brand, textStyle: const TextStyle(fontWeight: FontWeight.w700)),
      ),
      // 시안 입력 칸(.field): 흰 바탕, 1.5px 회색 테두리, 모서리 16, 누르면 파란 테두리.
      inputDecorationTheme: InputDecorationTheme(
        filled: true,
        fillColor: AppColors.card,
        hintStyle: TextStyle(color: AppColors.faint),
        contentPadding: const EdgeInsets.symmetric(horizontal: 16, vertical: 18),
        border: OutlineInputBorder(
          borderRadius: BorderRadius.circular(16),
          borderSide: BorderSide(color: AppColors.line, width: 1.5),
        ),
        enabledBorder: OutlineInputBorder(
          borderRadius: BorderRadius.circular(16),
          borderSide: BorderSide(color: AppColors.line, width: 1.5),
        ),
        focusedBorder: OutlineInputBorder(
          borderRadius: BorderRadius.circular(16),
          borderSide: BorderSide(color: AppColors.brand, width: 1.5),
        ),
        errorBorder: OutlineInputBorder(
          borderRadius: BorderRadius.circular(16),
          borderSide: BorderSide(color: AppColors.sos, width: 1.5),
        ),
      ),
      // 시안 바닥 시트(.sheet): 흰 바탕, 위 모서리 28.
      bottomSheetTheme: BottomSheetThemeData(
        backgroundColor: AppColors.card,
        surfaceTintColor: Colors.transparent,
        showDragHandle: true,
        dragHandleColor: AppColors.line,
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.vertical(top: Radius.circular(28))),
      ),
      dialogTheme: DialogThemeData(
        backgroundColor: AppColors.card,
        surfaceTintColor: Colors.transparent,
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(22)),
      ),
      // 시안 알림(.toast): 진한 바탕, 흰 글자, 모서리 16, 떠 있음.
      snackBarTheme: SnackBarThemeData(
        backgroundColor: AppColors.ink,
        contentTextStyle: TextStyle(color: AppColors.card, fontSize: 14.5, fontWeight: FontWeight.w600),
        behavior: SnackBarBehavior.floating,
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(16)),
      ),
      cardTheme: CardThemeData(
        color: AppColors.card,
        surfaceTintColor: Colors.transparent,
        elevation: 0,
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(22)),
      ),
      listTileTheme: ListTileThemeData(iconColor: AppColors.sub),
      switchTheme: SwitchThemeData(
        trackColor: WidgetStateProperty.resolveWith((s) => s.contains(WidgetState.selected) ? AppColors.ok : AppColors.line),
        thumbColor: const WidgetStatePropertyAll(Colors.white),
        trackOutlineColor: const WidgetStatePropertyAll(Colors.transparent),
      ),
      progressIndicatorTheme: ProgressIndicatorThemeData(color: AppColors.brand),
    );
  }
}

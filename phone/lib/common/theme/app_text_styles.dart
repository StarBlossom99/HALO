import 'package:flutter/material.dart';

import 'app_colors.dart';

/// 글자 스타일. 폰트를 내려받지 않고 기기 기본 글꼴을 쓴다. 현장 통신이 끊겨도 글자가 바뀌지 않게 하기 위해서다.
class AppTextStyles {
  AppTextStyles._();

  static const headlineLg = TextStyle(
    fontSize: 32,
    fontWeight: FontWeight.w700,
    height: 40 / 32,
    color: AppColors.onSurface,
  );

  static const headlineMd = TextStyle(
    fontSize: 24,
    fontWeight: FontWeight.w600,
    height: 32 / 24,
    color: AppColors.onSurface,
  );

  static const headlineSm = TextStyle(
    fontSize: 20,
    fontWeight: FontWeight.w600,
    height: 28 / 20,
    color: AppColors.onSurface,
  );

  static const bodyLg = TextStyle(
    fontSize: 16,
    fontWeight: FontWeight.w400,
    height: 24 / 16,
    color: AppColors.onSurface,
  );

  static const bodyMd = TextStyle(
    fontSize: 14,
    fontWeight: FontWeight.w400,
    height: 20 / 14,
    color: AppColors.onSurface,
  );

  static const labelSm = TextStyle(
    fontSize: 11,
    fontWeight: FontWeight.w700,
    height: 16 / 11,
    color: AppColors.onSurfaceVariant,
  );
}

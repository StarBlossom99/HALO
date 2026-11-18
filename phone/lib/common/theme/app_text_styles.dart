import 'package:flutter/material.dart';

import 'app_colors.dart';

/// 글자 스타일. 폰트를 내려받지 않고 기기 기본 글꼴을 쓴다. 현장 통신이 끊겨도 글자가 바뀌지 않게 하기 위해서다.
/// 시안은 Pretendard를 쓰지만 크기·굵기·자간만 시안 값으로 맞췄다(2026-11-17, safe-shift-v8).
/// 색이 폰의 밝은·어두운 모드를 따라 바뀌므로([AppColors]) 상수가 아니라 getter다.
class AppTextStyles {
  const AppTextStyles._();

  // ---------------- 시안 v8 글자 ----------------

  /// 화면 제목(.hdr h2: 22px 800).
  static TextStyle get title => TextStyle(fontSize: 22, fontWeight: FontWeight.w800, letterSpacing: -0.44, color: AppColors.ink);

  /// 큰 안내 제목(로그인·동의 등의 h2: 26~28px 800, 줄 간격 1.3).
  static TextStyle get display => TextStyle(
    fontSize: 26,
    fontWeight: FontWeight.w800,
    letterSpacing: -0.78,
    height: 1.3,
    color: AppColors.ink,
  );

  /// 카드 제목(.ttl: 15px 700).
  static TextStyle get cardTitle => TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: AppColors.ink);

  /// 보조 설명(.cap: 13px, 줄 간격 1.5).
  static TextStyle get caption => TextStyle(fontSize: 13, height: 1.5, color: AppColors.sub);

  /// 목록 첫 줄(.li .t1: 15.5px 700)과 둘째 줄(.t2: 13px).
  static TextStyle get listTitle => TextStyle(fontSize: 15.5, fontWeight: FontWeight.w700, color: AppColors.ink);
  static TextStyle get listSub => TextStyle(fontSize: 13, color: AppColors.sub);

  /// 단락 머리(.sec: 13px 700 보조색).
  static TextStyle get section => TextStyle(fontSize: 13, fontWeight: FontWeight.w700, color: AppColors.sub);

  /// 숫자 칸 값(.sig .v: 24px 800).
  static TextStyle get value => TextStyle(
    fontSize: 24,
    fontWeight: FontWeight.w800,
    letterSpacing: -0.48,
    color: AppColors.ink,
    fontFeatures: [FontFeature.tabularFigures()],
  );

  // ---------------- 예전 이름(아직 다시 그리지 않은 화면용) ----------------

  static TextStyle get headlineLg => TextStyle(
    fontSize: 32,
    fontWeight: FontWeight.w800,
    height: 40 / 32,
    color: AppColors.ink,
  );

  static TextStyle get headlineMd => TextStyle(
    fontSize: 24,
    fontWeight: FontWeight.w800,
    height: 32 / 24,
    color: AppColors.ink,
  );

  static TextStyle get headlineSm => TextStyle(
    fontSize: 20,
    fontWeight: FontWeight.w700,
    height: 28 / 20,
    color: AppColors.ink,
  );

  static TextStyle get bodyLg => TextStyle(
    fontSize: 16,
    fontWeight: FontWeight.w400,
    height: 24 / 16,
    color: AppColors.ink,
  );

  static TextStyle get bodyMd => TextStyle(
    fontSize: 14,
    fontWeight: FontWeight.w400,
    height: 20 / 14,
    color: AppColors.ink,
  );

  static TextStyle get labelSm => TextStyle(
    fontSize: 11,
    fontWeight: FontWeight.w700,
    height: 16 / 11,
    color: AppColors.sub,
  );
}

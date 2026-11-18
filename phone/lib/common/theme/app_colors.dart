import 'package:flutter/material.dart';

/// 앱 색 한 벌(밝은 테마 또는 어두운 테마). 값은 화면 시안 `docs/산출문서/safe-shift-v8.html`의 CSS 변수
/// (`:root`가 밝은 테마, `.dark`가 어두운 테마)를 그대로 옮겼다(2026-11-17).
class AppPalette {
  const AppPalette({
    required this.bg,
    required this.card,
    required this.ink,
    required this.sub,
    required this.faint,
    required this.line,
    required this.soft,
    required this.brand,
    required this.brandInk,
    required this.brandSoft,
    required this.ok,
    required this.okBg,
    required this.okInk,
    required this.warn,
    required this.warnBg,
    required this.warnInk,
    required this.sos,
    required this.sosBg,
    required this.sosInk,
    required this.hold,
    required this.holdBg,
    required this.work,
    required this.rest,
    required this.lunch,
    required this.onStrong,
    required this.shadow,
  });

  final Color bg, card, ink, sub, faint, line, soft;
  final Color brand, brandInk, brandSoft;
  final Color ok, okBg, okInk;
  final Color warn, warnBg, warnInk;
  final Color sos, sosBg, sosInk;
  final Color hold, holdBg;
  final Color work, rest, lunch;

  /// 진한 색(초록·주황·빨강 칸, 버튼) 위 글자. 밝은 테마는 흰색, 어두운 테마는 진한 색이다(시안 .dark의 진한 글자).
  final Color onStrong;
  final List<BoxShadow> shadow;

  /// 밝은 테마(시안 :root).
  static const light = AppPalette(
    bg: Color(0xFFF2F4F7),
    card: Color(0xFFFFFFFF),
    ink: Color(0xFF101828),
    sub: Color(0xFF667085),
    faint: Color(0xFF98A2B3),
    line: Color(0xFFEAECF0),
    soft: Color(0xFFF7F8FA),
    brand: Color(0xFF3B5BFD),
    brandInk: Color(0xFFFFFFFF),
    brandSoft: Color(0xFFEEF1FF),
    ok: Color(0xFF12B76A),
    okBg: Color(0xFFE9F8F0),
    okInk: Color(0xFF067647),
    warn: Color(0xFFF79009),
    warnBg: Color(0xFFFFF4E5),
    warnInk: Color(0xFFB54708),
    sos: Color(0xFFE5383B),
    sosBg: Color(0xFFFDEDED),
    sosInk: Color(0xFFB42318),
    hold: Color(0xFF98A2B3),
    holdBg: Color(0xFFF2F4F7),
    work: Color(0xFFD0D5DD),
    rest: Color(0xFF9DB0FF),
    lunch: Color(0xFFE4E7EC),
    onStrong: Color(0xFFFFFFFF),
    // --shadow: 0 1px 2px rgba(16,24,40,.04), 0 4px 16px rgba(16,24,40,.06)
    shadow: [
      BoxShadow(color: Color(0x0A101828), offset: Offset(0, 1), blurRadius: 2),
      BoxShadow(color: Color(0x0F101828), offset: Offset(0, 4), blurRadius: 16),
    ],
  );

  /// 어두운 테마(시안 .dark).
  static const dark = AppPalette(
    bg: Color(0xFF182230),
    card: Color(0xFF273448),
    ink: Color(0xFFF4F7FC),
    sub: Color(0xFFD0D9E5),
    faint: Color(0xFFAFBDD0),
    line: Color(0xFF62748E),
    soft: Color(0xFF36465E),
    brand: Color(0xFFADBCFF),
    brandInk: Color(0xFF122140),
    brandSoft: Color(0xFF35476E),
    ok: Color(0xFF51DBA5),
    okBg: Color(0xFF183F35),
    okInk: Color(0xFFB0F7DA),
    warn: Color(0xFFFFC46B),
    warnBg: Color(0xFF4A3420),
    warnInk: Color(0xFFFFDFAC),
    sos: Color(0xFFFF9999),
    sosBg: Color(0xFF522C36),
    sosInk: Color(0xFFFFD0D0),
    hold: Color(0xFFAFBDD0),
    holdBg: Color(0xFF36465E),
    work: Color(0xFF63748C),
    rest: Color(0xFF9EAEFF),
    lunch: Color(0xFF394A62),
    onStrong: Color(0xFF1E1A10),
    // --shadow: 0 1px 3px rgba(0,0,0,.2), 0 6px 20px rgba(0,0,0,.18)
    shadow: [
      BoxShadow(color: Color(0x33000000), offset: Offset(0, 1), blurRadius: 3),
      BoxShadow(color: Color(0x2E000000), offset: Offset(0, 6), blurRadius: 20),
    ],
  );
}

/// 앱 색상(2026-11-17). 폰의 밝은·어두운 모드 설정을 따라 [AppPalette.light]나 [AppPalette.dark]를 고른다.
///
/// 화면 코드가 `AppColors.ink`처럼 바로 쓰도록 값마다 정적 getter를 두었다. 지금 고른 색 한 벌은 [palette]이고,
/// 앱 맨 위(`SafeShiftApp`)가 폰 설정이 바뀌면 [use]로 바꾼 뒤 모든 화면을 다시 그린다. getter라서 `const` 위젯 안에서는 쓸 수
/// 없다(상수가 아니므로). 아래쪽 예전 Material 이름은 아직 쓰는 화면(디버그 화면 등)을 위해 남겨 둔 대응이다.
class AppColors {
  const AppColors._();

  static AppPalette _palette = AppPalette.light;

  /// 지금 쓰는 색 한 벌.
  static AppPalette get palette => _palette;

  /// 지금 어두운 테마인지.
  static bool get isDark => identical(_palette, AppPalette.dark);

  /// 색 한 벌을 바꾼다. 앱 맨 위에서만 부른다.
  static void use(AppPalette palette) => _palette = palette;

  // ---------------- 시안 v8 색 ----------------

  /// 화면 바탕(--bg).
  static Color get bg => _palette.bg;

  /// 카드·목록 바탕(--card).
  static Color get card => _palette.card;

  /// 본문 글자(--ink).
  static Color get ink => _palette.ink;

  /// 보조 글자(--sub).
  static Color get sub => _palette.sub;

  /// 흐린 글자·비활성 아이콘(--faint).
  static Color get faint => _palette.faint;

  /// 구분선·테두리(--line).
  static Color get line => _palette.line;

  /// 옅은 칸 바탕(--soft). 신호 칸, 안내 상자, 칩 바탕에 쓴다.
  static Color get soft => _palette.soft;

  /// 대표 파랑(--brand)과 그 위 글자, 옅은 파랑.
  static Color get brand => _palette.brand;
  static Color get brandInk => _palette.brandInk;
  static Color get brandSoft => _palette.brandSoft;

  /// 정상(초록): 진한 색, 옅은 바탕, 바탕 위 글자.
  static Color get ok => _palette.ok;
  static Color get okBg => _palette.okBg;
  static Color get okInk => _palette.okInk;

  /// 경고(주황).
  static Color get warn => _palette.warn;
  static Color get warnBg => _palette.warnBg;
  static Color get warnInk => _palette.warnInk;

  /// SOS(빨강). SOS만 긴급이다.
  static Color get sos => _palette.sos;
  static Color get sosBg => _palette.sosBg;
  static Color get sosInk => _palette.sosInk;

  /// 판정 보류(회색 점).
  static Color get hold => _palette.hold;
  static Color get holdBg => _palette.holdBg;

  /// 회복 리듬 바: 작업·휴식·점심 칸.
  static Color get work => _palette.work;
  static Color get rest => _palette.rest;
  static Color get lunch => _palette.lunch;

  /// 진한 색 칸·버튼 위 글자(밝은 테마 흰색, 어두운 테마 진한 색).
  static Color get onStrong => _palette.onStrong;

  /// 카드 그림자(--shadow).
  static List<BoxShadow> get shadow => _palette.shadow;

  // ---------------- 예전 이름(아직 다시 그리지 않은 화면용) ----------------

  static Color get surface => bg;
  static Color get surfaceContainerLow => soft;
  static Color get surfaceContainer => card;
  static Color get surfaceContainerHigh => soft;
  static Color get surfaceContainerHighest => line;

  static Color get onSurface => ink;
  static Color get onSurfaceVariant => sub;
  static Color get inverseSurface => ink;
  static Color get inverseOnSurface => card;

  static Color get outline => faint;
  static Color get outlineVariant => line;

  static Color get primary => brand;
  static Color get onPrimary => brandInk;
  static Color get primaryContainer => brandSoft;
  static Color get onPrimaryContainer => brand;

  static Color get secondary => warn;
  static Color get onSecondary => onStrong;
  static Color get secondaryContainer => warnBg;
  static Color get onSecondaryContainer => warnInk;

  static Color get tertiary => ok;

  static Color get error => sos;
  static Color get onError => onStrong;
  static Color get errorContainer => sosBg;
  static Color get onErrorContainer => sosInk;
}

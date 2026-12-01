import 'dart:math' as math;

import 'package:flutter/material.dart';

import '../theme/app_colors.dart';
import '../theme/app_text_styles.dart';

// 화면 시안 safe-shift-v8(docs/산출문서/safe-shift-v8.html)의 공통 부품(2026-11-17).
//
// 시안 CSS 클래스 하나에 위젯 하나를 대응시켰다. 이름 앞의 Ss는 SAFE SHIFT다. 화면은 이 부품만 조합해 그리고, 색·모서리·여백을
// 화면마다 따로 적지 않는다. 시안 클래스 이름을 각 위젯 주석에 적어 두었으니 시안을 고치면 같은 이름을 찾아 맞춘다.

/// 색의 쓰임(시안의 ok·warn·sos·mute·brand). 알약 표시, 큰 상태 카드, 아이콘 칸이 같은 값을 쓴다.
/// 색은 폰의 밝은·어두운 모드를 따라 바뀌므로 그때그때 [AppColors]에서 읽는다.
enum SsTone {
  ok,
  warn,
  sos,
  mute,
  brand;

  /// 진한 색(아이콘 칸 바탕, 버튼).
  Color get strong => switch (this) {
        ok => AppColors.ok,
        warn => AppColors.warn,
        sos => AppColors.sos,
        mute => AppColors.sub,
        brand => AppColors.brand,
      };

  /// 옅은 바탕.
  Color get bg => switch (this) {
        ok => AppColors.okBg,
        warn => AppColors.warnBg,
        sos => AppColors.sosBg,
        mute => AppColors.soft,
        brand => AppColors.brandSoft,
      };

  /// 옅은 바탕 위 글자.
  Color get ink => switch (this) {
        ok => AppColors.okInk,
        warn => AppColors.warnInk,
        sos => AppColors.sosInk,
        mute => AppColors.sub,
        brand => AppColors.brand,
      };
}

/// 화면 좌우 여백(.pad: 20px).
const double ssPad = 20;

/// 화면 머리(.hdr). 뒤로 가기가 있으면 '뒤로' 줄 아래에 큰 제목을 따로 둔다. [right]는 오른쪽 끝 위젯이다.
class SsHeader extends StatelessWidget {
  const SsHeader({super.key, required this.title, this.back = false, this.onBack, this.right});

  final String title;

  /// 뒤로 가기 줄을 보일지. 누르면 [onBack]이나 화면 닫기.
  final bool back;
  final VoidCallback? onBack;
  final Widget? right;

  @override
  Widget build(BuildContext context) {
    if (!back) {
      return Padding(
        padding: const EdgeInsets.fromLTRB(ssPad, 6, ssPad, 10),
        child: SizedBox(
          height: 36,
          child: Row(
            children: [
              Expanded(child: Text(title, style: AppTextStyles.title, overflow: TextOverflow.ellipsis)),
              ?right,
            ],
          ),
        ),
      );
    }
    return Padding(
      padding: const EdgeInsets.fromLTRB(ssPad - 8, 4, ssPad, 8),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              // .back: 화살표 + '뒤로'(16px 600).
              InkWell(
                borderRadius: BorderRadius.circular(10),
                onTap: onBack ?? () => Navigator.of(context).maybePop(),
                child: Padding(
                  padding: EdgeInsets.symmetric(horizontal: 4, vertical: 8),
                  child: Row(
                    mainAxisSize: MainAxisSize.min,
                    children: [
                      Icon(Icons.chevron_left, size: 26, color: AppColors.ink),
                      Text('뒤로', style: TextStyle(fontSize: 16, fontWeight: FontWeight.w600, color: AppColors.ink)),
                    ],
                  ),
                ),
              ),
              const Spacer(),
              ?right,
            ],
          ),
          Padding(
            padding: const EdgeInsets.only(left: 8, top: 2),
            child: Text(title, style: AppTextStyles.title.copyWith(fontSize: 24)),
          ),
        ],
      ),
    );
  }
}

/// 시안 화면 한 장: 바탕색, 머리, 스크롤되는 내용, 아래 고정 영역. 탭 안에서도 쓰고 새 화면(Scaffold)으로도 쓴다.
class SsPage extends StatelessWidget {
  const SsPage({super.key, this.header, required this.children, this.bottom, this.scaffold = false, this.padding});

  final Widget? header;
  final List<Widget> children;

  /// 스크롤 밖 아래에 고정할 위젯(예: SOS 버튼 줄).
  final Widget? bottom;

  /// 새 화면으로 열 때 참. Scaffold와 위쪽 안전 여백을 붙인다.
  final bool scaffold;

  final EdgeInsets? padding;

  @override
  Widget build(BuildContext context) {
    final body = Column(
      children: [
        ?header,
        Expanded(
          child: ListView(
            padding: padding ?? const EdgeInsets.fromLTRB(ssPad, 8, ssPad, 24),
            children: children,
          ),
        ),
        ?bottom,
      ],
    );
    if (!scaffold) return body;
    return Scaffold(backgroundColor: AppColors.bg, body: SafeArea(child: body));
  }
}

/// 카드(.card). 흰 바탕, 모서리 22, 그림자. [flat]이면 그림자 대신 테두리(.card.flat).
class SsCard extends StatelessWidget {
  const SsCard({super.key, required this.child, this.flat = false, this.onTap, this.padding, this.margin});

  final Widget child;
  final bool flat;
  final VoidCallback? onTap;
  final EdgeInsets? padding;
  final EdgeInsets? margin;

  @override
  Widget build(BuildContext context) {
    final radius = BorderRadius.circular(22);
    return Container(
      margin: margin ?? const EdgeInsets.only(bottom: 12),
      decoration: BoxDecoration(
        color: AppColors.card,
        borderRadius: radius,
        boxShadow: flat ? null : AppColors.shadow,
        border: flat ? Border.all(color: AppColors.line) : null,
      ),
      child: Material(
        color: Colors.transparent,
        borderRadius: radius,
        child: InkWell(
          borderRadius: radius,
          onTap: onTap,
          child: Padding(padding: padding ?? const EdgeInsets.all(20), child: child),
        ),
      ),
    );
  }
}

/// 카드 제목 줄(.ttl). 왼쪽 제목, 오른쪽 [trailing].
class SsCardTitle extends StatelessWidget {
  const SsCardTitle(this.title, {super.key, this.icon, this.trailing});

  final String title;
  final IconData? icon;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    return Row(
      children: [
        if (icon != null) ...[Icon(icon, size: 16, color: AppColors.ink), const SizedBox(width: 6)],
        Expanded(child: Text(title, style: AppTextStyles.cardTitle)),
        ?trailing,
      ],
    );
  }
}

/// 목록 상자(.list). 줄 사이에 구분선을 넣는다.
class SsList extends StatelessWidget {
  const SsList({super.key, required this.children});

  final List<Widget> children;

  @override
  Widget build(BuildContext context) {
    return Container(
      margin: const EdgeInsets.only(bottom: 12),
      decoration: BoxDecoration(color: AppColors.card, borderRadius: BorderRadius.circular(22), boxShadow: AppColors.shadow),
      clipBehavior: Clip.antiAlias,
      child: Material(
        color: AppColors.card,
        child: Column(
          children: [
            for (final (i, child) in children.indexed) ...[
              if (i > 0) Divider(height: 1, thickness: 1, color: AppColors.line),
              child,
            ],
          ],
        ),
      ),
    );
  }
}

/// 목록 한 줄(.li). 왼쪽 [leading], 제목·부제, 오른쪽 [trailing]. [chevron]이면 오른쪽 화살표를 붙인다.
class SsListItem extends StatelessWidget {
  const SsListItem({
    super.key,
    required this.title,
    this.subtitle,
    this.leading,
    this.trailing,
    this.onTap,
    this.chevron = false,
    this.titleStyle,
    this.titleMaxLines = 1,
  });

  final String title;

  /// 제목 최대 줄 수. 기본은 한 줄이고 넘치면 끝을 줄인다. 잘리면 누구인지 알 수 없는 줄(관리자 근무 기록)은 2를 준다.
  final int titleMaxLines;
  final String? subtitle;
  final Widget? leading;
  final Widget? trailing;
  final VoidCallback? onTap;
  final bool chevron;
  final TextStyle? titleStyle;

  @override
  Widget build(BuildContext context) {
    return InkWell(
      onTap: onTap,
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 16),
        child: Row(
          children: [
            if (leading != null) ...[leading!, SizedBox(width: 12)],
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(title, style: titleStyle ?? AppTextStyles.listTitle, maxLines: titleMaxLines, overflow: TextOverflow.ellipsis),
                  if (subtitle != null && subtitle!.isNotEmpty)
                    Padding(
                      padding: EdgeInsets.only(top: 3),
                      child: Text(subtitle!, style: AppTextStyles.listSub, maxLines: 2, overflow: TextOverflow.ellipsis),
                    ),
                ],
              ),
            ),
            if (trailing != null) ...[SizedBox(width: 10), trailing!],
            if (chevron) Padding(padding: EdgeInsets.only(left: 6), child: Icon(Icons.chevron_right, size: 18, color: AppColors.sub)),
          ],
        ),
      ),
    );
  }
}

/// 아이콘·글자 칸(.av). 40×40, 모서리 14.
class SsAvatar extends StatelessWidget {
  const SsAvatar({super.key, this.icon, this.text, this.tone = SsTone.mute, this.size = 40});

  final IconData? icon;
  final String? text;
  final SsTone tone;
  final double size;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: size,
      height: size,
      decoration: BoxDecoration(color: tone.bg, borderRadius: BorderRadius.circular(size * 0.35)),
      alignment: Alignment.center,
      child: icon != null
          ? Icon(icon, size: size * 0.42, color: tone.ink)
          : Text(text ?? '', style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, color: tone.ink)),
    );
  }
}

/// 알약 표시(.pill). 작은 둥근 상태 글자.
class SsPill extends StatelessWidget {
  const SsPill(this.text, {super.key, this.tone = SsTone.mute, this.small = false});

  final String text;
  final SsTone tone;

  /// 목록 오른쪽처럼 좁은 곳(11px).
  final bool small;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: EdgeInsets.symmetric(horizontal: small ? 8 : 10, vertical: 4),
      decoration: BoxDecoration(color: tone.bg, borderRadius: BorderRadius.circular(999)),
      child: Text(
        text,
        style: TextStyle(fontSize: small ? 11 : 12.5, fontWeight: FontWeight.w700, color: tone.ink),
        maxLines: 1,
      ),
    );
  }
}

/// 버튼 모양(.btn, .btn.ghost, .btn.line, .btn.warn, .btn.sos, .btn.withdraw).
enum SsButtonKind { primary, ghost, line, warn, sos, withdraw }

/// 버튼(.btn). 기본은 가로 전체, 높이 58. [small]이면 높이 44, 내용 너비(.btn.sm).
class SsButton extends StatelessWidget {
  const SsButton(
    this.label, {
    super.key,
    required this.onPressed,
    this.kind = SsButtonKind.primary,
    this.icon,
    this.small = false,
    this.busy = false,
  });

  final String label;
  final VoidCallback? onPressed;
  final SsButtonKind kind;
  final IconData? icon;
  final bool small;

  /// 처리 중이면 글자 대신 작은 돌림표를 보이고 누를 수 없다.
  final bool busy;

  @override
  Widget build(BuildContext context) {
    final (Color bg, Color fg, BorderSide? side) = switch (kind) {
      SsButtonKind.primary => (AppColors.brand, AppColors.brandInk, null),
      SsButtonKind.ghost => (AppColors.soft, AppColors.ink, null),
      SsButtonKind.line => (Colors.transparent, AppColors.ink, BorderSide(color: AppColors.line, width: 1.5)),
      SsButtonKind.warn => (AppColors.warn, AppColors.onStrong, null),
      SsButtonKind.sos => (AppColors.sos, AppColors.onStrong, null),
      SsButtonKind.withdraw => (AppColors.sosBg, AppColors.sosInk, BorderSide(color: AppColors.sosInk, width: 1.5)),
    };
    final enabled = onPressed != null && !busy;
    final button = TextButton(
      onPressed: enabled ? onPressed : null,
      style: TextButton.styleFrom(
        backgroundColor: bg,
        foregroundColor: fg,
        disabledForegroundColor: fg,
        side: side,
        minimumSize: Size(small ? 0 : double.infinity, small ? 44 : 58),
        padding: EdgeInsets.symmetric(horizontal: small ? 16 : 18),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(small ? 12 : 16)),
        textStyle: TextStyle(fontSize: small ? 15 : 17, fontWeight: FontWeight.w700),
      ),
      child: busy
          ? SizedBox(width: 20, height: 20, child: CircularProgressIndicator(strokeWidth: 2.4, color: fg))
          : Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                if (icon != null) ...[Icon(icon, size: small ? 16 : 20), SizedBox(width: 8)],
                Flexible(child: Text(label, textAlign: TextAlign.center)),
              ],
            ),
    );
    // 시안은 누를 수 없는 버튼을 40% 흐리게 보인다(.btn[disabled]).
    return Opacity(opacity: enabled || busy ? 1 : 0.4, child: button);
  }
}

/// 큰 상태 카드(.hero). 작업자 홈의 '정상이에요', 알림 상세 머리 등. [tone]이 mute면 흰 카드다.
class SsHero extends StatelessWidget {
  const SsHero({super.key, required this.tone, required this.icon, required this.title, this.subtitle, this.badge, this.onTap});

  final SsTone tone;
  final IconData icon;
  final String title;
  final String? subtitle;

  /// 오른쪽 위 알약(.hero .phase).
  final Widget? badge;
  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) {
    final mute = tone == SsTone.mute;
    final radius = BorderRadius.circular(26);
    return Container(
      margin: EdgeInsets.only(bottom: 12),
      decoration: BoxDecoration(
        color: mute ? AppColors.card : tone.bg,
        borderRadius: radius,
        boxShadow: mute ? AppColors.shadow : null,
      ),
      child: Material(
        color: Colors.transparent,
        borderRadius: radius,
        child: InkWell(
          borderRadius: radius,
          onTap: onTap,
          child: Padding(
            padding: EdgeInsets.all(22),
            child: Stack(
              children: [
                Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Container(
                      width: 48,
                      height: 48,
                      decoration: BoxDecoration(
                        color: mute ? AppColors.soft : tone.strong,
                        borderRadius: BorderRadius.circular(16),
                      ),
                      child: Icon(icon, color: mute ? AppColors.sub : AppColors.onStrong),
                    ),
                    SizedBox(height: 14),
                    Text(
                      title,
                      style: TextStyle(
                        fontSize: 28,
                        fontWeight: FontWeight.w800,
                        letterSpacing: -0.84,
                        height: 1.25,
                        color: mute ? AppColors.ink : tone.ink,
                      ),
                    ),
                    if (subtitle != null && subtitle!.isNotEmpty)
                      Padding(
                        padding: EdgeInsets.only(top: 6),
                        child: Text(subtitle!, style: TextStyle(fontSize: 14, fontWeight: FontWeight.w500, color: AppColors.sub)),
                      ),
                  ],
                ),
                if (badge != null) Positioned(top: 0, right: 0, child: badge!),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// 안내 상자(.info). 옅은 회색 바탕, 왼쪽 작은 아이콘.
class SsInfo extends StatelessWidget {
  const SsInfo({super.key, required this.icon, required this.child, this.tone});

  final IconData icon;

  /// 글이면 [Text]나 [Text.rich]를 넣는다. 버튼을 함께 둘 때도 쓴다.
  final Widget child;

  /// null이면 회색 안내, brand면 파란 안내(관리자 작업자 상세의 '생체 수치는 작업자 폰에만').
  final SsTone? tone;

  @override
  Widget build(BuildContext context) {
    final bg = tone == null ? AppColors.soft : tone!.bg;
    final fg = tone == null ? AppColors.sub : tone!.ink;
    return Container(
      margin: EdgeInsets.only(bottom: 12),
      padding: EdgeInsets.symmetric(horizontal: 16, vertical: 14),
      decoration: BoxDecoration(color: bg, borderRadius: BorderRadius.circular(16)),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Padding(padding: EdgeInsets.only(top: 1), child: Icon(icon, size: 16, color: tone == null ? AppColors.faint : fg)),
          SizedBox(width: 10),
          Expanded(
            child: DefaultTextStyle.merge(style: TextStyle(fontSize: 13, height: 1.55, color: fg), child: child),
          ),
        ],
      ),
    );
  }
}

/// 경고 상자(.err). 주황 바탕, 굵은 글자. 다시 동의·등록 안 된 워치·서버 연결 실패 등.
class SsAlertBox extends StatelessWidget {
  const SsAlertBox({super.key, required this.icon, required this.child});

  final IconData icon;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    return Container(
      margin: EdgeInsets.only(bottom: 12),
      padding: EdgeInsets.symmetric(horizontal: 16, vertical: 14),
      decoration: BoxDecoration(color: AppColors.warnBg, borderRadius: BorderRadius.circular(16)),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Icon(icon, size: 16, color: AppColors.warnInk),
          SizedBox(width: 10),
          Expanded(
            child: DefaultTextStyle.merge(
              style: TextStyle(fontSize: 13.5, height: 1.5, fontWeight: FontWeight.w600, color: AppColors.warnInk),
              child: child,
            ),
          ),
        ],
      ),
    );
  }
}

/// 이름-값 한 줄(.kv). 카드 안에 여러 줄을 두면 줄 사이에 선을 긋는다([SsKvList]).
class SsKv extends StatelessWidget {
  const SsKv(this.label, this.value, {super.key, this.valueColor, this.valueWidget});

  final String label;
  final String value;
  final Color? valueColor;

  /// 값 자리에 글자 대신 둘 위젯(알약 등).
  final Widget? valueWidget;

  @override
  Widget build(BuildContext context) {
    // 값 자리는 "55%와 (전체 폭 − 이름 한 줄 폭 − 사이 12) 중 큰 쪽"까지 쓰고, 이름은 남은 폭에서 줄을 바꾼다.
    // - 이름을 한 줄로 다 그리면 화면 크기를 키운 폰(좁은 폭)에서 값이 한 글자씩 세로로 꺾였다(2026-12-01 SM-A908N, '내 데이터는 어디에 있나요?').
    // - 값을 무조건 55%로 막으면 이름이 짧은 줄에서도 값이 줄을 바꿨다('근무 구역'의 'A동 상차'가 두 줄, 2026-12-01 21ae3e2 APK).
    final labelStyle = TextStyle(fontSize: 14.5, color: AppColors.sub);
    final labelPainter = TextPainter(
      text: TextSpan(text: label, style: DefaultTextStyle.of(context).style.merge(labelStyle)),
      textDirection: Directionality.of(context),
      textScaler: MediaQuery.textScalerOf(context),
      maxLines: 1,
    )..layout();
    // 소수점 아래를 올린다. 잰 폭이 실제 그릴 때보다 조금 작으면 이름이 경계에서 꺾일 수 있다(PR #220 리뷰).
    final labelWidth = labelPainter.width.ceilToDouble();
    labelPainter.dispose();
    return Padding(
      padding: EdgeInsets.symmetric(vertical: 13),
      child: LayoutBuilder(
        builder: (context, box) {
          final valueMax = math.max(box.maxWidth * 0.55, box.maxWidth - labelWidth - 12);
          return Row(
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Expanded(child: Text(label, style: labelStyle)),
              if (valueWidget != null || value.isNotEmpty) ...[
                SizedBox(width: 12),
                ConstrainedBox(
                  constraints: BoxConstraints(maxWidth: valueMax),
                  child: valueWidget ??
                      Text(
                        value,
                        textAlign: TextAlign.right,
                        style: TextStyle(fontSize: 14.5, fontWeight: FontWeight.w600, color: valueColor ?? AppColors.ink),
                      ),
                ),
              ],
            ],
          );
        },
      ),
    );
  }
}

/// [SsKv] 여러 줄. 줄 사이에 선을 긋는다.
class SsKvList extends StatelessWidget {
  const SsKvList(this.rows, {super.key});

  final List<Widget> rows;

  @override
  Widget build(BuildContext context) {
    return Column(
      children: [
        for (final (i, row) in rows.indexed) ...[
          if (i > 0) Divider(height: 1, color: AppColors.line),
          row,
        ],
      ],
    );
  }
}

/// 가로로 미는 칩 줄(.chips/.chip). 고른 칩은 진한 바탕이다.
class SsChips<T> extends StatelessWidget {
  const SsChips({super.key, required this.items, required this.selected, required this.onSelect, this.label});

  final List<T> items;
  final T selected;
  final ValueChanged<T> onSelect;

  /// 칩 글자. 없으면 toString.
  final String Function(T item)? label;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: EdgeInsets.only(bottom: 12),
      child: SingleChildScrollView(
        scrollDirection: Axis.horizontal,
        child: Row(
          children: [
            for (final item in items)
              Padding(
                padding: EdgeInsets.only(right: 8),
                child: SsChip(
                  label: label?.call(item) ?? item.toString(),
                  on: item == selected,
                  onTap: () => onSelect(item),
                ),
              ),
          ],
        ),
      ),
    );
  }
}

/// 칩 하나(.chip).
class SsChip extends StatelessWidget {
  const SsChip({super.key, required this.label, required this.on, required this.onTap});

  final String label;
  final bool on;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return Material(
      color: on ? AppColors.ink : AppColors.soft,
      borderRadius: BorderRadius.circular(999),
      child: InkWell(
        borderRadius: BorderRadius.circular(999),
        onTap: onTap,
        child: Padding(
          padding: EdgeInsets.symmetric(horizontal: 14, vertical: 8),
          child: Text(
            label,
            style: TextStyle(fontSize: 14, fontWeight: FontWeight.w600, color: on ? AppColors.card : AppColors.sub),
          ),
        ),
      ),
    );
  }
}

/// 두 칸 나누기(.seg). 관리자 근무 기록의 '근무 이력 / 알림 처리 이력'.
class SsSegmented<T> extends StatelessWidget {
  const SsSegmented({super.key, required this.items, required this.selected, required this.onSelect, required this.label});

  final List<T> items;
  final T selected;
  final ValueChanged<T> onSelect;
  final String Function(T item) label;

  @override
  Widget build(BuildContext context) {
    return Container(
      margin: EdgeInsets.only(bottom: 12),
      padding: EdgeInsets.all(4),
      decoration: BoxDecoration(color: AppColors.soft, borderRadius: BorderRadius.circular(12)),
      child: Row(
        children: [
          for (final item in items)
            Expanded(
              child: GestureDetector(
                onTap: () => onSelect(item),
                child: Container(
                  padding: EdgeInsets.symmetric(vertical: 9),
                  decoration: BoxDecoration(
                    color: item == selected ? AppColors.card : Colors.transparent,
                    borderRadius: BorderRadius.circular(9),
                    boxShadow: item == selected ? AppColors.shadow : null,
                  ),
                  alignment: Alignment.center,
                  child: Text(
                    label(item),
                    style: TextStyle(
                      fontSize: 14,
                      fontWeight: FontWeight.w600,
                      color: item == selected ? AppColors.ink : AppColors.sub,
                    ),
                  ),
                ),
              ),
            ),
        ],
      ),
    );
  }
}

/// 단락 머리(.sec). 오른쪽에 [trailing](예: '전체 보기')을 둘 수 있다.
class SsSection extends StatelessWidget {
  const SsSection(this.text, {super.key, this.trailing});

  final String text;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: EdgeInsets.fromLTRB(4, 18, 4, 8),
      child: Row(
        children: [
          Expanded(child: Text(text, style: AppTextStyles.section)),
          ?trailing,
        ],
      ),
    );
  }
}

/// 빈 목록 안내(.empty). 목록 상자 안에 넣는다.
class SsEmpty extends StatelessWidget {
  const SsEmpty({super.key, required this.icon, required this.text, this.compact = false});

  final IconData icon;
  final String text;
  final bool compact;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: EdgeInsets.symmetric(horizontal: 20, vertical: compact ? 28 : 44),
      child: Column(
        children: [
          if (!compact) ...[Icon(icon, size: 36, color: AppColors.faint), SizedBox(height: 10)],
          Text(text, textAlign: TextAlign.center, style: TextStyle(fontSize: 14, color: AppColors.sub)),
        ],
      ),
    );
  }
}

/// 둥근 진행 고리(시안 ring()). [value]는 0~1이고 가운데에 [child]를 둔다. 10초 취소, 숨 고르기, 기준선 학습에 쓴다.
class SsRing extends StatelessWidget {
  const SsRing({
    super.key,
    required this.value,
    required this.size,
    required this.stroke,
    required this.color,
    required this.track,
    this.child,
  });

  final double value;
  final double size;
  final double stroke;
  final Color color;
  final Color track;
  final Widget? child;

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      width: size,
      height: size,
      child: CustomPaint(
        painter: _RingPainter(value.clamp(0, 1).toDouble(), stroke, color, track),
        child: Center(child: child),
      ),
    );
  }
}

/// [SsRing]을 그린다. 12시 방향에서 시계 방향으로 채운다.
class _RingPainter extends CustomPainter {
  const _RingPainter(this.value, this.stroke, this.color, this.track);

  final double value;
  final double stroke;
  final Color color;
  final Color track;

  @override
  void paint(Canvas canvas, Size size) {
    final rect = Offset.zero & size;
    final arc = rect.deflate(stroke / 2);
    final paint = Paint()
      ..style = PaintingStyle.stroke
      ..strokeWidth = stroke
      ..strokeCap = StrokeCap.round;
    canvas.drawArc(arc, 0, math.pi * 2, false, paint..color = track);
    if (value > 0) canvas.drawArc(arc, -math.pi / 2, math.pi * 2 * value, false, paint..color = color);
  }

  @override
  bool shouldRepaint(_RingPainter old) =>
      old.value != value || old.color != color || old.track != track || old.stroke != stroke;
}

/// 단계 막대(.steps). 지나온 단계까지 파랗게 칠한다. SOS 진행, 알림 처리 단계, 기준선 학습에 쓴다.
class SsSteps extends StatelessWidget {
  const SsSteps({super.key, required this.labels, required this.reached, this.color});

  final List<String> labels;

  /// 지나온 마지막 단계 번호(0부터). -1이면 아무것도 칠하지 않는다.
  final int reached;

  /// 칠할 색. 없으면 대표 파랑(AppColors.brand)이다(색이 모드를 따라 바뀌어 기본값을 상수로 둘 수 없음).
  final Color? color;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.only(top: 12, bottom: 4),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          for (final (i, label) in labels.indexed) ...[
            if (i > 0) const SizedBox(width: 6),
            Expanded(
              child: Column(
                children: [
                  Container(
                    height: 6,
                    decoration: BoxDecoration(
                      color: i <= reached ? (color ?? AppColors.brand) : AppColors.soft,
                      borderRadius: BorderRadius.circular(3),
                    ),
                  ),
                  const SizedBox(height: 8),
                  Text(
                    label,
                    textAlign: TextAlign.center,
                    style: TextStyle(
                      fontSize: 12,
                      fontWeight: FontWeight.w700,
                      color: i <= reached ? AppColors.ink : AppColors.faint,
                    ),
                  ),
                ],
              ),
            ),
          ],
        ],
      ),
    );
  }
}

/// −/+ 조절기(.stepper). 관리자 근무 시간표의 작업·휴식 시간.
class SsStepper extends StatelessWidget {
  const SsStepper({super.key, required this.value, required this.onMinus, required this.onPlus});

  final String value;
  final VoidCallback? onMinus;
  final VoidCallback? onPlus;

  @override
  Widget build(BuildContext context) {
    Widget button(String text, VoidCallback? onTap) => Opacity(
          opacity: onTap == null ? 0.4 : 1,
          child: Material(
            color: AppColors.card,
            borderRadius: BorderRadius.circular(14),
            elevation: 0,
            child: InkWell(
              borderRadius: BorderRadius.circular(14),
              onTap: onTap,
              child: Container(
                width: 52,
                height: 52,
                decoration: BoxDecoration(borderRadius: BorderRadius.circular(14), boxShadow: AppColors.shadow),
                alignment: Alignment.center,
                child: Text(text, style: TextStyle(fontSize: 26, fontWeight: FontWeight.w600, color: AppColors.ink)),
              ),
            ),
          ),
        );
    return Container(
      padding: const EdgeInsets.all(8),
      decoration: BoxDecoration(color: AppColors.soft, borderRadius: BorderRadius.circular(18)),
      child: Row(
        children: [
          button('−', onMinus),
          Expanded(
            child: Text(
              value,
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 26, fontWeight: FontWeight.w800, color: AppColors.ink),
            ),
          ),
          button('+', onPlus),
        ],
      ),
    );
  }
}

/// 큰 선택 칸(.block). 근무 시작 설문의 보기.
class SsBlock extends StatelessWidget {
  const SsBlock({super.key, required this.label, required this.on, required this.onTap});

  final String label;
  final bool on;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return Material(
      color: on ? AppColors.brandSoft : AppColors.card,
      borderRadius: BorderRadius.circular(18),
      child: InkWell(
        borderRadius: BorderRadius.circular(18),
        onTap: onTap,
        child: Container(
          constraints: const BoxConstraints(minHeight: 68),
          padding: const EdgeInsets.all(10),
          decoration: BoxDecoration(
            borderRadius: BorderRadius.circular(18),
            border: Border.all(color: on ? AppColors.brand : AppColors.line, width: 2),
          ),
          alignment: Alignment.center,
          child: Text(
            label,
            textAlign: TextAlign.center,
            style: TextStyle(fontSize: 17, fontWeight: FontWeight.w700, color: on ? AppColors.brand : AppColors.ink),
          ),
        ),
      ),
    );
  }
}

/// 둥근 단추 선택(.opt). 바닥 시트의 처리 결과, 담당 구역, CSV 날짜.
class SsOption extends StatelessWidget {
  const SsOption({super.key, required this.label, required this.on, required this.onTap});

  final String label;
  final bool on;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 8),
      child: Material(
        color: on ? AppColors.brandSoft : Colors.transparent,
        borderRadius: BorderRadius.circular(16),
        child: InkWell(
          borderRadius: BorderRadius.circular(16),
          onTap: onTap,
          child: Container(
            padding: const EdgeInsets.all(16),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(16),
              border: Border.all(color: on ? AppColors.brand : AppColors.line, width: 1.5),
            ),
            child: Row(
              children: [
                Container(
                  width: 22,
                  height: 22,
                  decoration: BoxDecoration(
                    shape: BoxShape.circle,
                    color: on ? AppColors.brand : Colors.transparent,
                    border: Border.all(color: on ? AppColors.brand : AppColors.line, width: 2),
                  ),
                  alignment: Alignment.center,
                  child: on
                      ? Container(width: 8, height: 8, decoration: BoxDecoration(color: AppColors.brandInk, shape: BoxShape.circle))
                      : null,
                ),
                const SizedBox(width: 12),
                Expanded(
                  child: Text(label, style: TextStyle(fontSize: 15.5, fontWeight: FontWeight.w600, color: AppColors.ink)),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// 네모 체크 선택(.check). 동의 항목. [extra]는 아래 줄(전문 보기 등)이다.
class SsCheck extends StatelessWidget {
  const SsCheck({super.key, required this.label, required this.on, required this.onTap, this.extra});

  final String label;
  final bool on;
  final VoidCallback onTap;
  final Widget? extra;

  @override
  Widget build(BuildContext context) {
    return Container(
      margin: const EdgeInsets.only(bottom: 10),
      decoration: BoxDecoration(
        color: on ? AppColors.brandSoft : Colors.transparent,
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: on ? AppColors.brand : AppColors.line, width: 1.5),
      ),
      child: Material(
        color: Colors.transparent,
        child: InkWell(
          borderRadius: BorderRadius.circular(16),
          onTap: onTap,
          child: Padding(
            padding: const EdgeInsets.all(16),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Row(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Container(
                      width: 24,
                      height: 24,
                      decoration: BoxDecoration(
                        color: on ? AppColors.brand : Colors.transparent,
                        borderRadius: BorderRadius.circular(8),
                        border: Border.all(color: on ? AppColors.brand : AppColors.line, width: 2),
                      ),
                      child: on ? Icon(Icons.check, size: 16, color: AppColors.brandInk) : null,
                    ),
                    const SizedBox(width: 12),
                    Expanded(
                      child: Text(
                        label,
                        style: TextStyle(fontSize: 15, fontWeight: FontWeight.w700, height: 1.45, color: AppColors.ink),
                      ),
                    ),
                  ],
                ),
                if (extra != null) Padding(padding: const EdgeInsets.only(left: 36, top: 6), child: extra),
              ],
            ),
          ),
        ),
      ),
    );
  }
}

/// 비밀번호 규칙 한 줄(.rule). 맞으면 초록.
class SsRule extends StatelessWidget {
  const SsRule(this.text, {super.key, required this.ok});

  final String text;
  final bool ok;

  @override
  Widget build(BuildContext context) {
    final color = ok ? AppColors.okInk : AppColors.faint;
    return Padding(
      padding: const EdgeInsets.symmetric(vertical: 6),
      child: Row(
        children: [
          Icon(Icons.check, size: 16, color: color),
          const SizedBox(width: 8),
          Text(text, style: TextStyle(fontSize: 14, fontWeight: FontWeight.w500, color: color)),
        ],
      ),
    );
  }
}

/// 숫자 칸(.stat). 관리자 현황의 근무 전·작업 중·휴식 중·종료.
class SsStat extends StatelessWidget {
  const SsStat({super.key, required this.value, required this.label, this.onTap});

  final String value;
  final String label;
  final VoidCallback? onTap;

  @override
  Widget build(BuildContext context) {
    return Material(
      color: AppColors.soft,
      borderRadius: BorderRadius.circular(14),
      child: InkWell(
        borderRadius: BorderRadius.circular(14),
        onTap: onTap,
        child: Padding(
          padding: const EdgeInsets.symmetric(vertical: 12, horizontal: 8),
          child: Column(
            children: [
              Text(value, style: TextStyle(fontSize: 22, fontWeight: FontWeight.w800, color: AppColors.ink)),
              const SizedBox(height: 2),
              Text(label, style: TextStyle(fontSize: 12, fontWeight: FontWeight.w600, color: AppColors.sub)),
            ],
          ),
        ),
      ),
    );
  }
}

/// 바닥 시트(.sheet)를 연다. 제목(.sheet h4)과 내용을 받는다. 키보드가 올라오면 내용도 올라간다.
Future<T?> showSsSheet<T>(BuildContext context, {String? title, required WidgetBuilder builder}) {
  return showModalBottomSheet<T>(
    context: context,
    isScrollControlled: true,
    useSafeArea: true,
    builder: (sheetContext) => Padding(
      padding: EdgeInsets.only(bottom: MediaQuery.viewInsetsOf(sheetContext).bottom),
      child: SingleChildScrollView(
        // 맨 아래 버튼이 시스템 내비게이션 바(홈 버튼 줄)와 겹치지 않게 그 높이만큼 더 띄운다(2026-11-17 실기기).
        padding: EdgeInsets.fromLTRB(ssPad, 0, ssPad, 28 + MediaQuery.viewPaddingOf(sheetContext).bottom),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          mainAxisSize: MainAxisSize.min,
          children: [
            if (title != null)
              Padding(
                padding: const EdgeInsets.only(bottom: 8),
                child: Text(
                  title,
                  style: TextStyle(fontSize: 20, fontWeight: FontWeight.w800, letterSpacing: -0.4, color: AppColors.ink),
                ),
              ),
            builder(sheetContext),
          ],
        ),
      ),
    ),
  );
}

/// 예·아니오 바닥 시트(시안 근무 종료·SOS 취소 확인). 확인을 누르면 참.
Future<bool> confirmSsSheet(
  BuildContext context, {
  required String title,
  required String message,
  required String confirm,
  String cancel = '취소',
  SsButtonKind confirmKind = SsButtonKind.primary,
}) async {
  final answer = await showSsSheet<bool>(
    context,
    title: title,
    builder: (sheet) => Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Text(message, style: AppTextStyles.caption),
        const SizedBox(height: 20),
        Row(
          children: [
            Expanded(child: SsButton(cancel, kind: SsButtonKind.ghost, onPressed: () => Navigator.of(sheet).pop(false))),
            const SizedBox(width: 8),
            Expanded(child: SsButton(confirm, kind: confirmKind, onPressed: () => Navigator.of(sheet).pop(true))),
          ],
        ),
      ],
    ),
  );
  return answer == true;
}

/// 시안 알림(.toast)처럼 아래에 잠깐 띄운다.
void ssToast(BuildContext context, String message) {
  ScaffoldMessenger.of(context)
    ..hideCurrentSnackBar()
    ..showSnackBar(SnackBar(content: Text(message)));
}

/// 화면 아래 탭 줄(.tabbar). 흰 바탕, 위 테두리, 고른 탭은 진한 글자. [badges]는 탭 번호별 빨간 숫자다.
class SsTabBar extends StatelessWidget {
  const SsTabBar({super.key, required this.items, required this.index, required this.onSelect, this.badges = const {}});

  /// (이름, 아이콘) 목록.
  final List<(String, IconData)> items;
  final int index;
  final ValueChanged<int> onSelect;
  final Map<int, int> badges;

  @override
  Widget build(BuildContext context) {
    return Container(
      decoration: BoxDecoration(
        color: AppColors.card,
        border: Border(top: BorderSide(color: AppColors.line)),
      ),
      child: SafeArea(
        top: false,
        child: SizedBox(
          height: 64,
          child: Row(
            children: [
              for (final (i, (label, icon)) in items.indexed)
                Expanded(
                  child: InkWell(
                    onTap: () => onSelect(i),
                    child: Stack(
                      alignment: Alignment.center,
                      children: [
                        Column(
                          mainAxisAlignment: MainAxisAlignment.center,
                          children: [
                            Icon(icon, size: 22, color: i == index ? AppColors.ink : AppColors.faint),
                            const SizedBox(height: 4),
                            Text(
                              label,
                              style: TextStyle(
                                fontSize: 11.5,
                                fontWeight: FontWeight.w600,
                                color: i == index ? AppColors.ink : AppColors.faint,
                              ),
                            ),
                          ],
                        ),
                        if ((badges[i] ?? 0) > 0)
                          Positioned(
                            top: 8,
                            left: 0,
                            right: 0,
                            child: Center(
                              child: Transform.translate(
                                offset: const Offset(14, 0),
                                child: Container(
                                  constraints: const BoxConstraints(minWidth: 16),
                                  padding: const EdgeInsets.symmetric(horizontal: 5, vertical: 1),
                                  decoration: BoxDecoration(color: AppColors.sos, borderRadius: BorderRadius.circular(999)),
                                  child: Text(
                                    '${badges[i]}',
                                    textAlign: TextAlign.center,
                                    style: TextStyle(fontSize: 10, fontWeight: FontWeight.w700, color: AppColors.onStrong),
                                  ),
                                ),
                              ),
                            ),
                          ),
                      ],
                    ),
                  ),
                ),
            ],
          ),
        ),
      ),
    );
  }
}

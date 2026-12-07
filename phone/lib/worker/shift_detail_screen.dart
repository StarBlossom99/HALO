import 'package:flutter/material.dart';

import '../common/theme/app_colors.dart';
import '../common/ui/ss.dart';
import '../common/watch/watch_link.dart';

// '내 기록' 지난 근무(2026-12-01): 근무 한 번의 근무 시작 체크인과 휴식별 회복 판정을 보여 준다. 기록 탭의 근무 줄과 이 화면이
// 같은 글자·색을 쓰도록 판정 → 화면 글자 규칙을 여기 모은다. 값은 모두 이 폰 DB에만 있고 관리자는 보지 않는다.

/// 휴식 하나를 작업자에게 보여 줄 갈래.
enum RestKind {
  /// 분석기 '정상'.
  ok,

  /// 분석기 '후보'(평소보다 회복이 느림).
  slow,

  /// 보류·부하 미달·휴식 미확인·기준값 없음: 판정할 수 없었던 휴식.
  notJudged,

  /// 학습 중: 개인 기준선(평소)을 익히는 동안이라 판정하지 않는다.
  learning,
}

/// 분석기 판정 글자(`Verdict`) → 갈래. 빈 글자는 '아직 판정 전'이 아니라 근무 시작 기준선이나 그 시간대 기준값이 없어
/// 정상/후보를 정하지 않은 휴식이다(근무가 끝나도 그대로, PR #230 리뷰). 휴식 기록은 분석한 뒤에만 생기므로 판정 전 휴식은 없다.
RestKind restKindOf(RestRecord rest) => switch (rest.verdict) {
      '정상' => RestKind.ok,
      '후보' => RestKind.slow,
      '학습 중' => RestKind.learning,
      _ => RestKind.notJudged,
    };

/// 갈래 이름(점 범례, 상세 줄 제목).
String restKindLabel(RestKind kind) => switch (kind) {
      RestKind.ok => '잘 회복함',
      RestKind.slow => '회복 느림',
      RestKind.notJudged => '판정 못 함',
      RestKind.learning => '평소 익히는 중',
    };

/// 판정할 수 없었던 이유를 작업자가 알아들을 말로.
String _notJudgedReason(RestRecord rest) {
  final hold = rest.holdReason ?? '';
  return switch (rest.verdict) {
    '부하 미달' => '쉬기 전 활동이 적었어요',
    '휴식 미확인' => '쉬는 모습을 찾지 못했어요',
    '' => '비교할 기준 값이 없었어요',
    _ when hold.contains('미착용') => '워치를 벗고 있었어요',
    _ when hold.contains('접촉') => '워치가 손목에 잘 닿지 않았어요',
    _ when hold.contains('박동') => '심박 신호가 고르지 않았어요',
    _ => '신호가 약했어요',
  };
}

/// 올린 알림이 어떻게 됐는지. 알림의 지금 상태(`local_alerts.state`)를 먼저 본다: 휴식 요약의 `alerted`는 올린 순간
/// '알림'으로 적히고 1분 주기에야 '취소'로 바뀌며, 로그아웃으로 만료된 알림(관리자에게 가지 않음)도 '알림'으로 남는다(PR #230 리뷰).
/// 만료된 알림은 아무것도 붙이지 않는다. 상태를 모르면(알림 기록이 없음) `alerted`를 쓴다.
String? _alertLabel(RestRecord rest) => switch (rest.alertState) {
      'PENDING' => '알림 확인 중',
      'CANCELLED_BY_WORKER' => '괜찮아요 누름',
      'SENT' => '관리자에게 알림',
      'EXPIRED' => null,
      _ => rest.alerted == '취소' ? '괜찮아요 누름' : '관리자에게 알림',
    };

/// 회복을 평소와 비교한 말(2026-12-07). 판정은 본인 평소 대비라 사람마다 뜻이 다른 회복 %는 보이지 않는다
/// (1분 회복 분율은 사람마다 평소 값이 15~71%로 달라 같은 %가 어떤 사람에게는 정상, 어떤 사람에게는 느림이다).
String? _recoveryWords(RestRecord rest, RestKind kind) => switch (kind) {
      RestKind.ok => '평소처럼 심박이 잘 내려갔어요',
      // 제목('평소 익히는 중')과 말이 겹쳐 휴식 시각만 보인다(PR #265 리뷰).
      RestKind.learning || RestKind.notJudged => null,
      RestKind.slow => switch (rest.slowReason) {
          'hr' => '평소보다 심박이 천천히 내려갔어요',
          'rmssd' => '평소보다 심박 리듬이 늦게 안정됐어요',
          'trend' => '휴식할수록 회복이 조금씩 느려지고 있어요',
          'pattern' => '평소와 다른 회복 모습이었어요',
          _ => '평소보다 회복이 더뎠어요',
        },
    };

/// 상세 줄 부제: 휴식 시각과 평소와 비교한 회복, 알림 결과나 판정 못 한 이유.
String restDetail(RestRecord rest) {
  final kind = restKindOf(rest);
  return [
    if (rest.clock != null) '${rest.clock} 휴식',
    ?_recoveryWords(rest, kind),
    if (kind == RestKind.slow && rest.alertResult == 'RAISED') ?_alertLabel(rest),
    if (kind == RestKind.notJudged) _notJudgedReason(rest),
  ].join(' · ');
}

/// 점·칸 색.
Color restColor(RestKind kind) => switch (kind) {
      RestKind.ok => AppColors.ok,
      RestKind.slow => AppColors.warn,
      RestKind.notJudged => AppColors.hold,
      RestKind.learning => AppColors.faint,
    };

/// 상세 줄 캐릭터 칸 톤. 평소 익히는 중은 근무 줄 점([restColor])·요약 알약([shiftSummary])과 같은 회색이다(PR #265 리뷰).
SsTone restTone(RestKind kind) => switch (kind) {
      RestKind.ok => SsTone.ok,
      RestKind.slow => SsTone.warn,
      _ => SsTone.mute,
    };

/// 상세 줄 왼쪽: 캐릭터 칸과 그 왼쪽 위의 작은 휴식 번호(2026-12-07). 번호 칸을 따로 두지 않아 부제 글자 칸이 넓다.
/// 캐릭터 그림이 아직 없어 갈래 아이콘을 그린다(시안의 상태 배지와 같은 모양). 그림이 정해지면 [_RestArt]만 바꾼다.
class RestBadge extends StatelessWidget {
  const RestBadge({super.key, required this.restNo, required this.kind});

  final int restNo;
  final RestKind kind;

  @override
  Widget build(BuildContext context) {
    final tone = restTone(kind);
    return Semantics(
      label: '$restNo번 휴식',
      child: SizedBox(
        width: 44,
        height: 44,
        child: Stack(
          clipBehavior: Clip.none,
          children: [
            Positioned(right: 0, bottom: 0, child: _RestArt(kind: kind, tone: tone)),
            Positioned(
              left: 0,
              top: 0,
              child: Container(
                constraints: const BoxConstraints(minWidth: 19),
                height: 19,
                padding: const EdgeInsets.symmetric(horizontal: 4),
                alignment: Alignment.center,
                decoration: BoxDecoration(
                  color: AppColors.card,
                  borderRadius: BorderRadius.circular(10),
                  border: Border.all(color: tone.ink, width: 1.5),
                ),
                child: Text('$restNo', style: TextStyle(fontSize: 11.5, fontWeight: FontWeight.w800, color: tone.ink, height: 1)),
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// 캐릭터 자리(40dp 원). 지금은 갈래 아이콘.
class _RestArt extends StatelessWidget {
  const _RestArt({required this.kind, required this.tone});

  final RestKind kind;
  final SsTone tone;

  @override
  Widget build(BuildContext context) => Container(
        width: 40,
        height: 40,
        decoration: BoxDecoration(color: tone.bg, shape: BoxShape.circle),
        child: Icon(
          switch (kind) {
            RestKind.ok => Icons.check_rounded,
            RestKind.slow => Icons.schedule_rounded,
            RestKind.notJudged => Icons.remove_rounded,
            RestKind.learning => Icons.more_horiz_rounded,
          },
          size: 20,
          color: tone.ink,
        ),
      );
}

/// 휴식 점 하나. 학습 중은 속이 빈 원이다.
class RestDot extends StatelessWidget {
  const RestDot(this.kind, {super.key, this.size = 14});

  final RestKind kind;
  final double size;

  @override
  Widget build(BuildContext context) {
    final hollow = kind == RestKind.learning;
    return Container(
      width: size,
      height: size,
      decoration: BoxDecoration(
        shape: BoxShape.circle,
        color: hollow ? AppColors.card : restColor(kind),
        border: hollow ? Border.all(color: restColor(kind), width: size >= 14 ? 2 : 1.5) : null,
      ),
    );
  }
}

/// 근무 한 번의 요약 알약(기록 탭 근무 줄 오른쪽).
(String, SsTone) shiftSummary(ShiftRecord shift) {
  final kinds = [for (final r in shift.rests) restKindOf(r)];
  final slow = kinds.where((k) => k == RestKind.slow).length;
  final ok = kinds.where((k) => k == RestKind.ok).length;
  if (kinds.isEmpty) return shift.ongoing ? ('근무 중', SsTone.brand) : ('휴식 기록 없음', SsTone.mute);
  if (slow > 0) return ('회복 느림 $slow', SsTone.warn);
  if (ok > 0 && ok == kinds.length) return ('모두 잘 회복', SsTone.ok);
  if (ok > 0) return ('잘 회복함 $ok', SsTone.ok);
  if (kinds.every((k) => k == RestKind.learning)) return ('평소 익히는 중', SsTone.mute);
  return ('판정 못 함', SsTone.mute);
}

const List<String> _weekdays = ['월', '화', '수', '목', '금', '토', '일'];

/// "11월 30일 (월)".
String shiftDateLabel(DateTime d) => '${d.month}월 ${d.day}일 (${_weekdays[d.weekday - 1]})';

/// "08:03".
String hmLabel(DateTime t) => '${t.hour.toString().padLeft(2, '0')}:${t.minute.toString().padLeft(2, '0')}';

/// 수면 대표값(분) → 체크인에서 고른 블록 글자(work_start_screen.dart `_sleepOptions`와 같음).
String sleepLabel(int minutes) => switch (minutes) {
      180 => '4시간 미만',
      300 => '4–6시간',
      420 => '6–8시간',
      540 => '8시간 이상',
      _ => '${minutes ~/ 60}시간',
    };

/// 피로도·스트레스(1 낮음, 2 보통, 3 높음).
String levelLabel(int level) => switch (level) {
      1 => '낮음',
      2 => '보통',
      3 => '높음',
      _ => '-',
    };

String _symptomsLabel(ShiftCheckin c) {
  const names = {'NONE': '없음', 'DIZZINESS': '어지러움', 'SHORT_OF_BREATH': '숨이 참', 'PAIN': '통증'};
  final parts = [
    for (final code in c.symptoms)
      if (code == 'OTHER')
        (c.symptomNote?.trim().isNotEmpty ?? false) ? '기타(${c.symptomNote!.trim()})' : '기타'
      else
        names[code] ?? code,
  ];
  return parts.isEmpty ? '-' : parts.join(', ');
}

/// 기록 탭 근무 줄 부제: 근무 중 여부와 그날 수면·피로.
String shiftSubtitle(ShiftRecord shift) {
  final c = shift.checkin;
  return [
    if (shift.ongoing) '근무 중',
    if (c != null) ...['수면 ${sleepLabel(c.sleepMinutes)}', '피로 ${levelLabel(c.fatigue)}'] else '체크인 기록 없음',
  ].join(' · ');
}

/// 지난 근무 한 번의 상세(2026-12-01 시안 `docs/산출문서/worker-records-history.html` '바꾸면 · 근무 상세').
class ShiftDetailScreen extends StatelessWidget {
  const ShiftDetailScreen({super.key, required this.shift});

  final ShiftRecord shift;

  @override
  Widget build(BuildContext context) {
    final c = shift.checkin;
    final end = shift.end;
    final when = shift.ongoing ? '${hmLabel(shift.start)}– 근무 중' : '${hmLabel(shift.start)}–${end == null ? '?' : hmLabel(end)}';
    return SsPage(
      scaffold: true,
      header: SsHeader(title: '${shiftDateLabel(shift.start)} 근무', back: true),
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(2, 0, 2, 4),
          child: Text(
            [when, if (c?.zoneName != null) c!.zoneName!].join(' · '),
            style: TextStyle(fontSize: 13, color: AppColors.sub),
          ),
        ),
        const SsSection('근무 시작 체크인'),
        if (c == null)
          const SsList(children: [SsEmpty(icon: Icons.fact_check_outlined, text: '이 근무는 체크인 기록이 없어요', compact: true)])
        else
          SsCard(
            padding: const EdgeInsets.symmetric(horizontal: 20, vertical: 2),
            child: SsKvList([
              SsKv('수면', sleepLabel(c.sleepMinutes)),
              SsKv('피로도', levelLabel(c.fatigue)),
              SsKv('스트레스', levelLabel(c.stress)),
              SsKv('증상', _symptomsLabel(c)),
              SsKv('반응 속도', c.pvtMeanMs == null ? '하지 않음' : '${c.pvtMeanMs}ms'),
            ]),
          ),
        const SsSection('휴식별 회복'),
        SsList(children: [
          if (shift.rests.isEmpty)
            SsEmpty(
              icon: Icons.event_note_outlined,
              text: shift.ongoing ? '첫 휴식이 끝나면 회복 결과가 보여요' : '이 근무는 회복을 잰 휴식이 없어요',
              compact: true,
            ),
          for (final rest in shift.rests)
            Builder(builder: (context) {
              final kind = restKindOf(rest);
              return SsListItem(
                leading: RestBadge(restNo: rest.restNo, kind: kind),
                title: restKindLabel(kind),
                titleStyle: kind == RestKind.slow
                    ? TextStyle(fontSize: 15.5, fontWeight: FontWeight.w700, color: AppColors.warnInk)
                    : null,
                subtitle: restDetail(rest),
              );
            }),
        ]),
        if (shift.rests.any((r) => restKindOf(r) == RestKind.learning))
          const SsInfo(
            icon: Icons.school_outlined,
            child: Text('평소 익히는 중인 휴식은 내 평소 회복을 배우는 데 써요. 이때는 회복으로 알리지 않아요.'),
          ),
        const SsInfo(
          icon: Icons.lock_outline,
          tone: SsTone.brand,
          child: Text('체크인 응답과 회복 기록은 이 폰에만 있어요. 관리자는 볼 수 없어요.'),
        ),
      ],
    );
  }
}

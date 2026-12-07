import 'package:flutter_test/flutter_test.dart';
import 'package:safe_shift/common/ui/ss.dart';
import 'package:safe_shift/common/watch/watch_link.dart';
import 'package:safe_shift/worker/shift_detail_screen.dart';

// '내 기록' 지난 근무: 분석기 판정 → 작업자 화면 글자 규칙.

RestRecord rest(String verdict,
        {String? hold, String? why, String? alerted, String? result, String? state, String? clock = '14:00'}) =>
    RestRecord(
        restNo: 1,
        verdict: verdict,
        clock: clock,
        holdReason: hold,
        slowReason: why,
        alerted: alerted,
        alertResult: result,
        alertState: state);

ShiftRecord shift(List<RestRecord> rests, {bool ongoing = false}) =>
    ShiftRecord(start: DateTime(2026, 11, 30, 8), end: ongoing ? null : DateTime(2026, 11, 30, 17), ongoing: ongoing, rests: rests);

void main() {
  test('verdicts map to worker labels', () {
    expect(restKindLabel(restKindOf(rest('정상'))), '잘 회복함');
    expect(restKindLabel(restKindOf(rest('후보'))), '회복 느림');
    expect(restKindLabel(restKindOf(rest('보류'))), '판정 못 함');
    expect(restKindLabel(restKindOf(rest('부하 미달'))), '판정 못 함');
    expect(restKindLabel(restKindOf(rest('휴식 미확인'))), '판정 못 함');
    expect(restKindLabel(restKindOf(rest('학습 중'))), '평소 익히는 중');
    // 빈 판정은 기준값이 없어 정하지 않은 것이고 근무가 끝나도 그대로라 '판정 전'이 아니다(PR #230 리뷰).
    expect(restKindLabel(restKindOf(rest(''))), '판정 못 함');
  });

  test('rest detail shows recovery against usual and what the worker did', () {
    expect(restDetail(rest('정상')), '14:00 휴식 · 평소처럼 심박이 잘 내려갔어요');
    expect(restDetail(rest('학습 중')), '14:00 휴식 · 평소 회복을 익히는 중이에요');
    // 회복 느림: 후보가 된 까닭(네이티브 WorkHistory.slowReason)마다 문구가 다르다.
    expect(restDetail(rest('후보', why: 'hr', alerted: '취소', result: 'RAISED')), '14:00 휴식 · 평소보다 심박이 천천히 내려갔어요 · 괜찮아요 누름');
    expect(restDetail(rest('후보', why: 'rmssd', alerted: '알림', result: 'RAISED')), '14:00 휴식 · 평소보다 심박 리듬이 늦게 안정됐어요 · 관리자에게 알림');
    expect(restDetail(rest('후보', why: 'both')), '14:00 휴식 · 평소보다 회복이 더뎠어요');
    expect(restDetail(rest('후보', why: 'rule')), '14:00 휴식 · 평소보다 회복이 더뎠어요');
    expect(restDetail(rest('후보')), '14:00 휴식 · 평소보다 회복이 더뎠어요');
    expect(restDetail(rest('후보', why: 'trend')), '14:00 휴식 · 휴식할수록 회복이 조금씩 느려지고 있어요');
    expect(restDetail(rest('후보', why: 'pattern')), '14:00 휴식 · 평소와 다른 회복 모습이었어요');
    // 상태 엔진이 막은 후보(근무 밖 등)는 알림 결과를 쓰지 않는다.
    expect(restDetail(rest('후보', why: 'hr', alerted: '없음', result: 'BLOCKED: OFF_DUTY')), '14:00 휴식 · 평소보다 심박이 천천히 내려갔어요');
    // 알림의 지금 상태가 있으면 그것을 따른다(PR #230 리뷰): 10초 취소 창 동안, 취소 뒤 1분 주기 전, 로그아웃으로 만료.
    expect(restDetail(rest('후보', why: 'hr', alerted: '알림', result: 'RAISED', state: 'PENDING')), '14:00 휴식 · 평소보다 심박이 천천히 내려갔어요 · 알림 확인 중');
    expect(restDetail(rest('후보', why: 'hr', alerted: '알림', result: 'RAISED', state: 'CANCELLED_BY_WORKER')),
        '14:00 휴식 · 평소보다 심박이 천천히 내려갔어요 · 괜찮아요 누름');
    expect(restDetail(rest('후보', why: 'hr', alerted: '알림', result: 'RAISED', state: 'SENT')), '14:00 휴식 · 평소보다 심박이 천천히 내려갔어요 · 관리자에게 알림');
    expect(restDetail(rest('후보', why: 'hr', alerted: '알림', result: 'RAISED', state: 'EXPIRED')), '14:00 휴식 · 평소보다 심박이 천천히 내려갔어요');
    expect(restDetail(rest('보류', hold: '접촉')), '14:00 휴식 · 워치가 손목에 잘 닿지 않았어요');
    expect(restDetail(rest('보류', hold: '미착용')), '14:00 휴식 · 워치를 벗고 있었어요');
    expect(restDetail(rest('부하 미달')), '14:00 휴식 · 쉬기 전 활동이 적었어요');
    expect(restDetail(rest('휴식 미확인', clock: null)), '쉬는 모습을 찾지 못했어요');
    expect(restDetail(rest('')), '14:00 휴식 · 비교할 기준 값이 없었어요');
  });

  test('shift summary pill', () {
    expect(shiftSummary(shift([rest('정상'), rest('후보'), rest('보류')])), ('회복 느림 1', SsTone.warn));
    expect(shiftSummary(shift([rest('정상'), rest('정상')])), ('모두 잘 회복', SsTone.ok));
    expect(shiftSummary(shift([rest('정상'), rest('보류')])), ('잘 회복함 1', SsTone.ok));
    expect(shiftSummary(shift([rest('학습 중'), rest('학습 중')])), ('평소 익히는 중', SsTone.mute));
    expect(shiftSummary(shift([rest('보류')])), ('판정 못 함', SsTone.mute));
    // 기준값 없는 휴식만 있는 지난 근무를 '근무 중'으로 보이지 않는다.
    expect(shiftSummary(shift([rest(''), rest('')])), ('판정 못 함', SsTone.mute));
    expect(shiftSummary(shift([rest('학습 중'), rest('')])), ('판정 못 함', SsTone.mute));
    expect(shiftSummary(shift([], ongoing: true)), ('근무 중', SsTone.brand));
    expect(shiftSummary(shift([])), ('휴식 기록 없음', SsTone.mute));
  });

  test('date and checkin labels', () {
    expect(shiftDateLabel(DateTime(2026, 11, 30)), '11월 30일 (월)');
    expect(hmLabel(DateTime(2026, 11, 30, 8, 3)), '08:03');
    expect(sleepLabel(300), '4–6시간');
    expect(levelLabel(3), '높음');
    final s = ShiftRecord(
      start: DateTime(2026, 11, 30, 8),
      ongoing: true,
      rests: const [],
      checkin: const ShiftCheckin(sleepMinutes: 300, fatigue: 3, stress: 2, symptoms: ['NONE']),
    );
    expect(shiftSubtitle(s), '근무 중 · 수면 4–6시간 · 피로 높음');
  });

  test('a broken symptoms value does not drop the check-in', () {
    ShiftCheckin read(String symptoms) =>
        ShiftCheckin.fromMap({'sleepMinutes': 300, 'fatigue': 2, 'stress': 2, 'symptoms': symptoms});
    expect(read('["DIZZINESS","PAIN"]').symptoms, ['DIZZINESS', 'PAIN']);
    expect(read('{}').symptoms, isEmpty);
    expect(read('not json').symptoms, isEmpty);
  });
}

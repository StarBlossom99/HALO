import '../common/watch/watch_link.dart';

/// 하루 시간표의 칸 종류. 작업·휴식·점심.
enum DaySegmentType { work, rest, lunch }

/// 하루 시간표 칸 하나. [start]·[end]는 근무 시작 뒤 분이다.
class DaySegment {
  const DaySegment(this.type, this.start, this.end);

  final DaySegmentType type;
  final int start;
  final int end;
}

/// 화면에 그릴 하루 길이(분). 근무 종료를 누를 때까지 작업·휴식을 반복하므로 시안처럼 12시간까지만 그린다.
const int dayViewMinutes = 720;

/// 시간표 [plan]으로 하루 칸 목록을 만든다(시안 buildDay와 같은 규칙, 2026-11-17).
///
/// 점심은 근무 시작 뒤 [ShiftPlanView.lunchStartMinutes]부터 [ShiftPlanView.lunchMinutes]분이고, 점심 뒤 작업 주기를 새로 시작한다.
/// 휴식 창(T + 7분)이 점심 시작을 넘는 휴식은 건너뛴다. 네이티브 `DayPlan.segments`(워치 측정 계획)와 같은 휴식 위치를 낸다.
/// 화면 표시용이라 측정 모드(기준선·SpO2)는 나누지 않는다.
List<DaySegment> daySegments(ShiftPlanView plan, {int end = dayViewMinutes}) {
  final n = plan.workMinutes;
  final m = plan.breakMinutes;
  final lunchStart = plan.lunchStartMinutes;
  final lunchEnd = lunchStart + plan.lunchMinutes;
  final raw = <DaySegment>[];
  var t = 0;
  while (true) {
    if (t + n >= lunchStart) {
      raw.add(DaySegment(DaySegmentType.work, t, lunchStart));
      break;
    }
    raw.add(DaySegment(DaySegmentType.work, t, t + n));
    final restStart = t + n;
    // 휴식 창(T + 7분)이 점심 시작을 넘으면 그 휴식은 건너뛰고 점심까지 작업으로 둔다.
    if (restStart + 7 > lunchStart) {
      raw.add(DaySegment(DaySegmentType.work, restStart, lunchStart));
      break;
    }
    final restEnd = (restStart + m).clamp(0, lunchStart);
    raw.add(DaySegment(DaySegmentType.rest, restStart, restEnd));
    t = restEnd;
    if (t >= lunchStart) break;
  }
  raw.add(DaySegment(DaySegmentType.lunch, lunchStart, lunchEnd));
  t = lunchEnd;
  while (t < end) {
    final workEnd = (t + n).clamp(0, end);
    raw.add(DaySegment(DaySegmentType.work, t, workEnd));
    if (workEnd >= end) break;
    final restEnd = (workEnd + m).clamp(0, end);
    raw.add(DaySegment(DaySegmentType.rest, workEnd, restEnd));
    t = restEnd;
  }
  // 이어진 작업 칸을 하나로 합친다.
  final out = <DaySegment>[];
  for (final s in raw.where((s) => s.end > s.start)) {
    final last = out.isEmpty ? null : out.last;
    if (last != null && last.type == DaySegmentType.work && s.type == DaySegmentType.work) {
      out[out.length - 1] = DaySegment(DaySegmentType.work, last.start, s.end);
    } else {
      out.add(s);
    }
  }
  return out;
}

/// 근무 시작 뒤 [minute]분에 해당하는 칸. 12시간을 넘으면 작업으로 본다.
DaySegmentType segmentAt(List<DaySegment> segments, int minute) {
  for (final s in segments) {
    if (minute >= s.start && minute < s.end) return s.type;
  }
  return DaySegmentType.work;
}

"""측정 모드(segment)·시간대 칸(slot) 구간 만들기.

step-plan 13단계 '측정 사양'의 하루 시간표를 구간 목록으로 바꾼다. 1분 요약(features.window_features)이
각 분에 모드와 칸을 붙일 때 쓴다. 폰 Kotlin 이식 때도 같은 규칙을 쓴다.

모드 (`segment`)
  BASELINE     ① 시작 기준선: 근무 시작 직후 앉아서 2분
  WORK         ② 작업 (105/15)
  REST_WINDOW  ③ 휴식 창: 휴식 시각 T − 2분 ~ T + 7분 (연속, 원시 PPG)
  REST_LATE    ④ 휴식 후반: T + 7분 ~ 휴식 끝 (T + m)
  LUNCH        ⑤ 점심: 근무 시작 + 4시간부터 1시간

시간대 칸 (`slot`): 개인 기준선의 칸별 δ용
  AM           근무 시작 ~ 점심 시작
  POST_LUNCH   점심 끝 ~ 점심 뒤 첫 휴식 끝
  PM           그 뒤
  ""           점심 중, 또는 칸을 모름(라벨로 만든 구간)

시간표 규칙 (step-plan 13단계, 2026-11-13 결정)
  - 시간표는 근무 시작 시각부터 센다. 첫 휴식 T = 근무 시작 + n
  - 휴식 끝(T + m)부터 다시 n 뒤가 다음 휴식
  - 휴식 창 끝(T + 7분)이 점심 시작을 넘는 휴식은 건너뛴다. 휴식 후반이 점심에 걸리면 점심 시작에서 자른다
  - 점심 뒤 n 주기를 새로 시작한다 (점심 끝 + n 이 첫 휴식)
  - 근무 종료까지 반복한다. 자정을 넘는 야간 근무는 다루지 않는다 (끝을 안 주면 그날 자정까지)
  - 기본값 n 105분 / m 15분이면 휴식은 1:45 · 3:45 (오전), 6:45 (점심 직후), 8:45 (오후)

이미 모은 수집 데이터에는 시간표가 없으므로, segments_from_labels 가 블록 라벨을 모드로 바꿔 대신 쓴다
('안정 앉음' → BASELINE, 부하 라벨 → WORK, '휴식' → REST_WINDOW). 이때 칸은 비워 둔다.
"""
from __future__ import annotations

from dataclasses import dataclass

import pandas as pd

from resilience.sets import find_blocks

BASELINE, WORK, REST_WINDOW, REST_LATE, LUNCH = "BASELINE", "WORK", "REST_WINDOW", "REST_LATE", "LUNCH"
SEGMENTS = [BASELINE, WORK, REST_WINDOW, REST_LATE, LUNCH]
AM, POST_LUNCH, PM = "AM", "POST_LUNCH", "PM"
SLOTS = [AM, POST_LUNCH, PM]


@dataclass(frozen=True)
class Interval:
    """[start, end) 구간 하나."""
    start: pd.Timestamp
    end: pd.Timestamp
    segment: str
    slot: str = ""


@dataclass(frozen=True)
class ScheduleSettings:
    baseline_s: int = 120          # ① 시작 기준선 길이
    lunch_after_min: int = 240     # 점심 = 근무 시작 + 4시간부터
    lunch_min: int = 60            # 점심 1시간 고정
    window_before_s: int = 120     # 휴식 창 = T − 2분 ~
    window_after_s: int = 420      # ~ T + 7분


def day_schedule(shift_start: pd.Timestamp, work_min: int = 105, rest_min: int = 15,
                 shift_end: pd.Timestamp | None = None, settings: ScheduleSettings | None = None) -> list[Interval]:
    """근무 시작 시각과 작업 n·휴식 m(분)으로 하루 구간 목록을 만든다. 구간은 시간 순서이고 겹치지 않는다."""
    st = settings or ScheduleSettings()
    s = pd.Timestamp(shift_start)
    n, m = pd.Timedelta(minutes=work_min), pd.Timedelta(minutes=rest_min)
    wb, wa = pd.Timedelta(seconds=st.window_before_s), pd.Timedelta(seconds=st.window_after_s)
    base = pd.Timedelta(seconds=st.baseline_s)
    if m < wa:
        raise ValueError(f"휴식 {rest_min}분이 휴식 창 뒤쪽 {st.window_after_s // 60}분보다 짧음 (m 은 10~30분)")
    if n < wb + base:
        raise ValueError(f"작업 {work_min}분이 시작 기준선 + 휴식 창 앞쪽보다 짧음 (n 은 30~105분)")
    end = pd.Timestamp(shift_end) if shift_end is not None else s.normalize() + pd.Timedelta(days=1)
    lunch_start = s + pd.Timedelta(minutes=st.lunch_after_min)
    lunch_end = lunch_start + pd.Timedelta(minutes=st.lunch_min)

    out: list[Interval] = []

    def add(a, b, seg, slot):
        a, b = max(a, s), min(b, end)
        if b > a:
            out.append(Interval(a, b, seg, slot))

    add(s, s + base, BASELINE, AM)
    cur = s + base
    t = s + n
    while t + wa <= lunch_start:              # 휴식 창 끝이 점심을 넘으면 그 휴식은 건너뜀
        late_end = min(t + m, lunch_start)
        add(cur, t - wb, WORK, AM)
        add(t - wb, t + wa, REST_WINDOW, AM)
        add(t + wa, late_end, REST_LATE, AM)
        cur = late_end
        t = late_end + n
    add(cur, lunch_start, WORK, AM)
    add(lunch_start, lunch_end, LUNCH, "")

    cur, t, slot = lunch_end, lunch_end + n, POST_LUNCH
    while t - wb < end:
        add(cur, t - wb, WORK, slot)
        add(t - wb, t + wa, REST_WINDOW, slot)
        add(t + wa, t + m, REST_LATE, slot)
        cur, t, slot = t + m, t + m + n, PM
    add(cur, end, WORK, slot)
    return out


def rest_times(intervals: list[Interval]) -> list[pd.Timestamp]:
    """휴식 시각 T 목록 (휴식 창 시작 + 2분)."""
    st = ScheduleSettings()
    return [iv.start + pd.Timedelta(seconds=st.window_before_s) for iv in intervals if iv.segment == REST_WINDOW]


def segments_from_labels(rows: pd.DataFrame, labels: dict, break_s: float = 60) -> list[Interval]:
    """수집 데이터용: 블록 라벨을 모드로 바꾼다. 모드로 바꿀 수 없는 라벨(자세·기타 활동 등)의 블록은 넣지 않는다."""
    load = labels.get("load", [])
    load = [load] if isinstance(load, str) else list(load)
    to_seg = {labels.get("baseline", "안정 앉음"): BASELINE, labels.get("rest", "휴식"): REST_WINDOW,
              **{lab: WORK for lab in load}}
    return [Interval(b.start, b.end, to_seg[b.label]) for b in find_blocks(rows, break_s) if b.label in to_seg]

"""측정 모드(segment)·시간대 칸(slot) 구간 만들기.

step-plan 13단계 '측정 사양'의 하루 시간표를 구간 목록으로 바꾼다. 1분 요약(features.window_features)이
각 분에 모드와 칸을 붙일 때 쓴다. 폰 Kotlin 이식 때도 같은 규칙을 쓴다.

모드 (`segment`)
  BASELINE     ① 시작 기준선: 근무 시작 직후 앉아서 2분
  WORK         ② 작업 (105/15)
  REST_WINDOW  ③ 휴식 창: 휴식 시각 T − 2분 ~ T + 7분 (연속, 원시 PPG)
  SPO2         SpO2 한 번: T + 7분 ~ T + 7분 45초 (PPG 꺼짐, 폰 DayPlan.kt 의 spo2 구간)
  REST_LATE    ④ 휴식 후반: T + 7분 45초 ~ 휴식 끝 (T + m)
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
  - 근무 종료까지 반복하되 근무 시작 + 12시간을 넘지 않는다 (폰 DayPlan.HORIZON_MIN, 그 뒤는 워치 센서 꺼짐).
    끝을 안 주면 근무 시작 + 12시간까지
  - 기본값(관리자가 아무것도 입력하지 않은 초기값, 2026-11-16) n 50분 / m 10분이면 휴식은 0:50 · 1:50 · 2:50 · 3:50 (오전),
    5:50 (점심 직후), 6:50 · 7:50 · 8:50 … (오후). 이 과제의 현장 시간표 n 1시간 40분 / m 20분이면 1:40 · 3:40 (오전),
    6:40 (점심 직후), 8:40 (오후). 입력 범위는 n 30~110분(10분 단위), m 10~30분

구간 경계는 폰 phone/android/app/src/main/kotlin/com/safeshift/app/DayPlan.kt 와 같다 (PR #77 리뷰).
폰은 마지막에 센서 없는 'end' 구간을 붙이지만, 여기서는 그 시간을 구간에 넣지 않는다 (어느 모드에도 안 걸린 분은 빈칸).

이미 모은 수집 데이터에는 시간표가 없으므로, segments_from_labels 가 계단 세트(find_sets)의 블록을 모드로 바꿔 대신 쓴다
('안정 앉음' → BASELINE, 부하 → WORK, '휴식' → REST_WINDOW). 이때 칸은 비워 둔다.
"""
from __future__ import annotations

from dataclasses import dataclass
from types import SimpleNamespace

import pandas as pd

from resilience.config import DEFAULTS
from resilience.metrics import anchor_recovery
from resilience.sets import SetWindow, find_blocks, find_sets

BASELINE, WORK, REST_WINDOW, SPO2, REST_LATE, LUNCH = "BASELINE", "WORK", "REST_WINDOW", "SPO2", "REST_LATE", "LUNCH"
SEGMENTS = [BASELINE, WORK, REST_WINDOW, SPO2, REST_LATE, LUNCH]
AM, POST_LUNCH, PM = "AM", "POST_LUNCH", "PM"
SLOTS = [AM, POST_LUNCH, PM]


@dataclass(frozen=True)
class Interval:
    """[start, end) 구간 하나. rest_at 은 시간표 REST_WINDOW 의 휴식 시각 T (그 밖은 None)."""
    start: pd.Timestamp
    end: pd.Timestamp
    segment: str
    slot: str = ""
    rest_at: pd.Timestamp | None = None


@dataclass(frozen=True)
class ScheduleSettings:
    baseline_s: int = 120          # ① 시작 기준선 길이
    lunch_after_min: int = 240     # 점심 = 근무 시작 + 4시간부터
    lunch_min: int = 60            # 점심 1시간 고정
    window_before_s: int = 120     # 휴식 창 = T − 2분 ~
    window_after_s: int = 420      # ~ T + 7분
    spo2_s: int = 45               # T + 7분부터 SpO2 한 번 (DayPlan.SPO2_SECONDS)
    horizon_min: int = 12 * 60     # 근무 시작 + 12시간까지만 (DayPlan.HORIZON_MIN)


def day_schedule(shift_start: pd.Timestamp, work_min: int = 50, rest_min: int = 10,
                 shift_end: pd.Timestamp | None = None, settings: ScheduleSettings | None = None) -> list[Interval]:
    """근무 시작 시각과 작업 n·휴식 m(분)으로 하루 구간 목록을 만든다. 구간은 시간 순서이고 겹치지 않는다."""
    st = settings or ScheduleSettings()
    s = pd.Timestamp(shift_start)
    n, m = pd.Timedelta(minutes=work_min), pd.Timedelta(minutes=rest_min)
    wb, wa = pd.Timedelta(seconds=st.window_before_s), pd.Timedelta(seconds=st.window_after_s)
    base, spo2 = pd.Timedelta(seconds=st.baseline_s), pd.Timedelta(seconds=st.spo2_s)
    if m < wa + spo2:
        raise ValueError(f"휴식 {rest_min}분이 휴식 창 뒤쪽 + SpO2 ({(st.window_after_s + st.spo2_s) / 60:g}분)보다 짧음 (m 은 10~30분)")
    if n < wb + base:
        raise ValueError(f"작업 {work_min}분이 시작 기준선 + 휴식 창 앞쪽보다 짧음 (n 은 30~110분)")
    end = s + pd.Timedelta(minutes=st.horizon_min)
    if shift_end is not None:
        e = pd.Timestamp(shift_end)
        if e <= s:
            raise ValueError(f"근무 종료 {e:%H:%M} 가 근무 시작 {s:%H:%M} 보다 늦어야 함 (야간 근무는 다루지 않음)")
        if e > end:  # 말없이 자르지 않는다 (PR #77 3차 리뷰)
            raise ValueError(f"근무 {s:%H:%M}–{e:%H:%M} 가 {st.horizon_min / 60:g}시간을 넘음 "
                             f"(폰 DayPlan 은 근무 시작 + {st.horizon_min / 60:g}시간까지만 측정)")
        end = e
    lunch_start = s + pd.Timedelta(minutes=st.lunch_after_min)
    lunch_end = lunch_start + pd.Timedelta(minutes=st.lunch_min)

    out: list[Interval] = []

    def add(a, b, seg, slot, rest_at=None):
        a, b = max(a, s), min(b, end)
        if b > a:
            out.append(Interval(a, b, seg, slot, rest_at))

    def rest(t, late_end, slot):
        """휴식 하나: 창 T−2 ~ T+7, SpO2 ~ T+7:45, 후반 ~ late_end."""
        add(t - wb, t + wa, REST_WINDOW, slot, t)
        add(t + wa, min(t + wa + spo2, late_end), SPO2, slot)
        add(t + wa + spo2, late_end, REST_LATE, slot)

    add(s, s + base, BASELINE, AM)
    cur = s + base
    t = s + n
    while t + wa <= lunch_start:              # 휴식 창 끝이 점심을 넘으면 그 휴식은 건너뜀
        late_end = min(t + m, lunch_start)
        add(cur, t - wb, WORK, AM)
        rest(t, late_end, AM)
        cur = late_end
        t = late_end + n
    add(cur, lunch_start, WORK, AM)
    add(lunch_start, lunch_end, LUNCH, "")

    cur, t, slot = lunch_end, lunch_end + n, POST_LUNCH
    while t - wb < end:
        add(cur, t - wb, WORK, slot)
        rest(t, t + m, slot)
        cur, t, slot = t + m, t + m + n, PM
    add(cur, end, WORK, slot)
    return out


def rest_times(intervals: list[Interval]) -> list[pd.Timestamp]:
    """휴식 시각 T 목록. 시간표를 만들 때 REST_WINDOW 에 담아 둔 값이라 settings 를 바꿔도 맞다 (PR #77 리뷰)."""
    return [iv.rest_at for iv in intervals if iv.segment == REST_WINDOW and iv.rest_at is not None]


def segments_from_labels(rows: pd.DataFrame, labels: dict, windows: dict | None = None,
                         break_s: float = 60, exclude_at: list[pd.Timestamp] = (),
                         sets: list[SetWindow] | None = None) -> tuple[list[Interval], list[SetWindow]]:
    """수집 데이터용: 계단 세트(resilience.sets.find_sets)의 블록을 모드로 바꾼다. 돌려주는 값: (구간, 뺀 세트).

    - 세트 분석과 같은 규칙을 쓴다: labels.skip_memos·only_memos·load_memo 로 뺀 부하 블록(P1 아침 실내 자전거 등)과
      그 앞뒤 기준선·휴식, 세트에 들지 않은 블록은 넣지 않는다 (PR #77 리뷰)
    - 구간 끝은 그 블록 마지막 줄 시각 + 1ms 다. 다음 라벨 블록 시작까지 늘리지 않으므로 라벨을 끈 시간은 빈칸으로 남는다
    - 연속 세트가 이어받은 기준선은 한 번만 넣는다
    - exclude_at: config set_overrides 의 '제외' 시각. 세트 분석(analyze.py)처럼 회복 시작을 가속도로 옮긴 세트
      (metrics.anchor_recovery)에 SetWindow.covers 를 써서 같은 세트를 뺀다 (PR #77 2·3차 리뷰).
      뺀 세트의 블록은 다른 세트에도 넣지 않는다. 연속 세트의 첫 세트를 빼면 뒤 세트가 이어받은 그 기준선도 빠져,
      불량 기준선이 뒤 분의 안정 심박이 되지 않는다
    - 세트에 들지 않은 '안정 앉음' 블록 중 첫 세트보다 앞에 끝나고 라벨을 windows.standalone_baseline_min_s(기본 120)초
      이상 켠 것은 BASELINE 으로 넣는다 (11-18~ 수·금 오전 기준선 3분). 그날 첫 BASELINE 이 근무 시작 기준선이다.
      바로 뒤가 부하 블록인 것(세트에서 뺀 부하의 기준선, 예: 아침 실내 자전거)은 넣지 않는다
    - sets: 같은 rows·labels·windows·break_s 로 미리 구한 find_sets 결과 (주면 다시 찾지 않음, PR #123 리뷰 7번)
    """
    win = {**DEFAULTS["windows"], **(windows or {})}
    all_blocks = find_blocks(rows, break_s)
    if sets is None:
        sets, _ = find_sets(all_blocks, labels, win)
    if exclude_at:
        shim = SimpleNamespace(windows=win)   # anchor_recovery 는 cfg.windows 만 읽는다
        anchored = [anchor_recovery(rows, sw, shim) for sw in sets]
        excluded = [sw for sw in anchored if any(sw.covers(at) for at in exclude_at)]
    else:
        excluded = []
    gone = {sw.number for sw in excluded}

    def blocks(sw: SetWindow):
        return sw.baseline, sw.load, sw.rest

    seen: set[int] = {id(b) for sw in sets if sw.number in gone for b in blocks(sw) if b is not None}
    out: list[Interval] = []
    one_ms = pd.Timedelta(milliseconds=1)
    for sw in sets:
        if sw.number in gone:
            continue
        for blk, seg in zip(blocks(sw), (BASELINE, WORK, REST_WINDOW)):
            if blk is None or id(blk) in seen:
                continue
            seen.add(id(blk))
            out.append(Interval(blk.start, blk.last_row + one_ms, seg))
    # 첫 세트 앞에 따로 잰 '안정 앉음'(11-18~ 수·금 오전 기준선 3분)도 기준선 구간으로 넣는다. 그날 첫 BASELINE 이
    # 근무 시작 기준선이 되므로(recovery.baseline_before) 오후 세트를 오전 기준선과 비교할 수 있다 (수집 계획표 11-17 결정).
    # 라벨을 켠 시간이 standalone_baseline_min_s 보다 짧은 조각은 뺀다
    kept = [sw for sw in sets if sw.number not in gone]
    first = min((sw.start for sw in kept), default=None)
    min_s = win.get("standalone_baseline_min_s", 120)
    loads = labels.get("load", [])
    loads = [loads] if isinstance(loads, str) else list(loads)
    for i, blk in enumerate(all_blocks):
        if id(blk) in seen or (blk.label != labels.get("baseline") or (blk.last_row - blk.start).total_seconds() < min_s
                or (first is not None and blk.last_row >= first)):
            continue
        # 바로 뒤가 부하 블록이면 세트에서 뺀 부하(skip_memos 의 P1 아침 실내 자전거 등)의 기준선이라 넣지 않는다
        if i + 1 < len(all_blocks) and all_blocks[i + 1].label in loads:
            continue
        if any(sw.covers(blk.start) for sw in excluded):
            continue
        out.append(Interval(blk.start, blk.last_row + one_ms, BASELINE))
    return sorted(out, key=lambda iv: iv.start), excluded

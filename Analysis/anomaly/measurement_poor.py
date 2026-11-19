"""연속 품질 보류 → 측정 불량(`MEASUREMENT_POOR`) — step-plan 13단계 6-1번 (2026-11-13 팀 결정).

휴식 요약(recovery.recovery_events)을 시간 순으로 읽어, 품질 보류가 이어지면 작업자 착용 안내와 측정 불량 사유를 낸다.
학습 기간에도 그대로 돈다(step-plan 13단계 "학습 기간"). 폰 Kotlin 이식의 기준이다.

규칙
  - 품질 보류(verdict '보류', 보류 이유 '접촉' 또는 '박동 불규칙' = 채점 구간 유효 IBI 70% 미만)만 센다
  - 2번째 연속 품질 보류 → 작업자에게 '워치 다시 착용' 안내 (GUIDE)
  - 3번째 연속 품질 보류 → `MEASUREMENT_POOR` 열림 (OPEN): 작업자 경고, 관리자에게 바로 알림(10초 취소 없음)
  - 판정 휴식(judgeable: 품질을 통과하고 판정 지표를 구한 휴식, 학습 중·대체 기준선 휴식 포함)이 오면 셈을 0으로 되돌리고,
    열려 있으면 닫는다 (CLOSE, '판정 휴식 품질 통과')
  - 세지도 끊지도 않는 휴식: 미착용 보류, 휴식 미확인, 부하 미달, 근무 시작 기준선 없음(대체 기준선도 없는 첫날),
    판정 지표를 못 구한 휴식. 사양은 앞 셋만 적었고, 뒤 둘은 '판정 휴식이 품질을 통과'에 들지 않아 같은 쪽으로 둔다
  - 열린 뒤 '다시 차고 1분 동안 유효 IBI 70%'를 넘으면(아래) 그때 닫고 셈을 0으로 되돌린다. 두 닫는 조건 중 먼저 오는 쪽
  - 근무일마다 새로 센다(임시): 근무 종료 때 열려 있으면 그 시각에 닫고('근무 종료'), 다음 근무는 0부터 센다.
    근무 종료 뒤에는 워치 측정을 멈추고, 다음 근무는 다시 차고 근무 시작 기준선 2분을 재기 때문이다. 사양에 날을 넘겨
    셀지는 적혀 있지 않아 팀 확인이 필요하다

다시 착용 1분
  열린 시각 뒤의 유효 박동(resilience.ibi 필터 결과)만 본다. 박동 시각마다 그 앞 60초(rewear_window_s) 안의 박동이
  rewear_min_beats(임시 40)개 이상이고 그중 유효 비율이 70% 이상이면, 그 박동 시각에 닫는다. 창은 열린 시각 뒤에서만
  잡는다(열린 시각 + 60초부터). 박동 수 하한은 박동이 몇 개뿐인 창(측정 쉼 앞뒤 등)이 70%를 넘어 닫는 것을 막는다.
  60초 동안 심박 60이면 약 60박이라, 40은 박동의 2/3 가 들어온 창이다.

시각
  휴식의 판정 시각 = 회복 시작 + 채점한 초(채점 구간 끝). 회복 시작을 못 찾은 휴식은 휴식 시각 T.

출력 표 (COLUMNS): 상태가 바뀐 때마다 1행
  at        시각
  action    GUIDE(착용 안내) / OPEN(측정 불량 열림) / CLOSE(측정 불량 닫힘)
  rest_no   그 일을 일으킨 휴식 번호 (다시 착용·근무 종료로 닫히면 빈칸)
  streak    그 시각의 연속 품질 보류 수
  why       CLOSE 이유: '판정 휴식 품질 통과' / '다시 착용 1분 유효 IBI' / '근무 종료'. GUIDE·OPEN 은 보류 이유
"""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import pandas as pd

from .recovery import HOLD, HOLD_CONTACT, HOLD_IRREGULAR

GUIDE, OPEN, CLOSE = "GUIDE", "OPEN", "CLOSE"
CLOSE_REST, CLOSE_REWEAR, CLOSE_DAY_END = "판정 휴식 품질 통과", "다시 착용 1분 유효 IBI", "근무 종료"
QUALITY_HOLDS = (HOLD_CONTACT, HOLD_IRREGULAR)
COLUMNS = ["at", "action", "rest_no", "streak", "why"]


@dataclass(frozen=True)
class PoorSettings:
    guide_after: int = 2              # 2번째 연속 품질 보류 → 착용 안내
    open_after: int = 3               # 3번째 → MEASUREMENT_POOR
    rewear_window_s: float = 60       # 다시 착용 1분
    rewear_valid_ratio: float = 0.7   # 유효 IBI 70% (회복 판정 품질 기준과 같음)
    rewear_min_beats: int = 40        # 1분 창에 박동이 이보다 적으면 보지 않음 (임시값)


def decided_at(r) -> pd.Timestamp:
    """휴식의 판정 시각: 채점 구간 끝. 회복 시작을 못 찾았으면 휴식 시각 T."""
    start, scored = getattr(r, "recovery_start", pd.NaT), getattr(r, "scored_s", np.nan)
    if pd.notna(start) and pd.notna(scored):
        return pd.Timestamp(start) + pd.Timedelta(seconds=float(scored))
    return pd.Timestamp(r.rest_time)


def is_quality_hold(r) -> bool:
    return r.verdict == HOLD and r.hold_reason in QUALITY_HOLDS


def rewear_time(beats: pd.DataFrame, after: pd.Timestamp, before: pd.Timestamp | None,
                settings: PoorSettings | None = None) -> pd.Timestamp | None:
    """after 뒤 '다시 차고 1분 동안 유효 IBI 70%'를 처음 채운 시각 (before 전까지). 없으면 None."""
    st = settings or PoorSettings()
    if beats is None or beats.empty:
        return None
    b = beats[beats["t"] > after]
    if before is not None:
        b = b[b["t"] < before]
    if b.empty:
        return None
    s = b.sort_values("t").set_index("t")["valid"].astype(float)
    win = f"{int(st.rewear_window_s)}s"
    n, ratio = s.rolling(win).count(), s.rolling(win).mean()
    ok = (n >= st.rewear_min_beats) & (ratio >= st.rewear_valid_ratio) & \
         (s.index >= after + pd.Timedelta(seconds=st.rewear_window_s))
    hit = ok[ok]
    return hit.index[0] if len(hit) else None


def measurement_poor(events: pd.DataFrame, beats: pd.DataFrame | None, day_end: pd.Timestamp | None,
                     settings: PoorSettings | None = None) -> pd.DataFrame:
    """한 근무일 휴식 요약(시간 순) → 착용 안내·측정 불량 열림·닫힘 표. day_end 는 근무 종료(마지막 기록) 시각."""
    st = settings or PoorSettings()
    out: list[dict] = []
    if events is None or events.empty:
        return pd.DataFrame(columns=COLUMNS)
    streak, opened = 0, None

    def add(at, action, rest_no, why):
        out.append({"at": at, "action": action, "rest_no": rest_no, "streak": streak, "why": why})

    for r in events.sort_values("rest_time").itertuples(index=False):
        at = decided_at(r)
        if opened is not None:
            t = rewear_time(beats, opened, at, st)
            if t is not None:
                streak, opened = 0, None
                add(t, CLOSE, np.nan, CLOSE_REWEAR)
        if is_quality_hold(r):
            streak += 1
            if streak == st.guide_after:
                add(at, GUIDE, r.rest_no, r.hold_reason)
            if streak >= st.open_after and opened is None:
                opened = at
                add(at, OPEN, r.rest_no, r.hold_reason)
        elif bool(r.judgeable):
            streak = 0
            if opened is not None:
                opened = None
                add(at, CLOSE, r.rest_no, CLOSE_REST)
        # 그 밖의 휴식(미착용 보류·휴식 미확인·부하 미달·기준선 없음·지표 없음)은 세지도 끊지도 않는다
    if opened is not None:
        t = rewear_time(beats, opened, day_end, st)
        if t is not None:
            streak = 0
            add(t, CLOSE, np.nan, CLOSE_REWEAR)
        else:
            end = day_end if day_end is not None else opened
            streak = 0
            add(end, CLOSE, np.nan, CLOSE_DAY_END)
    return pd.DataFrame(out, columns=COLUMNS)

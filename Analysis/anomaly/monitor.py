"""상시 감시(최소 안전선·맥박 신호 소실) — step-plan 13단계 '최소 안전선', 분석설계_결정사항 8-5.

개인 기준선·학습 기간과 상관없이 근무 중 모든 모드(작업·휴식·점심)에서 돈다. 후보가 나면 폰은 `VITAL_ANOMALY`
(워치 10초 취소)로 보내고, 판정 근거(rule)로 회복 판정과 구분한다. 새 사유 코드는 만들지 않는다.
상시 감시 알림이 난 날의 휴식은 학습 기간 셈과 기준선 학습에서 뺀다(2026-11-16) — alert_dates 가 그 날짜를 준다.
폰 Kotlin 이식의 기준이다.

최소 안전선 (min_safety_line)
  기준 = 180 − 나이 (나이 = 그날 연도 − 생년, 시간대 보정 없음). 생년이 없으면 판정하지 않는다(step-plan 13단계).
  유효 HR(status 1, > 0)만 보고, 기준을 넘은 값부터 기준 이하인 유효 값이 나오기 전까지를 한 줄로 센다(8-5).
  사이에 유효 HR 이 빈 시간(측정 쉼 15초, 무효 HR −10 신호 약함 등)은 넘은 시간에 넣는다. 다만
    - 빈 시간이 max_gap_s(60초)를 넘으면 줄을 끊는다. 15초 쉼 + PPG 다시 켠 뒤 HR 이 잡히는 시간(최대 27초)은
      이어 세고, 그보다 긴 공백을 넘은 시간으로 메우지 않는다. 이 값은 B-5, 2026-12-01 팀 결정으로 60초 확정이다
      (현장 데이터가 생기면 다시 봄, PR #243). 값만 바꿔 다시 볼 수 있게 설정으로 둔다. 계단 세트 계산(8-5)은 30초로 끊어도 결과가 같았다.
      계단 부하 블록에서는 연속 무효가 120초를 넘는 경우가 있어 60초면 운반 중 줄이 끊길 수 있다(safety_line_gap.py, 11-19)
    - 그 사이 미착용 줄(HR status −3)이 있으면 끊는다
  후보 (줄마다 한 번, 먼저 오는 쪽):
    LONG   줄이 long_s(5분) 이어짐
    STILL  1분 요약 활동 등급 0·1(정지·가벼움) 분에 든 표본만 이어서 still_s(1분) 넘음 (2026-11-18).
           등급 2(활동)·−1(칸 모자람) 분의 표본이 오면 이 셈만 새로 시작한다(줄은 이어짐)
  후보가 난 뒤 같은 줄이 이어져도 다시 내지 않는다. 다시 알리는 것은 폰이 막는다(C-2, 2026-11-26 팀 결정: 생체 이상 사유가
  열려 있는 동안, 곧 관리자 대응 완료 전에는 다시 알리지 않음, docs/guide.md "팀이 결정해야 할 사항"의 C-2 줄).

맥박 신호 소실 (pulse_loss) — 1차: 상태 코드와 가속도 (원시 PPG 링 버퍼는 2차)
  유효 HR 과 유효 IBI 박동(resilience.ibi 필터를 통과한 박동)이 둘 다 없는 간격에서,
    잰 시간(가속도 줄이 들어온 초, features.measured_s 와 같은 기준) pulse_measured_s(60초) 또는
    벽시계 pulse_wall_s(90초) 중 먼저 닿는 시각에 후보를 낸다. SpO2 구간은 둘 다에서 뺀다
    (PPG 를 꺼 HR 이 없는 게 정상이고, 가속도는 계속 올 수 있다. PR #116 리뷰 1번).
  이 값은 주말 평상시 시범의 분석 쪽 제안(처음 사양은 "30~60초")이었고, 2026-12-01 팀 결정(A-3)으로 그대로 쓴다.
  심정지를 잡는 안전선이라 늦게 잡지 않는다(분석설계_결정사항 8-6). 대신 작업자가 취소한 맥박 신호 소실은 그날을
  학습 제외로 세지 않는다(recovery_events.py forgiven_incidents, 폰 PR #237).
  센서 줄(가속도·PPG·HR)이 max_silence_s(30초, 임시값) 넘게 하나도 없으면 간격을 거기서 끊는다(PR #116 리뷰 2번).
    끊긴 동안은 연결 끊김·측정 멈춤이라 기기 사유가 맡는다. 앞 조각은 끊기기 전 마지막 줄에서 닫히고(그 전에 기준에
    닿았으면 후보), 뒤 조각은 줄이 다시 들어온 시각부터 새로 센다. 30초는 측정 쉼 15초 + PPG 다시 켜는 3~5초보다 길고
    연결 끊김 알림 60초보다 짧다. bio_data 계단 세트·주말 105/15 수집에서 정상 공백은 가장 길어야 21초였다(11-19).
  후보로 치지 않는 간격:
    - 그 사이 미착용 줄(HR status −3)이 있음 (점심에 벗어 둔 시간 포함. 미착용은 기기 사유로 따로 다룬다)
    - 후보 시각까지의 10초 가속도 SD 중앙값이 still_sd(정지 경계 = config accel.grade_edges 앞 값, 기본 60) 이상
      (움직이고 있음. 1분 요약 활동 등급과 같은 경계를 쓴다, PR #116 리뷰 3번)
    - 가속도 칸이 하나도 없음 (가속도만 멈춤 등으로 움직임을 가릴 수 없음)
  다시 보기 (RECHECK, 2026-12-08 팀 결정): 위 첫 검사에서 거른 간격도 유효 값이 돌아올 때까지 매초 다시 본다.
    마지막으로 움직인 10초 칸(SD ≥ still_sd)이 끝난 시각부터 잰 시간 pulse_measured_s(60초) 또는 벽시계 pulse_wall_s(90초)
    (둘 다 SpO2 뺌, 첫 검사와 같은 셈)가 차고, 그 사이 가속도 칸이 pulse_recheck_bins(5, 60초면 6칸 중 5칸) 개 이상
    실제로 있으면 후보를 낸다. 움직인 칸이 없으면 간격 시작부터 센다. 첫 검사는 60초가 움직이는 중에 차면 그 간격을
    버려서, 계단을 오르는 동안 심박을 놓치다 쓰러지면 울리지 않았다(troubleshooting 2026-12-08 계단 뒤 워치 공백).
    빠진 칸(표본 min_samples 미만)은 가만히로 세지 않는다(PR #274 리뷰). 계단 뒤 앉아서 심박이 60초 안에 돌아오면
    울리지 않는다(HALO 27근무에 +2건, 둘 다 작업 중)
  데이터 마지막 유효 값 뒤 ~ 마지막 센서 줄까지의 간격도 본다(쓰러진 뒤 기록이 끝난 경우).
  첫 유효 값 앞(측정을 켠 직후)은 보지 않는다.

출력 표 (COLUMNS): 후보 1건 = 1행
  kind       MIN_SAFETY(최소 안전선) / PULSE_LOSS(맥박 신호 소실)
  rule       LONG / STILL / MEASURED / WALL / RECHECK — 후보를 낸 조건
  start      줄(또는 간격)이 시작한 시각, fired_at 후보 시각, end 줄·간격이 끝난 시각
  segment    fired_at 의 측정 모드 (구간을 주지 않으면 빈칸)
  threshold  180 − 나이 (맥박 소실은 빈칸)
  hr_peak    줄 안 최고 유효 HR (맥박 소실은 빈칸)
  measured_s, wall_s  맥박 소실: 후보 시각까지 잰 초·벽시계 초(SpO2 뺌, RECHECK 는 마지막 움직임 뒤부터). 최소 안전선: 후보까지 걸린 초(wall_s)
  acc_sd     후보 시각까지 10초 가속도 SD 중앙값 (RECHECK 는 마지막 움직임 뒤 칸만)
"""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import pandas as pd

from resilience.metrics import ACC_GRADE_EDGES, OFF_BODY_STATUS, acc_std_bins, hr_series

from .features import check_grade_edges
from .recovery import DaySignals, day_signals
from .schedule import SPO2, Interval

MIN_SAFETY, PULSE_LOSS = "MIN_SAFETY", "PULSE_LOSS"
LONG, STILL, MEASURED, WALL, RECHECK = "LONG", "STILL", "MEASURED", "WALL", "RECHECK"
COLUMNS = ["kind", "rule", "start", "fired_at", "end", "segment", "threshold", "hr_peak", "measured_s", "wall_s", "acc_sd"]


@dataclass(frozen=True)
class MonitorSettings:
    hr_ceiling_base: int = 180          # 최소 안전선 = 180 − 나이 (ACGIH 열 스트레스 기준)
    long_s: float = 300                 # 5분 이어서 넘으면 (2026-12-01 팀 결정, 11-17의 10분에서 처음 값으로 되돌림)
    still_s: float = 60                 # 정지·가벼움 분에서는 1분 (2026-11-18)
    still_grades: tuple[int, ...] = (0, 1)
    max_gap_s: float = 60               # 유효 HR 이 이보다 오래 비면 줄을 끊음 (2026-12-01 팀 결정 B-5로 60초 확정)
    pulse_measured_s: float = 60        # 맥박 소실: 잰 시간 60초 (2026-12-01 팀 결정 A-3으로 유지)
    pulse_wall_s: float = 90            #   또는 벽시계 90초(SpO2 뺌) 중 먼저
    still_sd: float = ACC_GRADE_EDGES[0]  # 10초 가속도 SD 중앙값이 이 값 미만이면 움직임 없음 (from_config 는 accel.grade_edges[0])
    max_silence_s: float = 30           # 맥박 소실: 센서 줄이 이보다 오래 없으면 간격을 끊음 (임시값, PR #116 리뷰 2번)
    pulse_recheck_bins: int = 5         # 다시 보기: 마지막 움직임 뒤 실제로 있어야 하는 10초 가속도 칸 (2026-12-08, 6칸 중 5칸)
    bin_s: float = 10                   # 10초 가속도 칸 길이 (from_config 는 accel.bin_s)

    @classmethod
    def from_config(cls, accel_cfg: dict | None, **kw) -> "MonitorSettings":
        """still_sd 를 config accel.grade_edges 의 정지 경계로 맞춘다. 1분 요약 활동 등급과 같은 경계를 써야
        한 분이 등급으로는 가벼움, 맥박 소실로는 정지가 되지 않는다 (PR #116 리뷰 3번). 없으면 기본 경계."""
        e = (accel_cfg or {}).get("grade_edges")
        kw.setdefault("bin_s", (accel_cfg or {}).get("bin_s", 10))
        return cls(still_sd=check_grade_edges(ACC_GRADE_EDGES if e is None else e)[0], **kw)


def _empty() -> pd.DataFrame:
    return pd.DataFrame(columns=COLUMNS)


def _off_between(off_t: np.ndarray, a: np.datetime64, b: np.datetime64) -> bool:
    """정렬한 미착용 시각 off_t 중 a < t < b 인 것이 있나 (searchsorted, PR #116 리뷰 7번)."""
    return bool(np.searchsorted(off_t, b, side="left") > np.searchsorted(off_t, a, side="right"))


def _sd10(rows: pd.DataFrame, accel_cfg: dict | None) -> pd.Series:
    """10초 가속도 SD (accel_cfg 가 없으면 빈 Series). 빈 결과도 acc_std_bins 처럼 시각 인덱스로 둔다."""
    if not accel_cfg:
        return pd.Series(dtype=float, index=pd.DatetimeIndex([]))
    return acc_std_bins(rows, accel_cfg.get("bin_s", 10), accel_cfg.get("min_samples", 25))


def _segment_at(t: pd.Timestamp, intervals: list[Interval]) -> str:
    for iv in intervals:
        if iv.start <= t < iv.end:
            return iv.segment
    return ""


def _acc_median(sd10: pd.Series, a: pd.Timestamp, b: pd.Timestamp) -> float:
    if sd10.empty:
        return float("nan")
    v = sd10[(sd10.index >= a) & (sd10.index < b)]
    return float(v.median()) if len(v) else float("nan")


def minute_grades(minutes: pd.DataFrame | None) -> pd.Series:
    """1분 요약(features.window_features)의 minute → grade. 없으면 빈 Series (STILL 규칙이 돌지 않음)."""
    if minutes is None or minutes.empty:
        return pd.Series(dtype=int)
    return pd.Series(minutes["grade"].astype(int).to_numpy(), index=pd.DatetimeIndex(minutes["minute"]))


def _grade_of(times: pd.Series, grades: pd.Series) -> np.ndarray:
    """각 시각이 든 1분 칸의 등급 (칸 시작 ≤ t < 칸 시작 + 1분). 어느 칸에도 없으면 −1."""
    if grades.empty:
        return np.full(len(times), -1)
    idx = grades.index.searchsorted(pd.DatetimeIndex(times), side="right") - 1
    ok = (idx >= 0)
    starts = grades.index[np.clip(idx, 0, None)]
    ok &= (pd.DatetimeIndex(times) - starts) < pd.Timedelta(minutes=1)
    return np.where(ok, grades.to_numpy()[np.clip(idx, 0, None)], -1)


def min_safety_line(rows: pd.DataFrame, birth_year: int | None, minutes: pd.DataFrame | None = None,
                    intervals: list[Interval] | None = None, accel_cfg: dict | None = None,
                    settings: MonitorSettings | None = None, *, hr: pd.DataFrame | None = None,
                    sd10: pd.Series | None = None) -> pd.DataFrame:
    """최소 안전선 후보 표. 생년이 없거나 유효 HR 이 없으면 빈 표.
    hr·sd10: 이미 구한 hr_series(rows)·10초 가속도 SD (monitor_events 가 하루 한 번 구해 넘김, PR #116 리뷰 6번)."""
    st = settings or MonitorSettings.from_config(accel_cfg)
    if not birth_year or rows.empty:
        return _empty()
    hr = (hr_series(rows) if hr is None else hr).sort_values("t")
    if hr.empty:
        return _empty()
    year = int(hr["t"].iloc[0].year)
    thr = st.hr_ceiling_base - (year - int(birth_year))
    off_t = np.sort(hr.loc[hr["hr_device_status"].eq(OFF_BODY_STATUS), "t"].to_numpy())
    ok = hr[hr["usable"]]
    if ok.empty:
        return _empty()
    t = pd.DatetimeIndex(ok["t"])
    t64 = t.to_numpy()
    v = ok["hr_device"].to_numpy(dtype=float)
    g = _grade_of(t, minute_grades(minutes))
    sd10 = _sd10(rows, accel_cfg) if sd10 is None else sd10
    max_gap = pd.Timedelta(seconds=st.max_gap_s)
    out = []
    run = None   # dict: start, last, last64, peak, fired, still_start

    def close(r, end):
        if r and r["fired"]:
            fired_at, rule = r["fired"]
            out.append({"kind": MIN_SAFETY, "rule": rule, "start": r["start"], "fired_at": fired_at, "end": end,
                        "segment": _segment_at(fired_at, intervals or []), "threshold": thr, "hr_peak": r["peak"],
                        "measured_s": np.nan, "wall_s": (fired_at - r["start"]).total_seconds(),
                        "acc_sd": _acc_median(sd10, r["start"], fired_at)})

    for i in range(len(t)):
        ti = t[i]
        if run is not None:
            if ti - run["last"] > max_gap or (len(off_t) and _off_between(off_t, run["last64"], t64[i])):
                close(run, run["last"])
                run = None
        if v[i] <= thr:
            if run is not None:
                close(run, ti)
                run = None
            continue
        if run is None:
            run = {"start": ti, "last": ti, "last64": t64[i], "peak": v[i], "fired": None, "still_start": None}
        run["last"], run["last64"], run["peak"] = ti, t64[i], max(run["peak"], v[i])
        if g[i] in st.still_grades:
            if run["still_start"] is None:
                run["still_start"] = ti
        else:
            run["still_start"] = None
        if run["fired"] is None:
            if (ti - run["start"]).total_seconds() >= st.long_s:
                run["fired"] = (ti, LONG)
            elif run["still_start"] is not None and (ti - run["still_start"]).total_seconds() >= st.still_s:
                run["fired"] = (ti, STILL)
    close(run, run["last"] if run else None)
    return pd.DataFrame(out, columns=COLUMNS) if out else _empty()


def pulse_loss(rows: pd.DataFrame, ibi_cfg: dict, accel_cfg: dict, intervals: list[Interval] | None = None,
               settings: MonitorSettings | None = None, *, signals: DaySignals | None = None,
               sd10: pd.Series | None = None) -> pd.DataFrame:
    """맥박 신호 소실 후보 표.
    signals·sd10: 이미 구한 하루 HR·필터한 박동(recovery.day_signals)·10초 가속도 SD. 주지 않으면 여기서 구한다
    (박동 추출·필터를 하루 한 번만 돌리려고, PR #116 리뷰 6번)."""
    st = settings or MonitorSettings.from_config(accel_cfg)
    if rows.empty:
        return _empty()
    sig = signals or day_signals(rows, ibi_cfg)
    hr, beats = sig.hr, sig.beats
    ev = pd.DatetimeIndex(hr.loc[hr["usable"], "t"])
    if len(beats):
        ev = ev.union(pd.DatetimeIndex(beats.loc[beats["valid"].astype(bool), "t"]))
    ev = ev.sort_values()
    if len(ev) == 0:
        return _empty()
    off_t = np.sort(hr.loc[hr["hr_device_status"].eq(OFF_BODY_STATUS), "t"].to_numpy())
    acc_cols = [c for c in ("acc_x", "acc_y", "acc_z") if c in rows]
    acc_rows = rows.loc[rows[acc_cols].notna().any(axis=1), "t"] if acc_cols else rows["t"].iloc[:0]
    acc_sec = pd.DatetimeIndex(acc_rows.dt.floor("s").unique()).sort_values()
    sensor_cols = [c for c in ("acc_x", "ppg_green", "hr_device", "hr_device_status") if c in rows]
    sensor_t = pd.DatetimeIndex(rows.loc[rows[sensor_cols].notna().any(axis=1), "t"]).sort_values()
    data_end = sensor_t.max() if len(sensor_t) else pd.NaT
    # 센서 줄이 max_silence_s 넘게 없는 곳 (연결 끊김·측정 멈춤): 앞 줄 시각, 다음 줄 시각
    # asi8 는 pandas 3 에서 us 단위일 수 있어 쓰지 않는다 (troubleshooting 2026-11-16_pandas3_시각단위_us)
    quiet_s = (sensor_t[1:] - sensor_t[:-1]).total_seconds().to_numpy() if len(sensor_t) > 1 else np.array([])
    long_quiet = np.flatnonzero(quiet_s > st.max_silence_s)
    silences = [(sensor_t[i], sensor_t[i + 1]) for i in long_quiet]
    sd10 = _sd10(rows, accel_cfg) if sd10 is None else sd10
    spo2 = [(iv.start, iv.end) for iv in (intervals or []) if iv.segment == SPO2]
    need = min(st.pulse_measured_s, st.pulse_wall_s)

    gaps = list(zip(ev[:-1], ev[1:], [True] * (len(ev) - 1)))
    if pd.notna(data_end) and data_end > ev[-1]:
        gaps.append((ev[-1], data_end, False))   # 마지막 유효 값 뒤 ~ 기록 끝 (끝이 열린 간격)
    out = []
    for a, b, closed in gaps:
        if (b - a).total_seconds() < need:
            continue
        if len(off_t) and _off_between(off_t, a.to_datetime64(), b.to_datetime64()):
            continue   # 미착용과 겹침 → 맥박 소실이 아님
        for pa, pb, pclosed in _split_at_silences(a, b, closed, silences):
            row = _pulse_loss_piece(pa, pb, pclosed, acc_sec, spo2, sd10, intervals, st)
            if row:
                out.append(row)
    return pd.DataFrame(out, columns=COLUMNS) if out else _empty()


def _split_at_silences(a, b, closed, silences):
    """간격 (a, b) 를 센서 줄이 오래 없는 곳에서 끊는다. 끊긴 앞 조각은 끊기기 전 마지막 줄에서 닫히고,
    뒤 조각은 줄이 다시 들어온 시각부터 새로 센다 (끊긴 동안은 연결 끊김 사유가 맡는다)."""
    pieces, cur = [], a
    for s0, s1 in silences:
        if s1 <= a or s0 >= b:
            continue
        if s0 > cur:
            pieces.append((cur, s0, True))
        cur = max(cur, s1)
    if cur < b:
        pieces.append((cur, b, closed))
    return pieces


def _pulse_loss_piece(a, b, closed, acc_sec, spo2, sd10, intervals, st):
    """끊긴 조각 하나의 맥박 소실 후보 (없으면 None)."""
    if (b - a).total_seconds() < min(st.pulse_measured_s, st.pulse_wall_s):
        return None
    secs = pd.date_range(a.floor("s") + pd.Timedelta(seconds=1), b.floor("s"), freq="1s")
    if len(secs) == 0:
        return None
    in_spo2 = np.zeros(len(secs), dtype=bool)
    for s0, s1 in spo2:
        in_spo2 |= (secs > s0) & (secs <= s1)
    # SpO2 동안은 PPG 를 꺼 HR 이 없는 게 정상이라 잰 시간·벽시계 둘 다에서 뺀다 (PR #116 리뷰 1번)
    measured = np.cumsum(secs.isin(acc_sec) & ~in_spo2)
    wall = np.cumsum(~in_spo2)
    hit = np.flatnonzero((measured >= st.pulse_measured_s) | (wall >= st.pulse_wall_s))
    if len(hit) == 0:
        return None
    k = hit[0]
    fired_at = secs[k]
    if fired_at >= b and closed:
        return None
    acc = _acc_median(sd10, a, fired_at)
    if not (acc < st.still_sd):
        # 움직이고 있거나 가속도가 없어 가릴 수 없음 → 유효 값이 돌아올 때까지 다시 본다 (2026-12-08)
        return _pulse_recheck(a, b, closed, secs, in_spo2, measured, wall, k, sd10, intervals, st)
    rule = MEASURED if measured[k] >= st.pulse_measured_s else WALL
    return {"kind": PULSE_LOSS, "rule": rule, "start": a, "fired_at": fired_at, "end": b if closed else pd.NaT,
            "segment": _segment_at(fired_at, intervals or []), "threshold": np.nan, "hr_peak": np.nan,
            "measured_s": int(measured[k]), "wall_s": int(wall[k]), "acc_sd": acc}


def _pulse_recheck(a, b, closed, secs, in_spo2, measured, wall, k0, sd10, intervals, st):
    """첫 검사(secs[k0])에서 거른 조각을 그 뒤 매초 다시 본다 (맨 위 '다시 보기'). 없으면 None.
    시각 t 의 셈 시작 = [a, t) 안 마지막으로 움직인 10초 칸의 끝(없으면 a). 그 뒤 잰 초·벽시계 초가 기준에 닿고
    셈 시작 ~ t 사이 가속도 칸이 pulse_recheck_bins 개 이상이면 t 에 후보."""
    ks = np.arange(k0 + 1, len(secs))
    ks = ks[~in_spo2[ks]]                         # SpO2 동안은 PPG 를 꺼 HR 이 없는 게 정상
    if closed:
        ks = ks[secs[ks] < b]
    v = sd10[(sd10.index >= a) & (sd10.index < b)] if not sd10.empty else sd10
    if len(ks) == 0 or len(v) < st.pulse_recheck_bins:
        return None
    bins = v.index
    moving_end = bins[v.to_numpy() >= st.still_sd] + pd.Timedelta(seconds=st.bin_s)
    t = secs[ks]
    # 칸 시작 < t 인 움직인 칸 수 (칸 시작 = 칸 끝 − bin_s)
    j = (moving_end - pd.Timedelta(seconds=st.bin_s)).searchsorted(t, side="left")
    sf = pd.DatetimeIndex([moving_end[i - 1] if i > 0 else a for i in j])
    p = secs.searchsorted(sf, side="right") - 1   # 셈 시작까지 든 초
    m0 = np.where(p >= 0, measured[np.maximum(p, 0)], 0)
    w0 = np.where(p >= 0, wall[np.maximum(p, 0)], 0)
    ms, ws = measured[ks] - m0, wall[ks] - w0
    n_bins = bins.searchsorted(t, side="left") - bins.searchsorted(sf, side="left")
    ok = np.flatnonzero(((ms >= st.pulse_measured_s) | (ws >= st.pulse_wall_s)) & (n_bins >= st.pulse_recheck_bins))
    if len(ok) == 0:
        return None
    i = ok[0]
    fired_at = t[i]
    return {"kind": PULSE_LOSS, "rule": RECHECK, "start": a, "fired_at": fired_at, "end": b if closed else pd.NaT,
            "segment": _segment_at(fired_at, intervals or []), "threshold": np.nan, "hr_peak": np.nan,
            "measured_s": int(ms[i]), "wall_s": int(ws[i]), "acc_sd": _acc_median(sd10, sf[i], fired_at)}


def monitor_events(rows: pd.DataFrame, ibi_cfg: dict, accel_cfg: dict, *, birth_year: int | None,
                   minutes: pd.DataFrame | None = None, intervals: list[Interval] | None = None,
                   settings: MonitorSettings | None = None, signals: DaySignals | None = None) -> pd.DataFrame:
    """하루 상시 감시 후보 (최소 안전선 + 맥박 신호 소실), 후보 시각 순.
    minutes: 1분 요약 또는 활동 등급만(features.activity_grades). signals: recovery.day_signals(rows) 를 이미 구했으면
    넘긴다. HR·박동·10초 가속도 SD 를 하루 한 번만 구해 두 판정이 같이 쓴다 (PR #116 리뷰 6번)."""
    st = settings or MonitorSettings.from_config(accel_cfg)
    if rows.empty:
        return _empty()
    sig = signals or day_signals(rows, ibi_cfg)
    sd10 = _sd10(rows, accel_cfg)
    parts = [min_safety_line(rows, birth_year, minutes, intervals, accel_cfg, st, hr=sig.hr, sd10=sd10),
             pulse_loss(rows, ibi_cfg, accel_cfg, intervals, st, signals=sig, sd10=sd10)]
    parts = [p for p in parts if not p.empty]
    if not parts:
        return _empty()
    return pd.concat(parts, ignore_index=True).sort_values("fired_at", ignore_index=True)


def alert_dates(events: pd.DataFrame) -> set[str]:
    """후보가 난 근무일(YYYY-MM-DD). 이 날의 휴식은 학습 기간 셈·기준선 학습에서 뺀다.
    폰에서는 작업자가 10초 안에 취소한 후보도 알림이 난 것으로 볼지 정하지 않았다 — 여기서는 후보가 나면 그날을 뺀다
    (CSV 에는 취소 기록이 없음. 빼는 쪽이 나쁜 휴식이 기준선에 섞일 위험이 적다)."""
    if events.empty:
        return set()
    return {f"{t:%Y-%m-%d}" for t in pd.DatetimeIndex(events["fired_at"])}

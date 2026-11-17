"""휴식 요약(recovery_events) 만들기 — step-plan 13단계 3-1번, 13-A 회복 판정.

휴식 창마다 1행. 회복 시작·출발 심박·회복 지표·품질·판정을 구한다. 폰 Kotlin 이식의 기준이다.
회복 시작(walk_stop)·출발 심박(departure_peak)·절반 회복 시간(time_to_target)은 계단 세트 분석
(resilience/metrics.py)과 같은 함수를 쓴다. 지표 정의는 분석설계_결정사항 2절.

휴식 하나를 채점하는 순서 (step-plan 13단계 "만들 것: 13-A")
  1. 회복 시작 = 휴식 창(T − 2분 ~ T + 7분) 안에서 걷기가 끝난 시각 (2초 가속도 SD > 300 이 2칸 이상 이어진 마지막 칸).
     못 찾으면 '휴식 미확인'. 라벨 휴식(계단 세트)은 버튼 + 60초까지만 찾는다 (rests_from_labels)
  2. 채점 구간 = 회복 시작 ~ min(회복 시작 + 5분 10초, 휴식 창 끝). 회복 시작이 T + 1분 50초보다 늦으면 남은 시간만
     채점한다(부분 채점, partial). 남은 시간이 1분 미만이면 HRR60 도 못 구하므로 '휴식 미확인'
  3. 판정 (앞에서 걸리면 뒤는 보지 않음)
     - 휴식 창 HR 줄의 절반 이상이 미착용(−3)         → '보류', 보류 이유 '미착용' (MEASUREMENT_POOR 로 세지 않음)
     - 채점 구간 유효 IBI 70% 미만                     → '보류', 보류 이유 '접촉'(상태·범위 통과도 70% 미만) /
                                                         '박동 불규칙'(상태·범위는 통과했는데 ±20% 급변에서 떨어짐)
     - 출발 %HRR < 30 (직전 작업이 가벼움)              → '부하 미달'
     - 기준값(reference) 대비 판정 지표 하나라도 20% 이상 나쁨 → '후보', 아니면 '정상'
     기준값이 없거나 판정 지표를 하나도 못 구하면 verdict 를 비우고 notes 에 이유를 적는다
  alerted 는 앱의 10초 취소 흐름 결과다. 오프라인에서는 취소를 알 수 없으므로 후보 = '알림', 나머지 = '없음'으로 둔다

열 (휴식 1행)
  rest_no, slot            그날 몇 번째 휴식, 시간대 칸(AM / POST_LUNCH / PM, 라벨로 만든 휴식은 빈 문자열)
  rest_time                휴식 시각 T (시간표) / 휴식 버튼 시각 (라벨)
  recovery_start, start_offset_s   회복 시작과 T 에서 떨어진 초 (앞이면 음수)
  scored_s, partial        채점한 초, 부분 채점 여부
  baseline_hr, baseline_rmssd      직전 기준선 구간 마지막 90초 (근무 시작 기준선)
  departure_hr, departure_source, departure_hrr_pct   출발 심박(회복 시작 −10 ~ +30초 최고), 출처 hr / ibi, 출발 %HRR
  hr_1min, hr_3min         회복 시작 +60초 / +180초 ±5초 유효 HR 중앙값
  hrr60                    출발 심박 − hr_1min
  frac_1min, frac_3min     (출발 − hr_1min) / (출발 − 기준선), (출발 − hr_3min) / (출발 − 기준선). 상승폭 10bpm 미만이면 빈칸
  drop_1_3                 hr_1min − hr_3min
  recovery_ibi_valid_ratio, recovery_ibi_range_ratio   채점 구간 박동 중 유효(±20% 통과) / 상태·범위 통과 비율
  recovery_rmssd, rmssd_ratio      회복 2분 ~ 채점 끝 RMSSD, ÷ 기준선 RMSSD
  half_recovery_s          (출발 − 기준선)의 절반만큼 내려온 시각까지 초. 못 내려오면 빈칸
  half_recovery_over_s     못 내려왔을 때 채점한 초 ("310초 초과" = 310)
  rest_end_hr              휴식 끝 30초 유효 HR 중앙값
  spo2                     휴식 안 성공한 마지막 SpO2 (status 2, 값 > 0. 폰 WatchVitals 와 같음). 판정에 안 씀
  hold_reason, verdict, alerted, notes
"""
from __future__ import annotations

from dataclasses import dataclass, field

import numpy as np
import pandas as pd

from resilience.ibi import apply_filters, extract_beats, ratios, rmssd
from resilience.metrics import OFF_BODY_STATUS, _between, departure_peak, hr_series, time_to_target, walk_stop

from .features import tanaka_hr_max
from .schedule import BASELINE, LUNCH, REST_LATE, REST_WINDOW, SPO2, Interval

NORMAL, CANDIDATE, HOLD, LOW_LOAD, NO_REST = "정상", "후보", "보류", "부하 미달", "휴식 미확인"
VERDICTS = [NORMAL, CANDIDATE, HOLD, LOW_LOAD, NO_REST]
HOLD_CONTACT, HOLD_IRREGULAR, HOLD_OFF_WRIST = "접촉", "박동 불규칙", "미착용"
ALERT_NONE, ALERT_CANCELLED, ALERT_SENT = "없음", "취소", "알림"

# 판정 지표의 좋은 방향 (+1 = 클수록 좋음, −1 = 작을수록 좋음)
DIRECTIONS = {"rmssd_ratio": 1, "frac_1min": 1, "frac_3min": 1, "hrr60": 1, "drop_1_3": 1, "half_recovery_s": -1}

COLUMNS = ["rest_no", "slot", "rest_time", "recovery_start", "start_offset_s", "scored_s", "partial",
           "baseline_hr", "baseline_rmssd", "departure_hr", "departure_source", "departure_hrr_pct",
           "hr_1min", "hr_3min", "hrr60", "frac_1min", "frac_3min", "drop_1_3",
           "recovery_ibi_valid_ratio", "recovery_ibi_range_ratio", "recovery_rmssd", "rmssd_ratio",
           "half_recovery_s", "half_recovery_over_s", "rest_end_hr", "spo2",
           "hold_reason", "verdict", "alerted", "notes"]
DAY_COLUMNS = ["shift_start", "baseline_hr", "baseline_rmssd", "lunch_start", "rests",
               *[f"n_{v}" for v in VERDICTS]]


@dataclass(frozen=True)
class Rest:
    """채점할 휴식 하나."""
    t: pd.Timestamp        # 휴식 시각 T
    lo: pd.Timestamp       # 회복 시작을 찾는 창 시작 (T − 2분)
    hi: pd.Timestamp       # 휴식 창 끝 = 채점 상한 (T + 7분, 라벨 휴식은 휴식 블록 끝이 더 이르면 그 시각)
    end: pd.Timestamp      # 휴식 끝 (T + m / 휴식 블록 끝). 휴식 끝 심박·SpO2 를 여기까지 본다
    slot: str = ""
    search_hi: pd.Timestamp | None = None   # 회복 시작을 찾는 창 끝. 없으면 hi (시간표 휴식)


@dataclass
class RecoverySettings:
    score_s: int = 310               # 회복 시작부터 5분 10초 채점
    min_score_s: int = 60            # 채점할 시간이 이보다 짧으면 휴식 미확인 (HRR60 을 못 구함)
    window_before_s: int = 120       # 라벨 휴식의 창: 버튼 − 2분 ~
    window_after_s: int = 420        # ~ 버튼 + 7분
    label_search_after_s: int = 60   # 라벨 휴식은 회복 시작을 버튼 + 60초까지만 찾는다 (계단 세트 analyze.py 의 anchor_after_s 와 같음).
                                     # 끝까지 찾으면 회복 5분 뒤 걸어 나간 시각이 '마지막 걷기'로 잡힌다 (11-13 P2·P4 오전)
    baseline_tail_s: int = 90        # 기준선 = 구간 마지막 90초
    rest_end_s: int = 30             # 휴식 끝 심박 = 끝 30초
    min_hrr_pct: float = 30.0        # 출발 %HRR 이 이보다 작으면 부하 미달
    ibi_min_valid: float = 0.7       # 채점 구간 유효 IBI 비율 하한 (아니면 보류)
    off_wrist_ratio: float = 0.5     # 휴식 창 HR 줄 중 미착용 비율이 이 이상이면 보류(미착용)
    rule_metrics: tuple[str, ...] = ("rmssd_ratio", "frac_1min")   # 회복 규칙 판정 지표 (임시, 32세트로 정함)
    rule_drop: float = 0.20          # 기준값 대비 이만큼 나쁘면 후보 (임시값)
    spo2_ok_status: int = 2          # SDK SpO2 측정 완료 (폰 WatchVitals.SPO2_STATUS_VALID)


def rests_from_schedule(intervals: list[Interval]) -> list[Rest]:
    """day_schedule 구간에서 휴식 목록. T 는 휴식 창에 담긴 rest_at. 휴식 끝 = 휴식 창 뒤로 이어지는 SpO2(T + 7분부터 45초)·
    휴식 후반 구간의 끝 (점심·근무 끝에서 잘리면 거기까지)."""
    out = []
    for i, iv in enumerate(intervals):
        if iv.segment != REST_WINDOW:
            continue
        end, j = iv.end, i + 1
        while j < len(intervals) and intervals[j].segment in (SPO2, REST_LATE) and intervals[j].start == end:
            end, j = intervals[j].end, j + 1
        t = iv.rest_at if iv.rest_at is not None else iv.start + pd.Timedelta(minutes=2)
        out.append(Rest(t, iv.start, iv.end, end, iv.slot))
    return out


def rests_from_labels(intervals: list[Interval], st: RecoverySettings | None = None) -> list[Rest]:
    """segments_from_labels 구간에서 휴식 목록. '휴식' 버튼 시각을 T 로 보고, 창은 T − 2분 ~ min(T + 7분, 블록 끝)."""
    st = st or RecoverySettings()
    out = []
    for iv in intervals:
        if iv.segment != REST_WINDOW:
            continue
        t = iv.start
        hi = min(t + pd.Timedelta(seconds=st.window_after_s), iv.end)
        search_hi = min(t + pd.Timedelta(seconds=st.label_search_after_s), iv.end)
        out.append(Rest(t, t - pd.Timedelta(seconds=st.window_before_s), hi, iv.end, iv.slot, search_hi))
    return out


@dataclass
class _Baseline:
    start: pd.Timestamp | None = None
    hr: float = np.nan
    rmssd: float = np.nan
    notes: list[str] = field(default_factory=list)


def baseline_before(t: pd.Timestamp, intervals: list[Interval], hr_ok: pd.DataFrame, beats: pd.DataFrame,
                    tail_s: int, min_pairs: int) -> _Baseline:
    """t 이전에 끝난 가장 최근 BASELINE 구간의 마지막 tail_s 초 HR 중앙값·RMSSD. 없으면 빈 값."""
    prev = [iv for iv in intervals if iv.segment == BASELINE and iv.end <= t]
    if not prev:
        return _Baseline(notes=["앞에 기준선 구간 없음"])
    iv = max(prev, key=lambda iv: iv.end)
    a = max(iv.start, iv.end - pd.Timedelta(seconds=tail_s))
    h = hr_ok.loc[(hr_ok["t"] >= a) & (hr_ok["t"] < iv.end), "hr_device"]
    r, _ = rmssd(_between(beats, a, iv.end), min_pairs)
    b = _Baseline(iv.start, float(h.median()) if len(h) else np.nan, r)
    if not len(h):
        b.notes.append("기준선 유효 HR 없음")
    return b


def _hr_at(hw: pd.DataFrame, c: pd.Timestamp, half: float) -> float:
    w = _between(hw, c - pd.Timedelta(seconds=half), c + pd.Timedelta(seconds=half))
    v = w.loc[w["usable"], "hr_device"]
    return float(v.median()) if len(v) else np.nan


def _frac(dep: float, hr_at: float, base: float, min_rise: float) -> float:
    rise = dep - base
    if np.isnan(rise) or rise < min_rise or np.isnan(hr_at):
        return np.nan
    return (dep - hr_at) / rise


def judge(row: dict, reference: dict | None, st: RecoverySettings) -> tuple[str, str]:
    """회복 규칙: 판정 지표 중 하나라도 기준값 대비 rule_drop 이상 나쁘면 후보. (verdict, note)"""
    if not reference:
        return "", "기준값 없음 (정상/후보 판정 안 함)"
    worse, used = [], []
    for k in st.rule_metrics:
        v, ref = row.get(k), reference.get(k)
        if ref is None or v is None or pd.isna(v) or pd.isna(ref) or ref == 0:
            continue
        used.append(k)
        change = (v - ref) / abs(ref) * DIRECTIONS.get(k, 1)   # 음수 = 나빠짐
        if change <= -st.rule_drop:
            worse.append(f"{k} {change:+.0%}")
    if not used:
        return "", "판정 지표를 못 구함"
    return (CANDIDATE, "기준 대비 " + ", ".join(worse)) if worse else (NORMAL, "")


def recovery_events(rows: pd.DataFrame, rests: list[Rest], intervals: list[Interval], ibi_cfg: dict,
                    windows: dict, *, birth_year: int | None = None, reference: dict | None = None,
                    settings: RecoverySettings | None = None) -> pd.DataFrame:
    """원시 줄 + 휴식 목록 → 휴식 1행.

    intervals: 기준선 구간을 찾는 데 쓴다 (day_schedule 또는 segments_from_labels)
    windows: config windows (walk_std, peak_*, hr_1min_s 등 계단 세트 분석과 같은 값)
    reference: 판정 지표 기준값 {지표: 값} (직업군 기준선). 없으면 verdict 의 정상/후보를 비운다
    """
    st = settings or RecoverySettings()
    W = windows
    hr = hr_series(rows)
    hr_ok = hr[hr["usable"]]
    beats = apply_filters(extract_beats(rows), **ibi_cfg)
    spo2 = pd.to_numeric(rows["spo2"], errors="coerce") if "spo2" in rows else pd.Series(np.nan, index=rows.index)
    spo2_st = pd.to_numeric(rows["spo2_status"], errors="coerce") if "spo2_status" in rows else spo2 * np.nan
    spo2_rows = rows.loc[spo2.gt(0) & spo2_st.eq(st.spo2_ok_status), ["t"]].assign(v=spo2)
    half = W["hr_1min_halfwidth_s"]

    out = []
    for no, r in enumerate(rests, 1):
        notes: list[str] = []
        row = {c: np.nan for c in COLUMNS}
        row.update(rest_no=no, slot=r.slot, rest_time=r.t, recovery_start=pd.NaT, partial=False,
                   departure_source="", hold_reason="", verdict="", alerted="", notes="")

        # 휴식 끝 심박·SpO2 는 판정과 상관없이 남긴다
        tail = hr_ok[(hr_ok["t"] >= r.end - pd.Timedelta(seconds=st.rest_end_s)) & (hr_ok["t"] < r.end)]["hr_device"]
        row["rest_end_hr"] = float(tail.median()) if len(tail) else np.nan
        sp = spo2_rows[(spo2_rows["t"] >= r.lo) & (spo2_rows["t"] < r.end)]
        row["spo2"] = float(sp["v"].iloc[-1]) if len(sp) else np.nan

        def finish(verdict: str, why: str = "", hold: str = ""):
            row["verdict"], row["hold_reason"] = verdict, hold
            row["alerted"] = ALERT_SENT if verdict == CANDIDATE else (ALERT_NONE if verdict else "")
            if why:
                notes.append(why)
            row["notes"] = "; ".join(notes)
            out.append(row)

        # 1. 회복 시작
        stop = walk_stop(rows, r.lo, r.search_hi or r.hi, W["walk_std"], W.get("walk_min_bins", 2))
        if stop is None:
            finish(NO_REST, "휴식 창 안에서 걷기가 끝난 시각을 못 찾음")
            continue
        row["recovery_start"] = stop
        row["start_offset_s"] = (stop - r.t).total_seconds()
        score_end = min(stop + pd.Timedelta(seconds=st.score_s), r.hi)
        scored = (score_end - stop).total_seconds()
        row["scored_s"], row["partial"] = scored, scored < st.score_s
        if scored < st.min_score_s:
            finish(NO_REST, f"회복 시작 뒤 {scored:.0f}초만 남음")
            continue
        if row["partial"]:
            notes.append(f"부분 채점 {scored:.0f}초")

        # 2. 지표
        base = baseline_before(stop, intervals, hr_ok, beats, st.baseline_tail_s, ibi_cfg.get("min_pairs", 10))
        notes += base.notes
        row["baseline_hr"], row["baseline_rmssd"] = base.hr, base.rmssd
        la = stop - pd.Timedelta(seconds=W["peak_before_s"])
        lb = min(stop + pd.Timedelta(seconds=W["peak_after_s"]), score_end)
        dp = departure_peak(hr, beats, la, lb, stop, W)
        dep = dp["peak"]
        row["departure_hr"], row["departure_source"] = dep, dp["source"]
        if dp["source"] == "ibi":
            notes.append("출발 심박은 IBI 심박 (워치 HR 늦게 잡힘)")
        if birth_year and not np.isnan(base.hr):
            hr_max = tanaka_hr_max(stop.year - int(birth_year))
            row["departure_hrr_pct"] = (dep - base.hr) / (hr_max - base.hr) * 100

        hw = _between(hr, stop, score_end)
        for key, sec in (("hr_1min", W["hr_1min_s"]), ("hr_3min", W.get("hr_3min_s", 180))):
            c = stop + pd.Timedelta(seconds=sec)
            row[key] = _hr_at(hw, c, half) if c + pd.Timedelta(seconds=half) <= score_end else np.nan
        row["hrr60"] = dep - row["hr_1min"]
        min_rise = W.get("frac_min_rise_bpm", 10)
        row["frac_1min"] = _frac(dep, row["hr_1min"], base.hr, min_rise)
        row["frac_3min"] = _frac(dep, row["hr_3min"], base.hr, min_rise)
        row["drop_1_3"] = row["hr_1min"] - row["hr_3min"]

        bb = _between(beats, stop, score_end)
        q = ratios(bb)
        row["recovery_ibi_valid_ratio"], row["recovery_ibi_range_ratio"] = q["ratio_valid"], q["ratio_status_range"]
        rr = _between(bb, stop + pd.Timedelta(seconds=W["recovery_rmssd_start_s"]), score_end)
        row["recovery_rmssd"], _ = rmssd(rr, ibi_cfg.get("min_pairs", 10))
        row["rmssd_ratio"] = row["recovery_rmssd"] / base.rmssd if base.rmssd and not np.isnan(base.rmssd) else np.nan

        if not np.isnan(dep) and not np.isnan(base.hr):
            target = dep - (dep - base.hr) * W["recovered_fraction"]
            t_half = time_to_target(hw, stop, target, dp["time"], dp["source"], W)
            row["half_recovery_s"] = t_half
            if np.isnan(t_half):
                row["half_recovery_over_s"] = scored

        # 3. 판정
        win_hr = _between(hr, r.lo, r.hi)
        if len(win_hr) and win_hr["hr_device_status"].eq(OFF_BODY_STATUS).mean() >= st.off_wrist_ratio:
            finish(HOLD, "휴식 창 대부분 미착용", HOLD_OFF_WRIST)
            continue
        valid = q["ratio_valid"]
        if q["n_beats"] == 0 or not (valid >= st.ibi_min_valid):
            contact = q["n_beats"] == 0 or not (q["ratio_status_range"] >= st.ibi_min_valid)
            finish(HOLD, f"유효 IBI {0 if q['n_beats'] == 0 else valid:.0%}", HOLD_CONTACT if contact else HOLD_IRREGULAR)
            continue
        if np.isnan(row["departure_hrr_pct"]):
            notes.append("출발 %HRR 없음 (출발 심박·기준선·생년 중 빈 값) → 부하 확인 안 함")
        elif row["departure_hrr_pct"] < st.min_hrr_pct:
            finish(LOW_LOAD, f"출발 %HRR {row['departure_hrr_pct']:.0f}%")
            continue
        verdict, why = judge(row, reference, st)
        finish(verdict, why)

    return pd.DataFrame(out, columns=COLUMNS)


def workday_info(intervals: list[Interval], rows: pd.DataFrame, events: pd.DataFrame, ibi_cfg: dict,
                 settings: RecoverySettings | None = None) -> dict:
    """근무일 정보 1행: 시작 기준선(첫 BASELINE 구간 마지막 90초 HR·RMSSD), 점심 시작, 휴식 수, 판정별 수."""
    st = settings or RecoverySettings()
    hr = hr_series(rows)
    beats = apply_filters(extract_beats(rows), **ibi_cfg)
    bases = [iv for iv in intervals if iv.segment == BASELINE]
    lunch = [iv for iv in intervals if iv.segment == LUNCH]
    info = {c: np.nan for c in DAY_COLUMNS}
    info.update(shift_start=bases[0].start if bases else pd.NaT, lunch_start=lunch[0].start if lunch else pd.NaT,
                rests=len(events))
    if bases:
        b = baseline_before(bases[0].end, intervals, hr[hr["usable"]], beats, st.baseline_tail_s,
                            ibi_cfg.get("min_pairs", 10))
        info["baseline_hr"], info["baseline_rmssd"] = b.hr, b.rmssd
    for v in VERDICTS:
        info[f"n_{v}"] = int((events["verdict"] == v).sum()) if len(events) else 0
    return info

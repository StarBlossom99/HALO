"""심박 보조: 워치 HR → 삼성 IBI 심박 → 원시 PPG 심박 순서로 빈 값을 채운다 (분석툴 개선안 3번, 2026-11-18).

지금 휴식 요약(anomaly/recovery.py)은 바꾸지 않는다. 이 모듈은 같은 휴식에서 새 방식 값을 따로 구해, 옛 값과 나란히
비교·검증하는 데 쓴다(hr_fallback_compare.py). 팀이 받아들이면 recovery_events 로 옮긴다.

순서 (11-11 팀 결정 '워치 HR 이 늦으면 IBI 심박'을 이어, PPG 를 세 번째 대안으로만 더함)
  1. 워치 HR(status 1)     hr_at 그대로 (시점 ±5초 중앙값)
  2. 삼성 IBI 심박          시점 ±5초 유효 박동(±20% 통과) 60000/IBI 중앙값, 박동 min_beats 개 이상
  3. PPG 심박               시점 ±5초 유효 PPG 박동(resilience/ppg.py) 60000/PPI 중앙값. 박동 min_beats 개 이상이고
                            그 안 유효 비율 ppg_min_valid 이상일 때만
     어긋남 검사: 시점 ±check_s 초 안에 워치 HR(없으면 IBI 심박)이 있으면 비교해 mismatch_bpm 이상 다르면 버린다.
     박동을 건너뛰어 심박이 절반으로 나오는 것 같은 큰 실패를 거르는 안전장치다(11-18 계단 세트 검증에서는 걸린 적 없음).
     비교할 값이 없으면 쓰되 출처 메모에 '비교 없음'을 남긴다
출발 심박은 departure_peak(워치 → IBI) 결과가 비었을 때만 PPG 심박(5박 중앙값)의 창 안 최고로 채운다.

세 값 모두 같은 손목 녹색 PPG 센서에서 나오므로 서로 맞는다고 정확하다는 뜻은 아니다 (분석설계_결정사항 10절).
"""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import pandas as pd

from resilience.metrics import departure_peak, hr_at, recovery_fraction
from resilience.ppg import ppg_hr

HR, IBI, PPG = "hr", "ibi", "ppg"


@dataclass
class FallbackSettings:
    half_s: float = 5.0          # 시점 ±초 (config windows.hr_1min_halfwidth_s 와 같게)
    min_beats: int = 3           # IBI·PPG 심박을 내려면 창 안 유효 박동 이만큼
    ppg_min_valid: float = 0.7   # PPG 는 창 안 박동 중 유효 비율이 이만큼 돼야 씀
    check_s: float = 15.0        # 어긋남 검사에 쓰는 워치 HR·IBI 를 찾는 범위 (시점 ±초)
    mismatch_bpm: float = 25.0   # 이만큼 넘게 어긋나면 PPG 값을 버림 (멘토 도구의 HR 불일치 기준)


def _win(df: pd.DataFrame, c: pd.Timestamp, half: float) -> pd.DataFrame:
    h = pd.Timedelta(seconds=half)
    return df[(df["t"] >= c - h) & (df["t"] <= c + h)]


def ibi_hr_at(beats: pd.DataFrame, c: pd.Timestamp, half: float, min_beats: int) -> float:
    v = _win(beats, c, half)
    v = v[v["valid"]]
    return float((60000.0 / v["ibi"]).median()) if len(v) >= min_beats else np.nan


def ppg_hr_at(ppg: pd.DataFrame, c: pd.Timestamp, st: FallbackSettings) -> float:
    w = _win(ppg, c, st.half_s)
    w = w[w["ok_range"]]
    v = w[w["valid"]]
    if len(v) < st.min_beats or len(v) / len(w) < st.ppg_min_valid:
        return np.nan
    return float((60000.0 / v["ppi"]).median())


def hr_point(c: pd.Timestamp, hr: pd.DataFrame, beats: pd.DataFrame, ppg: pd.DataFrame,
             st: FallbackSettings | None = None, use_watch: bool = True, use_ibi: bool = True) -> tuple[float, str, str]:
    """시점 c 의 심박 (값, 출처 hr/ibi/ppg/'', 메모). hr = hr_series 전체(usable 열), beats = 삼성 IBI 박동(apply_filters),
    ppg = detect_beats 결과. use_watch / use_ibi 를 끄면 그 출처가 없다고 치고 채운다 (검증: 지운 값을 얼마나 되살리나)."""
    st = st or FallbackSettings()
    if use_watch:
        w = hr_at(hr, c, st.half_s)
        if not np.isnan(w):
            return w, HR, ""
    if use_ibi:
        i = ibi_hr_at(beats, c, st.half_s, st.min_beats)
        if not np.isnan(i):
            return i, IBI, ""
    p = ppg_hr_at(ppg, c, st)
    if np.isnan(p):
        return np.nan, "", ""
    ref, ref_src = np.nan, ""
    if use_watch:
        ref = hr_at(hr, c, st.check_s)
        ref_src = HR
    if np.isnan(ref) and use_ibi:
        ref = ibi_hr_at(beats, c, st.check_s, st.min_beats)
        ref_src = IBI
    if np.isnan(ref):
        return p, PPG, "PPG(비교 없음)"
    if abs(p - ref) >= st.mismatch_bpm:
        return np.nan, "", f"PPG {p:.0f} 버림({ref_src} {ref:.0f}와 {st.mismatch_bpm:.0f}bpm 넘게 어긋남)"
    return p, PPG, ""


def ppg_departure(ppg: pd.DataFrame, la: pd.Timestamp, lb: pd.Timestamp, n: int = 5, min_beats: int = 5,
                  min_valid: float = 0.7) -> float:
    """[la, lb) PPG 박동 심박(n 박 중앙값)의 최고. 유효 박동이 min_beats 미만이거나 유효 비율이 min_valid 미만이면 NaN."""
    w = ppg[(ppg["t"] >= la) & (ppg["t"] < lb) & ppg["ok_range"]]
    if w.empty or w["valid"].sum() < min_beats or w["valid"].mean() < min_valid:
        return np.nan
    h = ppg_hr(w, n)
    return float(h.max()) if len(h) else np.nan


def fallback_row(ev: pd.Series, hr: pd.DataFrame, beats: pd.DataFrame, ppg: pd.DataFrame, windows: dict,
                 st: FallbackSettings | None = None) -> dict:
    """휴식 요약 한 행(ev)에 새 방식 값을 붙인다. 옛 값은 그대로 두고 *_v2 열과 출처를 돌려준다."""
    st = st or FallbackSettings(half_s=float(windows.get("hr_1min_halfwidth_s", 5)))
    out = {k: np.nan for k in ("departure_hr_v2", "ppg_departure", "hr_1min_v2", "hr_3min_v2", "hrr60_v2",
                               "frac_1min_v2", "frac_3min_v2")}
    out.update(departure_source_v2="", hr_1min_src="", hr_3min_src="", notes_v2="")
    stop = ev.get("recovery_start")
    if stop is None or pd.isna(stop) or pd.isna(ev.get("scored_s")):
        return out
    score_end = stop + pd.Timedelta(seconds=float(ev["scored_s"]))
    notes = []
    la = stop - pd.Timedelta(seconds=windows["peak_before_s"])
    lb = min(stop + pd.Timedelta(seconds=windows["peak_after_s"]), score_end)
    dp = departure_peak(hr, beats, la, lb, stop, windows)
    out["ppg_departure"] = ppg_departure(ppg, la, lb)
    if not np.isnan(dp["peak"]):
        out["departure_hr_v2"], out["departure_source_v2"] = dp["peak"], dp["source"]
    elif not np.isnan(out["ppg_departure"]):
        out["departure_hr_v2"], out["departure_source_v2"] = out["ppg_departure"], PPG
        notes.append("출발 심박 PPG")
    for key, sec in (("hr_1min", windows["hr_1min_s"]), ("hr_3min", windows.get("hr_3min_s", 180))):
        c = stop + pd.Timedelta(seconds=sec)
        if c + pd.Timedelta(seconds=st.half_s) > score_end:
            continue
        v, src, note = hr_point(c, hr, beats, ppg, st)
        out[f"{key}_v2"], out[f"{key}_src"] = v, src
        if note:
            notes.append(f"{key}: {note}")
    dep, base = out["departure_hr_v2"], ev.get("baseline_hr", np.nan)
    out["hrr60_v2"] = dep - out["hr_1min_v2"]
    rise = windows.get("frac_min_rise_bpm", 10)
    out["frac_1min_v2"] = recovery_fraction(dep, out["hr_1min_v2"], base, rise)
    out["frac_3min_v2"] = recovery_fraction(dep, out["hr_3min_v2"], base, rise)
    out["notes_v2"] = "; ".join(notes)
    return out

"""품질·회복 지표 계산."""
from __future__ import annotations

import numpy as np
import pandas as pd

from .ibi import ratios, rmssd
from .sets import Block, SetWindow

SENSOR_COLS = ["acc_x", "ppg_green", "hr_device"]
OFF_BODY_STATUS = -3


def _between(df: pd.DataFrame, a, b, col: str = "t") -> pd.DataFrame:
    return df[(df[col] >= a) & (df[col] < b)]


def hr_series(rows: pd.DataFrame) -> pd.DataFrame:
    hr = rows[rows["hr_device"].notna()][["t", "hr_device", "hr_device_status", "label_block"]].copy()
    hr["usable"] = (hr["hr_device_status"] == 1) & (hr["hr_device"] > 0)
    return hr


def acc_std_bins(rows: pd.DataFrame, bin_s: int, min_samples: int) -> pd.Series:
    """bin_s 초 단위 가속도 크기 표준편차 (index = 구간 시작 시각)."""
    acc = rows[rows["acc_x"].notna() & rows["acc_y"].notna() & rows["acc_z"].notna()]
    if acc.empty:
        return pd.Series(dtype=float)
    mag = pd.Series(np.sqrt(acc["acc_x"] ** 2 + acc["acc_y"] ** 2 + acc["acc_z"] ** 2).to_numpy(), index=acc["t"])
    g = mag.resample(f"{bin_s}s")
    std, cnt = g.std(), g.count()
    return std[cnt >= min_samples]


def wear_connected_ratio(rows: pd.DataFrame, a, b) -> float:
    """[a,b) 를 1초 칸으로 나눠, 센서 값이 들어왔고 미착용(HR status -3)이 아닌 칸의 비율."""
    total = int(np.ceil((b - a).total_seconds()))
    if total <= 0:
        return float("nan")
    w = _between(rows, a, b)
    sec = ((w["t"] - a).dt.total_seconds()).astype(int)
    has_data = w[SENSOR_COLS].notna().any(axis=1)
    off = w["hr_device_status"] == OFF_BODY_STATUS
    good = set(sec[has_data]) - set(sec[off])
    return len(good) / total


def usable_hr_ratio(hr: pd.DataFrame, a, b) -> float:
    w = _between(hr, a, b)
    return float(w["usable"].mean()) if len(w) else float("nan")


def _smooth(hr: pd.DataFrame, n: int) -> pd.Series:
    u = hr[hr["usable"]].set_index("t")["hr_device"]
    return u.rolling(n, center=True, min_periods=1).median() if len(u) else u


def segment_summary(rows: pd.DataFrame, beats: pd.DataFrame, blocks: list[Block], cfg) -> pd.DataFrame:
    """블록마다, 그리고 블록 안의 연속 데이터 구간(segment_gap_s 이상 비면 끊음)마다 품질 요약."""
    hr = hr_series(rows)
    acc = acc_std_bins(rows, cfg.accel["bin_s"], cfg.accel["min_samples"])
    gap = pd.Timedelta(seconds=cfg.quality["segment_gap_s"])
    out = []

    def summarize(label, part, a, b):
        bb = _between(beats, a, b)
        bb = bb[bb["label"] == label]
        r = ratios(bb)
        rm, npairs = rmssd(bb, cfg.ibi["min_pairs"])
        accw = acc[(acc.index >= a) & (acc.index < b)]
        hw = _between(hr, a, b)
        out.append({
            "block": label, "part": part,
            "start": a.strftime("%H:%M:%S"), "end": b.strftime("%H:%M:%S"),
            "duration_s": round((b - a).total_seconds()),
            "wear_connected_ratio": round(wear_connected_ratio(rows, a, b), 3),
            "usable_hr_ratio": round(usable_hr_ratio(hr, a, b), 3),
            "mean_usable_hr": round(hw.loc[hw["usable"], "hr_device"].mean(), 1),
            "ibi_beats": r["n_beats"],
            "ibi_ratio_status_range": round(r["ratio_status_range"], 3),
            "ibi_ratio_valid": round(r["ratio_valid"], 3),
            "rmssd_ms": round(rm, 1), "rmssd_pairs": npairs,
            "acc10s_std_median": round(accw.median(), 1) if len(accw) else np.nan,
            "acc10s_moving_bins": f"{int((accw > cfg.accel['movement_std']).sum())}/{len(accw)}",
        })

    for blk in blocks:
        summarize(blk.label, "블록 전체", blk.start, blk.end)
        w = _between(rows, blk.start, blk.end)
        w = w[w[SENSOR_COLS].notna().any(axis=1)]
        if w.empty:
            continue
        seg_id = (w["t"].diff() > gap).cumsum()
        segs = list(w.groupby(seg_id))
        if len(segs) > 1:
            for k, (_, g) in enumerate(segs, 1):
                summarize(blk.label, f"연속 구간 {k}", g["t"].iat[0], g["t"].iat[-1] + pd.Timedelta(milliseconds=1))
    return pd.DataFrame(out)


def set_metrics(rows: pd.DataFrame, beats: pd.DataFrame, s: SetWindow, cfg) -> dict:
    W = cfg.windows
    hr = hr_series(rows)
    acc = acc_std_bins(rows, cfg.accel["bin_s"], cfg.accel["min_samples"])
    notes = list(s.warnings)
    m: dict = {}

    m["date"] = s.start.date().isoformat()
    m["start_time"] = s.start.strftime("%H:%M:%S")
    m["end_time"] = s.end.strftime("%H:%M:%S")
    m["labels_complete"] = "Y" if s.complete else "N"
    bat = rows[rows["battery"].notna()]
    before = bat[bat["t"] <= s.start]
    inside = _between(bat, s.start, s.end)
    m["battery_start"] = (before["battery"].iat[-1] if len(before)
                          else inside["battery"].iat[0] if len(inside) else np.nan)
    upto = bat[bat["t"] <= s.end]
    m["battery_end"] = upto["battery"].iat[-1] if len(upto) else np.nan

    # J, K: 세트 전체(기준선 시작 ~ 회복 5분 끝)
    m["wear_connected_ratio"] = wear_connected_ratio(rows, s.start, s.end)
    m["usable_hr_ratio"] = usable_hr_ratio(hr, s.start, s.end)

    # 기준선
    if s.baseline_win:
        a, b = s.baseline_win
        hw = _between(hr, a, b)
        m["baseline_hr"] = hw.loc[hw["usable"], "hr_device"].mean()
        bb = _between(beats, a, b)
        bb = bb[bb["label"] == s.baseline.label]
        m["baseline_rmssd"], m["baseline_rmssd_pairs"] = rmssd(bb, cfg.ibi["min_pairs"])
        m["baseline_ibi_ratio_valid"] = ratios(bb)["ratio_valid"]
        accw = acc[(acc.index >= a) & (acc.index < b)]
        m["baseline_acc10s_std_median"] = accw.median() if len(accw) else np.nan
    else:
        m["baseline_hr"] = m["baseline_rmssd"] = m["baseline_ibi_ratio_valid"] = np.nan
        m["baseline_rmssd_pairs"] = 0
        m["baseline_acc10s_std_median"] = np.nan

    # 부하 최고 HR: 부하 블록 안 유효 HR 의 이동 중앙값 최고치 (튀는 한 점 방지)
    la, lb = s.load_win
    lw = _between(hr, la, lb)
    sm = _smooth(lw, W["hr_smooth_samples"])
    m["load_peak_hr"] = sm.max() if len(sm) else np.nan
    m["load_peak_time"] = sm.idxmax().strftime("%H:%M:%S") if len(sm) else ""

    # 회복
    m["recovery_1min_hr"] = m["recovery_rmssd"] = m["recovery_time_s"] = np.nan
    m["recovery_ibi_ratio"] = m["recovery_ibi_ratio_valid"] = np.nan
    m["recovery_rmssd_pairs"] = 0
    m["recovery_acc10s_std_median"] = np.nan
    m["recovery_acc10s_moving_bins"] = ""
    if s.recovery_win:
        ra, rb = s.recovery_win
        rest_label = s.rest.label
        hw = _between(hr, ra, rb)

        c = ra + pd.Timedelta(seconds=W["hr_1min_s"])
        h = pd.Timedelta(seconds=W["hr_1min_halfwidth_s"])
        one = _between(hw, c - h, c + h)
        m["recovery_1min_hr"] = one.loc[one["usable"], "hr_device"].median()
        if not one["usable"].any():
            notes.append("회복 1분 시점 ±5초에 유효 HR 없음")

        bb = _between(beats, ra, rb)
        bb = bb[bb["label"] == rest_label]
        r = ratios(bb)
        m["recovery_ibi_ratio"] = r["ratio_status_range"]  # L열 정의: status=0 & 300~2000ms
        m["recovery_ibi_ratio_valid"] = r["ratio_valid"]  # ±20% 까지 통과한 비율 (참고)
        rr = _between(bb, ra + pd.Timedelta(seconds=W["recovery_rmssd_start_s"]), rb)
        m["recovery_rmssd"], m["recovery_rmssd_pairs"] = rmssd(rr, cfg.ibi["min_pairs"])

        if not np.isnan(m["baseline_hr"]):
            target = m["baseline_hr"] + W["recovered_margin_bpm"]
            sm = _smooth(hw, W["hr_smooth_samples"])
            hit = sm[sm <= target]
            if len(hit):
                m["recovery_time_s"] = (hit.index[0] - ra).total_seconds()
            else:
                notes.append(f"회복 {int((rb - ra).total_seconds())}초 안에 기준선+{W['recovered_margin_bpm']}bpm 미도달")

        accw = acc[(acc.index >= ra) & (acc.index < rb)]
        if len(accw):
            m["recovery_acc10s_std_median"] = accw.median()
            m["recovery_acc10s_moving_bins"] = f"{int((accw > cfg.accel['movement_std']).sum())}/{len(accw)}"

    for name, k, present in [("기준선", "baseline_rmssd", s.baseline_win), ("회복", "recovery_rmssd", s.recovery_win)]:
        if present and np.isnan(m[k]):
            notes.append(f"{name} RMSSD 계산 불가 (이웃 유효 박동 쌍 {m[k + '_pairs']}개 < {cfg.ibi['min_pairs']})")

    m["notes"] = " / ".join(notes)
    return m

"""품질·회복 지표 계산."""
from __future__ import annotations

import re
from dataclasses import replace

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


def _walking_runs(over: pd.Series, min_bins: int) -> pd.Series:
    """2초 칸 중 walk_std 를 넘은 칸이 min_bins 개 이상 연달아 있는 칸만 True.

    앉은 뒤 자세를 고치느라 2초 한 칸만 튀는 것은 걷기로 보지 않는다 (11-11 P1_D2_1: 버튼 18초 뒤
    한 칸 312 때문에 회복 시작이 19초 늦게 잡힘). 빠진 칸(샘플 부족)은 연속을 끊는다.
    """
    if over.empty or min_bins <= 1:
        return over
    grid = over.reindex(pd.date_range(over.index[0], over.index[-1], freq="2s"), fill_value=False).astype(bool)
    run_id = (grid != grid.shift()).cumsum()
    run_len = grid.groupby(run_id).transform("size")
    keep = grid & (run_len >= min_bins)
    return keep.reindex(over.index, fill_value=False)


def anchor_recovery(rows: pd.DataFrame, s: SetWindow, cfg) -> SetWindow:
    """회복 시작을 휴식 버튼에서 '걷기가 멈춘 시각'으로 옮긴다 (C안, 11-10 결정, 분석설계_결정사항 2절).

    멈춘 시각 = 부하 블록 시작 ~ 휴식 버튼 + anchor_after_s 안에서 2초 가속도 SD 가 walk_std 를 넘은
    마지막 칸의 마지막 가속도 샘플 시각. 걷기가 안 보이면 버튼 시각 그대로 쓴다.
    회복 5분·회복 1분·회복 RMSSD(2~5분)·회복 소요·출발 심박 창이 모두 이 시각 기준이 된다.
    회복 끝은 휴식 블록 끝을 넘지 않는다.
    """
    W = cfg.windows
    if not s.recovery_win or s.rest is None or W.get("rest_anchor", "accel") != "accel":
        return s
    button = s.recovery_win[0]
    # 탐색 상한은 휴식 블록 끝을 넘지 않는다. 넘으면 멈춘 시각이 휴식 끝 뒤가 되어 회복 창이 거꾸로 됨 (PR #47 리뷰 2)
    lo = s.load_win[0]
    hi = min(button + pd.Timedelta(seconds=W["anchor_after_s"]), s.rest.end)
    win = _between(rows, lo, hi)
    bins = acc_std_bins(win, 2, 5)
    bins = bins[(bins.index >= lo) & (bins.index < hi)]
    big = bins[_walking_runs(bins > W["walk_std"], W.get("walk_min_bins", 2))]
    if big.empty:
        # 버튼 기준 그대로: find_sets 가 버튼 기준으로 낸 "회복 N초 (권장…)" 경고도 그대로 둔다 (리뷰 1)
        return replace(s, warnings=list(s.warnings) + ["가속도로 걷기 멈춘 시각을 못 찾음 → 휴식 버튼 기준"])
    b0 = big.index[-1]
    acc = win[win["acc_x"].notna() & (win["t"] >= b0) & (win["t"] < b0 + pd.Timedelta(seconds=2))]
    stop = acc["t"].max()
    r_end = min(stop + pd.Timedelta(seconds=W["recovery_s"]), s.rest.end)
    if r_end - stop <= pd.Timedelta(seconds=2):  # 휴식 블록 끝(마지막 2초 칸)까지 걸음
        return replace(s, warnings=list(s.warnings) + ["휴식 블록이 끝날 때까지 걷기 → 휴식 버튼 기준 (라벨 확인)"])
    warnings = [w for w in s.warnings if not re.match(r"회복 \d+초 \(권장", w)]
    if (r_end - stop).total_seconds() < W["recovery_s"] - 10:
        warnings.append(f"회복 {int((r_end - stop).total_seconds())}초 (권장 {W['recovery_s']}초)")
    off = (stop - button).total_seconds()
    if off > 15:
        warnings.append(f"휴식 버튼 뒤 {off:.0f}초까지 걷기 → 그 시각부터 회복 (일어났다 앉았는지 그래프 확인)")
    return replace(s, recovery_win=(stop, r_end), warnings=warnings, recovery_button=button)


def load_hrr_pct(peak_hr: float, baseline_hr: float, birth_year: int | None, year: int) -> float:
    """출발 %HRR = (출발 심박 − 기준선 HR) ÷ (HRmax − 기준선 HR) × 100, HRmax = 208 − 0.7 × 나이 (Tanaka).
    나이 = 세트 연도 − 출생연도 (만 나이와 1살 차이는 HRmax 0.7bpm, %HRR 1%p 미만이라 무시).
    부하가 약한 휴식을 판정에서 빼는 규칙(출발 %HRR 30% 미만, L1·L2 세트로 확인)에 쓴다 (11-16).
    출생연도·심박이 없거나 HRmax 가 기준선 이하면 빈칸."""
    if birth_year is None or np.isnan(peak_hr) or np.isnan(baseline_hr):
        return np.nan
    hrmax = 208 - 0.7 * (year - birth_year)
    if hrmax <= baseline_hr:
        return np.nan
    return 100 * (peak_hr - baseline_hr) / (hrmax - baseline_hr)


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
    # 배터리는 값이 바뀔 때만 기록된다. 세트 시작 전 마지막 값과 세트 시작 사이에 데이터 공백이 있으면
    # (앱 재연결·다른 세션) 그 값은 오래된 값이므로 세트 안의 첫 값을 쓴다. (11-06 리허설: 오전 90% 가 들어감)
    bat = rows[rows["battery"].notna()]
    before = bat[bat["t"] <= s.start]
    inside = _between(bat, s.start, s.end)
    stale = False
    if len(before):
        span = rows[(rows["t"] >= before["t"].iat[-1]) & (rows["t"] <= s.start)]["t"]
        stale = span.diff().dt.total_seconds().max() > cfg.quality["battery_gap_s"] if len(span) > 1 else False
    if len(before) and not (stale and len(inside)):
        m["battery_start"] = before["battery"].iat[-1]
    else:
        m["battery_start"] = inside["battery"].iat[0] if len(inside) else np.nan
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
        # IBI 심박 기준선 (11-12): RMSSD 와 같은 유효 박동(±20% 통과)으로 구한 평균 심박 = 60000 / 평균 IBI.
        # 워치 HR 은 삼성 알고리즘이 다듬은 값이라, 같은 박동으로 RMSSD·심박을 같이 보려고 따로 남긴다 (판정엔 아직 안 씀)
        # 계산이 recovery_1min_hr_ibi(박동별 심박의 중앙값)와 다른 이유: 기준선은 90초 창의 "평균 심박"이라
        # 창 안 박동 수 ÷ 시간과 같은 60000/평균 IBI 를 쓴다. 회복 1분은 ±5초 "한 지점 값"이라 박동 몇 개 중
        # 튀는 1개에 덜 흔들리는 중앙값을 쓴다. 둘을 서로 빼서 비교 지표로 쓰려면 한쪽으로 맞춘 뒤 쓴다 (PR #72 리뷰)
        vb = bb[bb["valid"]]
        m["baseline_hr_ibi"] = 60000.0 / vb["ibi"].mean() if len(vb) >= 3 else np.nan
        # 기준선 동안 유효 워치 HR 이 거의 없으면 IBI 심박 기준선으로 (11-16 P2_D3_2: Watch7 HR 이 기준선 3분 내내
        # 상태 −5 인데 IBI 는 98% 유효 → 기준선 HR 이 비어 HRR60 외 회복 소요·%HRR·회복분율이 모두 빈칸)
        m["baseline_hr_source"] = "hr"
        usable_ratio = hw["usable"].mean() if len(hw) else 0.0
        if usable_ratio < W.get("baseline_hr_min_ratio", 0.5) and not np.isnan(m["baseline_hr_ibi"]):
            m["baseline_hr"], m["baseline_hr_source"] = m["baseline_hr_ibi"], "ibi"
            notes.append(f"기준선 유효 워치 HR {usable_ratio:.0%} → 기준선 HR 은 IBI 심박")
        elif np.isnan(m["baseline_hr"]):
            m["baseline_hr_source"] = ""
        accw = acc[(acc.index >= a) & (acc.index < b)]
        m["baseline_acc10s_std_median"] = accw.median() if len(accw) else np.nan
    else:
        m["baseline_hr"] = m["baseline_rmssd"] = m["baseline_ibi_ratio_valid"] = m["baseline_hr_ibi"] = np.nan
        m["baseline_rmssd_pairs"] = 0
        m["baseline_acc10s_std_median"] = np.nan
        m["baseline_hr_source"] = ""

    # 출발 심박(현황판 Q '부하 최고 HR'): 회복 시작(걷기 멈춘 시각) 앞 peak_before_s ~ 뒤 peak_after_s 안
    # 유효 HR 의 이동 중앙값 최고치 (C안, 11-10). 부하 블록 전체 최고는 계단 꼭대기 값이라, 걸어 내려오는
    # 2~4분 동안의 회복까지 HRR60·회복 소요에 섞였다 (11-10: 회복 소요 0~22초가 대부분).
    # 멈춘 뒤 30초를 넣는 이유: 내려오는 동안 HR 이 걸음 박자에 잠겨 낮다가 멈춘 뒤 뛰어오르는 경우 (11-09)
    if s.recovery_win:
        ra0 = s.recovery_win[0]
        la, lb = ra0 - pd.Timedelta(seconds=W["peak_before_s"]), ra0 + pd.Timedelta(seconds=W["peak_after_s"])
    else:
        la, lb = s.load_win
    lw = _between(hr, la, lb)
    sm = _smooth(lw, W["hr_smooth_samples"])
    watch_peak = sm.max() if len(sm) else np.nan
    watch_t = sm.idxmax() if len(sm) else None
    # 워치 HR 이 늦게 잡힌 세트만 IBI 심박으로 (11-11 결정, 3안). 오르기만 하고 바로 앉으면 워치 HR 이 다시 잡히는 데
    # 20~40초 걸려 창에 값이 없거나 올라오는 중간값만 잡힌다(11-11 리허설 P2 21초·P4 42초). 내려오고 멈춘 세트는 1초 안.
    # IBI 심박 = 같은 창의 유효 박동(±20% 통과)을 60000/IBI 로 바꾼 5박 이동 중앙값의 최고치.
    # 둘 다 있을 때 높은 값을 고르지 않는 이유: 같은 시각끼리 보면 IBI 심박과 워치 HR 은 거의 같지만(18세트 중앙값
    # −0.3bpm), 창 안 최고치끼리는 세트마다 −18~+8bpm 으로 들쭉날쭉하다(멈춘 직후 박동이 걸러지면 IBI 가 낮고, 흔들림이
    # 크면 높다). 높은 값을 고르면 IBI 가 높게 튄 세트만 올라간다(11-11 P4 오전 워치 117, IBI 125). PR #47 리뷰 답
    ibi_peak, ibi_t = np.nan, None
    if W.get("peak_use_ibi", True):
        vb = _between(beats, la, lb)
        vb = vb[vb["valid"]]
        if len(vb) >= 3:
            ih = (60000.0 / vb.set_index("t")["ibi"]).rolling(5, center=True, min_periods=3).median().dropna()
            if len(ih):
                ibi_peak, ibi_t = ih.max(), ih.idxmax()
    m["load_peak_hr_watch"], m["load_peak_hr_ibi"] = watch_peak, ibi_peak
    stop_t = s.recovery_win[0] if s.recovery_win else la
    early = _between(hr, stop_t, stop_t + pd.Timedelta(seconds=W.get("peak_hr_late_s", 10)))
    watch_late = not early["usable"].any()
    m["hr_first_after_stop_s"] = np.nan
    after_stop = hr[(hr["t"] >= stop_t) & hr["usable"]]
    if len(after_stop):
        m["hr_first_after_stop_s"] = (after_stop["t"].iloc[0] - stop_t).total_seconds()
    # 워치 최고가 IBI 심박 최고보다 크게 낮으면 IBI (11-16 P2_D3_2: 워치 HR 이 상태 −5 에서 막 돌아오며 멈춘 직후
    # 1~2초에 '유효'로 87 을 내고 38초 뒤에야 138. 같은 창 IBI 최고 139.9). 11-09~11-11 18세트에서 창 최고끼리 차이는
    # −18~+8bpm 이라 peak_watch_low_bpm(25) 보다 크게 벌어진 적이 없다 → 정상 세트는 그대로 워치 값
    watch_low = (not np.isnan(ibi_peak) and not np.isnan(watch_peak)
                 and ibi_peak - watch_peak > W.get("peak_watch_low_bpm", 25))
    if not np.isnan(ibi_peak) and (np.isnan(watch_peak) or watch_late):
        m["load_peak_hr"], peak_t, m["load_peak_source"] = ibi_peak, ibi_t, "ibi"
        notes.append(f"멈춘 뒤 {W.get('peak_hr_late_s', 10)}초 안에 워치 HR 없음 → 출발 심박은 IBI 심박")
    elif watch_low:
        m["load_peak_hr"], peak_t, m["load_peak_source"] = ibi_peak, ibi_t, "ibi"
        notes.append(f"워치 최고 {watch_peak:.0f}가 IBI 심박 최고 {ibi_peak:.0f}보다 "
                     f"{W.get('peak_watch_low_bpm', 25)}bpm 넘게 낮음 → 출발 심박은 IBI 심박")
    else:
        m["load_peak_hr"], peak_t = watch_peak, watch_t
        m["load_peak_source"] = "hr" if watch_t is not None else ""
    m["load_peak_time"] = peak_t.strftime("%H:%M:%S") if peak_t is not None else ""

    # 부하 시간: 블록 길이(버튼 기준)와, 그 안에서 실제로 움직인 시간(가속도 2초 SD > movement_std 인
    # 첫 칸 ~ 마지막 칸). 버튼 누른 시각 차이(10~20초)를 빼고 세트끼리 오르내린 속도를 비교하려는 값
    la0, lb0 = s.load_win
    m["load_block_s"] = (lb0 - la0).total_seconds()
    mv = acc_std_bins(_between(rows, la0, lb0), 2, 5)
    mv = mv[(mv.index >= la0) & (mv.index < lb0) & (mv > cfg.accel["movement_std"])]
    m["load_move_s"] = (mv.index[-1] - mv.index[0]).total_seconds() + 2 if len(mv) else np.nan

    # 회복
    m["recovery_1min_hr"] = m["recovery_rmssd"] = m["recovery_time_s"] = m["recovery_target_hr"] = np.nan
    m["recovery_3min_hr"] = m["recovery_1min_hr_ibi"] = np.nan
    m["recovery_ibi_ratio"] = m["recovery_ibi_ratio_valid"] = np.nan
    m["recovery_rmssd_pairs"] = 0
    m["recovery_start"] = s.recovery_win[0].strftime("%H:%M:%S") if s.recovery_win else ""
    m["rest_anchor_offset_s"] = ((s.recovery_win[0] - s.recovery_button).total_seconds()
                                 if s.recovery_win and s.recovery_button is not None else 0.0)
    m["recovery_acc10s_std_median"] = np.nan
    m["recovery_acc10s_moving_bins"] = ""
    if s.recovery_win:
        ra, rb = s.recovery_win
        hw = _between(hr, ra, rb)

        c = ra + pd.Timedelta(seconds=W["hr_1min_s"])
        h = pd.Timedelta(seconds=W["hr_1min_halfwidth_s"])
        one = _between(hw, c - h, c + h)
        m["recovery_1min_hr"] = one.loc[one["usable"], "hr_device"].median()
        if not one["usable"].any():
            notes.append("회복 1분 시점 ±5초에 유효 HR 없음")
        # 최고점이 필요 없는 지표 (11-11, 3안): 1분 → 3분 심박 하강. 두 시점 모두 워치 HR 이 다시 잡힌 뒤라 안정적
        c3 = ra + pd.Timedelta(seconds=W.get("hr_3min_s", 180))
        three = _between(hw, c3 - h, c3 + h)
        m["recovery_3min_hr"] = three.loc[three["usable"], "hr_device"].median()
        if not three["usable"].any():
            notes.append(f"회복 {W.get('hr_3min_s', 180) // 60}분 시점 ±5초에 유효 HR 없음 (1분 → 3분 하강 빈칸)")

        # 회복 구간 박동은 시각으로만 고른다. 버튼보다 먼저 멈췄으면 버튼 전 박동(부하 라벨)도 회복이다
        bb = _between(beats, ra, rb)
        # IBI 심박 1분 (11-12): 워치 HR 과 같은 창(+60초 ±5초)의 유효 박동 60000/IBI 중앙값. 박동 3개 미만이면 빈칸
        # (baseline_hr_ibi 는 90초 평균이라 60000/평균 IBI. 계산이 다른 이유는 그쪽 주석)
        ob = _between(bb, c - h, c + h)
        ob = ob[ob["valid"]]
        m["recovery_1min_hr_ibi"] = float((60000.0 / ob["ibi"]).median()) if len(ob) >= 3 else np.nan
        r = ratios(bb)
        m["recovery_ibi_ratio"] = r["ratio_status_range"]  # L열 정의: status=0 & 300~2000ms
        m["recovery_ibi_ratio_valid"] = r["ratio_valid"]  # ±20% 까지 통과한 비율 (참고)
        rr = _between(bb, ra + pd.Timedelta(seconds=W["recovery_rmssd_start_s"]), rb)
        m["recovery_rmssd"], m["recovery_rmssd_pairs"] = rmssd(rr, cfg.ibi["min_pairs"])

        # 회복 소요: 다듬은 HR 이 최고 − (최고 − 기준선) × recovered_fraction 이하가 된 첫 시점 (기본 = 절반 회복)
        if not np.isnan(m["baseline_hr"]) and not np.isnan(m["load_peak_hr"]):
            frac = W["recovered_fraction"]
            target = m["load_peak_hr"] - (m["load_peak_hr"] - m["baseline_hr"]) * frac
            m["recovery_target_hr"] = target
            sm = _smooth(hw, W["hr_smooth_samples"])
            # 최고점이 휴식 시작 뒤(첫 30초)에 오면 그 전 값은 보지 않는다. 내려오는 동안 워치 HR 이 걸음 박자에
            # 잠겨 낮게 찍히다가 멈춘 뒤에야 뛰어오르는 경우, 휴식 시작 순간이 목표 이하로 잡혀 0초가 됐다 (11-09 P2·P3).
            # 시간은 그대로 휴식 시작부터 잰다
            if peak_t is not None and peak_t > ra:
                sm = sm[sm.index >= peak_t]
            # 출발 심박을 IBI 로 잡은 세트(워치 HR 이 늦게 잡힘)는 워치 HR 이 다시 잡히며 낮은 값에서 올라오는 동안을
            # 회복으로 보지 않는다. 멈춘 뒤 90초 안의 워치 HR 최고점부터 본다 (11-11 리허설 P2: 100 → 131 로 올라오는
            # 첫 값 때문에 회복 소요 20초)
            if m["load_peak_source"] == "ibi":
                early_sm = sm[sm.index < ra + pd.Timedelta(seconds=90)]
                if len(early_sm):
                    sm = sm[sm.index >= early_sm.idxmax()]
            hit = sm[sm <= target]
            if len(hit):
                m["recovery_time_s"] = (hit.index[0] - ra).total_seconds()
            else:
                notes.append(f"회복 {int((rb - ra).total_seconds())}초 안에 {frac:.0%} 회복({target:.0f}bpm) 미도달")

        accw = acc[(acc.index >= ra) & (acc.index < rb)]
        if len(accw):
            m["recovery_acc10s_std_median"] = accw.median()
            m["recovery_acc10s_moving_bins"] = f"{int((accw > cfg.accel['movement_std']).sum())}/{len(accw)}"

    for name, k, present in [("기준선", "baseline_rmssd", s.baseline_win), ("회복", "recovery_rmssd", s.recovery_win)]:
        if present and np.isnan(m[k]):
            notes.append(f"{name} RMSSD 계산 불가 (이웃 유효 박동 쌍 {m[k + '_pairs']}개 < {cfg.ibi['min_pairs']})")

    m["hr_drop_1to3min"] = m["recovery_1min_hr"] - m["recovery_3min_hr"]
    # 1분 회복분율 (11-12): HRR60 ÷ (출발 심박 − 기준선). HRR60 은 심박이 높이 오를수록 저절로 커진다
    # (25세트: HRR60–상승폭 r 0.67, 같은 사람 안 0.56 → 회복분율은 0.17, −0.19). 덜 힘들게 오른 날이 "회복 나쁨"으로
    # 보이지 않게 올라간 폭으로 나눈다. 상승폭이 frac_min_rise_bpm 보다 작으면 나눗셈이 흔들려 빈칸
    m["hrr60_frac"] = np.nan
    rise = m["load_peak_hr"] - m["baseline_hr"]
    if not np.isnan(rise) and not np.isnan(m["recovery_1min_hr"]):
        if rise >= W["frac_min_rise_bpm"]:
            m["hrr60_frac"] = (m["load_peak_hr"] - m["recovery_1min_hr"]) / rise
        else:
            notes.append(f"출발 심박 − 기준선 {rise:.0f}bpm < {W['frac_min_rise_bpm']} → 회복분율 빈칸")
    m["notes"] = " / ".join(notes)
    return m

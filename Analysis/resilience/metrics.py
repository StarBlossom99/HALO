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
# 활동 강도 등급 경계: 10초 칸 가속도 크기 SD 의 1분 중앙값. 왼쪽 닫힘 [0, 60) 정지 / [60, 300) 가벼움 / [300, ∞) 활동.
# 1분 구간 요약(anomaly/features.py)과 주말 시범(weekend_pilot.py)의 기본값이다. config accel.grade_edges 로 바꾸면
# 1분 요약만 따른다. 주말 시범은 결과 문서를 이미 낸 분석이라 이 상수를 그대로 쓴다 (PR #77 2차 리뷰)
# windows.walk_std(300)는 2초 SD 걷기 기준이라 값은 같아도 다른 설정이다 (PR #77 리뷰)
ACC_GRADE_EDGES = (60.0, 300.0)


def _between(df: pd.DataFrame, a, b, col: str = "t") -> pd.DataFrame:
    return df[(df[col] >= a) & (df[col] < b)]


def beats_in(beats: pd.DataFrame, a, b, label: str) -> pd.DataFrame:
    """블록 창 [a, b) 의 박동: 창 안에 놓였고, 그 블록 라벨이거나 창 시작 전에 시작한 묶음에서 넘어온 박동.

    IBI 묶음은 줄 시각부터 앞으로 놓여(ibi.extract_beats) 블록 마지막 줄의 묶음이 다음 블록 시간대로 최대 약 8초 넘어간다.
    라벨만 보면 그 박동은 어느 블록에도 안 들어가고(PR #121 추가 리뷰 2번), 시각만 보면 블록 창 끝(다음 블록 시작)까지의
    라벨을 끈 시간 박동까지 들어온다. 그래서 넘어온 박동(chunk_t < a)은 실제로 뛴 시간대의 블록에 넣고, 창 안에서 시작한
    다른 라벨(라벨을 끈 빈칸 등) 묶음은 뺀다. 블록을 넘어 RMSSD 쌍이 생기지는 않는다: apply_filters 가 라벨이 바뀐 묶음에서
    연속 구간(seg)을 끊고 rmssd 는 같은 seg 안 이웃만 쓴다."""
    w = _between(beats, a, b)
    if "chunk_t" not in w:
        return w[w["label"] == label]
    return w[(w["label"] == label) | (w["chunk_t"] < a)]


def hr_series(rows: pd.DataFrame) -> pd.DataFrame:
    hr = rows[rows["hr_device"].notna()][["t", "hr_device", "hr_device_status", "label_block"]].copy()
    hr["usable"] = (hr["hr_device_status"] == 1) & (hr["hr_device"] > 0)
    return hr


def acc_std_bins(rows: pd.DataFrame, bin_s: int, min_samples: int, origin: pd.Timestamp | None = None) -> pd.Series:
    """bin_s 초 단위 가속도 크기 표준편차 (index = 구간 시작 시각).
    origin 을 주면 칸을 그 시각부터 나눈다 (1분 요약을 근무 시작 기준으로 자를 때). 없으면 0시 기준."""
    acc = rows[rows["acc_x"].notna() & rows["acc_y"].notna() & rows["acc_z"].notna()]
    if acc.empty:
        # 빈 결과도 시각 인덱스로 둔다. 숫자 인덱스면 부르는 쪽의 `index >= 시각` 비교가 TypeError 로 멈춘다
        # (11-20 Kotlin 이식 실측 비교: 근무 시간표 동안 줄이 하나도 없는 날 recovery_events 가 멈춤)
        return pd.Series(dtype=float, index=pd.DatetimeIndex([]))
    mag = pd.Series(np.sqrt(acc["acc_x"] ** 2 + acc["acc_y"] ** 2 + acc["acc_z"] ** 2).to_numpy(), index=acc["t"])
    g = mag.resample(f"{bin_s}s", origin=origin if origin is not None else "start_day")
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
        bb = beats_in(beats, a, b, label)   # 앞 블록에서 넘어온 박동은 넣고, 라벨을 끈 시간 박동은 뺌 (PR #121 추가 리뷰 2번)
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


def walk_stop(rows: pd.DataFrame, lo, hi, walk_std: float, min_bins: int = 2,
              still_s: float | None = None) -> pd.Timestamp | None:
    """[lo, hi) 안에서 걷기가 멈춘 시각. 걷기 = 2초 가속도 SD 가 walk_std 를 넘은 칸이 min_bins 개 이상 연달아 있는 구간.
    계단 세트(anchor_recovery)와 13단계 휴식 요약(anomaly/recovery.py)이 같이 쓴다. 걷기가 안 보이면 None.

    still_s 가 있으면 걷기 구간을 앞에서부터 보며, 끝난 뒤 still_s 초 동안 다시 걷지 않은 첫 구간의 끝을 쓴다
    (PR #79 리뷰: 앉아서 쉬다가 화장실·엘리베이터로 잠깐 걸으면 '마지막 걷기'가 회복 시작이 되어 회복 구간을 버림).
    가만히 있었는지는 hi 뒤 still_s 초까지 본다. 그런 구간이 없으면 마지막 걷기 끝. still_s 가 없으면 마지막 걷기 끝(예전 규칙).
    시각 = 그 구간 마지막 칸의 마지막 가속도 샘플."""
    look_hi = hi + pd.Timedelta(seconds=still_s) if still_s else hi
    win = _between(rows, lo, look_hi)
    bins = acc_std_bins(win, 2, 5)
    if bins.empty:   # 창 안에 가속도가 없음 (미착용·끊김): 걷기를 찾을 수 없다
        return None
    bins = bins[(bins.index >= lo) & (bins.index < look_hi)]
    walking = list(bins[_walking_runs(bins > walk_std, min_bins)].index)
    in_win = [b for b in walking if b < hi]
    if not in_win:
        return None

    def end_of(b0: pd.Timestamp) -> pd.Timestamp:
        acc = win[win["acc_x"].notna() & (win["t"] >= b0) & (win["t"] < b0 + pd.Timedelta(seconds=2))]
        return acc["t"].max()

    if still_s:
        step, still = pd.Timedelta(seconds=2), pd.Timedelta(seconds=still_s)
        for i, b in enumerate(walking):
            if b >= hi:
                break
            nxt = walking[i + 1] if i + 1 < len(walking) else None
            if nxt is not None and nxt - b <= step:
                continue                                  # 같은 걷기 구간
            if nxt is None or nxt - (b + step) >= still:  # 끝난 뒤 still_s 동안 다시 걷지 않음
                return end_of(b)
    return end_of(in_win[-1])


REFIND, NO_ACC = "refind", "no_acc"
REFIND_MIN_ACC_COVER = 0.8   # 다시 찾기 전 [lo, hi) 를 덮어야 하는 2초 가속도 칸 비율 (PR #138 리뷰)


def recovery_start(rows: pd.DataFrame, lo, hi, W: dict, refind_lo=None) -> tuple[pd.Timestamp | None, str]:
    """회복 시작(걷기가 멈춘 시각). 계단 세트(anchor_recovery)와 휴식 요약(anomaly/recovery.py, 라벨 휴식)이 같이 쓴다
    (PR #135 리뷰 2번: 두 쪽이 따로 찾아 같은 휴식의 회복 시작이 갈렸음). 반환 (시각 또는 None, how).

    1. [max(lo, refind_lo), hi] 안에서 walk_stop(walk_still_s 규칙) → how ''. 부하 블록 시작보다 앞은 찾지 않는다
       (세트 분석 lo = max(부하 시작, 버튼 − 2분)과 같게. 부하가 2분보다 짧은 라벨 휴식이 그 앞의 걷기를 잡아 세트 분석과
       갈렸음, PR #138 리뷰 3번)
    2. 못 찾았고 refind_lo(부하 블록 시작)가 lo 보다 앞이면, [refind_lo, hi) 안 **마지막 걷기 구간의 끝** → how REFIND.
       [lo, hi] 에 걷기가 하나도 없었으니 그 끝부터는 계속 가만히 있었다는 뜻이다. walk_still_s 규칙(앞에서부터 첫 정지)으로
       다시 찾으면 작업 중 1분 넘게 가만히 선 손 작업이 먼저 잡혀 11-21 문제가 되살아난다 (PR #135 리뷰 1번).
       끝을 lo 가 아니라 hi 로 두는 것은 lo 에 걸친 짧은 걷기를 통째로 보려는 것이다. lo 에서 자르면 양쪽 조각이 모두
       walk_min_bins 보다 짧아 어느 쪽에서도 걷기가 아니게 되고, 더 앞의 걷기가 회복 시작이 된다 (PR #138 리뷰 2번)
    3. [lo, hi) 를 2초 가속도 칸이 REFIND_MIN_ACC_COVER(80%) 미만으로 덮으면(끊김·벗음) 다시 찾지 않는다 → (None, NO_ACC).
       빈 곳에 걷기가 있었는지 알 수 없어서, 부하 블록 앞쪽 걷기가 회복 시작이 되면 작업 중 심박으로 회복을 재게 된다
       (PR #135 리뷰 3번: 가속도가 아예 없을 때, PR #138 리뷰 1번: 창 앞 10초에만 남았을 때도)
    """
    find = lambda a, z, still: walk_stop(rows, a, z, W["walk_std"], W.get("walk_min_bins", 2), still)
    stop = find(lo if refind_lo is None else max(lo, refind_lo), hi, W.get("walk_still_s"))
    if stop is not None:
        return stop, ""
    if refind_lo is None or refind_lo >= lo:
        return None, ""
    if acc_cover(rows, lo, hi) < REFIND_MIN_ACC_COVER:
        return None, NO_ACC
    stop = find(refind_lo, hi, None)
    return (stop, REFIND) if stop is not None else (None, "")


def acc_cover(rows: pd.DataFrame, lo, hi) -> float:
    """[lo, hi) 를 덮은 2초 가속도 칸(walk_stop 과 같은 칸: 표본 5개 이상) 비율. 창이 비면 0."""
    span = (hi - lo).total_seconds()
    if span <= 0:
        return 0.0
    bins = acc_std_bins(_between(rows, lo, hi), 2, 5)
    return min(1.0, len(bins) * 2 / span)


def hr_at(hw: pd.DataFrame, c: pd.Timestamp, half_s: float) -> float:
    """c ± half_s 초 안 유효 워치 HR 중앙값 (회복 1분·3분 심박). 없으면 NaN.
    계단 세트(set_metrics)와 13단계 휴식 요약(anomaly/recovery.py)이 같이 쓴다 (PR #79 리뷰)."""
    h = pd.Timedelta(seconds=half_s)
    w = _between(hw, c - h, c + h)
    v = w.loc[w["usable"], "hr_device"]
    return float(v.median()) if len(v) else np.nan


def recovery_fraction(peak: float, hr_later: float, base: float, min_rise: float) -> float:
    """회복 비율 = (출발 심박 − 그 시점 심박) ÷ (출발 심박 − 기준선). 상승폭이 min_rise 미만이거나 값이 없으면 NaN.
    계단 세트 hrr60_frac 과 휴식 요약 frac_1min·frac_3min 이 같이 쓴다 (PR #79 리뷰)."""
    rise = peak - base
    if np.isnan(rise) or rise < min_rise or np.isnan(hr_later):
        return np.nan
    return (peak - hr_later) / rise


def anchor_recovery(rows: pd.DataFrame, s: SetWindow, cfg) -> SetWindow:
    """회복 시작을 휴식 버튼에서 '걷기가 멈춘 시각'으로 옮긴다 (C안, 11-10 결정, 분석설계_결정사항 2절).

    멈춘 시각 = max(부하 블록 시작, 휴식 버튼 − anchor_before_s) ~ 휴식 버튼 + anchor_after_s 안에서 walk_stop 으로 찾은
    걷기 끝(walk_still_s 동안 다시 걷지 않은 첫 걷기 구간의 마지막 가속도 샘플 시각). 그 창에 걷기가 없으면(버튼을
    anchor_before_s 넘게 늦게 누름) 부하 블록 안 마지막 걷기의 끝을 쓴다(recovery_start, 경고를 붙임). 그래도 걷기가
    안 보이거나 버튼 앞뒤 창에 가속도가 없으면 버튼 시각 그대로 쓴다.
    회복 5분·회복 1분·회복 RMSSD(2~5분)·회복 소요·출발 심박 창이 모두 이 시각 기준이 된다.
    회복 끝은 휴식 블록 끝을 넘지 않는다.
    """
    W = cfg.windows
    if not s.recovery_win or s.rest is None or W.get("rest_anchor", "accel") != "accel":
        return s
    button = s.recovery_win[0]
    # 탐색 상한은 휴식 블록 끝을 넘지 않는다. 넘으면 멈춘 시각이 휴식 끝 뒤가 되어 회복 창이 거꾸로 됨 (PR #47 리뷰 2)
    # 탐색 하한은 버튼 − anchor_before_s(휴식 요약 라벨 휴식 창 window_before_s 와 같은 2분)와 부하 시작 중 늦은 쪽.
    # 부하 시작부터 찾으면 긴 작업 중 1분 넘게 가만히 선 손 작업이 walk_still_s 를 채워 회복 시작이 작업 블록 안에
    # 잡힌다 (11-21 과부하 날 P2·P3 _2·_3: 작업 시작 18초 뒤, 회복 IBI 1~3%)
    # 그 창에 걷기가 없으면(버튼을 anchor_before_s 넘게 늦게 누름) 부하 블록 안 마지막 걷기의 끝을 쓴다. 안 그러면 늦은
    # 버튼 시각이 회복 시작이 되어 HRR60·회복 비율이 작게 나온다(11-10 늦은 버튼 보정이 깨짐, PR #134 리뷰 1번).
    # 휴식 요약(라벨 휴식)도 같은 recovery_start 를 쓴다 (PR #135 리뷰)
    load0 = s.load_win[0]
    lo = load0
    before = W.get("anchor_before_s")
    if before is not None:
        lo = max(lo, button - pd.Timedelta(seconds=before))
    hi = min(button + pd.Timedelta(seconds=W["anchor_after_s"]), s.rest.end)
    stop, how = recovery_start(rows, lo, hi, W, load0)
    if stop is None:
        # 버튼 기준 그대로: find_sets 가 버튼 기준으로 낸 "회복 N초 (권장…)" 경고도 그대로 둔다 (리뷰 1)
        why = "휴식 버튼 앞뒤에 가속도 없음" if how == NO_ACC else "가속도로 걷기 멈춘 시각을 못 찾음"
        return replace(s, warnings=list(s.warnings) + [f"{why} → 휴식 버튼 기준"])
    r_end = min(stop + pd.Timedelta(seconds=W["recovery_s"]), s.rest.end)
    if r_end - stop <= pd.Timedelta(seconds=2):  # 휴식 블록 끝(마지막 2초 칸)까지 걸음
        return replace(s, warnings=list(s.warnings) + ["휴식 블록이 끝날 때까지 걷기 → 휴식 버튼 기준 (라벨 확인)"])
    warnings = [w for w in s.warnings if not re.match(r"회복 \d+초 \(권장", w)]
    if (r_end - stop).total_seconds() < W["recovery_s"] - 10:
        warnings.append(f"회복 {int((r_end - stop).total_seconds())}초 (권장 {W['recovery_s']}초)")
    off = (stop - button).total_seconds()
    if off > 15:
        warnings.append(f"휴식 버튼 뒤 {off:.0f}초까지 걷기 → 그 시각부터 회복 (일어났다 앉았는지 그래프 확인)")
    if how == REFIND:   # PR #135 리뷰 3번: 다시 찾았으면 표시
        warnings.append(f"{refind_note(-off)} (그래프 확인)")
    return replace(s, recovery_win=(stop, r_end), warnings=warnings, recovery_button=button)


def refind_note(before_s: float) -> str:
    """다시 찾기로 회복 시작을 정했을 때 세트 경고·휴식 요약 notes 에 같이 쓰는 말."""
    return f"휴식 버튼 {before_s:.0f}초 전 걷기 끝 → 부하 블록 마지막 걷기로 다시 찾음"


def tanaka_hr_max(age):
    """예측 최대 심박 (Tanaka, Monahan & Seals 2001): 208 − 0.7 × 나이. 숫자·Series 모두 받는다.
    세트요약 출발 %HRR·1분 요약 hr_max·휴식 요약 출발 %HRR 이 같이 쓴다 (PR #80 리뷰, 예전엔 anomaly/features.py)."""
    return 208.0 - 0.7 * age


def load_hrr_pct(peak_hr: float, baseline_hr: float, birth_year: int | None, year: int) -> float:
    """출발 %HRR = (출발 심박 − 기준선 HR) ÷ (HRmax − 기준선 HR) × 100, HRmax = tanaka_hr_max(나이).
    나이 = 세트(휴식) 연도 − 출생연도 (만 나이와 1살 차이는 HRmax 0.7bpm, %HRR 1%p 미만이라 무시).
    부하가 약한 휴식을 판정에서 빼는 규칙(출발 %HRR 30% 미만, L1·L2 세트로 확인)에 쓴다 (11-16).
    세트요약 load_hrr_pct 와 휴식 요약 departure_hrr_pct 가 같이 쓴다 (PR #80 리뷰).
    출생연도·심박이 없거나 HRmax 가 기준선 이하면 빈칸."""
    if birth_year is None or np.isnan(peak_hr) or np.isnan(baseline_hr):
        return np.nan
    hrmax = tanaka_hr_max(year - int(birth_year))
    if hrmax <= baseline_hr:
        return np.nan
    return 100 * (peak_hr - baseline_hr) / (hrmax - baseline_hr)


def ibi_hr(valid_beats: pd.DataFrame, how: str) -> float:
    """유효 박동(±20% 통과)의 IBI 심박. 박동 3개 미만이면 NaN.
    how='mean' → 60000 ÷ 평균 IBI (구간 평균 심박, 세트요약 기준선), 'median' → 박동별 60000/IBI 의 중앙값 (휴식 요약)."""
    if len(valid_beats) < 3:
        return np.nan
    if how == "mean":
        return 60000.0 / valid_beats["ibi"].mean()
    return float((60000.0 / valid_beats["ibi"]).median())


def baseline_hr_or_ibi(hw: pd.DataFrame, valid_beats: pd.DataFrame, min_ratio: float, how: str) -> tuple[float, str, float]:
    """기준선 심박. hw = 기준선 구간의 hr_series(usable 열), valid_beats = 같은 구간 유효 박동.
    유효 워치 HR 비율이 min_ratio(windows.baseline_hr_min_ratio) 미만이고 IBI 심박이 있으면 IBI 심박을 쓴다
    (11-16 P2_D3_2: Watch7 HR 이 기준선 내내 상태 −5 인데 IBI 는 거의 다 유효 → 기준선이 비어 회복 지표가 모두 빈칸).
    how: 'mean'(세트요약, 평균 HR · 60000/평균 IBI) / 'median'(휴식 요약, 중앙값 HR · IBI 심박 중앙값).
    세트요약(set_metrics)과 13단계 휴식 요약(anomaly/recovery.py baseline_before)이 같이 쓴다 (PR #80 리뷰).
    반환 (심박, 출처 'hr'/'ibi'/'', 유효 워치 HR 비율)"""
    ratio = float(hw["usable"].mean()) if len(hw) else 0.0
    v = hw.loc[hw["usable"], "hr_device"] if len(hw) else pd.Series(dtype=float)
    watch = (float(v.mean()) if how == "mean" else float(v.median())) if len(v) else np.nan
    ibi = ibi_hr(valid_beats, how)
    if ratio < min_ratio and not np.isnan(ibi):
        return ibi, "ibi", ratio
    return watch, ("hr" if not np.isnan(watch) else ""), ratio


def departure_window(stop_t, W: dict, end=None) -> tuple:
    """출발 심박 창 (la, lb, ibi_lb). 워치 HR 창 [la, lb] = 멈춘 시각 stop_t 앞 peak_before_s ~ 뒤 peak_after_s,
    IBI 보완 창 끝 ibi_lb = stop_t 뒤 peak_ibi_after_s(11-19, 38초). end(휴식 판정 끝 등)가 있으면 두 창 끝을 모두 그 안으로 자른다.
    창 끝을 stop_t 에서 직접 재므로, 호출자가 자른 lb 에 IBI 연장분을 더해 경계를 넘는 일이 없다 (PR #121 리뷰)"""
    la = stop_t - pd.Timedelta(seconds=W["peak_before_s"])
    lb = stop_t + pd.Timedelta(seconds=W["peak_after_s"])
    ibi_lb = stop_t + pd.Timedelta(seconds=W.get("peak_ibi_after_s", W["peak_after_s"]))
    if end is not None:
        lb, ibi_lb = min(lb, end), min(ibi_lb, end)
    return la, lb, ibi_lb


def departure_peak(hr: pd.DataFrame, beats: pd.DataFrame, la, lb, stop_t, W: dict, ibi_lb=None) -> dict:
    """출발 심박(C안, 11-10·11-11): [la, lb] 안 유효 워치 HR 5개 이동 중앙값의 최고치.
    멈춘 시각 stop_t 뒤 peak_hr_late_s 초 안에 유효 워치 HR 이 없으면(늦게 잡힘) [la, ibi_lb] 안 IBI 심박 최고치.
    워치 최고가 IBI 심박 최고보다 peak_watch_low_bpm 넘게 낮아도 IBI 심박 (11-16).
    ibi_lb 는 IBI 보완 창 끝(departure_window 로 구함, 보통 멈춘 뒤 38초). 없으면 lb 와 같다(창을 늘리지 않음).
    IBI 심박 최고와 그 시각은 워치 창 끝 lb 를 넘을 수 있다(멈춘 뒤 30~38초).
    계단 세트(set_metrics)와 13단계 휴식 요약(anomaly/recovery.py)이 같이 쓴다.
    반환: peak, time, source('hr' / 'ibi' / ''), why('late' / 'low' / ''), watch_peak, ibi_peak, hr_first_after_stop_s"""
    lw = _between(hr, la, lb)
    sm = _smooth(lw, W["hr_smooth_samples"])
    watch_peak = sm.max() if len(sm) else np.nan
    watch_t = sm.idxmax() if len(sm) else None
    # 워치 HR 이 늦게 잡힌 세트만 IBI 심박으로 (11-11 결정, 3안). 오르기만 하고 바로 앉으면 워치 HR 이 다시 잡히는 데
    # 20~40초 걸려 창에 값이 없거나 올라오는 중간값만 잡힌다(11-11 리허설 P2 21초·P4 42초). 내려오고 멈춘 세트는 1초 안.
    # IBI 심박 = [la, ibi_lb] 안 유효 박동(±20% 통과)을 60000/IBI 로 바꾼 5박 이동 중앙값의 최고치.
    # 둘 다 있을 때 높은 값을 고르지 않는 이유: 같은 시각끼리 보면 IBI 심박과 워치 HR 은 거의 같지만(18세트 중앙값
    # −0.3bpm), 창 안 최고치끼리는 세트마다 −18~+8bpm 으로 들쭉날쭉하다(멈춘 직후 박동이 걸러지면 IBI 가 낮고, 흔들림이
    # 크면 높다). 높은 값을 고르면 IBI 가 높게 튄 세트만 올라간다(11-11 P4 오전 워치 117, IBI 125). PR #47 리뷰 답
    ibi_peak, ibi_t = np.nan, None
    if W.get("peak_use_ibi", True):
        # IBI 쪽 창 끝만 peak_ibi_after_s(38초)까지 늘린다(워치 HR 창은 peak_after_s 30초 그대로). 11-19 IBI 묶음 시각을
        # 바로잡자(줄 시각 = 묶음 시작) 첫 유효 IBI 가 묶음 하나(약 8초)만큼 늦어져, 창을 그대로 두면 IBI 보완이 필요한 휴식
        # 4개(계단 세트 48개 중)에서 IBI 출발 심박이 사라졌다. 옛 결과의 창은 실제 시각으로 약 38초까지였다
        # (분석설계_결정사항 '출발 심박 IBI 보완 창 38초', troubleshooting 2026-11-19_IBI_묶음_시각_고침_출발심박_창.md)
        vb = _between(beats, la, lb if ibi_lb is None else ibi_lb)
        vb = vb[vb["valid"]]
        if len(vb) >= 3:
            ih = (60000.0 / vb.set_index("t")["ibi"]).rolling(5, center=True, min_periods=3).median().dropna()
            if len(ih):
                ibi_peak, ibi_t = ih.max(), ih.idxmax()
    early = _between(hr, stop_t, stop_t + pd.Timedelta(seconds=W.get("peak_hr_late_s", 10)))
    watch_late = not early["usable"].any()
    first = np.nan
    after_stop = hr[(hr["t"] >= stop_t) & hr["usable"]]
    if len(after_stop):
        first = (after_stop["t"].iloc[0] - stop_t).total_seconds()
    # 워치 최고가 IBI 심박 최고보다 크게 낮으면 IBI (11-16 P2_D3_2: 워치 HR 이 상태 −5 에서 막 돌아오며 멈춘 직후
    # 1~2초에 '유효'로 낮은 값을 내고 30여 초 뒤에야 정상 값). 11-09~11-11 18세트에서 창 최고끼리 차이는
    # −18~+8bpm 이라 peak_watch_low_bpm(25) 보다 크게 벌어진 적이 없다 → 정상 세트는 그대로 워치 값 (PR #80 리뷰: 이 함수로 옮김)
    # 비교하는 IBI 최고는 [la, ibi_lb](멈춘 뒤 38초) 창, 워치 최고는 [la, lb](30초) 창이라 창 끝이 8초 다르다. 11-16 의
    # −18~+8bpm 도 박동이 약 8초 앞당겨진 옛 시각으로 잰 값이라, 실제 시각으로는 IBI 가 이미 멈춘 뒤 약 38초까지였다
    # (11-19 재계산에서 48휴식 출발 심박이 옛 값 그대로). IBI 최고를 고르면 그 시각(time)도 멈춘 뒤 30~38초일 수 있고,
    # time_to_target 은 그 시각부터 본다(최고점 앞의 오르는 구간을 회복으로 세지 않는 11-09 규칙 그대로, PR #121 리뷰)
    watch_low = (not np.isnan(ibi_peak) and not np.isnan(watch_peak)
                 and ibi_peak - watch_peak > W.get("peak_watch_low_bpm", 25))
    if not np.isnan(ibi_peak) and (np.isnan(watch_peak) or watch_late):
        peak, t, src, why = ibi_peak, ibi_t, "ibi", "late"
    elif watch_low:
        peak, t, src, why = ibi_peak, ibi_t, "ibi", "low"
    else:
        peak, t, src, why = watch_peak, watch_t, ("hr" if watch_t is not None else ""), ""
    return {"peak": peak, "time": t, "source": src, "why": why, "watch_peak": watch_peak, "ibi_peak": ibi_peak,
            "hr_first_after_stop_s": first}


def time_to_target(hw: pd.DataFrame, ra, target: float, peak_t, source: str, W: dict) -> float:
    """회복 소요(초): 회복 시작 ra 부터, 다듬은 워치 HR 이 target 이하가 된 첫 시점까지. 못 내려오면 NaN.
    hw 는 회복 구간의 hr_series. 계단 세트(set_metrics)와 13단계 휴식 요약(anomaly/recovery.py)이 같이 쓴다."""
    sm = _smooth(hw, W["hr_smooth_samples"])
    # 최고점이 휴식 시작 뒤(첫 30초)에 오면 그 전 값은 보지 않는다. 내려오는 동안 워치 HR 이 걸음 박자에
    # 잠겨 낮게 찍히다가 멈춘 뒤에야 뛰어오르는 경우, 휴식 시작 순간이 목표 이하로 잡혀 0초가 됐다 (11-09 P2·P3).
    # 시간은 그대로 휴식 시작부터 잰다
    if peak_t is not None and peak_t > ra:
        sm = sm[sm.index >= peak_t]
    # 출발 심박을 IBI 로 잡은 세트(워치 HR 이 늦게 잡힘)는 워치 HR 이 다시 잡히며 낮은 값에서 올라오는 동안을
    # 회복으로 보지 않는다. 멈춘 뒤 90초 안의 워치 HR 최고점부터 본다 (11-11 리허설 P2: 100 → 131 로 올라오는
    # 첫 값 때문에 회복 소요 20초)
    if source == "ibi":
        early_sm = sm[sm.index < ra + pd.Timedelta(seconds=90)]
        if len(early_sm):
            sm = sm[sm.index >= early_sm.idxmax()]
    hit = sm[sm <= target]
    return (hit.index[0] - ra).total_seconds() if len(hit) else np.nan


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
        # 기준선 박동도 구간 요약과 같은 규칙 (beats_in, PR #121 추가 리뷰 2번): 창 앞쪽에 앞 블록 마지막 묶음에서 넘어온
        # 박동(기준선 버튼 뒤에 뛴 박동)은 넣고, 창 끝(부하 시작) 뒤 박동은 시각으로 빠진다
        bb = beats_in(beats, a, b, s.baseline.label)
        m["baseline_rmssd"], m["baseline_rmssd_pairs"] = rmssd(bb, cfg.ibi["min_pairs"])
        m["baseline_ibi_ratio_valid"] = ratios(bb)["ratio_valid"]
        # IBI 심박 기준선 (11-12): RMSSD 와 같은 유효 박동(±20% 통과)으로 구한 평균 심박 = 60000 / 평균 IBI.
        # 워치 HR 은 삼성 알고리즘이 다듬은 값이라, 같은 박동으로 RMSSD·심박을 같이 보려고 따로 남긴다 (판정엔 아직 안 씀)
        # 계산이 recovery_1min_hr_ibi(박동별 심박의 중앙값)와 다른 이유: 기준선은 90초 창의 "평균 심박"이라
        # 창 안 박동 수 ÷ 시간과 같은 60000/평균 IBI 를 쓴다. 회복 1분은 ±5초 "한 지점 값"이라 박동 몇 개 중
        # 튀는 1개에 덜 흔들리는 중앙값을 쓴다. 둘을 서로 빼서 비교 지표로 쓰려면 한쪽으로 맞춘 뒤 쓴다 (PR #72 리뷰)
        vb = bb[bb["valid"]]
        m["baseline_hr_ibi"] = ibi_hr(vb, "mean")
        # 기준선 동안 유효 워치 HR 이 거의 없으면 IBI 심박 기준선으로 (11-16, 휴식 요약과 같은 함수)
        m["baseline_hr"], m["baseline_hr_source"], usable_ratio = baseline_hr_or_ibi(
            hw, vb, W.get("baseline_hr_min_ratio", 0.5), "mean")
        if m["baseline_hr_source"] == "ibi":
            notes.append(f"기준선 유효 워치 HR {usable_ratio:.0%} → 기준선 HR 은 IBI 심박")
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
    # 회복 구간이 없으면 부하 블록 전체가 창이고 IBI 창도 늘리지 않는다(멈춘 시각이 없어 38초를 잴 기준이 없음)
    if s.recovery_win:
        stop_t = s.recovery_win[0]
        la, lb, ibi_lb = departure_window(stop_t, W)
    else:
        la, lb = s.load_win
        stop_t, ibi_lb = la, lb
    dp = departure_peak(hr, beats, la, lb, stop_t, W, ibi_lb)
    m["load_peak_hr_watch"], m["load_peak_hr_ibi"] = dp["watch_peak"], dp["ibi_peak"]
    m["hr_first_after_stop_s"] = dp["hr_first_after_stop_s"]
    m["load_peak_hr"], peak_t, m["load_peak_source"] = dp["peak"], dp["time"], dp["source"]
    if dp["why"] == "late":
        notes.append(f"멈춘 뒤 {W.get('peak_hr_late_s', 10)}초 안에 워치 HR 없음 → 출발 심박은 IBI 심박")
    elif dp["why"] == "low":
        notes.append(f"워치 최고 {dp['watch_peak']:.0f}가 IBI 심박 최고 {dp['ibi_peak']:.0f}보다 "
                     f"{W.get('peak_watch_low_bpm', 25)}bpm 넘게 낮음 → 출발 심박은 IBI 심박")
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
        m["recovery_1min_hr"] = hr_at(hw, c, W["hr_1min_halfwidth_s"])
        if np.isnan(m["recovery_1min_hr"]):
            notes.append("회복 1분 시점 ±5초에 유효 HR 없음")
        # 최고점이 필요 없는 지표 (11-11, 3안): 1분 → 3분 심박 하강. 두 시점 모두 워치 HR 이 다시 잡힌 뒤라 안정적
        c3 = ra + pd.Timedelta(seconds=W.get("hr_3min_s", 180))
        m["recovery_3min_hr"] = hr_at(hw, c3, W["hr_1min_halfwidth_s"])
        if np.isnan(m["recovery_3min_hr"]):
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
            m["recovery_time_s"] = time_to_target(hw, ra, target, peak_t, m["load_peak_source"], W)
            if np.isnan(m["recovery_time_s"]):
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
    m["hrr60_frac"] = recovery_fraction(m["load_peak_hr"], m["recovery_1min_hr"], m["baseline_hr"], W["frac_min_rise_bpm"])
    rise = m["load_peak_hr"] - m["baseline_hr"]
    if not np.isnan(rise) and not np.isnan(m["recovery_1min_hr"]) and rise < W["frac_min_rise_bpm"]:
        notes.append(f"출발 심박 − 기준선 {rise:.0f}bpm < {W['frac_min_rise_bpm']} → 회복분율 빈칸")
    m["notes"] = " / ".join(notes)
    return m

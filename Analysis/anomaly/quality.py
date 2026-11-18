"""신호 품질 지도 — 구간을 짧은 창으로 밀며 창마다 신호가 좋은지 매긴다.

step-plan 13단계 '신호 품질'의 "SQI 는 ①(시작 기준선)·③(휴식 창) 구간에서 계산·기록만"에 해당한다. 판정·알림에는 아직
쓰지 않는다. 멘토 SQA 도구(2026-11-18 받음, 저장소 밖)의 창 판정 4가지를 참고해 다시 짰고, 가속도·삼성 IBI·HR 상태를 더했다.
개선안 전체와 시험 결과는 docs/분석관련문서/분석툴_개선안.md.

창: [start, start + win_s), start 는 구간 시작부터 step_s 씩. 창 끝이 구간을 넘는 창은 만들지 않는다
    (구간이 win_s 보다 짧으면 창이 없다). 기본 30초 / 10초는 멘토 도구의 기본 창·재생 이동 간격이고,
    가만히 있을 때 박동 30~40개가 들어가 RMSSD 를 구할 수 있는 최소 길이다. --win / --step 으로 바꿔 비교한다.

창 하나의 열 (멘토 도구와 다른 점은 [다름])
  ppg_gap_s     PPG 가 비었거나 나쁜 초. 1초 칸 중 good 표본(status 0, 값 ≠ 0)이 기대 수(표본률)의 절반 미만인 칸 수
                [다름: 멘토 도구는 표본 간격으로 공백 초를 더하고, 상태 코드는 보지 않는다]
  ppg_flat_s    good 인 1초 칸 중 값 폭(최대 − 최소)이 평평 기준 이하인 칸 수. 평평 기준 = 그 구간 good 칸 폭 중앙값 × flat_frac
                [다름: 기준을 파일 전체가 아니라 그 구간에서 잡는다 → 파일 길이에 따라 바뀌지 않음]
  ppg_jump_s    good 인 1초 칸 중 값 뜀(resilience/ppg.py jumps)이 있는 칸 수 [더함: 멘토 도구는 뜀을 보지 않아 필터가 가짜 파형을 만듦]
  bad_signal_ratio  (ppg_gap_s + ppg_flat_s + ppg_jump_s) ÷ win_s (겹치는 칸은 한 번만)
  ppi_cover     창 안에서 PPG 박동 간격(ok_range)이 덮은 시간 ÷ win_s.  ppi_gap_ratio = 1 − ppi_cover
                [다름: 실제 창 길이로 나눈다]
  ppi_n, ppi_outlier_ratio   창 안 PPG 박동 수, 그중 창 중앙값의 0.55배 미만·1.8배 초과 비율 (멘토 도구와 같은 띠)
  ppg_valid_ratio  ±20% 규칙(resilience/ppg.py)을 통과한 비율
  ppg_hr        창 안 유효 PPG 박동 60000/PPI 중앙값
  watch_hr      창 안 유효 워치 HR(status 1) 중앙값.  hr_diff = ppg_hr − watch_hr
                [다름: 멘토 도구는 피크와 같은 줄의 HR 을 읽어, HR 이 따로 줄에 오는 우리 CSV 에서는 거의 비었다]
  ibi_n, ibi_valid_ratio     창 안 삼성 IBI 박동 수와 유효(±20% 통과) 비율 [더함]
  moving_ratio  2초 가속도 SD 가 walk_std 를 넘은 칸 비율 [더함: 멘토 도구는 가속도를 보지 않음]
  reasons       PPG 쪽 나쁜 이유 (';' 구분, 빈 문자열이면 좋음)
                  no_ppg       good PPG 표본이 창의 절반도 안 됨 (원시 PPG 를 안 보내는 구간·미착용·상태 불량)
                  bad_signal   bad_signal_ratio ≥ 30%
                  ppi_gap      ppi_gap_ratio ≥ 20%
                  ppi_outlier  ppi_outlier_ratio ≥ 20%
                  hr_mismatch  |hr_diff| ≥ 25bpm (워치 HR 이 없으면 보지 않음)
                  moving       moving_ratio ≥ 30% (임시값)
  good_ppg      reasons == ""
  good_ibi      ibi_n ≥ win_s ÷ 2 (30bpm 이상) 이고 ibi_valid_ratio ≥ 70% (13단계 회복 판정의 품질 기준과 같은 값)

구간 요약 (summarize)
  win_n, good_ppg_ratio, good_ibi_ratio    창 수, 좋은 창 비율
  cover_ppg, cover_ibi       좋은 창에 하나라도 덮인 초 ÷ 구간 초 (슬라이딩)
  cover_ibi_fixed60          구간 시작부터 1분 고정 칸으로 잘라 good_ibi 기준으로 본 덮인 초 비율 (지금 1분 요약 방식의 손실 비교용)
  top_reasons                PPG 나쁜 이유 많은 순
"""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import pandas as pd

from resilience.metrics import acc_std_bins
from resilience.ppg import PpgSettings, detect_beats, jumps, ppg_samples, sample_rate

REASONS = ["no_ppg", "bad_signal", "ppi_gap", "ppi_outlier", "hr_mismatch", "moving"]
COLUMNS = ["start", "end", "ppg_gap_s", "ppg_flat_s", "ppg_jump_s", "bad_signal_ratio", "ppi_cover", "ppi_gap_ratio", "ppi_n",
           "ppi_outlier_ratio", "ppg_valid_ratio", "ppg_hr", "watch_hr", "hr_diff", "ibi_n", "ibi_valid_ratio",
           "moving_ratio", "reasons", "good_ppg", "good_ibi"]
SUMMARY_COLUMNS = ["win_n", "good_ppg_ratio", "good_ibi_ratio", "cover_ppg", "cover_ibi", "cover_ibi_fixed60", "top_reasons"]


@dataclass
class QualitySettings:
    win_s: int = 30
    step_s: int = 10
    flat_frac: float = 0.05            # 평평 기준 = 구간 1초 폭 중앙값의 이 비율 (멘토 도구와 같은 값)
    min_good_frac: float = 0.5         # 1초 칸 good 표본이 기대 수의 이 비율 미만이면 공백 칸
    bad_signal_max: float = 0.30       # 아래 네 값은 멘토 도구의 판정 기준 그대로
    ppi_gap_max: float = 0.20
    ppi_outlier_max: float = 0.20
    hr_mismatch_bpm: float = 25.0
    outlier_band: tuple[float, float] = (0.55, 1.8)
    moving_max: float = 0.30           # 임시값. 걷기 기준은 회복 시작 찾기와 같은 2초 SD (config windows.walk_std)
    walk_std: float = 300.0
    ibi_min_valid: float = 0.7


def _sec_bins(s: pd.DataFrame, a: pd.Timestamp, n_sec: int, fs: float):
    """[a, a + n_sec) 1초 칸마다 (공백 칸 여부, 값 폭). 폭은 good 표본만, 공백 칸은 NaN."""
    exp = max(1, int(round(fs)))
    sec = ((s["t"] - a) / pd.Timedelta(seconds=1)).to_numpy()
    k = np.floor(sec).astype(int)
    m = (k >= 0) & (k < n_sec) & s["good"].to_numpy()
    k, x = k[m], s["x"].to_numpy()[m]
    cnt = np.bincount(k, minlength=n_sec)
    rng = np.full(n_sec, np.nan)
    if len(k):
        order = np.argsort(k, kind="stable")
        ks, xs = k[order], x[order]
        starts = np.r_[0, np.flatnonzero(np.diff(ks)) + 1]
        mx, mn = np.maximum.reduceat(xs, starts), np.minimum.reduceat(xs, starts)
        rng[ks[starts]] = mx - mn
    return cnt, exp, rng


def quality_map(rows: pd.DataFrame, a: pd.Timestamp, b: pd.Timestamp, ibi_beats: pd.DataFrame, hr: pd.DataFrame,
                settings: QualitySettings | None = None, ppg_settings: PpgSettings | None = None,
                ppg_beats: pd.DataFrame | None = None) -> pd.DataFrame:
    """구간 [a, b) 의 창 품질 표. ibi_beats = apply_filters 결과(하루 전체여도 됨), hr = hr_series 결과.
    ppg_beats 를 주면 다시 검출하지 않는다 (같은 구간 [a, b) 를 detect_beats 로 구한 것. 뜀 기준이 구간 중앙값이라
    다른 구간에서 구한 박동을 넘기면 결과가 조금 달라진다)."""
    st = settings or QualitySettings()
    pst = ppg_settings or PpgSettings()
    n_sec = int((b - a) / pd.Timedelta(seconds=1))
    if n_sec < st.win_s:
        return pd.DataFrame(columns=COLUMNS)
    s = ppg_samples(rows, a, b)
    fs = sample_rate(s)
    cnt, exp, rng = _sec_bins(s, a, n_sec, fs)
    gap_sec = cnt < exp * st.min_good_frac
    jump_sec = np.zeros(n_sec, dtype=bool)
    jm = jumps(s, pst.max_gap_s, pst.jump_k)
    if jm.any():
        k = np.floor(((s["t"][jm] - a) / pd.Timedelta(seconds=1)).to_numpy()).astype(int)
        jump_sec[k[(k >= 0) & (k < n_sec)]] = True
    jump_sec &= ~gap_sec
    ok_rng = rng[~gap_sec & ~jump_sec & ~np.isnan(rng)]
    flat_thr = float(np.median(ok_rng)) * st.flat_frac if len(ok_rng) else 0.0
    flat_sec = ~gap_sec & ~jump_sec & (rng <= flat_thr) if flat_thr > 0 else np.zeros(n_sec, dtype=bool)

    pb = ppg_beats if ppg_beats is not None else detect_beats(s, pst, fs)
    pb = pb[(pb["t"] >= a) & (pb["t"] < b)]
    p_t = ((pb["t"] - a) / pd.Timedelta(seconds=1)).to_numpy()
    p_ppi = pb["ppi"].to_numpy(dtype=float)
    p_rng = pb["ok_range"].to_numpy(dtype=bool)
    p_val = pb["valid"].to_numpy(dtype=bool)

    ib = ibi_beats[(ibi_beats["t"] >= a) & (ibi_beats["t"] < b)]
    i_t = ((ib["t"] - a) / pd.Timedelta(seconds=1)).to_numpy()
    i_val = ib["valid"].to_numpy(dtype=bool)
    hu = hr[(hr["t"] >= a) & (hr["t"] < b) & hr["usable"]]
    h_t = ((hu["t"] - a) / pd.Timedelta(seconds=1)).to_numpy()
    h_v = hu["hr_device"].to_numpy(dtype=float)
    acc = acc_std_bins(rows[(rows["t"] >= a) & (rows["t"] < b)], 2, 5)
    acc = acc[(acc.index >= a) & (acc.index < b)]
    a_t = ((acc.index - a) / pd.Timedelta(seconds=1)).to_numpy()
    a_mv = acc.to_numpy() > st.walk_std

    out = []
    for w0 in range(0, n_sec - st.win_s + 1, st.step_s):
        w1 = w0 + st.win_s
        gap_s = int(gap_sec[w0:w1].sum())
        flat_s = int(flat_sec[w0:w1].sum())
        jump_s = int(jump_sec[w0:w1].sum())
        bad = min(gap_s + flat_s + jump_s, st.win_s) / st.win_s
        # PPI 가 덮은 시간: ok_range 박동 [앞 피크, 이 피크] 를 창으로 잘라 합 (박동끼리 겹치지 않음)
        m = (p_t >= w0) & (p_t < w1 + 2.0)
        cover = 0.0
        for tt, v, ok in zip(p_t[m], p_ppi[m], p_rng[m]):
            if ok:
                cover += max(0.0, min(tt, w1) - max(tt - v / 1000.0, w0))
        cover = min(cover / st.win_s, 1.0)
        inw = (p_t >= w0) & (p_t < w1) & p_rng
        n_ppi = int(inw.sum())
        v = p_ppi[inw]
        if n_ppi >= 3:
            med = np.median(v)
            lo, hi = st.outlier_band
            outlier = float(np.mean((v < max(300.0, med * lo)) | (v > min(2000.0, med * hi))))
        else:
            outlier = np.nan
        valid_ppi = p_ppi[(p_t >= w0) & (p_t < w1) & p_val]
        ppg_valid = float(p_val[(p_t >= w0) & (p_t < w1) & p_rng].mean()) if n_ppi else np.nan
        phr = float(60000.0 / np.median(valid_ppi)) if len(valid_ppi) else np.nan
        hv = h_v[(h_t >= w0) & (h_t < w1)]
        whr = float(np.median(hv)) if len(hv) else np.nan
        diff = phr - whr if not (np.isnan(phr) or np.isnan(whr)) else np.nan
        im = (i_t >= w0) & (i_t < w1)
        i_n = int(im.sum())
        i_ratio = float(i_val[im].mean()) if i_n else np.nan
        am = (a_t >= w0) & (a_t < w1)
        moving = float(a_mv[am].mean()) if am.any() else np.nan

        reasons = []
        if gap_s > st.win_s / 2:
            reasons.append("no_ppg")
        else:
            if bad >= st.bad_signal_max:
                reasons.append("bad_signal")
            if 1 - cover >= st.ppi_gap_max:
                reasons.append("ppi_gap")
            if not np.isnan(outlier) and outlier >= st.ppi_outlier_max:
                reasons.append("ppi_outlier")
            if not np.isnan(diff) and abs(diff) >= st.hr_mismatch_bpm:
                reasons.append("hr_mismatch")
        if not np.isnan(moving) and moving >= st.moving_max:
            reasons.append("moving")
        out.append({
            "start": a + pd.Timedelta(seconds=w0), "end": a + pd.Timedelta(seconds=w1),
            "ppg_gap_s": gap_s, "ppg_flat_s": flat_s, "ppg_jump_s": jump_s, "bad_signal_ratio": bad, "ppi_cover": cover,
            "ppi_gap_ratio": 1 - cover, "ppi_n": n_ppi, "ppi_outlier_ratio": outlier, "ppg_valid_ratio": ppg_valid,
            "ppg_hr": phr, "watch_hr": whr, "hr_diff": diff, "ibi_n": i_n, "ibi_valid_ratio": i_ratio,
            "moving_ratio": moving, "reasons": ";".join(reasons), "good_ppg": not reasons,
            "good_ibi": i_n >= st.win_s / 2 and not np.isnan(i_ratio) and i_ratio >= st.ibi_min_valid,
        })
    return pd.DataFrame(out, columns=COLUMNS)


def covered_ratio(qm: pd.DataFrame, a: pd.Timestamp, b: pd.Timestamp, col: str) -> float:
    """좋은 창(col 이 참)에 하나라도 덮인 초 ÷ 구간 초."""
    n = int((b - a) / pd.Timedelta(seconds=1))
    if n <= 0 or qm.empty:
        return np.nan
    cov = np.zeros(n, dtype=bool)
    for s0, s1 in qm.loc[qm[col].astype(bool), ["start", "end"]].itertuples(index=False):
        i0 = max(0, int((s0 - a) / pd.Timedelta(seconds=1)))
        i1 = min(n, int((s1 - a) / pd.Timedelta(seconds=1)))
        cov[i0:i1] = True
    return float(cov.mean())


def fixed_minute_cover(ibi_beats: pd.DataFrame, a: pd.Timestamp, b: pd.Timestamp,
                       settings: QualitySettings | None = None) -> float:
    """구간 시작부터 1분 고정 칸(마지막 자투리 칸 포함)마다 good_ibi 와 같은 기준(박동 ≥ 칸 초 ÷ 2, 유효 ≥ 70%)으로
    보고, 좋은 칸이 덮은 초 ÷ 구간 초. 지금 1분 요약처럼 칸을 통째로 쓰거나 버릴 때의 손실을 슬라이딩과 비교한다."""
    st = settings or QualitySettings()
    n = (b - a) / pd.Timedelta(seconds=1)
    if n <= 0:
        return np.nan
    ib = ibi_beats[(ibi_beats["t"] >= a) & (ibi_beats["t"] < b)]
    good = 0.0
    c = a
    while c < b:
        e = min(c + pd.Timedelta(seconds=60), b)
        dur = (e - c) / pd.Timedelta(seconds=1)
        m = ib[(ib["t"] >= c) & (ib["t"] < e)]
        if len(m) >= dur / 2 and m["valid"].mean() >= st.ibi_min_valid:
            good += dur
        c = e
    return good / n


def summarize(qm: pd.DataFrame, a: pd.Timestamp, b: pd.Timestamp, ibi_beats: pd.DataFrame,
              settings: QualitySettings | None = None) -> dict:
    out = {c: np.nan for c in SUMMARY_COLUMNS}
    out["win_n"] = len(qm)
    out["cover_ibi_fixed60"] = fixed_minute_cover(ibi_beats, a, b, settings)
    out["top_reasons"] = ""
    if qm.empty:
        return out
    out["good_ppg_ratio"] = float(qm["good_ppg"].mean())
    out["good_ibi_ratio"] = float(qm["good_ibi"].mean())
    out["cover_ppg"] = covered_ratio(qm, a, b, "good_ppg")
    out["cover_ibi"] = covered_ratio(qm, a, b, "good_ibi")
    r = qm["reasons"].str.split(";").explode()
    r = r[r != ""].value_counts()
    out["top_reasons"] = " · ".join(f"{k} {v}" for k, v in r.items())
    return out

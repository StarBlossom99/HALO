"""원시 PPG(녹색) → 박동 피크 → PPI(맥파 박동 간격).

멘토 SQA 도구(2026-11-18 받음, 저장소 밖)의 방식(0.5–4Hz 대역 필터 → 피크 검출 → PPI)을 참고해 다시 짰다.
코드는 가져오지 않았고, 아래가 다르다.
  - 피크 시각을 포물선 보간으로 표본 사이까지 잡는다 (25Hz 표본 간격 40ms 로 끊기지 않게)
  - PPG 상태 코드(status 0 만), 0 값, 0.12초 넘는 공백, 값 뜀에서 조각을 끊고, 조각마다 따로 필터한다.
    값 뜀: status 0 인데도 원시값이 한 표본 사이에 수십만~200만씩 뛰는 곳이 있다 (11-16 P4 휴식 3, 워치의 밝기·증폭 자동
    조정으로 추정). 그대로 필터하면 거대한 가짜 파형·피크가 된다. 표본 사이 변화가 그 구간 중앙값의 jump_k(50)배를 넘으면
    뜀으로 본다 (11-12·16 8개 파일에서 표본 사이의 0.1~1.2%). 원시값이 음수인 것은 흔해서(37~72%) 그대로 쓴다
  - PPI 필터는 삼성 IBI 와 같은 규칙(300~2000ms, 직전 박동 대비 ±20%, resilience/ibi.py)을 쓴다

쓰임 (2026-11-18, 11-12·13·16 계단 세트, docs/분석관련문서/분석툴_개선안.md)
  - 신호 품질 지도(anomaly/quality.py)의 PPI 공백·이상값·워치 HR 불일치
  - 심박 보조(anomaly/hr_fallback.py): 멈춘 직후 30초 유효 박동이 삼성 IBI 중앙 7.5개, PPG 44.5개.
    워치 HR 을 지웠다고 치고 되살리면 차이 절대값 중앙 1.6bpm, 5bpm 안 92%
  - HRV 는 삼성 IBI 로 둔다: PPG 박동 RMSSD 는 삼성 IBI 와 상관 0.89~0.90 이지만 약 1.15~1.24배로 높다
    (기준선 24개·회복 32개). 같은 출처끼리 나누는 비율 지표에서만 쓸 수 있는지 따로 본다
  처음 설정(신호를 뒤집어 골을 피크로)은 박동 위치가 흔들려 틀린 결론을 냈다 (troubleshooting/2026-11-18_PPG_뒤집기_설정_오판.md)

filtfilt 는 앞뒤 양방향 필터라 실시간이 아니라 구간이 끝난 뒤 처리한다 (휴식 창·기준선은 끝난 뒤 채점하므로 그대로 이식 가능).
"""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import pandas as pd
from scipy.signal import butter, filtfilt, find_peaks


@dataclass
class PpgSettings:
    band_hz: tuple[float, float] = (0.5, 4.0)   # 대역 필터 (30~240bpm). 원 기획서는 0.5–5Hz, 멘토 도구·폰 HR1 은 0.5–4Hz
    order: int = 3                              # Butterworth 차수
    max_gap_s: float = 0.12                     # 표본 사이가 이보다 길면 조각을 끊음 (25Hz 표본 간격의 3배)
    jump_k: float = 50.0                        # 표본 사이 변화가 중앙값의 이 배수를 넘으면 값 뜀 → 조각을 끊음
    min_run_s: float = 3.0                      # 이보다 짧은 조각은 필터·피크를 하지 않음
    min_peak_dist_s: float = 0.3                # 피크 최소 간격 (200bpm)
    prominence_frac: float = 0.15               # 피크 돌출 하한 = 조각 필터값 5~95% 폭의 이 비율
    invert: bool = False                        # True 면 뒤집어 골을 피크로 잡는다. 쓰지 않는다: 11-18 기준선 24개에서 뒤집으면
                                                # 유효 박동 60~88%·RMSSD 삼성의 1.6배, 안 뒤집으면 93~98%·1.15배였다
                                                # (troubleshooting/2026-11-18_PPG_뒤집기_설정_오판.md)
    min_ms: float = 300.0                       # PPI 범위·±20% 는 삼성 IBI 와 같은 값 (config ibi)
    max_ms: float = 2000.0
    max_change: float = 0.20


def ppg_samples(rows: pd.DataFrame, a=None, b=None) -> pd.DataFrame:
    """PPG 줄만 (t, x, good). good = status 0 이고 값이 0 이 아님. a·b 를 주면 [a, b)."""
    w = rows[rows["ppg_green"].notna()]
    if a is not None:
        w = w[(w["t"] >= a) & (w["t"] < b)]
    x = w["ppg_green"].to_numpy(dtype=float)
    st = w["ppg_green_status"].to_numpy(dtype=float) if "ppg_green_status" in w else np.zeros(len(w))
    return pd.DataFrame({"t": w["t"].to_numpy(), "x": x, "good": (st == 0) & (x != 0)})


def sample_rate(s: pd.DataFrame, default: float = 25.0) -> float:
    """표본 간격 중앙값으로 Hz. 표본이 모자라면 default."""
    if len(s) < 3:
        return default
    dt = np.diff(s["t"].to_numpy()) / np.timedelta64(1, "s")
    dt = dt[dt > 0]
    return float(1.0 / np.median(dt)) if len(dt) else default


def jumps(s: pd.DataFrame, max_gap_s: float = 0.12, jump_k: float = 50.0) -> np.ndarray:
    """표본마다 '앞 표본에서 값이 뛰었나' (첫 표본은 False). 둘 다 good 이고 max_gap_s 안에 이어진 표본끼리만 본다.
    기준 = 그런 표본 사이 |변화| 중앙값 × jump_k."""
    n = len(s)
    out = np.zeros(n, dtype=bool)
    if n < 3:
        return out
    sec = (s["t"].to_numpy() - s["t"].to_numpy()[0]) / np.timedelta64(1, "s")
    good = s["good"].to_numpy()
    d = np.abs(np.diff(s["x"].to_numpy()))
    pair = good[1:] & good[:-1] & (np.diff(sec) <= max_gap_s)
    if not pair.any():
        return out
    med = float(np.median(d[pair]))
    if med <= 0:
        return out
    out[1:] = pair & (d > med * jump_k)
    return out


def good_runs(s: pd.DataFrame, max_gap_s: float, jump: np.ndarray | None = None) -> np.ndarray:
    """조각 번호 (good 이 아닌 표본은 −1). good 이 끊기거나, 표본 간격이 max_gap_s 를 넘거나, jump 가 참인 표본에서 새 조각."""
    if s.empty:
        return np.array([], dtype=int)
    sec = (s["t"].to_numpy() - s["t"].to_numpy()[0]) / np.timedelta64(1, "s")
    good = s["good"].to_numpy()
    brk = np.r_[True, (np.diff(sec) > max_gap_s) | (good[1:] != good[:-1])]
    if jump is not None:
        brk = brk | jump
    run = np.cumsum(brk) - 1
    return np.where(good, run, -1)


def _runs(s: pd.DataFrame, st: "PpgSettings") -> np.ndarray:
    return good_runs(s, st.max_gap_s, jumps(s, st.max_gap_s, st.jump_k))


def detect_beats(s: pd.DataFrame, settings: PpgSettings | None = None, fs: float | None = None) -> pd.DataFrame:
    """PPG 표본 → 박동 표. 열:
      t       피크 시각 (보간)
      run     조각 번호
      ppi     같은 조각 안 앞 피크와의 간격 ms (조각 첫 피크는 NaN)
      ok_range  ppi 가 min_ms ~ max_ms
      valid   ok_range 이고 직전 ok_range 박동 대비 ±max_change (조각이 바뀌면 기준 초기화, resilience/ibi.py 와 같은 규칙)
    """
    st = settings or PpgSettings()
    cols = ["t", "run", "ppi", "ok_range", "valid"]
    if s.empty:
        return pd.DataFrame(columns=cols)
    fs = fs or sample_rate(s)
    b, a = butter(st.order, list(st.band_hz), btype="bandpass", fs=fs)
    pad = 3 * max(len(a), len(b))
    run = _runs(s, st)
    t0 = s["t"].to_numpy()[0]
    sec = (s["t"].to_numpy() - t0) / np.timedelta64(1, "s")
    x = s["x"].to_numpy()
    recs = []
    for r in np.unique(run[run >= 0]):
        idx = np.flatnonzero(run == r)
        if len(idx) <= pad or sec[idx[-1]] - sec[idx[0]] < st.min_run_s:
            continue
        y = filtfilt(b, a, x[idx])
        if st.invert:
            y = -y
        q05, q95 = np.percentile(y, [5, 95])
        pk, _ = find_peaks(y, distance=max(1, int(fs * st.min_peak_dist_s)),
                           prominence=max(1e-9, (q95 - q05) * st.prominence_frac))
        pk = pk[(pk > 0) & (pk < len(y) - 1)]
        if len(pk) == 0:
            continue
        y0, y1, y2 = y[pk - 1], y[pk], y[pk + 1]
        den = y0 - 2 * y1 + y2
        off = np.divide(0.5 * (y0 - y2), den, out=np.zeros(len(pk)), where=den != 0)
        pt = sec[idx][pk] + np.clip(off, -0.5, 0.5) / fs
        ppi = np.r_[np.nan, np.diff(pt) * 1000]
        for tt, v in zip(pt, ppi):
            recs.append((tt, r, v))
    if not recs:
        return pd.DataFrame(columns=cols)
    out = pd.DataFrame(recs, columns=["sec", "run", "ppi"])
    out["t"] = t0 + pd.to_timedelta(out["sec"], unit="s")
    out["ok_range"] = out["ppi"].between(st.min_ms, st.max_ms)
    valid = np.zeros(len(out), dtype=bool)
    prev, prev_run = None, None
    for i, (ok, v, r) in enumerate(zip(out["ok_range"].to_numpy(), out["ppi"].to_numpy(), out["run"].to_numpy())):
        if r != prev_run:
            prev, prev_run = None, r
        if not ok:
            continue
        valid[i] = prev is None or abs(v - prev) <= st.max_change * prev
        prev = v
    out["valid"] = valid
    return out[cols]


def filtered_signal(s: pd.DataFrame, settings: PpgSettings | None = None, fs: float | None = None) -> pd.Series:
    """그림용: 조각마다 필터한 값 (index = 시각, 필터하지 못한 표본은 NaN). detect_beats 와 같은 필터·뒤집기."""
    st = settings or PpgSettings()
    out = pd.Series(np.nan, index=pd.DatetimeIndex(s["t"].to_numpy()))
    if s.empty:
        return out
    fs = fs or sample_rate(s)
    b, a = butter(st.order, list(st.band_hz), btype="bandpass", fs=fs)
    pad = 3 * max(len(a), len(b))
    run = _runs(s, st)
    vals = out.to_numpy().copy()
    for r in np.unique(run[run >= 0]):
        idx = np.flatnonzero(run == r)
        if len(idx) <= pad:
            continue
        y = filtfilt(b, a, s["x"].to_numpy()[idx])
        vals[idx] = -y if st.invert else y
    return pd.Series(vals, index=out.index)


def ppg_hr(beats: pd.DataFrame, n: int = 5) -> pd.Series:
    """유효 박동의 심박 60000/PPI 를 n 박 이동 중앙값으로 (index = 박동 시각). 그림·심박 보조용."""
    v = beats[beats["valid"]]
    if v.empty:
        return pd.Series(dtype=float)
    return (60000.0 / v.set_index("t")["ppi"]).rolling(n, center=True, min_periods=max(1, n // 2 + 1)).median()

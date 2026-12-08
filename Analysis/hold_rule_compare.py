"""품질 보류 규칙 비교 — 11-19 당시 규칙(채점 구간 전체 유효 IBI 70%)과 대안들을 나란히 계산한다.

2026-12-08부터 제품 규칙은 회복 +60초 ~ 끝의 유효 IBI 70%다(anomaly/recovery.py quality_gate). 아래 '지금'은 그 전 규칙이고
휴식 요약의 recovery_ibi_valid_ratio(채점 구간 전체 값, 열 뜻은 그대로)로 계산하므로, 휴식 요약의 보류와 다를 수 있다.

분석툴_개선안 4번(슬라이딩 창 품질 기준)의 시험이다. 판정·휴식 요약·현황판은 바꾸지 않고 reports/hold_rule/ 에만 쓴다.
먼저 recovery_events.py 를 그 날짜들로 돌려 둔다 (휴식 요약의 회복 시작·지표를 그대로 쓴다).

규칙 (회복 시작 = 휴식 요약 recovery_start, 채점 구간 = 회복 시작부터 scored_s, RMSSD 구간 = +120초 ~ 채점 끝)
  지금  채점 구간 전체(5분 10초)의 삼성 유효 IBI ≥ 70% 가 아니면 휴식 전체 보류
  A    지표별 기준: IBI 가 나빠도 1분 회복분율(워치 HR 로 구함)은 판정에 쓴다. RMSSD 회복률만 IBI 기준을 따른다
  B    슬라이딩 창: RMSSD 구간을 30초 창 · 10초 이동으로 보고(anomaly/quality.py good_ibi = 박동 ≥ 15 · 유효 ≥ 70%),
       좋은 창이 RMSSD 구간의 min_cover(임시 50%) 이상 덮고 좋은 창 안 이웃 유효 박동 쌍이 10개 이상이면
       그 박동으로 RMSSD 를 구한다
  C    RMSSD 구간만 보기: 품질 기준을 RMSSD 를 실제로 구하는 +120초 ~ 끝의 유효 IBI ≥ 70% 로 옮긴다
       (멈춘 직후 2분은 워치가 늦게 잡는 구간이라 RMSSD 에 쓰지 않는데도 지금은 품질 판정에 들어감)
  D    원시 PPG SQI 로 창 고르기: RMSSD 구간을 30초 창 · 10초 이동으로 보고, 원시 PPG 로 매긴 좋은 창
       (anomaly/quality.py good_ppg: 공백·평평·값 뜀 30% 미만, PPG 박동 간격 공백·이상 20% 미만, 워치 HR 과 25bpm 안,
       움직임 30% 미만)이 min_cover 이상 덮으면 그 창 안의 삼성 유효 IBI 로 RMSSD 를 구한다. 삼성 IBI 의 70% 비율 기준은
       보지 않는다(이웃 유효 박동 쌍 10개 이상만). 값은 계속 삼성 IBI 라 출처가 섞이지 않는다
  D2   D 의 좋은 창에 "창 안 PPG 박동 유효 비율(±20% 통과, ppg_valid_ratio) ≥ 70%"를 더한 엄격한 버전
       (D 의 good_ppg 는 멘토 도구 기준이라 박동 간격 이상을 0.55~1.8배 띠로만 봐서, 앉은 휴식에서는 거의 다 좋은 창이 됨)
  E    삼성 상태 코드 무시: IBI 상태 코드를 보지 않고 범위(300~2000ms)·±20% 만으로 유효를 다시 정해, 채점 구간 전체
       유효 ≥ 70% 면 그 박동으로 RMSSD 를 구한다 (resilience/ibi.py apply_filters 에 status = 0 으로 넣음)
  F    손목이 가만히 있던 칸만 상태 코드 무시: 삼성이 무효 표시한 IBI 라도 그 박동이 든 10초 칸 가속도 SD 가 still_sd(20) 이하면
       받아들이고(status = 0), 범위·±20% 는 그대로 거친다. 채점 구간 전체 유효 ≥ 70% 면 판정 가능
판정 가능 = 판정 지표(1분 회복분율, RMSSD 회복률) 중 하나 이상을 그 규칙으로 쓸 수 있음. 부하 미달·휴식 미확인 같은
다른 이유는 따지지 않는다 (품질 보류만 비교).

검증: 지금 규칙을 통과한 휴식에서 B 로 구한 RMSSD 가 지금 RMSSD 와 얼마나 같은지 (기준 장비가 없어 '일치도').
D 를 보며 더한 확인: RMSSD 구간에서 삼성이 상태 코드로 무효 표시한 IBI 가 값 자체는 같은 시각(±5초) 워치 HR 의
간격(60000 / HR)과 ±15% 안에 드는 비율 (inv_agree). 평균 심박과 맞는지만 보는 거친 확인이라, 박동 간 차이(RMSSD)를
구할 만큼 정확한지는 말해 주지 않는다.
한 박씩 비교: RMSSD 구간의 삼성 IBI 마다 시각이 가장 가까운(±0.5초) 우리 PPG 유효 박동의 간격(PPI)과 차이(ms)를 구한다.
삼성 유효 IBI 와 무효 표시 IBI(범위 안)의 차이 분포를 같은 방법으로 비교한다. 이웃 박동끼리 짝지어질 수 있어
차이에는 박동 간 변동(RMSSD 크기)도 섞이므로, 절대값보다 두 분포가 비슷한지를 본다.
같은 비교를 박동이 든 10초 칸 가속도 SD 로 가만히 있음(≤ still_sd)·움직임(> still_sd)으로 나눠, 무효 표시 비율과 차이를 따로 본다.

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python hold_rule_compare.py data/2026-11-09 data/2026-11-10 data/2026-11-11 data/2026-11-12 data/2026-11-13 data/2026-11-16 data/2026-11-18 data/2026-11-19
"""
from __future__ import annotations

import argparse
import contextlib
import io
import sys
from pathlib import Path

import numpy as np
import pandas as pd

from analyze import collect_csvs
from anomaly.quality import QualitySettings, quality_map
from anomaly.recovery import day_signals
from resilience.config import load_config
from resilience.ibi import apply_filters, extract_beats, rmssd
from resilience.metrics import acc_std_bins
from resilience.ppg import detect_beats, ppg_samples
from window_features import iter_days

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

EMPTY_PPG = pd.DataFrame({"t": pd.Series(dtype="datetime64[ns]"), "run": [], "ppi": [], "ok_range": [], "valid": []})


def in_good_windows(beats: pd.DataFrame, qm: pd.DataFrame, col: str = "good_ibi") -> np.ndarray:
    """박동마다 좋은 창(col 이 참)에 들었는지. 창이 겹치면 한 번만."""
    keep = np.zeros(len(beats), dtype=bool)
    if qm.empty or beats.empty:
        return keep
    t = beats["t"].to_numpy()
    for s0, s1 in qm.loc[qm[col].astype(bool), ["start", "end"]].itertuples(index=False):
        keep |= (t >= np.datetime64(s0)) & (t < np.datetime64(s1))
    return keep


def good_cover(qm: pd.DataFrame, a: pd.Timestamp, b: pd.Timestamp, col: str) -> float:
    n = int((b - a) / pd.Timedelta(seconds=1))
    if qm.empty or n <= 0:
        return np.nan
    cov = np.zeros(n, dtype=bool)
    for s0, s1 in qm.loc[qm[col].astype(bool), ["start", "end"]].itertuples(index=False):
        cov[max(0, int((s0 - a).total_seconds())):min(n, int((s1 - a).total_seconds()))] = True
    return float(cov.mean())


def nearest_ppi_diff(sb: pd.DataFrame, pv: pd.DataFrame, max_dt_s: float = 0.5) -> np.ndarray:
    """삼성 박동마다 가장 가까운 PPG 유효 박동 간격과의 차이(ms, 삼성 − PPG). 짝이 없으면 NaN."""
    if sb.empty or pv.empty:
        return np.full(len(sb), np.nan)
    pt = pv["t"].to_numpy()
    st = sb["t"].to_numpy()
    i = np.searchsorted(pt, st).clip(1, len(pt) - 1) if len(pt) > 1 else np.zeros(len(st), dtype=int)
    if len(pt) > 1:
        left = np.abs(st - pt[i - 1]) < np.abs(pt[i] - st)
        i = np.where(left, i - 1, i)
    dt = np.abs((pt[i] - st) / np.timedelta64(1, "s"))
    d = sb["ibi"].to_numpy(dtype=float) - pv["ppi"].to_numpy(dtype=float)[i]
    return np.where(dt <= max_dt_s, d, np.nan)


def compare_rest(ev: pd.Series, sig, qs: QualitySettings, rows, rmssd_start_s: float, min_pairs: int,
                 min_cover: float, beats_nostatus: pd.DataFrame | None = None, beats_still: pd.DataFrame | None = None,
                 sd10: pd.Series | None = None, still_sd: float = 20.0) -> dict:
    stop = ev["recovery_start"]
    end = stop + pd.Timedelta(seconds=float(ev["scored_s"]))
    ra = stop + pd.Timedelta(seconds=rmssd_start_s)
    out = {"ibi_score": ev["recovery_ibi_valid_ratio"], "ibi_rmssd_win": np.nan, "cover_rmssd_win": np.nan,
           "rmssd_now": ev["recovery_rmssd"], "rmssd_B": np.nan, "pairs_B": 0,
           "cover_ppg_win": np.nan, "rmssd_D": np.nan, "pairs_D": 0,
           "ibi_valid_in_good_ppg": np.nan, "ibi_valid_in_bad_ppg": np.nan, "n_in_good_ppg": 0, "n_in_bad_ppg": 0,
           "cover_ppg_strict": np.nan, "rmssd_D2": np.nan, "pairs_D2": 0, "ibi_valid_in_strict": np.nan}
    if ra >= end:
        return out
    bw = sig.beats[(sig.beats["t"] >= ra) & (sig.beats["t"] < end)]
    out["ibi_rmssd_win"] = float(bw["valid"].mean()) if len(bw) else np.nan
    qm = quality_map(rows, ra, end, sig.beats, sig.hr, qs, ppg_beats=EMPTY_PPG)
    if not qm.empty:
        out["cover_rmssd_win"] = good_cover(qm, ra, end, "good_ibi")
        out["rmssd_B"], out["pairs_B"] = rmssd(bw[in_good_windows(bw, qm, "good_ibi")], min_pairs)
    # D: 원시 PPG SQI 로 창을 고름 (PPG 박동은 RMSSD 구간에서 검출, 값 뜀 기준이 구간 중앙값)
    ppg = detect_beats(ppg_samples(rows, ra, end))
    qp = quality_map(rows, ra, end, sig.beats, sig.hr, qs, ppg_beats=ppg)
    if not qp.empty:
        out["cover_ppg_win"] = good_cover(qp, ra, end, "good_ppg")
        g = in_good_windows(bw, qp, "good_ppg")
        out["rmssd_D"], out["pairs_D"] = rmssd(bw[g], min_pairs)
        out["n_in_good_ppg"], out["n_in_bad_ppg"] = int(g.sum()), int((~g).sum())
        if g.any():
            out["ibi_valid_in_good_ppg"] = float(bw.loc[g, "valid"].mean())
        if (~g).any():
            out["ibi_valid_in_bad_ppg"] = float(bw.loc[~g, "valid"].mean())
        qp = qp.assign(good_ppg_strict=qp["good_ppg"].astype(bool) & (pd.to_numeric(qp["ppg_valid_ratio"], errors="coerce") >= qs.ibi_min_valid))
        out["cover_ppg_strict"] = good_cover(qp, ra, end, "good_ppg_strict")
        g2 = in_good_windows(bw, qp, "good_ppg_strict")
        out["rmssd_D2"], out["pairs_D2"] = rmssd(bw[g2], min_pairs)
        out["ibi_valid_in_strict"] = float(bw.loc[g2, "valid"].mean()) if g2.any() else np.nan
    # 구간 빼기 검증용: RMSSD 구간을 30초 칸으로 나눠 짝수 칸만 / 홀수 칸만 남긴 RMSSD (덮임 약 50%를 흉내)
    if len(bw):
        k = ((bw["t"] - ra) / pd.Timedelta(seconds=30)).astype(int)
        out["rmssd_half_even"], _ = rmssd(bw[k % 2 == 0], min_pairs)
        out["rmssd_half_odd"], _ = rmssd(bw[k % 2 == 1], min_pairs)
    # 한 박씩: 삼성 IBI 대 우리 PPG 박동 간격
    pv = ppg[ppg["valid"].astype(bool)].sort_values("t") if len(ppg) else ppg
    if len(bw) and len(pv):
        dv = nearest_ppi_diff(bw[bw["valid"].astype(bool)], pv)
        di = nearest_ppi_diff(bw[(~bw["ok_status"].astype(bool)) & bw["ibi"].between(300, 2000)], pv)
        out["_diff_valid"], out["_diff_inv"] = dv[~np.isnan(dv)], di[~np.isnan(di)]
        if sd10 is not None and not sd10.empty:   # 가만히 있음·움직임으로 나눔
            bsd = bw["t"].dt.floor("10s").map(sd10).to_numpy(dtype=float)
            is_val = bw["valid"].to_numpy(dtype=bool)
            is_inv = (~bw["ok_status"].to_numpy(dtype=bool)) & bw["ibi"].between(300, 2000).to_numpy()
            for tag, m in (("still", bsd <= still_sd), ("move", bsd > still_sd)):
                out[f"n_vi_{tag}"], out[f"n_inv_{tag}"] = int(((is_val | is_inv) & m).sum()), int((is_inv & m).sum())
                a = nearest_ppi_diff(bw[is_val & m], pv)
                b = nearest_ppi_diff(bw[is_inv & m], pv)
                out[f"_dv_{tag}"], out[f"_di_{tag}"] = a[~np.isnan(a)], b[~np.isnan(b)]
    # E: 상태 코드 무시
    if beats_nostatus is not None:
        sw = beats_nostatus[(beats_nostatus["t"] >= stop) & (beats_nostatus["t"] < end)]
        out["ibi_score_E"] = float(sw["valid"].mean()) if len(sw) else np.nan
        rw = beats_nostatus[(beats_nostatus["t"] >= ra) & (beats_nostatus["t"] < end)]
        out["rmssd_E"], out["pairs_E"] = rmssd(rw, min_pairs)
    # F: 손목이 가만히 있던 칸만 상태 코드 무시
    if beats_still is not None:
        sw = beats_still[(beats_still["t"] >= stop) & (beats_still["t"] < end)]
        out["ibi_score_F"] = float(sw["valid"].mean()) if len(sw) else np.nan
        rw = beats_still[(beats_still["t"] >= ra) & (beats_still["t"] < end)]
        out["rmssd_F"], out["pairs_F"] = rmssd(rw, min_pairs)
        out["rmssd_now_calc"], _ = rmssd(bw, min_pairs)   # 같은 구간·같은 방식의 지금 RMSSD (F 비교용)
    # 삼성이 무효 표시한 IBI 가 워치 HR 과 맞는지 (거친 확인)
    hv = sig.hr[sig.hr["usable"]].sort_values("t")
    hv = hv[(hv["t"] >= ra - pd.Timedelta(seconds=10)) & (hv["t"] < end + pd.Timedelta(seconds=10))]
    if len(bw) and len(hv):
        idx = np.searchsorted(hv["t"].to_numpy(), bw["t"].to_numpy()).clip(0, len(hv) - 1)
        ref = 60000.0 / hv["hr_device"].to_numpy(dtype=float)[idx]
        near = np.abs((hv["t"].to_numpy()[idx] - bw["t"].to_numpy()) / np.timedelta64(1, "s")) <= 5
        agree = (np.abs(bw["ibi"].to_numpy(dtype=float) / ref - 1) <= 0.15) & near
        inv = (~bw["ok_status"].to_numpy(dtype=bool)) & near
        val = bw["valid"].to_numpy(dtype=bool) & near
        out["n_inv"], out["n_inv_agree"] = int(inv.sum()), int((agree & inv).sum())
        out["n_val"], out["n_val_agree"] = int(val.sum()), int((agree & val).sum())
    return out


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("folders", nargs="+")
    ap.add_argument("--config", default="config.yaml")
    ap.add_argument("--min-cover", type=float, default=0.5, help="B: 좋은 창이 RMSSD 구간을 덮어야 하는 비율 (임시 0.5)")
    ap.add_argument("--still-sd", type=float, default=20.0, help="F·나눔: 10초 가속도 SD 가 이 값 이하면 가만히 있음 (임시 20)")
    args = ap.parse_args(argv)
    cfg = load_config(args.config)
    qs = QualitySettings()
    W = cfg.windows
    rmssd_start_s = W.get("recovery_rmssd_start_s", 120)
    min_pairs = cfg.ibi.get("min_pairs", 10)
    min_valid = qs.ibi_min_valid

    rows_out = []
    diffs_valid, diffs_inv, diff_tags, split = [], [], [], []
    with contextlib.redirect_stdout(io.StringIO()):   # iter_days 머리줄 숨김
        days = list(iter_days(cfg, collect_csvs(args.folders)))
    for who, pid, date, rec, rows in days:
        f = cfg.reports_dir / "recovery_events" / f"{pid}_{date}_휴식요약.csv"
        if pid is None or not f.exists():
            continue
        evs = pd.read_csv(f, encoding="utf-8-sig", keep_default_na=False, parse_dates=["recovery_start", "rest_time"])
        for c in ("recovery_ibi_valid_ratio", "recovery_rmssd", "baseline_rmssd", "frac_1min", "scored_s", "rmssd_ratio"):
            evs[c] = pd.to_numeric(evs[c], errors="coerce")
        evs = evs[evs["recovery_start"].notna() & evs["scored_s"].notna()]
        if evs.empty:
            continue
        sig = day_signals(rows, cfg.ibi)
        with contextlib.redirect_stdout(io.StringIO()):
            raw = extract_beats(rows)
        b_ns = apply_filters(raw.assign(status=0), **cfg.ibi)   # E: 상태 코드 무시
        sd10 = acc_std_bins(rows, 10, 5)
        if len(raw) and not sd10.empty:
            rsd = raw["t"].dt.floor("10s").map(sd10).to_numpy(dtype=float)
        else:
            rsd = np.full(len(raw), np.nan)
        raw_f = raw.copy()
        raw_f.loc[(raw_f["status"] != 0).to_numpy() & (rsd <= args.still_sd), "status"] = 0
        b_still = apply_filters(raw_f, **cfg.ibi)   # F: 손목이 가만히 있던 칸만 상태 코드 무시
        for _, ev in evs.iterrows():
            r = compare_rest(ev, sig, qs, rows, rmssd_start_s, min_pairs, args.min_cover, b_ns, b_still, sd10,
                             args.still_sd)
            diffs_valid.append(r.pop("_diff_valid", np.array([])))
            diffs_inv.append(r.pop("_diff_inv", np.array([])))
            held = pd.notna(r["ibi_score"]) and r["ibi_score"] < min_valid
            diff_tags.append((pid, held))
            item = {"pid": pid, "held": held}
            for k in ("_dv_still", "_di_still", "_dv_move", "_di_move"):
                item[k] = r.pop(k, np.array([]))
            for k in ("n_vi_still", "n_inv_still", "n_vi_move", "n_inv_move"):
                item[k] = r.get(k, 0)
            split.append(item)
            base = ev["baseline_rmssd"]
            now_ok = pd.notna(r["ibi_score"]) and r["ibi_score"] >= min_valid
            has_frac = pd.notna(ev["frac_1min"])
            has_rmssd_now = pd.notna(ev["rmssd_ratio"])
            b_ok = (pd.notna(r["cover_rmssd_win"]) and r["cover_rmssd_win"] >= args.min_cover and pd.notna(r["rmssd_B"])
                    and pd.notna(base) and base > 0)
            c_ok = pd.notna(r["ibi_rmssd_win"]) and r["ibi_rmssd_win"] >= min_valid and has_rmssd_now
            d_ok = (pd.notna(r["cover_ppg_win"]) and r["cover_ppg_win"] >= args.min_cover and pd.notna(r["rmssd_D"])
                    and pd.notna(base) and base > 0)
            e_ok = (pd.notna(r.get("ibi_score_E")) and r["ibi_score_E"] >= min_valid and pd.notna(r.get("rmssd_E"))
                    and pd.notna(base) and base > 0)
            f_gate = pd.notna(r.get("ibi_score_F")) and r["ibi_score_F"] >= min_valid
            f_rmssd = pd.notna(r.get("rmssd_F")) and pd.notna(base) and base > 0
            d2_ok = (pd.notna(r["cover_ppg_strict"]) and r["cover_ppg_strict"] >= args.min_cover and pd.notna(r["rmssd_D2"])
                     and pd.notna(base) and base > 0)
            rows_out.append({
                "participant": pid, "date": date, "rest_time": ev["rest_time"], "test_set": ev.get("test_set", ""),
                **r, "baseline_rmssd": base, "frac_1min": ev["frac_1min"],
                "judge_now": now_ok and (has_frac or has_rmssd_now),
                "judge_A": has_frac or (now_ok and has_rmssd_now),
                "judge_B": (now_ok and (has_frac or has_rmssd_now)) or b_ok,
                "judge_C": (now_ok and (has_frac or has_rmssd_now)) or c_ok,
                "judge_D": (now_ok and (has_frac or has_rmssd_now)) or d_ok,
                "judge_AD": has_frac or d_ok or (now_ok and has_rmssd_now),
                "judge_D2": (now_ok and (has_frac or has_rmssd_now)) or d2_ok,
                "judge_E": (now_ok and (has_frac or has_rmssd_now))
                           or (pd.notna(r.get("ibi_score_E")) and r["ibi_score_E"] >= min_valid and (has_frac or e_ok)),
                "rmssd_ratio_E": r.get("rmssd_E", np.nan) / base if e_ok else np.nan,
                "judge_F": (now_ok and (has_frac or has_rmssd_now)) or (f_gate and (has_frac or f_rmssd)),
                "judge_AB": has_frac or b_ok or (now_ok and has_rmssd_now),
                "judge_ABC": has_frac or b_ok or c_ok or (now_ok and has_rmssd_now),
                "judge_all": has_frac or b_ok or c_ok or d_ok or (now_ok and has_rmssd_now),
                "rmssd_ratio_B": r["rmssd_B"] / base if b_ok else np.nan,
                "rmssd_ratio_D": r["rmssd_D"] / base if d_ok else np.nan,
            })
    df = pd.DataFrame(rows_out)
    if df.empty:
        print("휴식 없음 — recovery_events.py 를 먼저 돌리기")
        return 1
    out = cfg.reports_dir / "hold_rule"
    out.mkdir(parents=True, exist_ok=True)
    df.to_csv(out / "휴식별.csv", index=False, encoding="utf-8-sig")

    print(f"품질 보류 규칙 비교 (판정 가능 휴식 수 / 전체, B 덮임 기준 {args.min_cover:.0%})")
    print("  참가자  전체  지금   A 지표별  B 슬라이딩  C RMSSD구간  D PPG SQI  D2 엄격  E 상태무시  F 가만히  A+B  A+B+C")
    for p, g in df.groupby("participant"):
        print(f"  {p:<6} {len(g):>4}  {g.judge_now.sum():>4}  {g.judge_A.sum():>8}  {g.judge_B.sum():>10}  {g.judge_C.sum():>11}"
              f"  {g.judge_D.sum():>9}  {g.judge_D2.sum():>7}  {g.judge_E.sum():>9}  {g.judge_F.sum():>7}  {g.judge_AB.sum():>3}  {g.judge_ABC.sum():>5}")
    bad = df[df["ibi_score"] < min_valid]
    if len(bad):
        print(f"  보류 휴식 {len(bad)}개의 원시 PPG 좋은 창 덮임 중앙: D {bad['cover_ppg_win'].median():.0%} · D2 {bad['cover_ppg_strict'].median():.0%}"
              f" (통과 휴식: D {df.loc[df['ibi_score'] >= min_valid, 'cover_ppg_win'].median():.0%}"
              f" · D2 {df.loc[df['ibi_score'] >= min_valid, 'cover_ppg_strict'].median():.0%})")
    ok = df[df["ibi_score"] >= min_valid]
    both = ok.dropna(subset=["rmssd_now", "rmssd_B"])
    if len(both):
        rel = (both["rmssd_B"] / both["rmssd_now"] - 1).abs()
        print(f"\n검증 1: 지금 규칙 통과 휴식 {len(both)}개에서 B RMSSD 대 지금 RMSSD — 차이 절대값 중앙 {rel.median():.1%}, "
              f"10% 안 {(rel <= 0.10).mean():.0%} (좋은 휴식은 창이 거의 다 좋아 같은 박동을 씀 → 당연히 같음)")
    bothd = ok.dropna(subset=["rmssd_now", "rmssd_D"])
    if len(bothd):
        rel = (bothd["rmssd_D"] / bothd["rmssd_now"] - 1).abs()
        print(f"검증 3: 지금 규칙 통과 휴식 {len(bothd)}개에서 D RMSSD 대 지금 RMSSD — 차이 절대값 중앙 {rel.median():.1%}, "
              f"10% 안 {(rel <= 0.10).mean():.0%}, 20% 안 {(rel <= 0.20).mean():.0%}, 상관 {bothd['rmssd_D'].corr(bothd['rmssd_now']):.2f}")
    ng, nb = df["n_in_good_ppg"].sum(), df["n_in_bad_ppg"].sum()
    if ng and nb:
        vg = (df["ibi_valid_in_good_ppg"] * df["n_in_good_ppg"]).sum() / ng
        vb = (df["ibi_valid_in_bad_ppg"].fillna(0) * df["n_in_bad_ppg"]).sum() / nb
        print(f"검증 4: RMSSD 구간 삼성 IBI 박동 중 유효 비율 — PPG 좋은 창 안 {vg:.0%} ({ng:,}박) / 나쁜 창 {vb:.0%} ({nb:,}박)"
              " (원시 PPG SQI 와 삼성 판정이 같은 쪽을 가리키는지)")
    if "n_inv" in df and df["n_inv"].sum():
        bad = df["ibi_score"] < min_valid
        for name, m in (("보류 휴식", bad), ("통과 휴식", ~bad)):
            g = df[m]
            if g["n_inv"].sum():
                print(f"확인 ({name} {m.sum()}개): 삼성이 무효 표시한 IBI 중 워치 HR 간격과 ±15% 안 "
                      f"{g['n_inv_agree'].sum() / g['n_inv'].sum():.0%} ({int(g['n_inv'].sum()):,}박), "
                      f"유효 IBI는 {g['n_val_agree'].sum() / max(g['n_val'].sum(), 1):.0%}")
    def _dist(a):
        a = np.abs(a)
        return f"차이 절대값 중앙 {np.median(a):.0f}ms, 20ms 안 {(a <= 20).mean():.0%}, 50ms 안 {(a <= 50).mean():.0%} ({len(a):,}박)"
    for name, sel in (("전체", lambda t: True), ("보류 휴식", lambda t: t[1]), ("P4", lambda t: t[0] == "P4")):
        dv = np.concatenate([d for d, t in zip(diffs_valid, diff_tags) if sel(t)] or [np.array([])])
        di = np.concatenate([d for d, t in zip(diffs_inv, diff_tags) if sel(t)] or [np.array([])])
        if len(dv) and len(di):
            print(f"한 박씩 ({name}): 삼성 유효 IBI 대 PPG — {_dist(dv)} / 삼성 무효 표시 IBI 대 PPG — {_dist(di)}")
    oke = df[(df["ibi_score"] >= min_valid)].dropna(subset=["rmssd_now", "rmssd_E"])
    if len(oke):
        ratio = oke["rmssd_E"] / oke["rmssd_now"]
        rel = (ratio - 1).abs()
        print(f"검증 5 (E): 지금 규칙 통과 휴식 {len(oke)}개에서 상태 코드 무시 RMSSD 대 지금 RMSSD — 비율 중앙 {ratio.median():.2f}, "
              f"차이 절대값 중앙 {rel.median():.1%}, 10% 안 {(rel <= 0.10).mean():.0%}, 20% 안 {(rel <= 0.20).mean():.0%}, "
              f"상관 {oke['rmssd_E'].corr(oke['rmssd_now']):.2f}")
    for name, sel in (("통과 휴식", df["ibi_score"] >= min_valid), ("보류 휴식", df["ibi_score"] < min_valid)):
        x = df[sel].dropna(subset=["rmssd_now_calc", "rmssd_F"])
        if len(x):
            ratio = x["rmssd_F"] / x["rmssd_now_calc"]
            rel = (ratio - 1).abs()
            print(f"검증 6 (F, {name} {len(x)}개): 손목이 가만히 있던 칸만 상태 무시 RMSSD 대 지금 RMSSD — 비율 중앙 {ratio.median():.2f} "
                  f"(범위 {ratio.min():.2f}~{ratio.max():.2f}), 10% 안 {(rel <= 0.10).mean():.0%}, 20% 안 {(rel <= 0.20).mean():.0%}")
    S = pd.DataFrame(split)
    if len(S):
        groups = (("전체", S["pid"].notna()), ("보류 휴식", S["held"].astype(bool)), ("P4", S["pid"] == "P4"),
                  ("P1·P2", S["pid"].isin(["P1", "P2"])))
        for name, m in groups:
            g = S[m]
            for tag, lab, sign in (("still", "가만히 있음", "≤"), ("move", "움직임", ">")):
                nvi, ninv = g[f"n_vi_{tag}"].sum(), g[f"n_inv_{tag}"].sum()
                dv = np.concatenate(list(g[f"_dv_{tag}"]) or [np.array([])])
                di = np.concatenate(list(g[f"_di_{tag}"]) or [np.array([])])
                if nvi and len(dv) and len(di):
                    print(f"가만히 있음·움직임 ({name} {lab}, 10초 SD {sign} {args.still_sd:g}): 무효 표시 비율 {ninv / nvi:.0%}"
                          f" | 유효 IBI 대 PPG {_dist(dv)} | 무효 IBI 대 PPG {_dist(di)}")
    half = pd.concat([ok[["rmssd_now", c]].rename(columns={c: "half"}) for c in ("rmssd_half_even", "rmssd_half_odd")
                      if c in ok]).dropna()
    if len(half):
        rel = (half["half"] / half["rmssd_now"] - 1).abs()
        print(f"검증 2 (구간 빼기): 같은 휴식에서 RMSSD 구간을 30초 칸 번갈아 절반만 남기면 ({len(half)}개) — "
              f"차이 절대값 중앙 {rel.median():.1%}, 10% 안 {(rel <= 0.10).mean():.0%}, 20% 안 {(rel <= 0.20).mean():.0%}, "
              f"상관 {half['half'].corr(half['rmssd_now']):.2f}")
    print(f"\n저장: {out / '휴식별.csv'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

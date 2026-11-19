"""품질 보류 규칙 비교 — 지금 규칙(채점 구간 전체 유효 IBI 70%)과 대안 세 가지를 나란히 계산한다.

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
판정 가능 = 판정 지표(1분 회복분율, RMSSD 회복률) 중 하나 이상을 그 규칙으로 쓸 수 있음. 부하 미달·휴식 미확인 같은
다른 이유는 따지지 않는다 (품질 보류만 비교).

검증: 지금 규칙을 통과한 휴식에서 B 로 구한 RMSSD 가 지금 RMSSD 와 얼마나 같은지 (기준 장비가 없어 '일치도').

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
from resilience.ibi import rmssd
from window_features import iter_days

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

EMPTY_PPG = pd.DataFrame({"t": pd.Series(dtype="datetime64[ns]"), "run": [], "ppi": [], "ok_range": [], "valid": []})


def good_window_beats(beats: pd.DataFrame, qm: pd.DataFrame) -> pd.DataFrame:
    """좋은 IBI 창(good_ibi)에 든 박동만. 창이 겹치면 한 번만."""
    if qm.empty:
        return beats.iloc[0:0]
    keep = np.zeros(len(beats), dtype=bool)
    t = beats["t"].to_numpy()
    for s0, s1 in qm.loc[qm["good_ibi"].astype(bool), ["start", "end"]].itertuples(index=False):
        keep |= (t >= np.datetime64(s0)) & (t < np.datetime64(s1))
    return beats[keep]


def compare_rest(ev: pd.Series, sig, qs: QualitySettings, rows, rmssd_start_s: float, min_pairs: int,
                 min_cover: float) -> dict:
    stop = ev["recovery_start"]
    end = stop + pd.Timedelta(seconds=float(ev["scored_s"]))
    ra = stop + pd.Timedelta(seconds=rmssd_start_s)
    out = {"ibi_score": ev["recovery_ibi_valid_ratio"], "ibi_rmssd_win": np.nan, "cover_rmssd_win": np.nan,
           "rmssd_now": ev["recovery_rmssd"], "rmssd_B": np.nan, "pairs_B": 0}
    if ra >= end:
        return out
    bw = sig.beats[(sig.beats["t"] >= ra) & (sig.beats["t"] < end)]
    out["ibi_rmssd_win"] = float(bw["valid"].mean()) if len(bw) else np.nan
    qm = quality_map(rows, ra, end, sig.beats, sig.hr, qs, ppg_beats=EMPTY_PPG)
    if not qm.empty:
        n = int((end - ra) / pd.Timedelta(seconds=1))
        cov = np.zeros(n, dtype=bool)
        for s0, s1 in qm.loc[qm["good_ibi"].astype(bool), ["start", "end"]].itertuples(index=False):
            cov[max(0, int((s0 - ra).total_seconds())):min(n, int((s1 - ra).total_seconds()))] = True
        out["cover_rmssd_win"] = float(cov.mean())
        gb = good_window_beats(bw, qm)
        out["rmssd_B"], out["pairs_B"] = rmssd(gb, min_pairs)
    # 구간 빼기 검증용: RMSSD 구간을 30초 칸으로 나눠 짝수 칸만 / 홀수 칸만 남긴 RMSSD (덮임 약 50%를 흉내)
    if len(bw):
        k = ((bw["t"] - ra) / pd.Timedelta(seconds=30)).astype(int)
        out["rmssd_half_even"], _ = rmssd(bw[k % 2 == 0], min_pairs)
        out["rmssd_half_odd"], _ = rmssd(bw[k % 2 == 1], min_pairs)
    return out


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("folders", nargs="+")
    ap.add_argument("--config", default="config.yaml")
    ap.add_argument("--min-cover", type=float, default=0.5, help="B: 좋은 창이 RMSSD 구간을 덮어야 하는 비율 (임시 0.5)")
    args = ap.parse_args(argv)
    cfg = load_config(args.config)
    qs = QualitySettings()
    W = cfg.windows
    rmssd_start_s = W.get("recovery_rmssd_start_s", 120)
    min_pairs = cfg.ibi.get("min_pairs", 10)
    min_valid = qs.ibi_min_valid

    rows_out = []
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
        for _, ev in evs.iterrows():
            r = compare_rest(ev, sig, qs, rows, rmssd_start_s, min_pairs, args.min_cover)
            base = ev["baseline_rmssd"]
            now_ok = pd.notna(r["ibi_score"]) and r["ibi_score"] >= min_valid
            has_frac = pd.notna(ev["frac_1min"])
            has_rmssd_now = pd.notna(ev["rmssd_ratio"])
            b_ok = (pd.notna(r["cover_rmssd_win"]) and r["cover_rmssd_win"] >= args.min_cover and pd.notna(r["rmssd_B"])
                    and pd.notna(base) and base > 0)
            c_ok = pd.notna(r["ibi_rmssd_win"]) and r["ibi_rmssd_win"] >= min_valid and has_rmssd_now
            rows_out.append({
                "participant": pid, "date": date, "rest_time": ev["rest_time"], "test_set": ev.get("test_set", ""),
                **r, "baseline_rmssd": base, "frac_1min": ev["frac_1min"],
                "judge_now": now_ok and (has_frac or has_rmssd_now),
                "judge_A": has_frac or (now_ok and has_rmssd_now),
                "judge_B": (now_ok and (has_frac or has_rmssd_now)) or b_ok,
                "judge_C": (now_ok and (has_frac or has_rmssd_now)) or c_ok,
                "judge_ABC": has_frac or b_ok or c_ok or (now_ok and has_rmssd_now),
                "rmssd_ratio_B": r["rmssd_B"] / base if b_ok else np.nan,
            })
    df = pd.DataFrame(rows_out)
    if df.empty:
        print("휴식 없음 — recovery_events.py 를 먼저 돌리기")
        return 1
    out = cfg.reports_dir / "hold_rule"
    out.mkdir(parents=True, exist_ok=True)
    df.to_csv(out / "휴식별.csv", index=False, encoding="utf-8-sig")

    print(f"품질 보류 규칙 비교 (판정 가능 휴식 수 / 전체, B 덮임 기준 {args.min_cover:.0%})")
    print("  참가자  전체  지금   A 지표별  B 슬라이딩  C RMSSD구간  A+B+C")
    for p, g in df.groupby("participant"):
        print(f"  {p:<6} {len(g):>4}  {g.judge_now.sum():>4}  {g.judge_A.sum():>8}  {g.judge_B.sum():>10}  {g.judge_C.sum():>11}  {g.judge_ABC.sum():>5}")
    ok = df[df["ibi_score"] >= min_valid]
    both = ok.dropna(subset=["rmssd_now", "rmssd_B"])
    if len(both):
        rel = (both["rmssd_B"] / both["rmssd_now"] - 1).abs()
        print(f"\n검증 1: 지금 규칙 통과 휴식 {len(both)}개에서 B RMSSD 대 지금 RMSSD — 차이 절대값 중앙 {rel.median():.1%}, "
              f"10% 안 {(rel <= 0.10).mean():.0%} (좋은 휴식은 창이 거의 다 좋아 같은 박동을 씀 → 당연히 같음)")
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

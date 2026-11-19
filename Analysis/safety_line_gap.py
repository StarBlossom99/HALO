"""최소 안전선 '10분 이상' 세는 방법 비교 — 체크리스트 B-5 (무효 HR 처리). 판정 코드는 바꾸지 않는다.

[1] 계단 부하 블록(라벨 '선 채 팔 작업'·'기타')에서 워치 HR 상태 코드 분포, 블록별 유효 HR 비율, 연속 무효 구간 길이.
    연속 무효 구간 = HR 줄 중 유효(status 1, > 0)가 아닌 줄이 이어진 구간, 길이 = 첫 줄 ~ 끝 줄 + 1초.
[2] 기준(180 − 나이)을 10분 넘게 이어서 넘은 기록(11-15 P1 달리기)에 anomaly/monitor.min_safety_line 을 그대로 돌려
    MonitorSettings.max_gap_s(유효 HR 이 이보다 오래 비면 줄을 끊음)만 바꿔 LONG 후보 시각을 비교한다.
    유효 비율 창 규칙(10분 창 안 유효 HR 비율 ≥ a, 유효 값 중 기준 넘음 비율 ≥ b)도 같이 본다(코드에 없는 대안).
    판 세 가지:
      실제          수집 앱 600초 측정 / 1초 쉼 그대로
      제품 주기     구간 시작부터 120초마다 마지막 15초의 줄을 지움 (제품 105초 측정 / 15초 쉼 흉내)
      + 무효 r      제품 주기 판에서 HR 줄을 평균 20초(지수 분포) 덩어리로 골라 status −10 으로 바꿈, 전체의 r 만큼.
                    계단 부하처럼 무효가 섞이는 운반 작업을 흉내 낸 **가상 실험**이다(seed 0~19 반복)
    알림 시각은 구간 안에서 처음 기준을 넘은 유효 HR 부터 센 분.

한계: 기준을 10분 넘게 넘은 실제 기록은 1명 1번이고 박스 없는 달리기다. 평소 작업의 헛알림 쪽은 이 데이터로 볼 수 없다.

실행 (Analysis 폴더에서, 계단 세트 날짜 폴더를 넣는다. 주말 폴더는 넣지 않는다):
  .\\.venv\\Scripts\\python safety_line_gap.py data/2026-11-12 data/2026-11-13 data/2026-11-16 data/2026-11-18 data/2026-11-19 ^
      --run data/run/2026-11-15 --run-pid P1 --run-window 06:35-08:00
출력 (reports/safety_line_gap/):
  부하블록.csv        블록마다 참가자·날짜·시작·길이·HR 줄 수·상태 코드별 줄 수·유효 비율·가장 긴 연속 무효(초)
  달리기_규칙비교.csv  판 × 규칙별 알림 시각(분, 빈칸 = 알림 없음). 무효 섞은 판은 seed 0
  달리기_반복.csv      무효 비율 × 규칙별 20번 중 알림 난 횟수와 알림 시각 중앙값
"""
from __future__ import annotations

import argparse
import contextlib
import io
import sys
from dataclasses import replace
from pathlib import Path

import numpy as np
import pandas as pd

from analyze import collect_csvs
from anomaly.monitor import LONG, MonitorSettings, min_safety_line
from resilience.config import load_config
from resilience.loader import load_csv
from resilience.metrics import hr_series
from resilience.sets import find_blocks
from window_features import iter_days

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

INVALID_STATUS = -10          # 계단 부하에서 가장 많이 나온 무효 코드 (신호 약함)
GAPS = [30, 60, 120, 180, None]   # None = 끊지 않음 (8-5 계단 세트 계산 방식)
WINDOW_RULES = [(0.5, 0.9), (0.7, 0.9), (0.3, 0.8)]
RATIOS = [0.3, 0.5, 0.7]
SEEDS = range(20)


def invalid_runs(hr: pd.DataFrame) -> list[float]:
    """hr_series 표 → 연속 무효 구간 길이(초) 목록."""
    if hr.empty:
        return []
    ok = hr["usable"].to_numpy()
    run_id = np.cumsum(np.r_[True, ok[1:] != ok[:-1]])
    out = []
    for rid in np.unique(run_id[~ok]):
        t = hr["t"].to_numpy()[run_id == rid]
        out.append((t[-1] - t[0]) / np.timedelta64(1, "s") + 1)
    return out


def load_blocks(cfg, files) -> pd.DataFrame:
    """계단 부하 블록마다 1행."""
    load_labels = set(cfg.labels["load"])
    rows_out = []
    with contextlib.redirect_stdout(io.StringIO()):     # iter_days 머리줄은 숨김
        days = list(iter_days(cfg, files))
    for _who, pid, date, _rec, rows in days:
        for b in find_blocks(rows, cfg.quality["label_break_s"]):
            if b.label not in load_labels:
                continue
            hr = hr_series(rows[(rows["t"] >= b.start) & (rows["t"] < b.end)]).sort_values("t")
            if hr.empty:
                continue
            counts = hr["hr_device_status"].value_counts()
            runs = invalid_runs(hr)
            rows_out.append({"participant": pid, "date": date, "start": b.start, "duration_s": b.duration_s,
                             "hr_rows": len(hr), "valid_ratio": float(hr["usable"].mean()),
                             "longest_invalid_s": max(runs) if runs else 0.0,
                             **{f"status_{int(k)}": int(v) for k, v in counts.items()}})
    df = pd.DataFrame(rows_out)
    status_cols = sorted([c for c in df.columns if c.startswith("status_")], key=lambda c: int(c.split("_")[1]))
    return df[[c for c in df.columns if not c.startswith("status_")] + status_cols].fillna({c: 0 for c in status_cols})


def thin_cycle(rows: pd.DataFrame, cycle_s: float = 120, rest_s: float = 15) -> pd.DataFrame:
    """제품 측정 주기 흉내: 첫 줄부터 cycle_s 마다 마지막 rest_s 초의 줄을 지운다."""
    if rows.empty:
        return rows
    sec = (rows["t"] - rows["t"].iloc[0]).dt.total_seconds() % cycle_s
    return rows[sec < cycle_s - rest_s].reset_index(drop=True)


def inject_invalid(rows: pd.DataFrame, ratio: float, seed: int, mean_run_s: float = 20) -> pd.DataFrame:
    """HR 줄을 평균 mean_run_s 초 덩어리로 골라 status 를 INVALID_STATUS 로 바꾼다 (HR 줄의 ratio 만큼, 가상 실험)."""
    rows = rows.copy()
    hr_idx = rows.index[rows["hr_device_status"].notna()].to_numpy()
    n = len(hr_idx)
    if n == 0 or ratio <= 0:
        return rows
    rng = np.random.default_rng(seed)
    bad = np.zeros(n, bool)
    target = int(n * ratio)
    while bad.sum() < target:
        i = int(rng.integers(0, n))
        bad[i:i + max(1, int(rng.exponential(mean_run_s)))] = True
    rows.loc[hr_idx[bad], "hr_device_status"] = INVALID_STATUS
    return rows


def window_alert(rows: pd.DataFrame, threshold: float, min_valid: float, min_over: float,
                 need_s: int = 600) -> pd.Timestamp | None:
    """10분 창(1초씩 밀기): 창 안 초 중 유효 HR 이 있는 초 비율 ≥ min_valid, 유효 초 중 기준 넘은 초 비율 ≥ min_over 인 첫 창 끝."""
    hr = hr_series(rows)
    if hr.empty:
        return None
    s = hr.set_index("t")
    ok = s["usable"].astype(float).resample("1s").max().fillna(0)
    over = (s["usable"] & (s["hr_device"] > threshold)).astype(float).resample("1s").max().fillna(0)
    roll = f"{need_s}s"
    valid_r = ok.rolling(roll).mean()
    over_r = over.rolling(roll).sum() / ok.rolling(roll).sum()
    full = (ok.index - ok.index[0]).total_seconds() >= need_s
    hit = ok.index[(valid_r >= min_valid) & (over_r >= min_over) & full]
    return hit[0] if len(hit) else None


def first_long(rows: pd.DataFrame, birth_year: int, gap_s: float | None) -> pd.Timestamp | None:
    """min_safety_line 의 첫 LONG 후보 시각 (생년이 있으니 STILL 은 1분 요약 없이는 돌지 않음)."""
    st = replace(MonitorSettings(), max_gap_s=gap_s if gap_s is not None else 1e12)
    c = min_safety_line(rows, birth_year, settings=st)
    c = c[c["rule"] == LONG]
    return c["fired_at"].min() if len(c) else None


def rule_names() -> list[str]:
    names = [f"공백 {g}초 넘으면 끊음" if g else "끊지 않음 (8-5 방식)" for g in GAPS]
    names += [f"10분 창: 유효 {int(a * 100)}%↑ · 넘음 {int(b * 100)}%↑" for a, b in WINDOW_RULES]
    return names


def alerts(rows: pd.DataFrame, birth_year: int, threshold: float) -> list[pd.Timestamp | None]:
    return [first_long(rows, birth_year, g) for g in GAPS] + [window_alert(rows, threshold, a, b) for a, b in WINDOW_RULES]


def _minutes(t, t0) -> float:
    return np.nan if t is None or pd.isna(t) else round((t - t0).total_seconds() / 60, 1)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="최소 안전선 무효 HR 처리 비교 (체크리스트 B-5)")
    ap.add_argument("inputs", nargs="+", help="계단 세트 CSV 파일 또는 날짜 폴더")
    ap.add_argument("--run", required=True, help="기준을 10분 넘게 넘은 기록의 CSV 파일 또는 폴더 (예: data/run/2026-11-15)")
    ap.add_argument("--run-pid", required=True, help="그 기록의 참가자 (생년은 config.local.yaml birth_years)")
    ap.add_argument("--run-window", required=True, help="볼 구간 HH:MM-HH:MM (그 날짜 안)")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/safety_line_gap)")
    args = ap.parse_args(argv)

    cfg = load_config(args.config)
    out = Path(args.out) if args.out else cfg.reports_dir / "safety_line_gap"
    out.mkdir(parents=True, exist_ok=True)

    # [1] 계단 부하 블록
    blocks = load_blocks(cfg, collect_csvs(args.inputs))
    blocks.to_csv(out / "부하블록.csv", index=False, encoding="utf-8-sig")
    status_cols = [c for c in blocks.columns if c.startswith("status_")]
    tot = blocks[status_cols].sum()
    print(f"[1] 계단 부하 블록 {len(blocks)}개 · 길이 중앙값 {blocks['duration_s'].median():.0f}초")
    print("  HR 상태 코드:", ", ".join(f"{c.split('_')[1]}: {int(v)} ({v / tot.sum():.0%})"
                                  for c, v in tot.sort_values(ascending=False).items()))
    vr = blocks["valid_ratio"]
    print(f"  블록별 유효 HR 비율: 중앙값 {vr.median():.0%} · 25% {vr.quantile(.25):.0%} · 75% {vr.quantile(.75):.0%} · 최소 {vr.min():.0%}")
    li = blocks["longest_invalid_s"]
    print(f"  블록마다 가장 긴 연속 무효: 중앙값 {li.median():.0f}초 · 최대 {li.max():.0f}초")
    for g in GAPS[:-1]:
        print(f"    {g}초 넘는 연속 무효가 있는 블록: {int((li > g).sum())}/{len(blocks)}")

    # [2] 기준을 10분 넘게 넘은 기록
    birth = cfg.birth_years.get(args.run_pid)
    if not birth:
        print(f"[오류] {args.run_pid} 생년 없음 (config.local.yaml birth_years)")
        return 1
    run_files = collect_csvs([args.run])
    if not run_files:
        print(f"[오류] {args.run}: CSV 없음")
        return 1
    rows = pd.concat([load_csv(f).rows for f in run_files]).sort_values("t").reset_index(drop=True)
    day = rows["t"].dt.normalize().iloc[0]
    a, b = args.run_window.split("-")
    lo, hi = day + pd.Timedelta(a + ":00"), day + pd.Timedelta(b + ":00")
    rows = rows[(rows["t"] >= lo) & (rows["t"] < hi)].reset_index(drop=True)
    thr = 180 - (lo.year - int(birth))
    hr = hr_series(rows)
    over = hr.loc[hr["usable"] & (hr["hr_device"] > thr), "t"]
    if over.empty:
        print(f"[오류] {args.run_window} 안에 기준 {thr}bpm 을 넘은 유효 HR 없음")
        return 1
    t0 = over.min()
    counts = hr["hr_device_status"].value_counts()
    print(f"\n[2] {args.run_pid} {lo:%Y-%m-%d} {args.run_window} · 기준 {thr}bpm (180 − 나이) · 처음 넘은 시각 {t0:%H:%M:%S}")
    print("  HR 상태 코드:", ", ".join(f"{int(k)}: {v} ({v / len(hr):.0%})" for k, v in counts.items()))

    names = rule_names()
    base = thin_cycle(rows)
    variants = [("실제 (600초/1초)", rows), ("제품 주기 (120초마다 15초 지움)", base)]
    variants += [(f"제품 주기 + 무효 {int(r * 100)}% (seed 0)", inject_invalid(base, r, 0)) for r in RATIOS]
    table = pd.DataFrame({v: [_minutes(t, t0) for t in alerts(vr_rows, birth, thr)] for v, vr_rows in variants},
                         index=names)
    table.index.name = "rule"
    table.to_csv(out / "달리기_규칙비교.csv", encoding="utf-8-sig")
    print("\n  규칙별 알림 시각 (처음 넘은 뒤 분, NaN = 알림 없음)")
    print(table.to_string())

    rep = []
    for r in RATIOS:
        res = [alerts(inject_invalid(base, r, s), birth, thr) for s in SEEDS]
        for j, name in enumerate(names):
            mins = [_minutes(x[j], t0) for x in res if x[j] is not None]
            rep.append({"invalid_ratio": r, "rule": name, "alerted": len(mins), "runs": len(SEEDS),
                        "minutes_median": float(np.median(mins)) if mins else np.nan})
    rep = pd.DataFrame(rep)
    rep.to_csv(out / "달리기_반복.csv", index=False, encoding="utf-8-sig")
    print(f"\n  무효 섞기 {len(SEEDS)}번 반복: 알림 난 횟수 · 알림 시각 중앙값(분)")
    piv = rep.assign(cell=[f"{a}/{n} · {m:.1f}분" if a else f"0/{n}" for a, n, m in
                           zip(rep.alerted, rep.runs, rep.minutes_median)])
    print(piv.pivot(index="rule", columns="invalid_ratio", values="cell").reindex(names).to_string())
    print(f"\n[참고] 무효 섞기는 가상 실험이다. 결과: {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

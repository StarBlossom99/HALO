"""이상 탐지 모델 평가 (13단계 분석기 설계 초안).

사용:
  python anomaly_eval.py ../bio_data                 # galaxy_watch_full_*.csv 전부
  python anomaly_eval.py data/2026-11-12 --out reports/anomaly
  python anomaly_eval.py ../bio_data --simulate 10   # 실측 분포를 본뜬 가상 8시간 × 10일로 평가

참가자는 config.yaml participants(워치 node id)로 찾는다. 결과는 reports/anomaly/(git 제외)에 쓴다.
"""
from __future__ import annotations

import argparse
from pathlib import Path

import pandas as pd

from anomaly.evaluate import ModelSettings, evaluate, load_windows, summarize
from anomaly.simulate import simulate
from resilience.config import load_config


def main() -> None:
    ap = argparse.ArgumentParser(description="개인 기준선 이상 탐지(마할라노비스 / Isolation Forest) 평가")
    ap.add_argument("folder", type=Path, help="galaxy_watch_full_*.csv 가 있는 폴더")
    ap.add_argument("--config", type=Path, default=Path(__file__).with_name("config.yaml"))
    ap.add_argument("--out", type=Path, default=None, help="결과 폴더 (기본: reports/anomaly)")
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--simulate", type=int, default=0, metavar="DAYS",
                    help="실측 1분 요약의 사람별 분포로 가상 8시간 근무일 DAYS 일을 만들어 평가 (실제 성능 근거 아님)")
    args = ap.parse_args()

    cfg = load_config(args.config)
    out = args.out or cfg.reports_dir / "anomaly"
    paths = sorted(args.folder.rglob("galaxy_watch_full_*.csv"))
    if not paths:
        raise SystemExit(f"{args.folder}: galaxy_watch_full_*.csv 없음")

    print(f"CSV {len(paths)}개 읽는 중 …")
    windows = load_windows(paths, cfg)
    if windows.empty:
        raise SystemExit("1분 요약이 하나도 없음")

    print("\n[1분 요약] 참가자·날짜별 (사용 가능 / 전체)")
    tbl = (windows.assign(n=1).groupby(["pid", "date", "feature_set"])
           .agg(total=("n", "sum"), usable=("usable", "sum")).reset_index())
    print(tbl.to_string(index=False))
    reasons = windows.loc[~windows["usable"], "reason"].str.split(";").explode().value_counts()
    print("\n[제외 사유] 구간 수\n" + reasons.to_string())

    if args.simulate:
        windows = simulate(windows, args.simulate, args.seed)
        out = out / "simulated"
        print(f"\n[가상 데이터] 사람 {windows['pid'].nunique()}명 × {args.simulate}일 × 8시간, "
              f"1분 구간 {len(windows)}개 (실측 분포를 본뜸, 실제 성능 근거 아님)")

    ms = ModelSettings(seed=args.seed)
    folds = evaluate(windows, ms)
    if folds.empty:
        raise SystemExit("평가할 수 있는 날이 없음 (사람마다 2일 이상, 하루 시험 구간 10개 이상 필요)")
    summary = summarize(folds)

    pd.set_option("display.width", 200)
    pd.set_option("display.float_format", lambda v: f"{v:.3f}")
    print(f"\n[날짜별 결과] 지속 조건 {ms.persist_n}/{ms.persist_m}분, 기준 = 학습 데이터 {ms.q:.0%} 분위수")
    print(folds.to_string(index=False))
    print("\n[요약] 시험 구간 수 가중 평균")
    print(summary.to_string(index=False))

    out.mkdir(parents=True, exist_ok=True)
    windows.to_csv(out / "window_features.csv", index=False, encoding="utf-8-sig")
    folds.to_csv(out / "folds.csv", index=False, encoding="utf-8-sig")
    summary.to_csv(out / "summary.csv", index=False, encoding="utf-8-sig")
    print(f"\n저장: {out}/ (window_features.csv, folds.csv, summary.csv)")


if __name__ == "__main__":
    main()

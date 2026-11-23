"""출발 심박을 IBI 심박으로 고른 휴식 점검 — troubleshooting/2026-11-23_GalaxyPPG_IBI_보완_팔흔들림_절반심박.md.

recovery_events(휴식 요약, 13단계 제품 판정)를 그대로 돌리면서 departure_peak 호출을 가로채, 출발 심박이 IBI 인 휴식마다
IBI 창(멈춤 −10 ~ +38초) 안 유효 박동과 앞뒤 값을 적는다. 판정 코드는 바꾸지 않는다. 기준 장비가 없어 정답과는 못 비교하고
"앞뒤가 맞는지"만 본다:
  before_stop      멈추기 전 유효 박동 수 (GalaxyPPG 달리기 뒤 실패: 멈추기 전 팔 흔들림을 박동으로 잡음)
  n_valid          창 안 유효 박동 수 (5 미만이면 놓친 박동에 흔들리기 쉬움, 11-20 기록)
  ibi_minus_1min   IBI 최고 − 회복 1분 심박 (음수면 앞뒤가 안 맞음 → 가드 (b) 후보)
  ibi_minus_watch  IBI 최고 − 워치 출발 창 최고 (−25 미만이면 가드 (a) 후보, 지금 low 규칙의 반대 방향)
  ibi_minus_watch60 IBI 최고 − 멈춘 뒤 60초 안 유효 워치 HR 최고

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python ibi_departure_check.py data/2026-11-12 data/2026-11-13 ... [--out 폴더]
출력: <out>/IBI출발점검.csv (기본 reports/ibi_departure) 와 recovery_events 의 휴식 요약들
"""
from __future__ import annotations

import argparse
import os
import sys
from pathlib import Path

import numpy as np
import pandas as pd

import anomaly.recovery as recovery
import recovery_events
from resilience.config import load_config

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

GUARD_WATCH_BPM = 25.0   # 가드 (a) 후보: config windows.peak_watch_low_bpm 과 같은 값


def capture(inputs: list[str], out: Path, config: str) -> list[dict]:
    calls: list[dict] = []
    orig = recovery.departure_peak

    def wrap(hr, beats, la, lb, stop, W, ibi_lb=None):
        d = orig(hr, beats, la, lb, stop, W, ibi_lb)
        if d["source"] == "ibi":
            end = ibi_lb if ibi_lb is not None else lb
            v = beats[(beats["t"] >= la) & (beats["t"] <= end) & beats["valid"]]
            h = hr[(hr["t"] >= stop) & (hr["t"] <= stop + pd.Timedelta(seconds=60)) & hr["usable"]]
            calls.append({"stop": stop, "res": d, "beats": v.copy(),
                          "watch_max_60": h["hr_device"].max() if len(h) else np.nan})
        return d

    recovery.departure_peak = wrap
    try:
        recovery_events.main([*inputs, "--no-iforest", "--config", config, "--out", str(out)])
    finally:
        recovery.departure_peak = orig
    return calls


def rows(calls: list[dict], out: Path) -> pd.DataFrame:
    ev = []
    for f in out.glob("*_휴식요약.csv"):
        d = pd.read_csv(f)
        who, date = f.name.split("_")[:2]
        ev.append(d.assign(who=who, date=date))
    if not ev:
        return pd.DataFrame()
    ev = pd.concat(ev)
    ev["recovery_start"] = pd.to_datetime(ev["recovery_start"])
    by = {c["stop"]: c for c in calls}
    out_rows = []
    for _, r in ev[ev["departure_source"] == "ibi"].iterrows():
        c = by.get(r["recovery_start"])
        if c is None:
            continue
        v, st, d = c["beats"], c["stop"], c["res"]
        out_rows.append({
            "who": r["who"], "date": r["date"], "rest_no": r["rest_no"], "why": d["why"],
            "after_work": r["after_work"], "test_set": r["test_set"], "verdict": r["verdict"], "hold_reason": r["hold_reason"],
            "n_valid": len(v), "before_stop": int((v["t"] < st).sum()),
            "first_valid_s": (v["t"].iloc[0] - st).total_seconds() if len(v) else np.nan,
            "peak_after_stop_s": (d["time"] - st).total_seconds() if d["time"] is not None else np.nan,
            "ibi_peak": d["ibi_peak"], "watch_peak": d["watch_peak"], "watch_max_60": c["watch_max_60"],
            "hr_1min": r["hr_1min"], "departure_hrr_pct": r["departure_hrr_pct"],
            "ibi_minus_1min": d["ibi_peak"] - r["hr_1min"],
            "ibi_minus_watch": d["ibi_peak"] - d["watch_peak"],
            "ibi_minus_watch60": d["ibi_peak"] - c["watch_max_60"],
            "ibi_ms": ";".join(str(int(round(x))) for x in v["ibi"]),
        })
    return pd.DataFrame(out_rows).sort_values(["date", "who", "rest_no"]) if out_rows else pd.DataFrame()


def summarize(ev_all: int, x: pd.DataFrame) -> None:
    print(f"\n출발 심박이 IBI 인 휴식 {len(x)}개 (휴식 요약 전체 {ev_all}개)")
    if x.empty:
        return
    print(f"  why: {x['why'].value_counts().to_dict()} · 첫 유효 IBI 30초 넘음 {(x['first_valid_s'] > 30).sum()}")
    print(f"  멈추기 전 유효 박동 있음 {(x['before_stop'] > 0).sum()} (최고가 멈추기 전 {(x['peak_after_stop_s'] < 0).sum()})")
    print(f"  유효 박동 5개 미만 {(x['n_valid'] < 5).sum()}")
    print(f"  IBI 최고 − 1분 심박: 중앙 {x['ibi_minus_1min'].median():+.1f} · 음수 {(x['ibi_minus_1min'] < 0).sum()} → 가드 (b) 후보")
    print(f"  IBI 최고 − 워치 출발 창 최고 < −{GUARD_WATCH_BPM:.0f}: {(x['ibi_minus_watch'] < -GUARD_WATCH_BPM).sum()} → 가드 (a) 후보")
    flag = x[(x["ibi_minus_1min"] < 0) | (x["ibi_minus_watch"] < -GUARD_WATCH_BPM) | (x["before_stop"] > 0) | (x["n_valid"] < 5)]
    for _, r in flag.iterrows():
        print(f"    {r['who']} {r['date']} 휴식 {r['rest_no']}: IBI {r['ibi_peak']:.0f} · 워치 {r['watch_peak']:.0f} · 1분 {r['hr_1min']:.0f}"
              f" · 박동 {r['n_valid']}(멈추기 전 {r['before_stop']}) · {r['verdict']}")


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="출발 심박을 IBI 로 고른 휴식 점검 (판정 코드는 그대로)")
    ap.add_argument("inputs", nargs="+", help="날짜 폴더 (recovery_events 와 같음)")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/ibi_departure)")
    args = ap.parse_args(argv)
    out = Path(args.out) if args.out else load_config(args.config).reports_dir / "ibi_departure"
    out.mkdir(parents=True, exist_ok=True)
    calls = capture(args.inputs, out, args.config)
    x = rows(calls, out)
    n_all = sum(len(pd.read_csv(f)) for f in out.glob("*_휴식요약.csv"))
    x.to_csv(out / "IBI출발점검.csv", index=False, encoding="utf-8-sig")
    summarize(n_all, x)
    print(f"\n결과: {os.fspath(out / 'IBI출발점검.csv')}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

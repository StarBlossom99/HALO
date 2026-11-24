"""출발 심박을 IBI 심박으로 고른 휴식 점검 — troubleshooting/2026-11-23_GalaxyPPG_IBI_보완_팔흔들림_절반심박.md.

recovery_events(휴식 요약, 13단계 제품 판정)를 그대로 돌리면서 departure_peak 호출을 가로채, 출발 심박이 IBI 인 휴식마다
IBI 창(멈춤 −10 ~ +38초) 안 유효 박동과 앞뒤 값을 적는다. 판정 코드는 바꾸지 않는다. 기준 장비가 없어 정답과는 못 비교하고
"앞뒤가 맞는지"만 본다:
  before_stop      멈추기 전 유효 박동 수 (GalaxyPPG 달리기 뒤 실패: 멈추기 전 팔 흔들림을 박동으로 잡음)
  n_valid          창 안 유효 박동 수 (5 미만이면 놓친 박동에 흔들리기 쉬움, 11-20 기록)
  ibi_minus_1min   IBI 최고 − 회복 1분 심박 (음수면 앞뒤가 안 맞음 → 가드 (b) 후보)
  ibi_minus_watch  IBI 최고 − 워치 출발 창 최고 (−25 미만이면 가드 (a) 후보, 지금 low 규칙의 반대 방향)
  ibi_minus_watch60 IBI 최고 − 멈춘 뒤 60초 안 유효 워치 HR 최고
휴식은 (작업자, 날짜, 멈춘 시각)으로 가로챈 호출과 맞추고, 이번 실행이 쓴 휴식 요약만 센다 (PR #136 리뷰).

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


def capture(inputs: list[str], out: Path, config: str) -> tuple[list[dict], list[tuple[str, str]]]:
    """(가로챈 호출, 이번 실행이 처리한 (작업자, 날짜)). 호출마다 그때 처리하던 (작업자, 날짜)를 붙인다 — 멈춘 시각만으로
    휴식을 찾으면 같은 날 두 사람이 같은 시각에 멈췄을 때 다른 사람의 박동이 붙는다 (PR #136 리뷰)."""
    calls: list[dict] = []
    days: list[tuple[str, str]] = []
    orig, orig_days = recovery.departure_peak, recovery_events.iter_days

    def wrap(hr, beats, la, lb, stop, W, ibi_lb=None):
        d = orig(hr, beats, la, lb, stop, W, ibi_lb)
        if d["source"] == "ibi":
            end = ibi_lb if ibi_lb is not None else lb
            # 제품 departure_peak 와 같은 반열림 구간 [la, end) (_between)
            v = beats[(beats["t"] >= la) & (beats["t"] < end) & beats["valid"]]
            h = hr[(hr["t"] >= stop) & (hr["t"] <= stop + pd.Timedelta(seconds=60)) & hr["usable"]]
            calls.append({"day": days[-1] if days else None, "stop": stop, "res": d, "beats": v.copy(),
                          "watch_max_60": h["hr_device"].max() if len(h) else np.nan})
        return d

    def wrap_days(*a, **k):
        for who, pid, date, rec, rws in orig_days(*a, **k):
            days.append((pid or who, date))       # 휴식 요약 파일 이름과 같은 키 (recovery_events.main)
            yield who, pid, date, rec, rws

    recovery.departure_peak, recovery_events.iter_days = wrap, wrap_days
    try:
        recovery_events.main([*inputs, "--no-iforest", "--config", config, "--out", str(out)])
    finally:
        recovery.departure_peak, recovery_events.iter_days = orig, orig_days
    return calls, days


def read_events(out: Path, days: list[tuple[str, str]]) -> pd.DataFrame:
    """이번 실행이 쓴 휴식 요약만 (출력 폴더에 남은 지난 실행 결과는 읽지 않음, PR #136 리뷰)."""
    ev = []
    for who, date in dict.fromkeys(days):
        f = out / f"{who}_{date}_휴식요약.csv"
        if f.exists():
            ev.append(pd.read_csv(f).assign(who=who, date=date))
    return pd.concat(ev, ignore_index=True) if ev else pd.DataFrame()


def rows(calls: list[dict], ev: pd.DataFrame) -> pd.DataFrame:
    if ev.empty:
        return pd.DataFrame()
    ev = ev.copy()
    ev["recovery_start"] = pd.to_datetime(ev["recovery_start"])
    by = {(*c["day"], c["stop"]): c for c in calls if c["day"] is not None}
    out_rows, missed = [], []
    for _, r in ev[ev["departure_source"] == "ibi"].iterrows():
        c = by.get((r["who"], r["date"], r["recovery_start"]))
        if c is None:
            missed.append(f"{r['who']} {r['date']} 휴식 {r['rest_no']}")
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
    if missed:
        print(f"[경고] 출발 심박이 IBI 인데 가로챈 호출과 짝을 못 찾은 휴식 {len(missed)}개: {', '.join(missed)}")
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
    calls, days = capture(args.inputs, out, args.config)
    ev = read_events(out, days)
    x = rows(calls, ev)
    n_all = len(ev)
    x.to_csv(out / "IBI출발점검.csv", index=False, encoding="utf-8-sig")
    summarize(n_all, x)
    print(f"\n결과: {os.fspath(out / 'IBI출발점검.csv')}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

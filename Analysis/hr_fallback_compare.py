"""심박 보조(분석툴 개선안 3번) 비교·검증 — 옛 휴식 요약 값과 새 방식(워치 HR → IBI 심박 → PPG 심박) 값을 나란히 본다.

판정·현황판·휴식 요약은 바꾸지 않는다. 정의는 anomaly/hr_fallback.py. 결과는 reports/hr_fallback/ 에만 쓴다.

검증 세 가지 (기준 장비가 없어 모두 '일치도'다, 분석설계_결정사항 10절)
  1. 지우고 되살리기: 채점 구간의 +30초 ~ +300초를 30초마다 보며, 워치 HR 이 있는 시점에서 워치 HR 을 지웠다고 치고
     IBI 심박·PPG 심박(어긋남 검사 전·후)이 워치 HR 과 얼마나 같은지 (차이 중앙값, 5bpm 안 비율, 25bpm 넘는 큰 실패 비율)
  2. 출발 심박: 워치 HR 로 출발 심박을 잡은 휴식에서 IBI·PPG 출발 심박이 얼마나 같은지
  3. 옛 값 대 새 값: 빈칸이던 출발 심박·1분·3분 심박·회복 비율이 몇 개 채워지는지, 채운 값의 출처

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python hr_fallback_compare.py data/2026-11-12 data/2026-11-13 data/2026-11-16
"""
from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

import numpy as np
import pandas as pd

from analyze import collect_csvs
from anomaly.hr_fallback import FallbackSettings, fallback_row, ibi_hr_at, ppg_hr_at
from anomaly.recovery import RecoverySettings, day_signals, recovery_events, rests_from_labels, rests_from_schedule
from resilience.config import load_config
from resilience.metrics import hr_at
from resilience.ppg import detect_beats, ppg_samples
from window_features import add_schedule_args, check_schedule_args, day_intervals, iter_days

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

COMPARE = ["departure_hr", "hr_1min", "hr_3min", "frac_1min", "frac_3min"]


def watch_model(meta: dict) -> str:
    m = re.search(r"Galaxy\s*Watch\s*(\d+)", meta.get("device_id", ""), re.I)
    return f"Watch{m.group(1)}" if m else "?"


def masked_points(ev: pd.Series, hr, beats, ppg, st: FallbackSettings, step_s: int = 30, last_s: int = 300) -> list[dict]:
    """채점 구간 +step ~ +last 초를 step 초마다: 워치 HR 이 있는 시점의 워치 값과 다른 출처 값."""
    out = []
    stop = ev["recovery_start"]
    end = stop + pd.Timedelta(seconds=float(ev["scored_s"]))
    for sec in range(step_s, last_s + 1, step_s):
        c = stop + pd.Timedelta(seconds=sec)
        if c + pd.Timedelta(seconds=st.half_s) > end:
            break
        w = hr_at(hr, c, st.half_s)
        if np.isnan(w):
            continue
        i = ibi_hr_at(beats, c, st.half_s, st.min_beats)
        p = ppg_hr_at(ppg, c, st)
        ref = ibi_hr_at(beats, c, st.check_s, st.min_beats)   # 워치를 지웠으니 어긋남 검사는 IBI 와만
        kept = p if np.isnan(ref) or np.isnan(p) or abs(p - ref) < st.mismatch_bpm else np.nan
        out.append({"sec": sec, "watch_hr": w, "ibi": i, "ppg_raw": p, "ppg_checked": kept})
    return out


def agreement(df: pd.DataFrame, col: str) -> dict:
    d = (df[col] - df["watch_hr"]).dropna()
    n_all = len(df)
    if d.empty:
        return {"채운 비율": 0.0, "n": 0, "차이 절대값 중앙": np.nan, "5bpm 안": np.nan, "25bpm 넘음": np.nan}
    return {"채운 비율": len(d) / n_all, "n": len(d), "차이 절대값 중앙": d.abs().median(),
            "5bpm 안": (d.abs() <= 5).mean(), "25bpm 넘음": (d.abs() > 25).mean()}


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="심박 보조 비교·검증 (워치 HR → IBI → PPG)")
    ap.add_argument("inputs", nargs="+", help="CSV 파일 또는 폴더 (하위 폴더 포함)")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    add_schedule_args(ap)
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/hr_fallback)")
    args = ap.parse_args(argv)
    check_schedule_args(ap, args)

    cfg = load_config(args.config)
    files = collect_csvs(args.inputs)
    if not files:
        print("처리할 CSV 없음")
        return 1
    W = cfg.windows
    st = FallbackSettings(half_s=float(W.get("hr_1min_halfwidth_s", 5)))
    out = Path(args.out) if args.out else cfg.reports_dir / "hr_fallback"
    out.mkdir(parents=True, exist_ok=True)

    rests_rows, points = [], []
    for who, pid, date, rec, rows in iter_days(cfg, files):
        intervals, rows, _, _ = day_intervals(cfg, args, date, rows, pid)
        rests = rests_from_schedule(intervals) if args.shift_start else rests_from_labels(intervals, RecoverySettings())
        sig = day_signals(rows, cfg.ibi)
        by = cfg.birth_years.get(pid) if pid else None
        ev = recovery_events(rows, rests, intervals, cfg.ibi, W, birth_year=by, signals=sig, accel_cfg=cfg.accel)
        model = watch_model(rec.meta)
        for no, r in enumerate(rests, 1):
            e = ev.iloc[no - 1]
            ppg = detect_beats(ppg_samples(rows, r.lo, r.hi))   # 휴식 창마다 (signal_quality.py 와 같음)
            v2 = fallback_row(e, sig.hr, sig.beats, ppg, W, st)
            base = {"participant": pid or who, "date": date, "rest_no": no, "watch": model}
            rests_rows.append({**base, "verdict": e["verdict"], "hold_reason": e["hold_reason"],
                               "departure_source": e["departure_source"],
                               **{c: e[c] for c in COMPARE}, **v2})
            if pd.notna(e["recovery_start"]) and pd.notna(e["scored_s"]):
                points += [{**base, **p} for p in masked_points(e, sig.hr, sig.beats, ppg, st)]
    if not rests_rows:
        print("휴식 없음")
        return 0
    rd = pd.DataFrame(rests_rows)
    pt = pd.DataFrame(points)
    rd.to_csv(out / "휴식별_비교.csv", index=False, encoding="utf-8-sig")
    pt.to_csv(out / "검증_시점별.csv", index=False, encoding="utf-8-sig")

    print(f"\n휴식 {len(rd)}개 · 검증 시점 {len(pt)}개 (워치 HR 이 있는 시점)")
    print("\n[1] 워치 HR 을 지웠다고 치고 되살린 값 vs 실제 워치 HR (일치도)")
    rows_ = []
    for name, g in [("전체", pt), *[(m, g) for m, g in pt.groupby("watch")]]:
        for col, label in (("ibi", "IBI 심박"), ("ppg_raw", "PPG 심박(검사 전)"), ("ppg_checked", "PPG 심박(IBI와 어긋남 검사 후)")):
            rows_.append({"묶음": name, "방법": label, **agreement(g, col)})
    t = pd.DataFrame(rows_)
    print(t.to_string(index=False, formatters={"채운 비율": "{:.0%}".format, "5bpm 안": "{:.0%}".format,
                                               "25bpm 넘음": "{:.0%}".format, "차이 절대값 중앙": "{:.1f}".format}))
    t.to_csv(out / "검증_일치도.csv", index=False, encoding="utf-8-sig")

    print("\n[2] 출발 심박: 워치 HR 로 잡은 휴식에서 다른 출처와의 차이")
    hw = rd[rd["departure_source"] == "hr"]
    d = (hw["ppg_departure"] - hw["departure_hr"]).dropna()
    print(f"  워치 출발 심박 휴식 {len(hw)}개 중 PPG 출발 심박 있음 {len(d)}개 · 차이 중앙 {d.median():+.1f} · "
          f"절대값 중앙 {d.abs().median():.1f} · 10bpm 넘음 {int((d.abs() > 10).sum())}개" if len(d) else
          f"  워치 출발 심박 휴식 {len(hw)}개, PPG 출발 심박 없음")

    print("\n[3] 옛 값 대 새 값: 빈칸이 채워진 수")
    for c in COMPARE:
        old, new = rd[c].isna(), rd[f"{c}_v2"].isna()
        src_col = {"departure_hr": "departure_source_v2", "hr_1min": "hr_1min_src", "hr_3min": "hr_3min_src"}.get(c)
        src = ""
        if src_col:
            filled = rd[old & ~new]
            src = " (" + ", ".join(f"{k} {v}" for k, v in filled[src_col].value_counts().items()) + ")" if len(filled) else ""
        same = (rd[c] - rd[f"{c}_v2"]).abs().dropna()
        print(f"  {c:<13} 옛 빈칸 {int(old.sum())} → 새 빈칸 {int(new.sum())}{src} · 둘 다 있는 값 중 달라진 것 {int((same > 1e-9).sum())}")
    dropped = rd["notes_v2"].str.contains("버림").sum()
    print(f"  PPG 값을 어긋남 검사로 버린 휴식: {int(dropped)}개")
    print(f"\n저장: {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

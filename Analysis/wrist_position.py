"""손목 안쪽 착용 비교 (11-19) — P3·P4 의 낮은 회복 품질이 착용 위치(손목 위)와 관계있는지 본다.

수집: 오전 L2(12:02~, 4명 모두 손목 위)와 같은 절차(앉아 3분 → 박스 없이 2개 층 → 앉아 7분 10초)를 14:39 에 다시 했다.
이번에는 P3·P4 만 워치를 손목 안쪽(손바닥 쪽)으로 찼고, P1·P2 는 원래대로 손목 위에 찼다. 같은 사람·같은 워치끼리 비교하고,
P1·P2 는 점심 뒤라서 생긴 차이를 가늠하는 대조군이다. 판정·현황판·휴식 요약에는 쓰지 않는다.

CSV 는 워치마다 0시부터 내보낸 파일 하나(data/wrist_inner/). 오전 L2 도 같은 파일에 들어 있다.
구간·지표는 watch_swap.py 와 같다 (걷기 시작은 가속도, 회복 = walk_stop 부터 310초, 앉음 = 걷기 시작 185초 ~ 5초 전).
더한 것: 회복 구간 10초 가속도 SD 중앙값(손목 움직임), 회복 구간 삼성 IBI 무효 표시 비율을 손목이 가만히 있던 10초 칸
(SD ≤ still_sd)과 움직인 칸으로 나눈 값.
기준 장비가 없어 결과는 일치도이고, 한 번씩만 잰 값이라 경향으로 본다.

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python wrist_position.py data/wrist_inner
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import numpy as np
import pandas as pd

from anomaly.quality import QualitySettings
from anomaly.recovery import day_signals
from resilience.config import load_config
from resilience.loader import load_csv
from resilience.metrics import acc_std_bins, walk_stop
from watch_swap import SCORE_S, SIT_GAP_S, SIT_S, STILL_S, _ts, walk_start, window_metrics

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

# 워치 → (참가자, 오후에 손목 안쪽으로 찼는지)
WATCHES = {
    "GalaxyWatch8-RETT": ("P1", False),
    "GalaxyWatch7-BPGP": ("P2", False),
    "GalaxyWatch6-H24T": ("P3", True),
    "GalaxyWatch6-V2MH": ("P4", True),
}
# 걷기를 찾는 창
WINDOWS = {"오전 L2 (손목 위)": ("12:04:30", "12:08:00"), "오후": ("14:41:30", "14:45:30")}


def movement(rows: pd.DataFrame, sig, a: pd.Timestamp, b: pd.Timestamp, still_sd: float) -> dict:
    w = rows[(rows["t"] >= a) & (rows["t"] < b)]
    sd = acc_std_bins(w, 10, 5)
    bb = sig.beats[(sig.beats["t"] >= a) & (sig.beats["t"] < b)]
    out = {"acc_sd10_median": float(sd.median()) if len(sd) else np.nan}
    if len(bb) and len(sd):
        bsd = bb["t"].dt.floor("10s").map(sd).to_numpy(dtype=float)
        rng = bb["ibi"].between(300, 2000).to_numpy()
        inv = (~bb["ok_status"].to_numpy(dtype=bool)) & rng
        cnt = (bb["valid"].to_numpy(dtype=bool) | inv)
        for tag, m in (("still", bsd <= still_sd), ("move", bsd > still_sd)):
            n = int((cnt & m).sum())
            out[f"inv_ratio_{tag}"] = float((inv & m).sum() / n) if n else np.nan
            out[f"n_{tag}"] = n
    return out


def analyze_file(path: Path, cfg, qs: QualitySettings, still_sd: float) -> list[dict]:
    key = next((k for k in WATCHES if k in path.name), None)
    if key is None:
        print(f"[건너뜀] {path.name}: 워치 목록에 없음")
        return []
    pid, inner = WATCHES[key]
    rows = load_csv(path).rows
    sig = day_signals(rows, cfg.ibi)
    walk_std = cfg.windows.get("walk_std", 300)
    out = []
    for cond, (lo, hi) in WINDOWS.items():
        lo, hi = _ts(lo), _ts(hi)
        place = "손목 안쪽" if (cond == "오후" and inner) else "손목 위"
        base = {"participant": pid, "watch": key.replace("Galaxy", ""), "condition": cond, "placement": place}
        ws = walk_start(rows, lo, hi, walk_std)
        stop = walk_stop(rows, lo, hi + pd.Timedelta(minutes=2), walk_std, 2, still_s=STILL_S)
        if ws is not None:
            a, b = ws - pd.Timedelta(seconds=SIT_S + SIT_GAP_S), ws - pd.Timedelta(seconds=SIT_GAP_S)
            out.append({**base, "part": "앉음", "start": a, "end": b, **window_metrics(rows, sig, a, b, qs),
                        **movement(rows, sig, a, b, still_sd)})
        if stop is not None:
            a, b = stop, min(stop + pd.Timedelta(seconds=SCORE_S), rows["t"].max())
            out.append({**base, "part": "회복", "start": a, "end": b, **window_metrics(rows, sig, a, b, qs),
                        **movement(rows, sig, a, b, still_sd)})
    return out


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("folder")
    ap.add_argument("--config", default="config.yaml")
    ap.add_argument("--still-sd", type=float, default=20.0, help="10초 가속도 SD 가 이 값 이하면 손목이 가만히 있음 (임시 20)")
    args = ap.parse_args(argv)
    cfg = load_config(args.config)
    qs = QualitySettings()
    rows = []
    for f in sorted(Path(args.folder).glob("*.csv")):
        rows += analyze_file(f, cfg, qs, args.still_sd)
    df = pd.DataFrame(rows)
    if df.empty:
        print("결과 없음")
        return 1
    out = cfg.reports_dir / "wrist_position"
    out.mkdir(parents=True, exist_ok=True)
    df.to_csv(out / "비교.csv", index=False, encoding="utf-8-sig")

    def pct(v):
        return "–" if pd.isna(v) else f"{v:.0%}"

    for part in ("회복", "앉음"):
        print(f"\n[{part}] 오전 L2(손목 위) → 오후 (삼성 유효 IBI / PPG 유효 박동 / 10초 가속도 SD 중앙 / "
              f"무효 표시 비율: 손목 가만히 · 움직임)")
        t = df[df["part"] == part]
        for pid, g in t.groupby("participant"):
            for _, r in g.sort_values("start").iterrows():
                print(f"  {pid} {r['watch']:<12} {r['condition']:<11} {r['placement']:<5} {r['start']:%H:%M:%S}  "
                      f"IBI {pct(r['ibi_valid'])}  PPG {pct(r['ppg_valid'])}  움직임 {r['acc_sd10_median']:5.1f}  "
                      f"무효 {pct(r.get('inv_ratio_still'))} · {pct(r.get('inv_ratio_move'))}")
    print(f"\n저장: {out / '비교.csv'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

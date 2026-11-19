"""워치 바꿔 차기 비교 (11-19) — Watch6 착용자만 품질이 낮은 게 기종 탓인지 사람·착용 탓인지 본다.

수집계획.md "워치 바꿔 차기". 판정·현황판·휴식 요약에는 쓰지 않고 콘솔과 reports/watch_swap/비교.csv 에만 쓴다.

같은 워치 파일 하나에서 두 구간을 본다 (CSV 는 워치 주인의 폰에서 나오고 0시부터라 오전 L2 도 들어 있다)
  - 자기 워치: 오전 L2 (자기 워치로 앉아 3분 → 박스 없이 2개 층 → 앉아 7분 10초)
  - 바꿔 차기: 오후 (짝의 워치로 앉아 3분 30초 → 박스 없이 2개 층 → 앉아 7분 10초)
구간은 가속도로 자른다 (메모·라벨은 쓰지 않음: 끝 메모가 없고, 바꿔 차는 동안 누른 라벨이 있음)
  - 걷기 시작: 찾는 창 안 첫 걷기(2초 가속도 SD > walk_std 가 2칸 이상)의 첫 칸
  - 앉음: [걷기 시작 − 185초, 걷기 시작 − 5초) — 일어나는 움직임을 피해 5초 앞에서 끊는다
  - 회복: 회복 시작(walk_stop, 휴식 요약과 같은 함수·같은 60초 규칙)부터 310초 (휴식 요약 채점 구간과 같은 길이)
지표
  - ibi_valid: 그 구간 삼성 IBI 박동 중 유효(상태·범위·±20% 통과) 비율 = 휴식 요약 recovery_ibi_valid_ratio 와 같은 계산
  - ppg_valid: 그 구간 원시 PPG 로 검출한 박동 중 유효 비율 (resilience/ppg.py)
  - cover_ibi, cover_ppg: 30초 창 · 10초 이동으로 좋은 창이 덮은 초 비율 (anomaly/quality.py, signal_quality.py 와 같음)
기준 장비가 없어 결과는 정확도가 아니라 '일치도'다. 구간마다 한 번씩만 잰 값이라 경향으로만 본다.

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python watch_swap.py data/swap
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import numpy as np
import pandas as pd

from anomaly.quality import QualitySettings, quality_map, summarize
from anomaly.recovery import day_signals
from resilience.config import load_config
from resilience.ibi import ratios
from resilience.loader import load_csv
from resilience.metrics import acc_std_bins, walk_stop
from resilience.ppg import detect_beats, ppg_samples

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

DAY = "2026-11-19"
# 워치(파일 이름의 기종-코드) → (주인, 바꿔 차기 때 착용자). 짝: P1 ↔ P3, P2 ↔ P4 (11-19 바꿈)
WATCHES = {
    "GalaxyWatch8-RETT": ("P1", "P3"),
    "GalaxyWatch7-BPGP": ("P2", "P4"),
    "GalaxyWatch6-H24T": ("P3", "P1"),
    "GalaxyWatch6-V2MH": ("P4", "P2"),
}
# 걷기를 찾는 창 (시각)
WINDOWS = {"자기 워치 (오전 L2)": ("12:04:30", "12:08:00"), "바꿔 차기": ("12:44:30", "12:49:00")}
SIT_S, SIT_GAP_S, SCORE_S, STILL_S = 180, 5, 310, 60


def _ts(hhmmss: str) -> pd.Timestamp:
    return pd.Timestamp(f"{DAY} {hhmmss}")


def walk_start(rows: pd.DataFrame, lo: pd.Timestamp, hi: pd.Timestamp, walk_std: float) -> pd.Timestamp | None:
    win = rows[(rows["t"] >= lo) & (rows["t"] < hi)]
    bins = acc_std_bins(win, 2, 5)
    if bins.empty:
        return None
    moving = (bins > walk_std).astype(int)
    run2 = moving & moving.shift(-1, fill_value=0)   # 2칸 이상 연달아
    hits = bins.index[run2.astype(bool)]
    return hits[0] if len(hits) else None


def window_metrics(rows, sig, a: pd.Timestamp, b: pd.Timestamp, qs: QualitySettings) -> dict:
    bb = sig.beats[(sig.beats["t"] >= a) & (sig.beats["t"] < b)]
    q = ratios(bb)
    ppg = detect_beats(ppg_samples(rows, a, b))
    s = summarize(quality_map(rows, a, b, sig.beats, sig.hr, qs, ppg_beats=ppg), a, b, sig.beats, qs)
    return {"ibi_n": q["n_beats"], "ibi_valid": q["ratio_valid"],
            "ppg_n": len(ppg), "ppg_valid": float(ppg["valid"].mean()) if len(ppg) else np.nan,
            "cover_ibi": s["cover_ibi"], "cover_ppg": s["cover_ppg"]}


def analyze_file(path: Path, cfg, qs: QualitySettings) -> list[dict]:
    key = next((k for k in WATCHES if k in path.name), None)
    if key is None:
        print(f"[건너뜀] {path.name}: 워치 목록에 없음")
        return []
    owner, swap_wearer = WATCHES[key]
    rec = load_csv(path)
    rows = rec.rows
    sig = day_signals(rows, cfg.ibi)
    walk_std = cfg.windows.get("walk_std", 300)
    out = []
    for cond, (lo, hi) in WINDOWS.items():
        lo, hi = _ts(lo), _ts(hi)
        ws = walk_start(rows, lo, hi, walk_std)
        stop = walk_stop(rows, lo, hi + pd.Timedelta(minutes=2), walk_std, 2, still_s=STILL_S)
        wearer = owner if cond.startswith("자기") else swap_wearer
        base = {"watch": key.replace("Galaxy", ""), "owner": owner, "wearer": wearer, "condition": cond,
                "walk_start": ws, "recovery_start": stop}
        if ws is not None:
            a, b = ws - pd.Timedelta(seconds=SIT_S + SIT_GAP_S), ws - pd.Timedelta(seconds=SIT_GAP_S)
            out.append({**base, "part": "앉음", "start": a, "end": b, **window_metrics(rows, sig, a, b, qs)})
        if stop is not None:
            a, b = stop, stop + pd.Timedelta(seconds=SCORE_S)
            last = rows["t"].max()
            if b > last:
                b = last
            out.append({**base, "part": "회복", "start": a, "end": b, **window_metrics(rows, sig, a, b, qs)})
    return out


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("folder", help="바꿔 차기 CSV 폴더 (워치마다 0시부터 내보낸 파일 하나)")
    ap.add_argument("--config", default="config.yaml")
    args = ap.parse_args(argv)
    cfg = load_config(args.config)
    qs = QualitySettings()
    rows = []
    for f in sorted(Path(args.folder).glob("*.csv")):
        rows += analyze_file(f, cfg, qs)
    df = pd.DataFrame(rows)
    if df.empty:
        print("결과 없음")
        return 1
    out = cfg.reports_dir / "watch_swap"
    out.mkdir(parents=True, exist_ok=True)
    df.to_csv(out / "비교.csv", index=False, encoding="utf-8-sig")
    for part in ("앉음", "회복"):
        t = df[df["part"] == part]
        print(f"\n[{part}] 착용자 × 워치 (삼성 유효 IBI / PPG 유효 박동 / 좋은 창 덮임 IBI·PPG)")
        for _, r in t.sort_values(["watch", "condition"]).iterrows():
            print(f"  {r['watch']:<12} 착용 {r['wearer']} ({r['condition']:<10}) {r['start']:%H:%M:%S}–{r['end']:%H:%M:%S}"
                  f"  IBI {r['ibi_valid']:.0%} ({r['ibi_n']}박)  PPG {r['ppg_valid']:.0%}"
                  f"  덮임 IBI {r['cover_ibi']:.0%} · PPG {r['cover_ppg']:.0%}")
    print(f"\n저장: {out / '비교.csv'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

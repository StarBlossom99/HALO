"""GalaxyPPG 공개 데이터셋 구조 확인 — 공개데이터셋_PPG박동_검증계획 0단계. 판정·현황판과 별개.

GalaxyPPG(Park, Zheng, Lee, Scientific Data 2025, doi:10.1038/s41597-025-05152-z, CC BY 4.0)를
Zenodo(doi:10.5281/zenodo.14635823)에서 받아 data/public/galaxyppg/ 에 푼 뒤 돌린다 (data/ 는 git 제외).

참가자마다 1행:
  ppg_rows, ppg_fs, ppg_status     Galaxy Watch 원시 PPG 줄 수, 표본 간격 중앙값으로 구한 Hz, 상태 코드별 줄 수
  hr_status                        삼성 HR 상태 코드별 줄 수 (우리 hr_device_status 와 같은 코드)
  ibi_valid_all, ibi_valid_seated  삼성 IBI 박동 중 상태 0 비율. 전체 / 앉은 세션(baseline·meditation·rest) 안에
                                   놓인 박동(박동 시각 = extract_beats, 줄 시각부터 앞으로. PR #136 리뷰 전에는 줄 시각으로 잘랐음)
  lag_s, hr_mad_s                  Polar HR(phoneTimestamp − 9시간)과 삼성 HR(상태 1)을 1초 칸으로 맞출 때
                                   차이 절대값 중앙값이 가장 작은 지연(초, −60~+60)과 그때의 중앙값(bpm).
                                   삼성 HR 은 다듬어진 값이라 이 지연에는 알고리즘 지연이 섞인다 (박동 단위 맞추기는 다음 단계)
  after_last_event_s               마지막 이벤트(running 끝) 뒤로 워치 PPG 가 더 기록된 초 (달리기 뒤 회복, 라벨 없음)
세션마다 길이(초)와 이벤트 기록 오류(대소문자 오타, 끝 이름이 다른 세션으로 찍힘)도 낸다.

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python galaxyppg_inspect.py data/public/galaxyppg/Dataset
출력: reports/public_ppg/구조확인.csv, 세션길이.csv
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import numpy as np
import pandas as pd

from resilience.ibi import extract_beats

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

POLAR_OFFSET_MS = 9 * 3600 * 1000      # Polar phoneTimestamp 는 UTC+9 기준 ms (README) → Unix ms 로 맞춤
SEATED = ["baseline", "meditation-1", "meditation-2", "rest-1", "rest-2", "rest-3", "rest-4", "rest-5"]


def sessions(event: pd.DataFrame) -> tuple[dict[str, tuple[int, int]], list[str]]:
    """세션 → (시작 ms, 끝 ms)와 기록 오류 목록.

    ENTER 다음에 오는 첫 EXIT 로 짝짓는다. Event.csv 에는 'EXIt' 같은 대소문자 오타(P10·P17·P18)와 끝 이름이
    다음 세션으로 찍힌 줄(P13 rest-1 끝이 'rest-2,EXIT')이 있어, 이름이 같은 EXIT 를 찾으면 세션이 빠진다."""
    ev = event.assign(status=event["status"].str.upper()).sort_values("timestamp", kind="stable")
    out, issues, open_ = {}, [], None
    for r in ev.itertuples(index=False):
        if r.status == "ENTER":
            if open_ is not None:
                issues.append(f"{open_[0]} 끝 없음")
            open_ = (r.session, int(r.timestamp))
        elif r.status == "EXIT":
            if open_ is None:      # 짝 없는 EXIT 도 소리 없이 버리지 않고 남긴다 (PR #136 리뷰)
                issues.append(f"{r.session} 시작 없이 끝만 있음")
                continue
            if r.session != open_[0]:
                issues.append(f"{open_[0]} 끝이 '{r.session}'으로 찍힘")
            out[open_[0]] = (open_[1], int(r.timestamp))
            open_ = None
    if open_ is not None:          # 기록이 ENTER 로 끝남: 그 세션은 빠진다 (PR #136 리뷰)
        issues.append(f"{open_[0]} 끝 없음")
    if (event["status"] != event["status"].str.upper()).any():
        issues.append("상태 대소문자 오타: " + ", ".join(sorted(event.loc[event["status"] != event["status"].str.upper(), "session"])))
    return out, issues


def ibi_status(hr: pd.DataFrame) -> list[int]:
    return [x for v in hr["ibiStatus"].dropna() for x in json.loads(v)]


def ibi_rows(h: pd.DataFrame) -> pd.DataFrame:
    """GalaxyWatch/HR.csv → resilience.ibi.extract_beats 가 읽는 줄(t, ibi_list, ibi_status_list, label_block).
    IBI 가 빈 줄은 뺀다. 박동은 extract_beats 가 줄 시각부터 앞으로 놓는다(묶음이 첫 데이터 포인트에 담김, PR #121)."""
    lists = h["ibi"].fillna("[]").map(json.loads)
    stats = h["ibiStatus"].fillna("[]").map(json.loads)
    keep = lists.map(len) > 0
    return pd.DataFrame({"t": pd.to_datetime(h.loc[keep, "timestamp"].astype("int64"), unit="ms").to_numpy(),
                         "ibi_list": lists[keep].map(lambda v: ";".join(str(x) for x in v)).to_numpy(),
                         "ibi_status_list": stats[keep].map(lambda v: ";".join(str(x) for x in v)).to_numpy(),
                         "label_block": ""})


def seated_valid_ratio(hr: pd.DataFrame, ses: dict[str, tuple[int, int]]) -> float:
    """앉은 세션 안에 놓인 박동 중 상태 0 비율. 박동 시각으로 자른다: 줄 시각으로 자르면 세션 끝 직전 줄의 묶음(최대 약
    750초)이 다음 걷기 세션 박동까지 앉은 세션에 넣는다 (PR #136 리뷰)."""
    b = extract_beats(ibi_rows(hr))
    if b.empty:
        return np.nan
    inside = pd.Series(False, index=b.index)
    for s in SEATED:
        if s in ses:
            a, z = (pd.to_datetime(x, unit="ms") for x in ses[s])
            inside |= (b["t"] >= a) & (b["t"] < z)
    return float((b.loc[inside, "status"] == 0).mean()) if inside.any() else np.nan


def best_lag(galaxy_hr: pd.DataFrame, polar_hr: pd.DataFrame, max_lag: int = 60, min_n: int = 300):
    g = galaxy_hr[galaxy_hr["hrStatus"] == 1]
    gs = pd.Series(g["hr"].to_numpy(float), index=(g["timestamp"] // 1000).to_numpy()).groupby(level=0).mean()
    p = polar_hr[polar_hr["hr"] > 0]
    ps = pd.Series(p["hr"].to_numpy(float),
                   index=((p["phoneTimestamp"] - POLAR_OFFSET_MS) // 1000).to_numpy()).groupby(level=0).mean()
    best = (np.nan, np.nan)
    for lag in range(-max_lag, max_lag + 1):
        a = gs.reindex(ps.index + lag).to_numpy()
        m = ~np.isnan(a)
        if m.sum() < min_n:
            continue
        d = float(np.median(np.abs(a[m] - ps.to_numpy()[m])))
        if np.isnan(best[1]) or d < best[1]:
            best = (lag, d)
    return best


def inspect(root: Path) -> tuple[pd.DataFrame, pd.DataFrame]:
    rows, lens = [], []
    for p in sorted(root.glob("P*")):
        r: dict = {"uid": p.name}
        gw, ev_path = p / "GalaxyWatch", p / "Event.csv"
        ev = pd.read_csv(ev_path) if ev_path.exists() else None
        ses, issues = sessions(ev) if ev is not None else ({}, [])
        r["event_issues"] = "; ".join(issues)
        for s, (a, b) in ses.items():
            lens.append({"uid": p.name, "session": s, "seconds": (b - a) / 1000})
        if (gw / "PPG.csv").exists():
            ppg = pd.read_csv(gw / "PPG.csv", usecols=["timestamp", "status"])
            r["ppg_rows"] = len(ppg)
            r["ppg_fs"] = round(1000 / float(np.median(np.diff(ppg["timestamp"].to_numpy()))), 2)
            r["ppg_status"] = json.dumps({int(k): int(v) for k, v in ppg["status"].value_counts().items()})
            if ev is not None:
                r["after_last_event_s"] = (ppg["timestamp"].max() - ev["timestamp"].max()) / 1000
        if (gw / "HR.csv").exists():
            hr = pd.read_csv(gw / "HR.csv")
            r["hr_status"] = json.dumps({int(k): int(v) for k, v in hr["hrStatus"].value_counts().items()})
            st = ibi_status(hr)
            r["ibi_beats"] = len(st)
            r["ibi_valid_all"] = float(np.mean(np.array(st) == 0)) if st else np.nan
            r["ibi_valid_seated"] = seated_valid_ratio(hr, ses)
            polar_hr = p / "PolarH10" / "HR.csv"
            if polar_hr.exists():
                r["lag_s"], r["hr_mad_bpm"] = best_lag(hr, pd.read_csv(polar_hr))
        polar_ibi = p / "PolarH10" / "IBI.csv"
        r["polar_ibi_rows"] = len(pd.read_csv(polar_ibi)) if polar_ibi.exists() else 0
        rows.append(r)
    return pd.DataFrame(rows), pd.DataFrame(lens)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="GalaxyPPG 구조 확인 (공개데이터셋_PPG박동_검증계획 0단계)")
    ap.add_argument("dataset", help="풀어 둔 Dataset 폴더 (P01 … P24, Meta.csv)")
    ap.add_argument("--out", default=str(Path(__file__).with_name("reports") / "public_ppg"))
    args = ap.parse_args(argv)
    root = Path(args.dataset)
    if not (root / "P02").exists():
        print(f"[오류] {root}: P02 폴더가 없음 (Dataset 폴더를 넣는다)")
        return 1
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    summary, lens = inspect(root)
    summary.to_csv(out / "구조확인.csv", index=False, encoding="utf-8-sig")
    lens.to_csv(out / "세션길이.csv", index=False, encoding="utf-8-sig")
    pd.set_option("display.width", 220, "display.max_colwidth", 70)
    print(summary.round(3).to_string(index=False))
    agg = lens.groupby("session")["seconds"].agg(["median", "min", "max", "count"]).round(0)
    print("\n세션 길이(초)\n" + agg.to_string())
    bad = summary[summary["event_issues"] != ""]
    if len(bad):
        print("\n이벤트 기록 오류 (ENTER 다음 EXIT 로 짝지어 씀):")
        for r in bad.itertuples():
            print(f"  {r.uid}: {r.event_issues}")
    for col in ("ibi_valid_seated", "lag_s", "hr_mad_bpm", "after_last_event_s"):
        if col in summary:
            v = summary[col].dropna()
            print(f"{col}: 중앙값 {v.median():.2f} · 범위 {v.min():.2f}~{v.max():.2f} · {len(v)}명")
    return 0


if __name__ == "__main__":
    sys.exit(main())

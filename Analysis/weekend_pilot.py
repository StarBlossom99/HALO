"""주말 평상시 기록 시범 분석 (11-14·15, 수집계획 '주말 평상시 기록').

13단계 측정 사양(분석설계_결정사항 8-3, step-plan 13단계)의 1분 요약·활동 등급·등급별 Isolation Forest·
맥박 소실 감시를 앱 없이 CSV로 돌려 본다. 계단 세트 분석(analyze.py)과 별개이고 현황판에 쓰지 않는다.

실행:
  .\\.venv\\Scripts\\python weekend_pilot.py data/weekend

입력:
  - data/weekend/<날짜>/ 의 CSV (블록 버튼을 누르지 않은 105s/15s 기록). 참가자는 config.yaml participants 로 찾는다
  - 같은 폴더의 활동기록_<P>.md (없으면 활동기록.md). '| 13:05 | 식사 |' 꼴 줄만 읽는다. 첫 시각 ~ '종료' 시각만 분석.
    기록표가 없으면 파일 전체를 분석하고 활동별 표는 건너뛴다
출력 (reports/weekend/, git 제외):
  - <P>_<날짜>_1분요약.csv : 1분 = 1행 (가속도 SD, 등급, HR, IBI 유효 비율, RMSSD, 잰 초, 기록 활동, IF 표시)
  - 요약.csv : 참가자·날짜마다 1행 (주말평상시기록_시범결과.md 표의 값)

시범이라 IF는 같은 날 데이터로 학습하고 같은 데이터를 채점한다(상위 contamination 비율은 반드시 걸림).
"""
from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path

import numpy as np
import pandas as pd
from sklearn.ensemble import IsolationForest

from resilience.config import find_participant, load_config
from resilience.ibi import apply_filters, extract_beats
from resilience.loader import load_csv
from resilience.metrics import acc_std_bins, hr_series

GRADES = ["정지", "가벼움", "활동"]
GRADE_EDGES = [-1, 60, 300, float("inf")]  # 10초 가속도 SD 중앙값 (step-plan 13단계 window_features)
PULSE_GAP_S = 30           # 맥박 소실 후보: HR·IBI 둘 다 이 초 이상 없음 (사양 30~60초의 앞 값)
STILL_SD = 60              # 그 사이 가속도 SD 중앙값이 이 값 미만이면 '움직임 없음'
IF_CONTAMINATION = 0.05
IF_MIN_ROWS = 30
CAUTION_WINDOW, CAUTION_MIN = 5, 3   # IF '주의': 5분 중 3분
AFTER_ACTIVE_MIN = 3       # 걸린 분 앞 3분 안에 '활동' 등급이 있었는지
NO_LOG = "(기록 없음)"
OFF_ACT = "워치 벗음·충전"
RMSSD_MIN_PAIRS = 8       # 1분 RMSSD 에 필요한 이웃 유효 박동 쌍
REPORTS = Path("reports/weekend")
LOG_LINE = re.compile(r"^\|\s*(\d{1,2}:\d{2})\s*\|\s*([^|]+?)\s*\|")


def read_log(folder: Path, pid: str) -> list[tuple[str, str]]:
    for name in (f"활동기록_{pid}.md", "활동기록.md"):
        p = folder / name
        if p.exists():
            out = []
            for line in p.read_text(encoding="utf-8").splitlines():
                m = LOG_LINE.match(line.strip())
                if m:
                    out.append((m.group(1).zfill(5), m.group(2).strip()))
            return out
    return []


def label_minutes(index: pd.DatetimeIndex, log: list[tuple[pd.Timestamp, str]]) -> list[str]:
    acts = []
    for ts in index:
        a = ""
        for (start, name), (end, _) in zip(log, log[1:]):
            if start <= ts < end:
                a = name
                break
        acts.append(a)
    return acts


def minute_rmssd(beats: pd.DataFrame, min_pairs: int) -> pd.Series:
    """1분 칸마다, 같은 연속 구간 안에서 원래 순서상 이웃한 유효 박동 쌍으로 RMSSD."""
    v = beats[beats["valid"]].sort_values("seq")
    if v.empty:
        return pd.Series(dtype=float)
    d = v["ibi"].diff()
    adjacent = (v["seq"].diff() == 1) & (v["seg"].diff() == 0)
    pairs = pd.Series(d[adjacent].to_numpy() ** 2, index=v.loc[adjacent, "t"].to_numpy())
    g = pairs.resample("1min")
    out = np.sqrt(g.mean())
    return out[g.count() >= min_pairs]


def analyse(path: Path, cfg) -> dict | None:
    rec = load_csv(path)
    pid = find_participant(cfg, rec.meta, path.name) or rec.meta.get("device_id", path.stem)
    rows = rec.rows
    day = rows["t"].iloc[0].normalize()
    raw_log = read_log(path.parent, pid)
    log = [(day + pd.Timedelta(hours=int(h[:2]), minutes=int(h[3:])), a) for h, a in raw_log]
    if len(log) >= 2:
        t0, t1 = log[0][0], log[-1][0]
    else:
        t0, t1 = rows["t"].iloc[0].floor("min"), rows["t"].iloc[-1].ceil("min")
        log = []
    rows = rows[(rows["t"] >= t0) & (rows["t"] < t1)]
    print(f"\n=== {pid} · {day:%Y-%m-%d} · {path.name}")
    print(f"  분석 구간 {t0:%H:%M}–{t1:%H:%M} · 측정 {rec.meta.get('measure_times', '?')} · 기록표 {'있음' if log else '없음'}")
    if rows.empty:
        print("  [경고] 분석 구간에 줄이 없음")
        return None

    sd10 = acc_std_bins(rows, 10, 5)
    hr = hr_series(rows)
    hr_ok = hr[hr["usable"]].set_index("t")["hr_device"]
    ib = cfg.ibi
    beats = apply_filters(extract_beats(rows), **ib)
    beat_t = beats.set_index("t")
    ppg_sec = rows[rows["ppg_green_status"].notna()].set_index("t")["ppg_green_status"].resample("1s").count().gt(0)

    m = pd.DataFrame({
        "acc_sd10_med": sd10.resample("1min").median(),
        "hr": hr_ok.resample("1min").median(),
        "hr_n": hr_ok.resample("1min").count(),
        "ibi_valid": beat_t["valid"].resample("1min").sum(),
        "ibi_all": beat_t["valid"].resample("1min").count(),
        "measured_s": ppg_sec.resample("1min").sum(),
    })
    m["rmssd"] = minute_rmssd(beats, RMSSD_MIN_PAIRS)
    m = m[(m.index >= t0) & (m.index < t1)].copy()
    m["ibi_ratio"] = m["ibi_valid"] / m["ibi_all"].replace(0, np.nan)
    m["grade"] = pd.cut(m["acc_sd10_med"], GRADE_EDGES, labels=GRADES)
    m["activity"] = label_minutes(m.index, log) if log else ""
    m.loc[m["activity"] == "", "activity"] = NO_LOG
    # 미착용·충전: 기록표가 '워치 벗음·충전'이거나, 그 분 HR 상태의 절반 이상이 −3(미착용)
    off_ratio = hr.set_index("t")["hr_device_status"].eq(-3).resample("1min").mean()
    # 데이터 없음: 가속도도 PPG도 한 줄도 없는 분 (워치 꺼짐·충전대·측정 멈춤). 쉼 중 가속도를 켜 둔
    # 기록(rest_keep=acc)은 재는 동안 가속도가 늘 들어오므로, 둘 다 없으면 측정하지 않은 시간이다
    m["no_data"] = m["acc_sd10_med"].isna() & m["measured_s"].fillna(0).eq(0)
    m["off_wrist"] = (m["activity"] == OFF_ACT) | (off_ratio.reindex(m.index).fillna(0) >= 0.5) | m["no_data"]
    full = m
    m = full[~full["off_wrist"]].copy()
    if full["off_wrist"].any():
        print(f"  미착용·충전·데이터 없음 {int(full['off_wrist'].sum())}분은 아래 계산에서 뺌"
              f" (그중 데이터 없음 {int(full['no_data'].sum())}분)")

    # 등급별
    g = m.groupby("grade", observed=False)
    by_grade = pd.DataFrame({"분": g.size(), "HR중앙": g["hr"].median().round(1),
                             "IBI유효중앙": g["ibi_ratio"].median().round(2),
                             "RMSSD나온비율": g["rmssd"].apply(lambda s: s.notna().mean() if len(s) else np.nan).round(2)})
    print(f"  1분 행 {len(m)} · HR 있는 분 {m['hr'].notna().mean():.0%} · RMSSD 나온 분 {m['rmssd'].notna().mean():.0%} · 1분 중 잰 초 중앙 {m['measured_s'].median():.0f}")
    print("  [등급별]\n" + by_grade.to_string().replace("\n", "\n    ").join(["    ", ""]))
    if log:
        ct = pd.crosstab(m["activity"], m["grade"]).reindex(columns=GRADES, fill_value=0)
        print("  [기록 활동 × 가속도 등급, 분]\n" + ct.to_string().replace("\n", "\n    ").join(["    ", ""]))

    def still_share(name):
        s = m[m["activity"] == name]
        return round(float((s["grade"] == "정지").mean()), 2) if len(s) else np.nan

    # Isolation Forest (등급별, HR·가속도, 심박 높은 쪽만)
    m["if_flag"] = False
    for grade, sub in m.dropna(subset=["hr", "acc_sd10_med"]).groupby("grade", observed=True):
        if len(sub) < IF_MIN_ROWS:
            continue
        clf = IsolationForest(n_estimators=200, contamination=IF_CONTAMINATION, random_state=0)
        out = clf.fit_predict(sub[["hr", "acc_sd10_med"]].to_numpy()) == -1
        m.loc[sub.index[out & (sub["hr"].to_numpy() > sub["hr"].median())], "if_flag"] = True
    active = (m["grade"] == "활동").astype(int)
    m["after_active"] = active.shift(1).rolling(AFTER_ACTIVE_MIN, min_periods=1).max().fillna(0).astype(bool)
    m["if_caution"] = m["if_flag"].astype(int).rolling(CAUTION_WINDOW, min_periods=1).sum() >= CAUTION_MIN
    flagged = m[m["if_flag"]]
    print(f"  [IF] 심박 높은 쪽으로 걸린 분 {len(flagged)} (그중 앞 {AFTER_ACTIVE_MIN}분 안에 '활동' {int(flagged['after_active'].sum())}) · "
          f"'5분 중 3분' 주의 {int(m['if_caution'].sum())}분")
    for ts, r in flagged.iterrows():
        print(f"    {ts:%H:%M} {r['grade']} HR {r['hr']:.0f} 가속도 {r['acc_sd10_med']:.0f} {r['activity']}"
              f"{' · 활동 직후' if r['after_active'] else ''}{' · 주의' if r['if_caution'] else ''}")

    # 맥박 소실: 유효 HR·유효 박동 둘 다 없는 간격
    ev = pd.DatetimeIndex(hr_ok.index).union(pd.DatetimeIndex(beats.loc[beats["valid"], "t"])).sort_values()
    ev = ev[(ev >= t0) & (ev < t1)]
    gaps = []
    for a, b in zip(ev[:-1], ev[1:]):
        wall = (b - a).total_seconds()
        if wall < PULSE_GAP_S:
            continue
        if full.loc[(full.index >= a.floor("min")) & (full.index <= b.floor("min")), "off_wrist"].any():
            continue  # 미착용·충전과 겹치는 간격은 맥박 소실이 아님
        acc = sd10[(sd10.index >= a) & (sd10.index < b)].median()
        measured = int(ppg_sec[(ppg_sec.index >= a.floor("s")) & (ppg_sec.index < b.floor("s"))].sum())
        gaps.append((a, wall, measured, acc))
    G = pd.DataFrame(gaps, columns=["start", "wall_s", "measured_s", "acc"])
    still = G[G["acc"] < STILL_SD] if len(G) else G
    n_wall30, n_wall60 = len(still), int((still["wall_s"] >= 60).sum()) if len(still) else 0
    n_meas30 = int((still["measured_s"] >= PULSE_GAP_S).sum()) if len(still) else 0
    print(f"  [맥박 소실] 움직임 없이 HR·IBI 둘 다 {PULSE_GAP_S}초+ 없음: 벽시계 기준 {n_wall30}건 (60초+ {n_wall60}건) · "
          f"잰 시간만 세면 {n_meas30}건 (최대 {int(still['measured_s'].max()) if len(still) else 0}초)")
    for _, gr in (still[still["measured_s"] >= PULSE_GAP_S].iterrows() if len(still) else []):
        print(f"    {gr['start']:%H:%M:%S}부터 벽시계 {gr['wall_s']:.0f}초 · 잰 시간 {gr['measured_s']}초 · 가속도 {gr['acc']:.0f}")

    # 배터리: 착용한 분 안에서 줄어든 양만 더해 착용 시간으로 나눈다 (충전 중 오른 값은 안 셈)
    bat = rows[rows["battery"].notna()].set_index("t")["battery"]
    worn_min = full.index[~full["off_wrist"]]
    drop = bat.diff()
    drop = drop[(drop < 0) & drop.index.floor("min").isin(worn_min)]
    worn_h = len(worn_min) / 60
    per_h = float(-drop.sum() / worn_h) if len(bat) > 1 and worn_h else np.nan
    charged = bool((bat.diff() > 0).any())
    print(f"  [배터리] {bat.iloc[0]:.0f} → {bat.iloc[-1]:.0f}% · 착용 {worn_h:.1f}시간 동안 {-drop.sum():.0f}% 줄어 {per_h:.1f}%/h"
          f"{' · 중간에 충전함' if charged else ''}")

    reports = REPORTS
    reports.mkdir(parents=True, exist_ok=True)
    full = full.join(m[["if_flag", "after_active", "if_caution"]])
    full.to_csv(reports / f"{pid}_{day:%Y-%m-%d}_1분요약.csv", encoding="utf-8-sig", index_label="minute")

    row = {"participant": pid, "date": f"{day:%Y-%m-%d}", "device": rec.meta.get("device_id", ""),
           "measure_times": rec.meta.get("measure_times", ""), "window": f"{t0:%H:%M}-{t1:%H:%M}",
           "minutes": len(m), "off_wrist_min": int(full["off_wrist"].sum()), "hr_minute_ratio": round(m["hr"].notna().mean(), 2),
           "rmssd_minute_ratio": round(m["rmssd"].notna().mean(), 2), "measured_s_median": m["measured_s"].median()}
    for gname in GRADES:
        r = by_grade.loc[gname]
        row.update({f"{gname}_분": int(r["분"]), f"{gname}_HR": r["HR중앙"], f"{gname}_IBI유효": r["IBI유효중앙"]})
    row.update({"누움·낮잠_정지비율": still_share("누움·낮잠"), "앉아쉼_정지비율": still_share("앉아 쉼"),
                "if_flag_min": len(flagged), "if_flag_after_active": int(flagged["after_active"].sum()),
                "if_caution_min": int(m["if_caution"].sum()),
                "pulse_gap_wall30": n_wall30, "pulse_gap_wall60": n_wall60, "pulse_gap_measured30": n_meas30,
                "max_1min_hr": m["hr"].max(), "battery_per_h": round(per_h, 1) if per_h == per_h else np.nan})
    return row


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="주말 평상시 기록 시범 분석")
    ap.add_argument("inputs", nargs="+", help="CSV 또는 폴더 (예: data/weekend)")
    ap.add_argument("--config", default="config.yaml", help="참가자 매핑·IBI 필터를 읽을 설정")
    args = ap.parse_args(argv)
    cfg = load_config(args.config)
    files = []
    for p in map(Path, args.inputs):
        files += sorted(p.rglob("*.csv")) if p.is_dir() else [p]
    if not files:
        print("처리할 CSV 없음")
        return 1
    rows = [r for f in files if (r := analyse(f, cfg))]
    out = REPORTS / "요약.csv"
    out.parent.mkdir(parents=True, exist_ok=True)
    pd.DataFrame(rows).to_csv(out, encoding="utf-8-sig", index=False)
    print(f"\n요약: {out.resolve()}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

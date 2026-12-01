"""최소 안전선: 5분 규칙·줄 끊는 공백을 바꿔 보고, 움직일 때와 가만히 있을 때 심박을 이어서 잰 비율을 센다.

판정 코드는 바꾸지 않는다. PR #238(10분 → 5분)에 남은 재분석과, 최소 안전선을 '심박을 잴 수 있을 때의 보조 안전망'으로
설명하기로 한 근거다 (docs/분석관련문서/분석설계_결정사항.md 8-5, 2026-12-01).

[1] 지속 시간(5분·10분) × 줄 끊는 공백(60·120·180·300초)마다 anomaly/monitor.min_safety_line 후보 수.
    LONG = 지속 시간 규칙, STILL = 정지·가벼움 1분 규칙. 가장 긴 줄도 찍는다(기준 아래 값에서
    닫힌 줄은 그 값의 시각까지라 최대 한 표본 간격만큼 길게 나온다, PR #243 리뷰).
[2] 유효 HR 사이가 60초 넘게 빈 곳을 min_safety_line 을 거치지 않고 따로 센다. 빈 곳 앞뒤 유효 HR 이 모두 기준 위(위→위)인
    것만 max_gap_s 가 줄을 끊은 것이다. 미착용(HR 상태 −3)으로 끊기는 것은 보지 않는다.
[3] 1분 활동 등급(features.activity_grades)이 5분 내내 움직임(2) 또는 정지·가벼움(0·1)인 창에서, 유효 HR 이 60초 넘게 비지
    않고(창 처음·끝 포함) 하나 이상 있으면 '이어서 쟀다'로 센다. 미착용 줄이 있는 분은 뺀다.
    겹침 = 1분씩 옮긴 창, 안 겹침 = 앞에서부터 겹치지 않게 고른 창. --cover-from 날짜부터만 센다.
[4] --second-sweep 참가자:YYYY-MM-DDTHH:MM : 그 시각의 0~59초를 1분 칸 시작으로 바꿔 가며 최소 안전선 후보가 나는 초를 찍는다
    (그 시각 앞 1분부터의 줄만 씀. 하루 두 근무면 나중 근무의 시작 분을 준다).

한계: 건강한 4명이고 쓰러진 사례가 없어 '놓침'은 볼 수 없다. 움직일 때 잡힌 유효 HR 도 걸음 박자에 잠긴 값일 수 있다.
하루 전체 파일을 쓰므로 계단 세트 밖과 점심 걷기 등 근무 밖 움직임도 들어간다. [1]의 1분 칸은 정각에서 시작한다.

실행 (Analysis 폴더에서. 같은 날 같은 워치의 겹치는 파일은 하나만 준다):
  .\\.venv\\Scripts\\python safety_line_cover.py data/2026-11-26 data/2026-11-27 data/2026-11-30 data/2026-12-01 ^
      --second-sweep P4:2026-12-01T14:03
  12-01 기록의 57인일은 시범·계단·HALO 를 따로 돌려 더한 것이다. 돌린 날짜와 뺀 파일은 README 명령에 있다.
출력 (reports/safety_line_cover/): 후보.csv (참가자·날짜·설정별), 공백.csv, 창.csv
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
from anomaly.features import activity_grades
from anomaly.monitor import LONG, STILL, MonitorSettings, _sd10, min_safety_line
from resilience.config import load_config
from resilience.metrics import OFF_BODY_STATUS, hr_series
from window_features import iter_days

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

GAPS = (60, 120, 180, 300)
LONGS = (300, 600)
GAP_S = 60
WINDOW_MIN = 5
STATES = {"움직임(등급 2)": (2,), "정지·가벼움(등급 0·1)": (0, 1)}


def usable(hr: pd.DataFrame) -> pd.DataFrame:
    return hr[hr["usable"]].sort_values("t")


def gap_kinds(hr: pd.DataFrame, threshold: float, gap_s: float = GAP_S) -> dict[str, int]:
    """유효 HR 사이가 gap_s 넘게 빈 곳을 앞뒤 값이 기준 위/아래인지로 나눠 센다 ('위→위'만 줄을 끊은 것)."""
    ok = usable(hr)
    t, over = ok["t"].to_numpy(), ok["hr_device"].to_numpy(dtype=float) > threshold
    out: dict[str, int] = {}
    for i in np.where(np.diff(t) / np.timedelta64(1, "s") > gap_s)[0]:
        k = ("위" if over[i] else "아래") + "→" + ("위" if over[i + 1] else "아래")
        out[k] = out.get(k, 0) + 1
    return out


def cover_windows(hr: pd.DataFrame, grades: pd.DataFrame, gap_s: float = GAP_S) -> pd.DataFrame:
    """5분이 통째로 한 상태인 창마다 유효 HR 이 gap_s 넘게 비지 않았는지. 열: start, state, covered, disjoint(안 겹치는 창인지)."""
    off = set(hr.loc[hr["hr_device_status"].eq(OFF_BODY_STATUS), "t"].dt.floor("min"))
    g = {m: v for m, v in zip(pd.to_datetime(grades["minute"]), grades["grade"]) if m.floor("min") not in off}
    t = usable(hr)["t"].to_numpy()
    step, rows = pd.Timedelta(minutes=1), []
    for state, want in STATES.items():
        free = None   # 안 겹치는 다음 창이 시작할 수 있는 시각
        for m in sorted(g):
            if not all(g.get(m + k * step) in want for k in range(WINDOW_MIN)):
                continue
            a, b = np.datetime64(m), np.datetime64(m + WINDOW_MIN * step)
            x = t[(t >= a) & (t < b)]
            edge = np.concatenate([[a], x, [b]]).astype("datetime64[ns]")
            covered = len(x) > 0 and bool((np.diff(edge) / np.timedelta64(1, "s")).max() <= gap_s)
            disjoint = free is None or m >= free
            if disjoint:
                free = m + WINDOW_MIN * step
            rows.append({"start": m, "state": state, "covered": covered, "disjoint": disjoint})
    return pd.DataFrame(rows, columns=["start", "state", "covered", "disjoint"])


def sweep_seconds(rows: pd.DataFrame, at: pd.Timestamp, birth_year: int, accel_cfg: dict) -> list[int]:
    """1분 칸 시작 초를 0~59로 바꿔 최소 안전선 후보가 나는 초 목록."""
    rows = rows[rows["t"] >= at - pd.Timedelta(minutes=1)]
    hr, sd10 = hr_series(rows), _sd10(rows, accel_cfg)
    return [s for s in range(60) if len(min_safety_line(
        rows, birth_year, activity_grades(rows, accel_cfg, origin=at + pd.Timedelta(seconds=s)),
        accel_cfg=accel_cfg, hr=hr, sd10=sd10))]


def parse_sweep(text: str) -> tuple[str, pd.Timestamp]:
    who, _, at = text.partition(":")
    t = pd.to_datetime(at, format="%Y-%m-%dT%H:%M", errors="coerce")
    if not who or pd.isna(t):
        raise argparse.ArgumentTypeError(f"'{text}': 참가자:YYYY-MM-DDTHH:MM 이어야 함")
    return who, t


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="최소 안전선: 지속 시간·공백을 바꾼 후보 수와 심박을 이어서 잰 비율")
    ap.add_argument("inputs", nargs="+", help="CSV 파일 또는 날짜 폴더")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    ap.add_argument("--cover-from", default="", metavar="YYYY-MM-DD", help="[3]을 이 날짜부터만 셈 (기본 모두)")
    ap.add_argument("--second-sweep", action="append", default=[], type=parse_sweep, metavar="참가자:YYYY-MM-DDTHH:MM")
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/safety_line_cover)")
    args = ap.parse_args(argv)

    cfg = load_config(args.config)
    files = collect_csvs(args.inputs)
    if not files:
        print("처리할 CSV 없음")
        return 1
    with contextlib.redirect_stdout(io.StringIO()):
        days = list(iter_days(cfg, files))
    base = MonitorSettings.from_config(cfg.accel)
    cand, gaps, wins, used = [], [], [], set()
    for who, pid, date, _, rows in days:
        by = cfg.birth_years.get(pid) if pid else None
        key = pid or who
        hr = hr_series(rows)
        grades = activity_grades(rows, cfg.accel)
        if date >= args.cover_from:
            wins.append(cover_windows(hr, grades).assign(participant=key, date=date))
        if not by:
            print(f"[경고] {key} {date}: 생년 없음 → [1]·[2]·[4]에서 뺌")
            continue
        sd10 = _sd10(rows, cfg.accel)
        thr = base.hr_ceiling_base - (int(date[:4]) - int(by))
        gaps += [{"participant": key, "date": date, "kind": k, "n": n} for k, n in gap_kinds(hr, thr).items()]
        for gap in GAPS:
            run = min_safety_line(rows, by, None, None, cfg.accel, replace(base, max_gap_s=gap, long_s=0), hr=hr, sd10=sd10)
            longest = (pd.to_datetime(run["end"]) - pd.to_datetime(run["start"])).dt.total_seconds().max() if len(run) else 0
            for long_s in LONGS:
                ev = min_safety_line(rows, by, grades, None, cfg.accel, replace(base, max_gap_s=gap, long_s=long_s),
                                     hr=hr, sd10=sd10)
                cand.append({"participant": key, "date": date, "max_gap_s": gap, "long_s": long_s,
                             "LONG": int(ev["rule"].eq(LONG).sum()), "STILL": int(ev["rule"].eq(STILL).sum()),
                             "longest_run_s": longest, "fired_at": " ".join(f"{pd.Timestamp(t):%H:%M}" for t in ev["fired_at"])})
        for p, at in args.second_sweep:
            if p == key and f"{at:%Y-%m-%d}" == date:
                used.add((p, at))
                if not rows["t"].ge(at - pd.Timedelta(minutes=1)).any():
                    print(f"[경고] --second-sweep {p}:{at:%Y-%m-%dT%H:%M}: 그 시각 뒤에 데이터가 없음")
                    continue
                hit = sweep_seconds(rows, at, by, cfg.accel)
                first = rows.loc[rows["t"] >= at - pd.Timedelta(minutes=1), "t"].min()
                print(f"[4] {p} {at:%m-%d %H:%M} 1분 칸 시작 초: 후보 나는 초 {len(hit)} / 60 {hit} · 첫 줄 {first:%H:%M:%S}")
    for p, at in args.second_sweep:
        if (p, at) not in used:
            print(f"[경고] --second-sweep {p}:{at:%Y-%m-%dT%H:%M}: 그 참가자·날짜가 없음")

    out = Path(args.out) if args.out else cfg.reports_dir / "safety_line_cover"
    out.mkdir(parents=True, exist_ok=True)
    c = pd.DataFrame(cand)
    g = pd.DataFrame(gaps, columns=["participant", "date", "kind", "n"])
    w = (pd.concat(wins, ignore_index=True) if wins
         else pd.DataFrame(columns=["start", "state", "covered", "disjoint", "participant", "date"]))
    for name, df in (("후보", c), ("공백", g), ("창", w)):
        df.to_csv(out / f"{name}.csv", index=False, encoding="utf-8-sig")
    if len(c):
        print(f"[1] 후보 수 ({c[['participant', 'date']].drop_duplicates().shape[0]}인일)")
        print(c.groupby(["max_gap_s", "long_s"]).agg(LONG=("LONG", "sum"), STILL=("STILL", "sum"),
                                                     최장초=("longest_run_s", "max")).to_string())
        hit = c[c["max_gap_s"].eq(GAPS[0]) & c["long_s"].eq(LONGS[0]) & (c["LONG"] + c["STILL"] > 0)]
        print("    후보: " + (", ".join(f"{r.participant} {r.date} {r.fired_at}" for r in hit.itertuples()) or "없음"))
    cut = int(g.loc[g["kind"].eq("위→위"), "n"].sum())
    print(f"[2] 유효 HR 이 {GAP_S}초 넘게 빈 곳 {int(g['n'].sum())}개 {g.groupby('kind')['n'].sum().to_dict()}"
          f" → 공백이 끊은 줄(위→위) {cut}개")
    print("[3] 5분을 이어서 잰 비율 (창 수 · 이어서 잰 수 · 비율)")
    for lab, d in (("겹침", w), ("안 겹침", w[w["disjoint"].astype(bool)])):
        for state, x in d.groupby("state"):
            each = " ".join(f"{p} {int(y['covered'].sum())}/{len(y)}" for p, y in x.groupby("participant"))
            print(f"    {lab} {state}: {len(x)} · {int(x['covered'].sum())} · {x['covered'].mean():.0%} ({each})")
    print(f"저장: {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

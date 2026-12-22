"""주간 수집 현황판 — 2026-11-25~ HALO 시간표 하루(50분 / 10분) 수집용.

이번 주는 라벨을 '휴식'만 눌러 세트 분석(analyze.py)·현황판 행이 만들어지지 않는다. 그래서 시간표 분석
(recovery_events.py --shift-start, 제품 경로)으로 휴식마다 한 칸씩 채운 엑셀을 따로 만든다.

하는 일
  1. recovery_events.py 를 두 번 돌린다: 제품 기준(폰과 같음) / 수집 기준(창 앞 안전망 --search-before-min 은 이쪽에만).
     취소한 감시 알림 --cancelled-alert 는 두 실행 모두에 넘긴다(취소한 맥박 신호 소실만 봐줌, 2026-12-01 팀 결정·폰 PR #237)
  2. 원본 CSV 로 워치가 하루 시간표대로 쟀는지 본다: CSV 첫 줄 schedule, 작업 구간 원시 PPG 비율(하루 시간표면 거의 0,
     옛 105/15 방식이면 약 87%), 근무 시작 기준선·휴식 창(T − 2분 ~ T + 7분) 원시 PPG 덮은 비율, PPG 상태 −1 비율,
     SpO2 완료, 배터리, 미착용 전환, '휴식' 버튼 시각
  3. reports/week_board/주간현황판.xlsx 에 쓴다 (생체 데이터라 git 제외)
     - 휴식판: 참가자·날짜 1행, T1~T7 칸마다 판정·회복 시작·유효 IBI·출발 %HRR (색으로 상태)
     - 학습: 참가자별 판정 가능한 휴식 수(학습 12번까지 남은 수), 칸별 수(칸 δ 에 3개, 학습이 끝나면 개인 기준선 값), 출발 %HRR 흩어짐(부하 보정 β)
     - 근무일: 하루 품질 확인
     - 휴식목록: 휴식 1행 전체
     - 읽는 법

실행 (Analysis 폴더에서, 모은 날을 한 번에 줘야 학습 횟수가 날을 넘어 이어진다):
  .\\.venv\\Scripts\\python week_board.py data/2026-11-25 data/2026-11-26 --shift-start 08:50 --shift-end 17:30 ^
      --day-shift 2026-11-25=09:30-17:30
  (macOS: .venv/bin/python …, 줄 이음은 \\)
  이 PC 처럼 sklearn 이 막히면 --no-iforest 를 더한다 (IF 주의만 빠짐. 주의 뒤 첫 판정 휴식은 기준이 20% → 10% 라
  판정이 바뀔 수 있지만, 11-25~12-07 휴식 130개에서는 바뀐 판정이 없었다)
  폰과 맞춰 볼 때 앱이 11-24 시범 휴식을 더 센 사람(P1·P2)은 그 사람 파일만 --learning-rests 11 로 따로 돌린다
  (학습이 한 번 일찍 끝나 판정된 휴식이 기준선에서 빠지므로, 12 로 돌리면 평소 값이 달라짐. 12-07 P1 폰 기록으로 확인)
"""
from __future__ import annotations

import argparse
import contextlib
import re
import sys
from pathlib import Path

import numpy as np
import pandas as pd
import yaml
from openpyxl import Workbook
from openpyxl.styles import Alignment, Font, PatternFill
from openpyxl.utils import get_column_letter

import recovery_events
from analyze import collect_csvs
from anomaly.baseline import FIT_METRICS, BaselineSettings, beta_on, beta_rests
from anomaly.recovery import CANDIDATE, HOLD, LEARNING, LOW_LOAD, NO_REST, NORMAL, RecoverySettings, is_true
from anomaly.schedule import BASELINE, REST_WINDOW, SLOTS, WORK
from resilience.config import load_config
from window_features import add_schedule_args, check_schedule_args, day_intervals, day_plan, iter_days

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

EVENT_FILE = re.compile(r"^(.+)_(\d{4}-\d{2}-\d{2})_휴식요약\.csv$")
OLD_MODE_WORK_PPG = 0.2   # 작업 구간 원시 PPG 가 이 비율을 넘으면 옛 운영 일정(105/15)으로 잰 것으로 본다
WINDOW_PPG_OK = 0.9       # 휴식 창 원시 PPG 가 이 비율 아래면 표시 (11-24 저녁 Watch8: 앞 5분 40초 빔)

FILL = {k: PatternFill("solid", fgColor=c) for k, c in {
    "ok": "C6EFCE", "cand": "F4B6B6", "net": "FFF2B3", "hold": "F8CBAD", "none": "E7E6E6", "head": "DDEBF7"}.items()}
SLOT_KO = {"AM": "오전", "POST_LUNCH": "점심 직후", "PM": "오후"}


def _pct(v) -> str:
    return "–" if v is None or pd.isna(v) else f"{v:.0%}"


def _num(v, spec=".0f") -> str:
    return "–" if v is None or pd.isna(v) else format(v, spec)


def _offset(s) -> str:
    """T 기준 초 → '+1:05' / '−0:20'."""
    if s is None or pd.isna(s):
        return "–"
    sign = "−" if s < 0 else "+"
    s = abs(int(round(s)))
    return f"{sign}{s // 60}:{s % 60:02d}"


# ---------------------------------------------------------------- 1. 휴식 요약 두 번

def events_argv(args, collection: bool = False) -> list[str]:
    """recovery_events.py 인자. collection=False 는 제품 기준(폰과 같음), True 는 수집 기준.

    창 앞 안전망(--search-before-min)은 수집 기준에만 넣는다(폰에는 없음).
    취소한 감시 알림(--cancelled-alert)은 두 기준 모두에 넣는다. 2026-12-01부터 폰도 작업자가 취소한 맥박 신호 소실은
    그날(근무)을 학습 제외로 세지 않으므로(PR #237), recovery_events.py 가 같은 규칙(맥박 신호 소실만, 최소 안전선은
    취소해도 뺌)으로 걸러야 제품 기준이 폰과 같아진다. (PR #178 리뷰 1번 때는 폰이 취소해도 그날을 빼서 수집 기준에만 넣었다.)
    """
    argv = [*args.inputs, "--config", args.config, "--shift-start", args.shift_start,
            "--work-min", str(args.work_min), "--rest-min", str(args.rest_min)]
    if args.shift_end:
        argv += ["--shift-end", args.shift_end]
    for d in args.day_shift:
        argv += ["--day-shift", d]
    if args.no_iforest:
        argv.append("--no-iforest")
    if getattr(args, "learning_rests", None) is not None:
        argv += ["--learning-rests", str(args.learning_rests)]
    for c in args.cancelled_alert:   # 두 기준 모두: 취소한 맥박 신호 소실만 봐주는 것은 recovery_events.py 가 가린다
        argv += ["--cancelled-alert", c]
    if collection:
        argv += ["--search-before-min", f"{args.search_before_min:g}"]
    return argv


def run_events(argv: list[str], out: Path, log: Path) -> None:
    out.mkdir(parents=True, exist_ok=True)
    # 지난 실행에서 남은 날·기준선이 섞이지 않게. recovery_events 는 이번에 학습이 끝난 사람의 기준선만 덮어쓴다 (PR #267 리뷰)
    for old in [*out.glob("*_휴식요약.csv"), *(out / "개인기준선").glob("*.yaml")]:
        old.unlink()
    with open(log, "w", encoding="utf-8") as fh, contextlib.redirect_stdout(fh):
        rc = recovery_events.main(argv + ["--out", str(out)])
    if rc:
        raise SystemExit(f"recovery_events 실패 (코드 {rc}), 기록: {log}")


def read_events(out: Path) -> pd.DataFrame:
    parts = []
    for p in sorted(out.glob("*_휴식요약.csv")):
        m = EVENT_FILE.match(p.name)
        if not m:
            continue
        ev = pd.read_csv(p, encoding="utf-8-sig", parse_dates=["rest_time", "recovery_start"])
        parts.append(ev.assign(participant=m.group(1), date=m.group(2)))
    if not parts:
        return pd.DataFrame()
    ev = pd.concat(parts, ignore_index=True)
    ev["judgeable"] = ev["judgeable"].map(is_true)
    ev["notes"] = ev["notes"].fillna("")
    for c in ("verdict", "hold_reason", "slot"):
        ev[c] = ev[c].astype(object).where(ev[c].notna(), "")
    return ev


# ---------------------------------------------------------------- 2. 원본 품질

def _seconds(t: pd.Series) -> set:
    return set(t.dt.floor("s"))


def _cover(secs: set, a: pd.Timestamp, b: pd.Timestamp) -> float:
    n = int((b - a).total_seconds())
    if n <= 0:
        return np.nan
    hit = sum(1 for k in range(n) if a + pd.Timedelta(seconds=k) in secs)
    return hit / n


def quality(cfg, args, files) -> tuple[pd.DataFrame, pd.DataFrame]:
    """(근무일 1행, 휴식 창 1행)."""
    days, rests = [], []
    for who, pid, date, rec, rows in iter_days(cfg, files):
        key = pid or who
        _, _, n, m = day_plan(args, date)
        intervals, rows, start, _ = day_intervals(cfg, args, date, rows, pid)
        rows = rows[rows["t"] >= start]
        ppg = rows.loc[rows["ppg_green"].notna(), ["t", "ppg_green_status"]]
        secs = _seconds(ppg["t"])
        work = [iv for iv in intervals if iv.segment == WORK]
        work_s = sum((iv.end - iv.start).total_seconds() for iv in work)
        work_hit = sum(_cover(secs, iv.start, iv.end) * (iv.end - iv.start).total_seconds() for iv in work) if work else 0
        base = [iv for iv in intervals if iv.segment == BASELINE]
        bat = rows["battery"].dropna()
        hours = (rows["t"].max() - rows["t"].min()).total_seconds() / 3600 if len(rows) else np.nan
        wear = pd.to_numeric(rows["wear"], errors="coerce").dropna() if "wear" in rows else pd.Series(dtype=float)
        sched = rec.meta.get("schedule", "")
        work_ppg = work_hit / work_s if work_s else np.nan
        days.append({
            "participant": key, "date": date, "shift_start": start, "schedule": sched,
            "plan_ok": f"day plan {n}/{m}" in sched,
            "work_ppg": work_ppg, "old_mode": bool(work_ppg > OLD_MODE_WORK_PPG) if pd.notna(work_ppg) else False,
            "baseline_ppg": _cover(secs, base[0].start, base[0].end) if base else np.nan,
            "ppg_minus1": float(ppg["ppg_green_status"].eq(-1).mean()) if len(ppg) else np.nan,
            "battery_start": bat.iloc[0] if len(bat) else np.nan, "battery_end": bat.iloc[-1] if len(bat) else np.nan,
            "battery_per_h": (bat.iloc[0] - bat.iloc[-1]) / hours if len(bat) > 1 and hours else np.nan,
            "off_wrist": int(((wear == 0) & (wear.shift(fill_value=1) != 0)).sum()),
            "first_t": rows["t"].min(), "last_t": rows["t"].max(),
        })
        spo2 = pd.to_numeric(rows["spo2"], errors="coerce") if "spo2" in rows else pd.Series(np.nan, index=rows.index)
        spo2_st = pd.to_numeric(rows["spo2_status"], errors="coerce") if "spo2_status" in rows else spo2 * np.nan
        lb = rows["label_block"].fillna("")
        btn = rows.loc[lb.eq("휴식") & lb.shift(fill_value="").ne("휴식"), "t"]
        for no, iv in enumerate([iv for iv in intervals if iv.segment == REST_WINDOW], 1):
            t = iv.rest_at
            first = ppg.loc[(ppg["t"] >= iv.start) & (ppg["t"] < iv.end), "t"]
            near = btn[(btn - t).abs() <= pd.Timedelta(minutes=8)]
            ok_spo2 = (spo2.gt(0) & spo2_st.eq(2) & (rows["t"] >= iv.end) & (rows["t"] < iv.end + pd.Timedelta(minutes=2))).any()
            rests.append({
                "participant": key, "date": date, "rest_no": no, "rest_time": t,
                "window_ppg": _cover(secs, iv.start, iv.end),
                "window_ppg_late_s": (first.min() - iv.start).total_seconds() if len(first) else np.nan,
                "button_offset_s": (near.iloc[0] - t).total_seconds() if len(near) else np.nan,
                "spo2_done": bool(ok_spo2),
            })
    return pd.DataFrame(days), pd.DataFrame(rests)


# ---------------------------------------------------------------- 3. 칸 내용

def status(prod: pd.Series | None, net: pd.Series | None) -> tuple[str, str]:
    """(짧은 상태, 색 키). prod = 제품 기준 휴식 1행, net = 안전망 기준."""
    if prod is None:
        return "데이터 없음", "none"
    v = prod["verdict"]
    if prod["judgeable"]:
        if v == CANDIDATE:
            return "후보(알림)", "cand"
        if v == LEARNING:
            return f"학습 {int(prod['learning_count'])}", "ok"
        if v == NORMAL:
            return "정상", "ok"
        return "판정 가능", "ok"
    if v == NO_REST and net is not None and net["judgeable"]:
        return "안전망으로 살림", "net"
    if v == HOLD:
        return f"보류({prod['hold_reason'] or '?'})", "hold"
    if v == LOW_LOAD:
        return "부하 미달", "none"
    if v == NO_REST:
        return "휴식 미확인", "none"
    if "근무 시작 기준선 없음" in prod["notes"]:
        return "기준선 없음(근무 시작 2분)", "none"
    return (prod["notes"].split(";")[0][:30] or "판정 안 함"), "none"


def cell_text(prod, net, q) -> str:
    head, _ = status(prod, net)
    use = net if (net is not None and head == "안전망으로 살림") else prod
    lines = [head]
    if use is not None:
        lines.append(f"시작 {_offset(use['start_offset_s'])} · IBI {_pct(use['recovery_ibi_valid_ratio'])}"
                     f" · %HRR {_num(use['departure_hrr_pct'])}")
    if q is not None:
        extra = []
        if pd.notna(q["window_ppg"]) and q["window_ppg"] < WINDOW_PPG_OK:
            extra.append(f"창 PPG {_pct(q['window_ppg'])}")
        if pd.notna(q["button_offset_s"]):
            extra.append(f"버튼 {_offset(q['button_offset_s'])}")
        if not q["spo2_done"]:
            extra.append("SpO2 없음")
        if extra:
            lines.append(" · ".join(extra))
    return "\n".join(lines)


def learned_baselines(out: Path) -> dict[str, dict]:
    """recovery_events 가 남긴 마지막 개인 기준선 <out>/개인기준선/<작업자>.yaml (학습이 끝난 사람만 있음)."""
    bdir = out / "개인기준선"
    return {p.stem: yaml.safe_load(p.read_text(encoding="utf-8")) or {} for p in sorted(bdir.glob("*.yaml"))} if bdir.is_dir() else {}


def learning_table(prod: pd.DataFrame, net: pd.DataFrame, st: RecoverySettings, bst: BaselineSettings,
                   baselines: dict[str, dict] | None = None) -> pd.DataFrame:
    """참가자별 학습 상태. 학습 셈(learning_count)으로 센 휴식에는 알림이 난 휴식·상시 감시 알림이 난 날·대체 기준선 휴식도
    들어 있어, 학습이 끝난 뒤의 칸 수·β·'칸 δ 모자람'은 실제 개인 기준선(baselines, learned_baselines)으로 적는다
    (12-07: P1 오전 칸 12 → 실제 11, P3 오후 칸 3개인데 β 로 다시 세어 δ 없음)."""
    out = []
    for who, ev in prod.groupby("participant"):
        counted = ev[ev["judgeable"] & ev["learning_count"].diff().fillna(ev["learning_count"]).gt(0)]
        n = int(ev["learning_count"].max()) if len(ev) else 0
        nn = int(net.loc[net["participant"] == who, "learning_count"].max()) if len(net) else n
        slots = counted["slot"].value_counts()
        # 평균·표준편차는 baseline.py `load_mean` 처럼 학습 휴식 전체의 출발 %HRR (PR #200 리뷰 2번)
        load = pd.to_numeric(counted["departure_hrr_pct"], errors="coerce")
        sd = float(load.std(ddof=1)) if load.notna().sum() > 1 else np.nan
        beta = _beta_state(counted, load, bst)
        short = [SLOT_KO[s] for s in SLOTS if slots.get(s, 0) < bst.min_slot_rests]
        left = max(0, st.learning_rests - n)
        bl = (baselines or {}).get(who) if not left else None   # 학습 중이면 학습 셈 값 (PR #267 리뷰)
        if bl:
            slots = pd.Series(bl.get("slot_n") or {}, dtype=int)
            on = list(bl.get("beta") or {})
            beta = f"켜짐 {len(on)}개 지표 ({', '.join(on)})" if on else "꺼짐"
            off = list(bl.get("beta_off") or {})   # 방향이 반대라 끈 지표 (PR #279 다음 PR)
            beta += f" · 방향 반대로 끔 {len(off)}개 ({', '.join(off)})" if off else ""
            short = [SLOT_KO[s] for s in SLOTS if s not in (bl.get("delta") or {})]
        if left:
            state = f"학습 중: {left}번 남음"
        else:
            state = "학습 끝 → 다음 근무일부터 판정" + (f" (칸 δ 모자람: {', '.join(short)})" if short else "")
        out.append({"참가자": who, "판정 가능(제품 기준)": n, "판정 가능(수집 기준)": nn,
                    f"학습 {st.learning_rests}번까지 남음": left,
                    **{f"{SLOT_KO[s]} 칸": int(slots.get(s, 0)) for s in SLOTS},
                    "출발 %HRR 평균": round(float(load.mean()), 1) if load.notna().any() else np.nan,
                    "출발 %HRR 표준편차": round(sd, 1) if pd.notna(sd) else np.nan,
                    "부하 보정 β 켜짐 조건": beta,
                    "상태": state})
    return pd.DataFrame(out)


def _beta_state(counted: pd.DataFrame, load: pd.Series, bst: BaselineSettings) -> str:
    """지표마다 baseline.py 와 같은 셈(beta_rests·beta_on)으로 β 가 켜지는지. 켜진 지표 수, 없으면 휴식이 가장 많은 지표의 모자란 점
    (PR #200 리뷰 1번: 출발 %HRR 만 보고 세면 지표 값이 빈 휴식까지 세어 '충족'인데 앱은 그 지표의 β 를 끌 수 있음)."""
    tr = pd.DataFrame({k: pd.to_numeric(counted[k], errors="coerce") for k in FIT_METRICS if k in counted},
                      index=counted.index)
    if "rmssd_ratio" in tr:
        tr = tr.assign(ln_rmssd_ratio=np.log(tr["rmssd_ratio"].where(tr["rmssd_ratio"] > 0)))
    slots = counted["slot"].fillna("")
    per = {}
    for k in FIT_METRICS:
        if k not in tr or tr[k].notna().sum() == 0:
            continue
        m = beta_rests(tr[k], slots, load, bst)
        per[k] = (int(m.sum()), float(load[m].std(ddof=1)) if m.sum() > 1 else np.nan, beta_on(tr[k], slots, load, bst))
    if not per:
        return "아직 (회복 지표 없음)"
    on = [k for k, v in per.items() if v[2]]
    if on:
        return f"충족 {len(on)}/{len(per)} 지표 ({', '.join(on)})"
    k = max(per, key=lambda x: per[x][0])
    n, s, _ = per[k]
    return f"아직 (휴식이 가장 많은 {k}: {n}/{bst.min_beta_rests}, 표준편차 {_num(s, '.1f')}/{bst.min_load_sd:g})"


# ---------------------------------------------------------------- 4. 엑셀

def _write_df(ws, df: pd.DataFrame) -> None:
    ws.append(list(df.columns))
    for c in ws[1]:
        c.fill, c.font = FILL["head"], Font(bold=True)
    for row in df.itertuples(index=False):
        ws.append([("" if (isinstance(v, float) and np.isnan(v)) else
                    v.to_pydatetime() if isinstance(v, pd.Timestamp) else v) for v in row])
    for i, col in enumerate(df.columns, 1):
        width = max([len(str(col))] + [len(str(v)) for v in df[col].head(200)]) + 2
        ws.column_dimensions[get_column_letter(i)].width = min(max(width, 8), 45)
    ws.freeze_panes = "B2"


def write_board(path: Path, prod, net, days, rests, learn, args) -> None:
    wb = Workbook()
    ws = wb.active
    ws.title = "휴식판"
    key = ["participant", "date", "rest_no"]
    P = {tuple(r[k] for k in key): r for _, r in prod.iterrows()} if len(prod) else {}
    N = {tuple(r[k] for k in key): r for _, r in net.iterrows()} if len(net) else {}
    Q = {tuple(r[k] for k in key): r for _, r in rests.iterrows()} if len(rests) else {}
    max_no = int(max([k[2] for k in Q] + [k[2] for k in P] + [1]))
    head = ["참가자", "날짜", "근무 시작", "워치 시간표", "기준선 HR · RMSSD"] + [f"T{i}" for i in range(1, max_no + 1)] \
        + ["그날 판정 가능", "누적(제품)"]
    ws.append(head)
    for c in ws[1]:
        c.fill, c.font = FILL["head"], Font(bold=True)
    D = {(r["participant"], r["date"]): r for _, r in days.iterrows()} if len(days) else {}
    pairs = sorted(set((k[0], k[1]) for k in list(Q) + list(P)))
    for who, date in pairs:
        d = D.get((who, date))
        day_ev = prod[(prod["participant"] == who) & (prod["date"] == date)] if len(prod) else prod
        if d is None:
            plan = "CSV 없음"
        elif d["old_mode"]:
            plan = f"✕ 옛 방식 (작업 PPG {_pct(d['work_ppg'])})"
        elif d["plan_ok"]:
            plan = "○ " + d["schedule"]
        else:
            plan = f"△ {d['schedule'] or '첫 줄 없음'}"
        base = day_ev.iloc[0] if len(day_ev) else None
        base_txt = f"{_num(base['baseline_hr'])} · {_num(base['baseline_rmssd'])}" if base is not None else "–"
        row = [who, date, f"{d['shift_start']:%H:%M:%S}" if d is not None else "", plan, base_txt]
        fills = []
        for i in range(1, max_no + 1):
            k = (who, date, i)
            p, n_, q = P.get(k), N.get(k), Q.get(k)
            if p is None and q is None:
                row.append("")
                fills.append(None)
                continue
            t = (q if q is not None else p)["rest_time"]
            if d is not None and pd.Timestamp(t) - pd.Timedelta(minutes=2) > d["last_t"]:
                row.append(f"수집 안 함\n(데이터 끝 {d['last_t']:%H:%M})")
                fills.append(None)
                continue
            row.append(cell_text(p, n_, q))
            fills.append(status(p, n_)[1])
        row += [int(day_ev["judgeable"].sum()) if len(day_ev) else 0,
                int(day_ev["learning_count"].max()) if len(day_ev) else 0]
        ws.append(row)
        r = ws.max_row
        for j, f in enumerate(fills):
            c = ws.cell(row=r, column=6 + j)
            c.alignment = Alignment(wrap_text=True, vertical="top")
            if f:
                c.fill = FILL[f]
        ws.cell(row=r, column=4).fill = FILL["ok" if plan.startswith("○") else "cand" if plan.startswith("✕") else "net"]
        ws.row_dimensions[r].height = 48
    for i, w in enumerate([8, 11, 10, 26, 14] + [24] * max_no + [12, 10], 1):
        ws.column_dimensions[get_column_letter(i)].width = w
    ws.freeze_panes = "F2"

    _write_df(wb.create_sheet("학습"), learn)

    dd = days.copy()
    if len(dd):
        dd = pd.DataFrame({
            "참가자": dd["participant"], "날짜": dd["date"], "근무 시작": dd["shift_start"].dt.strftime("%H:%M:%S"),
            "CSV 첫 줄 schedule": dd["schedule"], "시간표 일치": dd["plan_ok"].map({True: "○", False: "✕"}),
            "작업 중 원시 PPG": dd["work_ppg"].map(_pct), "옛 방식 의심": dd["old_mode"].map({True: "✕ 예", False: ""}),
            "근무 시작 기준선 PPG": dd["baseline_ppg"].map(_pct), "PPG 상태 −1": dd["ppg_minus1"].map(_pct),
            "배터리 시작→끝": dd.apply(lambda r: f"{_num(r['battery_start'])} → {_num(r['battery_end'])}", axis=1),
            "배터리 %/h": dd["battery_per_h"].round(1), "미착용 전환": dd["off_wrist"],
            "데이터 처음": dd["first_t"].dt.strftime("%H:%M"), "데이터 끝": dd["last_t"].dt.strftime("%H:%M")})
    _write_df(wb.create_sheet("근무일"), dd)

    cols = ["participant", "date", "rest_no", "slot", "rest_time", "verdict", "hold_reason", "judgeable", "learning_count",
            "start_offset_s", "scored_s", "departure_hr", "departure_hrr_pct", "hrr60", "frac_1min", "frac_3min",
            "rmssd_ratio", "recovery_ibi_valid_ratio", "baseline_hr", "baseline_rmssd", "spo2", "notes"]
    lst = prod[cols].copy() if len(prod) else pd.DataFrame(columns=cols)
    if len(net):
        nn = net[key + ["verdict", "judgeable", "start_offset_s"]].rename(
            columns={"verdict": "안전망_verdict", "judgeable": "안전망_judgeable", "start_offset_s": "안전망_start_offset_s"})
        lst = lst.merge(nn, on=key, how="left")
    if len(rests):
        lst = lst.merge(rests[key + ["window_ppg", "window_ppg_late_s", "button_offset_s", "spo2_done"]], on=key, how="left")
    _write_df(wb.create_sheet("휴식목록"), lst)

    guide = wb.create_sheet("읽는 법")
    for line in [
        "주간 수집 현황판 (week_board.py). 시간표 분석(제품 경로)으로 만든다. 세트 분석·현황판.xlsx 와 별개",
        f"실행 옵션: {' '.join(sys.argv[1:])}",
        "",
        "휴식판 칸 색",
        "  초록 = 판정 가능 (학습 n = 그 휴식까지 쌓인 학습 횟수, 학습이 끝나면 정상)",
        "  빨강 = 후보(알림)",
        "  노랑 = 안전망으로 살림: 폰(제품)은 휴식 미확인, 수집 분석만 --search-before-min 으로 창 앞에서 회복 시작을 찾음",
        "  주황 = 보류 (접촉 = 회복 구간 유효 IBI 70% 미만, 미착용 등)",
        "  회색 = 휴식 미확인(걷기를 못 찾음·늦게 앉음) / 부하 미달(출발 %HRR 30 미만) / 기준선 없음",
        "칸 둘째 줄: 시작 = 회복 시작(걷기 멈춘 시각)이 T 에서 떨어진 시간, IBI = 회복 구간 유효 IBI, %HRR = 출발 부하",
        "칸 셋째 줄(문제 있을 때만): 창 PPG = 휴식 창 원시 PPG 가 덮은 비율(90% 미만), 버튼 = '휴식' 버튼이 T 에서 떨어진 시간, SpO2 없음",
        "워치 시간표: ○ CSV 첫 줄이 day plan n/m / ✕ 작업 구간에도 원시 PPG 가 많음(옛 105/15 방식) / △ 첫 줄이 다름",
        "",
        "학습 시트",
        f"  학습 기간 = 판정 가능한 휴식 {getattr(args, 'learning_rests', None) or RecoverySettings().learning_rests}번(제품 기준, 폰과 같음)."
        " 근무 종료 뒤 학습해 다음 근무일부터 판정. 앱이 11-24 시범 휴식을 더 센 P1·P2는 --learning-rests 11 로 따로 돌려야 폰과 같음",
        "  판정 가능(수집 기준) = 창 앞 안전망을 더 반영한 수. 제품 성능은 제품 기준 열로 센다."
        " 취소한 감시 알림(--cancelled-alert)은 두 기준 모두 취소한 맥박 신호 소실만 그날을 학습에서 빼지 않음(폰과 같음)",
        f"  칸 δ: 오전·점심 직후·오후 칸마다 판정 가능 휴식 {BaselineSettings().min_slot_rests}개가 있어야 그 칸 휴식을 판정함",
        "  출발 %HRR 평균·표준편차: 판정 가능한 학습 휴식 전체(기준선의 기준 부하와 같은 범위)",
        f"  부하 보정 β: 지표마다 따로 켜짐. 그 지표 값과 출발 %HRR 이 둘 다 있고 칸 δ 를 만드는 칸(3개 이상)의 학습 휴식이"
        f" {BaselineSettings().min_beta_rests}개 이상, 그 휴식의 출발 %HRR 표준편차 {BaselineSettings().min_load_sd:g} 이상일 때"
        " (baseline.py 와 같은 셈). '충족 k/n 지표'는 켜진 지표 수",
        "  학습이 끝난 사람은 칸 수·β·'칸 δ 모자람'을 실제 개인 기준선(제품/개인기준선/*.yaml)에서 가져옴."
        " 알림이 난 휴식·상시 감시 알림이 난 날·대체 기준선 휴식은 빠지고, β 가 켜지면 출발 %HRR 이 없는 휴식이 칸에서 빠져"
        " 칸 수가 3이어도 δ 가 없을 수 있음",
        "",
        "늦게 앉으면: T + 1분 50초까지는 7분 창만 빠짐, T + 5분 55초를 넘으면 휴식 미확인",
        "같은 폴더의 로그_제품.txt · 로그_안전망.txt · 로그_품질.txt 에 실행 기록이 있다",
    ]:
        guide.append([line])
    guide.column_dimensions["A"].width = 120
    path.parent.mkdir(parents=True, exist_ok=True)
    wb.save(path)


# ---------------------------------------------------------------- main

def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="주간 수집 현황판 (HALO 시간표 하루, 시간표 분석)")
    ap.add_argument("inputs", nargs="+", help="CSV 파일 또는 폴더 (모은 날을 한 번에)")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    add_schedule_args(ap)
    ap.add_argument("--search-before-min", type=float, default=3, metavar="분",
                    help="안전망 기준 실행의 창 앞 탐색 (기본 %(default)s분)")
    ap.add_argument("--no-iforest", action="store_true", help="IF 학습을 빼고 돌림 (sklearn 이 막힌 PC)")
    ap.add_argument("--learning-rests", type=int, default=RecoverySettings().learning_rests, metavar="번",
                    help="학습 기간(판정 가능한 휴식 수). 앱이 11-24 시범 휴식을 더 센 P1·P2는 그 사람만 11 로 따로 돌려야 폰과 같음")
    ap.add_argument("--cancelled-alert", action="append", default=[], metavar="작업자:YYYY-MM-DDTHH:MM",
                    help="작업자가 '괜찮아요'로 취소한 상시 감시 알림 (recovery_events.py 와 같음). 두 기준 실행 모두에 넘기고,"
                         " 그중 맥박 신호 소실만 그날을 학습에서 빼지 않음 (최소 안전선은 취소해도 뺌, 폰과 같음)")
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/week_board)")
    args = ap.parse_args(argv)
    if not args.shift_start:
        ap.error("--shift-start 가 필요함 (시간표 분석으로 만든다)")
    check_schedule_args(ap, args)
    if not 0 < args.search_before_min <= 10:
        ap.error("--search-before-min 은 0 초과 10 이하")

    cfg = load_config(args.config)
    files = collect_csvs(args.inputs)
    if not files:
        print("처리할 CSV 없음")
        return 1
    out = Path(args.out) if args.out else cfg.reports_dir / "week_board"
    out.mkdir(parents=True, exist_ok=True)
    print(f"1/3 시간표 분석 (제품 기준, 폰과 같음: 안전망 없음, 취소한 감시 알림 {len(args.cancelled_alert)}건 중 맥박 신호 소실만 봐줌)")
    run_events(events_argv(args), out / "제품", out / "로그_제품.txt")
    print(f"2/3 시간표 분석 (수집 기준: 안전망 {args.search_before_min:g}분, 취소한 감시 알림은 제품 기준과 같음)")
    run_events(events_argv(args, collection=True), out / "안전망", out / "로그_안전망.txt")
    print("3/3 원본 품질 확인")
    with open(out / "로그_품질.txt", "w", encoding="utf-8") as fh, contextlib.redirect_stdout(fh):
        days, rests = quality(cfg, args, files)
    prod, net = read_events(out / "제품"), read_events(out / "안전망")
    st = RecoverySettings(learning_rests=args.learning_rests)
    bst = BaselineSettings(min_rests=max(st.learning_rests, 1))
    learn = learning_table(prod, net, st, bst, learned_baselines(out / "제품")) if len(prod) else pd.DataFrame()
    path = out / "주간현황판.xlsx"
    write_board(path, prod, net, days, rests, learn, args)

    # 화면 요약
    for _, d in days.iterrows():
        flag = "✕ 옛 방식" if d["old_mode"] else ("○" if d["plan_ok"] else "△")
        print(f"  {d['participant']} {d['date']} 시작 {d['shift_start']:%H:%M:%S} · 시간표 {flag} ({d['schedule'] or '첫 줄 없음'})"
              f" · PPG −1 {_pct(d['ppg_minus1'])} · 배터리 {_num(d['battery_start'])}→{_num(d['battery_end'])}")
    for _, r in learn.iterrows():
        print(f"  {r['참가자']}: 판정 가능 {r['판정 가능(제품 기준)']} (수집 기준 {r['판정 가능(수집 기준)']}) · {r['상태']}")
    print(f"현황판: {path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

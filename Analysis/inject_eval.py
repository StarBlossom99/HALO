"""재현율·특이도 주입 실험 — 15단계 평가 지표 '위험 감지 재현율'·'오알림률'을 실제 근무 데이터로 잰다. 판정 코드는 바꾸지 않는다.

입력은 bio_data/ 의 날짜 폴더(YYYYMMDD) 안 CSV 만 쓴다(폴더 밖 옛 수집 파일은 읽지 않음). --start 로 첫 날짜를 주면 그날부터의
폴더만 쓰고, 여러 개 주면 경우마다 따로 돌려 나란히 비교한다(예: --start 2026-11-25 2026-11-26).

근무 찾기: CSV 에는 근무 시작·시간표 기록이 없다. 하루 시간표(10단계)에서 워치는 근무 시작 기준선 2분과 휴식 창(T − 2분 ~ T + 7분)
에서만 원시 PPG 를 보내므로, 원시 PPG 덩어리로 근무를 찾는다.
  기준선 = 1~2.6분 덩어리, 휴식 창 = 6~9.6분 덩어리. 휴식 창 앞의 마지막 기준선이 근무 시작 S, 첫 휴식 T1 = 휴식 창 시작 + 2분,
  작업 n = T1 − S (10분 단위로 맞춤), 휴식 m = 점심 전 이웃한 두 휴식 창 간격 − n (5분 단위). 휴식이 하나뿐이면 m = 10(가정, notes).
  근무 종료 = 다음 근무 시작 또는 그날 마지막 줄. 하루에 근무가 여럿이면(오후 다시 시작) 폰처럼 근무마다 따로 판정한다.
  찾은 근무와 예정 휴식 창이 실제 덩어리와 맞은 수는 <out>/근무목록.csv 에 남긴다.

작업자별 흐름은 폰 WorkerAnalyzer 와 같은 순서(kotlin_fixture.schedule_day·chain_days 와 같음): 근무마다 휴식 요약 → 상시 감시 →
학습 셈 → 개인 기준선 판정 → 근무가 끝나면 학습 기간이 찼을 때 기준선을 다시 학습. 학습 제외는 근무 단위(alert_shifts)다.
--cancelled-alert 로 준 '괜찮아요' 취소 맥박 신호 소실은 recovery_events.py 처럼 학습 제외로 세지 않는다.

[1] 특이도 (주입 없음): 원래 데이터를 그대로 흘려 정상 데이터에서 나는 후보를 센다. 수집 기간은 모두 평상시라고 본다(가정).
    회복 판정: 기준선이 생긴 뒤 판정('정상'·'후보')된 휴식 중 '후보' 비율과 95% 상한(윌슨, 0건이면 3/n 도 함께),
    근무당 후보 수. 상시 감시: 근무 시간당 후보 수. IF 주의 수(알리지 않음, 다음 휴식 기준만 10%로).
[2] 재현율 — 회복 저하 주입: [1]에서 '정상'으로 판정된 휴식마다 하나씩, 그 휴식의 회복을 크기 s 만큼 나쁘게 만든 원시값으로
    그 근무를 다시 판정한다(그 근무 앞까지 배운 기준선 그대로). 회복 시작부터 채점 끝(5분 10초) + 15초 동안
      심박(워치 HR 유효 값, IBI 를 심박으로 바꾼 값) h → 출발 − (출발 − h) × (1 − s)     → 1분·3분 회복 분율이 s 만큼 줄어듦
      박동 흔들림(유효 IBI − 이웃 7박 중앙값) × (1 − s) × (새 중앙값 ÷ 옛 중앙값)        → RMSSD 회복률이 대략 s 이상 줄어듦
    출발 심박·회복 시작은 원래 판정 값을 쓴다. 휴식마다 하나씩만 넣어 추세 규칙·마할라노비스가 다른 휴식의 주입을 보지 않게 한다.
    '후보'가 되면 잡음. 실제로 바뀐 지표(1분·3분 회복 분율, RMSSD 회복률)의 비율도 남긴다.
[3] 재현율 — 상시 감시 사건 주입: 근무의 작업 구간(시작 + 3분 뒤)에 사건을 넣는다. 학습 기간과 상관없이 돈다.
      still  (최소 안전선, 정지): 가속도를 그 시각 값으로 고정 + 워치 HR 을 (180 − 나이) + --hr-over 로, 길이 --still-s
      moving (최소 안전선, 움직임 그대로): 워치 HR 만 위처럼, 길이 --moving-min
      pulse  (맥박 신호 소실): 가속도 고정 + 워치 HR 상태 −10·IBI 상태 −1 (쓰러짐: 움직임·맥박이 함께 없음), 길이 --pulse-s
    원래 데이터에서 그 시각 앞뒤 3분에 상시 감시 후보가 있거나, 넣을 구간에 가속도·HR 줄이 없으면(측정 끊김) 넣지 않는다.
    같은 종류 후보가 넣은 구간 시작 1분 전 ~ 끝 + 150초 안에 나면 잡음. 감지 지연 = 후보 시각(fired_at) − 넣은 시작.
    한 근무에 사건을 --per-shift 개까지(20분 넘게 떨어뜨려) 한 번에 넣는다.

한계(결과에 함께 적는다): 주입한 이상은 실제 위험이 아니라 '평소보다 회복이 s 만큼 나쁜 모양'이다. 학생 4명, 평상시 데이터라
특이도의 '정상' 라벨은 가정이다. 상시 감시 주입은 설계 기준(1분·5분·60초)이 실제 데이터 잡음(측정 쉼·활동 등급) 위에서도
지켜지는지 보는 것이다. 2026-11-30 팀 결정 B-20(재현율 정답은 만들지 않음)과의 관계는 발표 전에 팀과 맞춘다.

실행 (Analysis 폴더에서, 경우 둘을 한 번에, 작업자마다 나란히):
  .venv/bin/python inject_eval.py ../bio_data --start 2026-11-25 2026-11-26 --jobs 4 --shift-hint 2026-11-25=50/10 \\
      --cancelled-alert P2:2026-11-25T12:13 --cancelled-alert P1:2026-11-25T13:36 --cancelled-alert P4:2026-11-26T14:07
  .\\.venv\\Scripts\\python inject_eval.py ..\\bio_data --start 2026-11-25 2026-11-26 --jobs 4 --shift-hint 2026-11-25=50/10 ^
      --cancelled-alert P2:2026-11-25T12:13 --cancelled-alert P1:2026-11-25T13:36 --cancelled-alert P4:2026-11-26T14:07
  빨리 확인만: --only spec (특이도만) / --severity 0.3 / --kinds pulse
출력 (reports/inject_eval/start_<MMDD>/, 생체 값이 들어 있어 git 제외): 근무목록.csv, 특이도_휴식.csv, 특이도_상시감시.csv,
  재현율_회복.csv(시험마다), 재현율_상시.csv(시험마다), 요약.txt. 경우가 둘 이상이면 reports/inject_eval/비교.csv
"""
from __future__ import annotations

import argparse
import contextlib
import io
import math
import re
import sys
import time
from collections import defaultdict
from concurrent.futures import ProcessPoolExecutor
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np
import pandas as pd

from anomaly.baseline import (BaselineSettings, format_dropped, if_cautions, judge_personal, keep_window_minutes,
                              learn_baseline, mark_next_rest, place_cautions, start_baseline_fallback)
from anomaly.features import window_features
from anomaly.monitor import MIN_SAFETY, PULSE_LOSS, monitor_events
from anomaly.recovery import (CANDIDATE, NORMAL, RecoverySettings, apply_learning, day_signals, recovery_events,
                              rests_from_schedule, workday_info)
from anomaly.schedule import REST_WINDOW, WORK, day_schedule
from recovery_events import CANCEL_MATCH_MIN, forgiven_incidents, mark_cancelled
from resilience.config import find_participant, load_config
from resilience.loader import load_csv, parse_meta
from window_features import iter_days

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

DATE_DIR = re.compile(r"^\d{8}$")
GAP_S = 20                       # 원시 PPG 줄 사이가 이보다 비면 덩어리를 끊는다
BASE_MIN, BASE_MAX = 1.0, 2.6    # 기준선 덩어리 길이(분)
WIN_MIN, WIN_MAX = 6.0, 9.6      # 휴식 창 덩어리 길이(분), 9분이 정상
MATCH_S = 45                     # 예정 휴식 창과 실제 덩어리 시작이 이 초 안이면 맞음
SEVERITIES = [0.1, 0.2, 0.3, 0.4, 0.5]
INJECT_TAIL_S = 15               # 회복 주입: 채점 끝 뒤 이만큼 더
ACUTE_LEAD = pd.Timedelta(minutes=3)
ACUTE_SPACING = pd.Timedelta(minutes=20)
ACUTE_CLEAR = pd.Timedelta(minutes=3)
DETECT_BEFORE = pd.Timedelta(seconds=60)
DETECT_AFTER = pd.Timedelta(seconds=150)
KIND_OF = {"still": MIN_SAFETY, "moving": MIN_SAFETY, "pulse": PULSE_LOSS}


# ------------------------------------------------------------------ 입력

def date_files(root: Path, start: str) -> list[Path]:
    """root 바로 아래 YYYYMMDD 폴더 중 start(YYYY-MM-DD) 이후 폴더의 CSV. 폴더 밖 파일은 쓰지 않는다."""
    s = start.replace("-", "")
    out = []
    for d in sorted(p for p in root.iterdir() if p.is_dir() and DATE_DIR.match(p.name)):
        if d.name >= s:
            out += sorted(d.glob("*.csv"))
    return out


def file_participant(cfg, f: Path) -> str | None:
    with open(f, encoding="utf-8-sig") as fh:
        meta = parse_meta(fh.readline())
    return find_participant(cfg, meta, f.name)


# ------------------------------------------------------------------ 근무 찾기

@dataclass
class Shift:
    sid: str
    date: str
    start: pd.Timestamp
    end: pd.Timestamp
    work: int
    rest: int
    windows_seen: int = 0
    windows_matched: int = 0
    notes: str = ""


def ppg_blocks(rows: pd.DataFrame) -> list[tuple[pd.Timestamp, pd.Timestamp]]:
    t = rows.loc[rows["ppg_green"].notna(), "t"]
    if t.empty:
        return []
    t = t.reset_index(drop=True)
    cut = t.diff().dt.total_seconds().fillna(np.inf) > GAP_S
    starts = np.flatnonzero(cut.to_numpy())
    ends = np.r_[starts[1:] - 1, len(t) - 1]
    return [(t[a], t[b]) for a, b in zip(starts, ends)]


def _snap(v: float, step: int, lo: int, hi: int) -> int | None:
    k = int(round(v / step) * step)
    return k if lo <= k <= hi and abs(v - k) <= 1.5 else None


def detect_shifts(rows: pd.DataFrame, who: str, date: str,
                  hint: tuple[int, int] | None = None) -> tuple[list[Shift], list[str]]:
    """원시 PPG 덩어리 → 근무 목록. 찾지 못한 이유는 두 번째 값으로.
    hint: 그날 시간표 (n, m). 기준선은 있는데 휴식 창 PPG 가 하나도 없을 때만 쓴다 (11-25 Watch8: 오전 휴식 창이 통째로 빠짐)."""
    blocks = ppg_blocks(rows)
    dur = [(b - a).total_seconds() / 60 for a, b in blocks]
    is_base = [BASE_MIN <= d <= BASE_MAX for d in dur]
    is_win = [WIN_MIN <= d <= WIN_MAX for d in dur]
    shifts: list[Shift] = []
    wins_of: list[list[pd.Timestamp]] = []
    warns: list[str] = []
    cand = None
    for (a, b), base, win in zip(blocks, is_base, is_win):
        if base:
            cand = a
            continue
        if not win:
            continue
        if cand is not None and (not shifts or cand > shifts[-1].start):
            n = _snap((a + pd.Timedelta(minutes=2) - cand).total_seconds() / 60, 10, 30, 110)
            if n is None:
                warns.append(f"{who} {date}: 기준선 {cand:%H:%M:%S} 뒤 첫 휴식 창 {a:%H:%M:%S} 간격이 n(30~110분)과 안 맞음")
                cand = None
                continue
            shifts.append(Shift(sid="", date=date, start=cand, end=pd.NaT, work=n, rest=0))
            wins_of.append([])
            cand = None
        if shifts:
            wins_of[-1].append(a)
    if not shifts and hint is not None and any(is_base):
        a = [blk[0] for blk, base in zip(blocks, is_base) if base][-1]
        shifts.append(Shift(sid="", date=date, start=a, end=pd.NaT, work=hint[0], rest=hint[1],
                            notes="휴식 창 PPG 없음, 시간표는 --shift-hint"))
        wins_of.append([])
    if not shifts:
        why = "기준선 2분 + 휴식 창 9분 원시 PPG 없음"
        if any(is_base):
            why += ". 기준선은 있음: 그날 시간표를 알면 --shift-hint YYYY-MM-DD=n/m"
        return [], warns + [f"{who} {date}: 근무를 찾지 못함 ({why})"]

    last_t = rows["t"].max()
    for i, sh in enumerate(shifts):
        sh.end = (shifts[i + 1].start - pd.Timedelta(seconds=1)) if i + 1 < len(shifts) else last_t + pd.Timedelta(seconds=1)
        lunch = sh.start + pd.Timedelta(hours=4)
        before = [w for w in wins_of[i] if w < lunch]
        gaps = [(y - x).total_seconds() / 60 for x, y in zip(before, before[1:])]
        if sh.notes:   # --shift-hint 로 만든 근무
            gaps = []
        m = sh.rest or None
        for g in gaps:
            m = _snap(g - sh.work, 5, 10, 30)
            if m is not None:
                break
        if m is None:
            m, sh.notes = 10, "휴식 m 을 간격으로 못 구해 10분으로 둠"
        sh.rest = m
        sh.sid = f"{date}T{sh.start:%H%M%S}"
        ivs = day_schedule(sh.start, sh.work, sh.rest, sh.end)
        planned = [iv.start for iv in ivs if iv.segment == REST_WINDOW]
        sh.windows_seen = len(wins_of[i])
        sh.windows_matched = sum(any(abs((w - p).total_seconds()) <= MATCH_S for p in planned) for w in wins_of[i])
    return shifts, warns


# ------------------------------------------------------------------ 근무 하나 판정 (kotlin_fixture.schedule_day 와 같은 순서)

@dataclass
class State:
    learned: int = 0
    bl: object = None
    infos: list = field(default_factory=list)
    history: list = field(default_factory=list)
    minutes: list = field(default_factory=list)
    work_days: list = field(default_factory=list)
    alert_shifts: set = field(default_factory=set)


@dataclass
class Ctx:
    cfg: object
    st: RecoverySettings
    bst: BaselineSettings
    by: int | None
    cancelled: list


def run_shift(ctx: Ctx, rows: pd.DataFrame, sh: Shift, state: State, monitor_only: bool = False) -> dict:
    cfg, st, bst = ctx.cfg, ctx.st, ctx.bst
    ivs = day_schedule(sh.start, sh.work, sh.rest, sh.end)
    sig = day_signals(rows, cfg.ibi)
    w = window_features(rows, cfg.ibi, cfg.accel, intervals=ivs, birth_year=ctx.by, origin=sh.start)
    mon = monitor_events(rows, cfg.ibi, cfg.accel, birth_year=ctx.by, minutes=w, intervals=ivs, signals=sig)
    if len(mon):
        mon = mon.assign(cancelled=mark_cancelled(mon, ctx.cancelled) if ctx.cancelled else False)
        mon["forgiven"] = forgiven_incidents(mon)
    if monitor_only:
        return {"mon": mon, "ivs": ivs}
    alert = bool(len(mon)) and not bool(mon["forgiven"].all())
    fallback = start_baseline_fallback(state.infos, bst)
    ev = recovery_events(rows, rests_from_schedule(ivs), ivs, cfg.ibi, cfg.windows, birth_year=ctx.by, settings=st,
                         signals=sig, accel_cfg=cfg.accel, fallback_baseline=fallback)
    ev, learned = apply_learning(ev, state.learned, st, skip_day=alert)
    info = workday_info(ivs, rows, ev, cfg.ibi, st, signals=sig, windows=cfg.windows)
    day_hr, sub = info["baseline_hr"], False
    if pd.isna(day_hr) and fallback is not None:
        day_hr, sub = fallback[0], bool(pd.notna(fallback[0]))
    w = w.assign(date=sh.date, day_baseline_hr=day_hr, day_baseline_fallback=sub, test_set_minute=False, shift=sh.sid)
    bl = state.bl
    cautions = if_cautions(w, bl, bst) if (bl is not None and len(w)) else []
    lunch = info["lunch_start"] if pd.notna(info["lunch_start"]) else None
    _, dropped = place_cautions(ev, cautions, lunch)
    info["if_caution_dropped"] = format_dropped(dropped)
    ev = judge_personal(mark_next_rest(ev, cautions, lunch), bl, st, bst)
    return {"ev": ev, "w": w, "mon": mon, "info": info, "learned": learned, "alert": alert, "cautions": cautions,
            "ivs": ivs}


def advance(ctx: Ctx, state: State, sh: Shift, res: dict) -> State:
    """근무가 끝난 뒤 학습 상태 (chain_days 와 같음, 학습 제외는 근무 단위)."""
    new = State(learned=res["learned"], bl=state.bl, infos=state.infos + [res["info"]],
                history=state.history + ([res["ev"].assign(date=sh.date, shift=sh.sid)] if len(res["ev"]) else []),
                work_days=state.work_days + [sh.date],
                alert_shifts=state.alert_shifts | ({sh.sid} if res["alert"] else set()))
    new.minutes = keep_window_minutes(state.minutes + [res["w"]], new.work_days, ctx.bst)
    if new.learned >= ctx.st.learning_rests and new.history:
        bl = learn_baseline(pd.concat(new.history, ignore_index=True), new.work_days,
                            minutes=pd.concat(new.minutes, ignore_index=True) if new.minutes else None,
                            alert_shifts=sorted(new.alert_shifts), settings=ctx.bst)
        if bl is not None:
            new.bl = bl
    return new


# ------------------------------------------------------------------ 주입

def _fmt_ibi(vals: np.ndarray, orig: list[str]) -> str:
    return ";".join(o if np.isnan(v) else str(int(round(v))) for v, o in zip(vals, orig))


def inject_recovery(rows: pd.DataFrame, t0: pd.Timestamp, t1: pd.Timestamp, dep: float, s: float) -> pd.DataFrame:
    """[t0, t1) 회복을 s 만큼 나쁘게 (맨 위 [2])."""
    out = rows.copy()
    inside = (out["t"] >= t0) & (out["t"] < t1)
    hr_ok = inside & out["hr_device"].notna() & (out["hr_device_status"] == 1) & (out["hr_device"] > 0)
    h = out.loc[hr_ok, "hr_device"]
    out.loc[hr_ok, "hr_device"] = (dep - (dep - h) * (1 - s)).round()

    idx = out.index[inside & (out["ibi_list"] != "")]
    if not len(idx):
        return out
    pieces, flat_v, flat_ok = [], [], []
    for i in idx:
        vs = out.at[i, "ibi_list"].split(";")
        ss = out.at[i, "ibi_status_list"].split(";")
        v = pd.to_numeric(pd.Series(vs), errors="coerce").to_numpy(float)
        st = pd.to_numeric(pd.Series(ss[:len(vs)] + ["nan"] * (len(vs) - len(ss))), errors="coerce").to_numpy(float)
        ok = (st == 0) & (v >= 300) & (v <= 2000)
        pieces.append((i, vs, len(v)))
        flat_v.append(v)
        flat_ok.append(ok)
    v = np.concatenate(flat_v)
    ok = np.concatenate(flat_ok)
    new = v.copy()
    if ok.sum() >= 3:
        good = pd.Series(v[ok])
        sm = good.rolling(7, center=True, min_periods=1).median().to_numpy()
        sm_hr = 60000.0 / sm
        new_sm = 60000.0 / (dep - (dep - sm_hr) * (1 - s))
        new_sm = np.where(np.isfinite(new_sm) & (new_sm > 0), new_sm, sm)
        new[ok] = new_sm + (v[ok] - sm) * (1 - s) * (new_sm / sm)
    k = 0
    for i, vs, n in pieces:
        out.at[i, "ibi_list"] = _fmt_ibi(new[k:k + n], vs)
        k += n
    return out


def _freeze_acc(out: pd.DataFrame, m: pd.Series) -> None:
    acc = m & out["acc_x"].notna()
    if acc.any():
        first = out.index[acc][0]
        for c in ("acc_x", "acc_y", "acc_z"):
            out.loc[acc, c] = out.at[first, c]


def inject_acute(rows: pd.DataFrame, kind: str, a: pd.Timestamp, b: pd.Timestamp, hr_level: float) -> pd.DataFrame:
    out = rows.copy()
    m = (out["t"] >= a) & (out["t"] < b)
    hr = m & out["hr_device"].notna()
    if kind in ("still", "pulse"):
        _freeze_acc(out, m)
    if kind in ("still", "moving"):
        out.loc[hr, "hr_device"] = hr_level
        out.loc[hr, "hr_device_status"] = 1
    else:
        out.loc[hr, "hr_device"] = 0
        out.loc[hr, "hr_device_status"] = -10
        ib = m & (out["ibi_list"] != "")
        out.loc[ib, "ibi_status_list"] = out.loc[ib, "ibi_status_list"].map(lambda x: ";".join("-1" for _ in x.split(";")))
    return out


def acute_slots(ivs, mon_clean: pd.DataFrame, rows: pd.DataFrame, length: pd.Timedelta, k: int) -> list[pd.Timestamp]:
    """작업 구간 시작 + 3분에서, 원래 후보와 3분 넘게 떨어지고 그 구간에 가속도·HR 줄이 있는 시각을 20분 넘게 떨어뜨려 k 개."""
    out: list[pd.Timestamp] = []
    t = rows["t"]
    for iv in ivs:
        if iv.segment != WORK or len(out) >= k:
            continue
        a = iv.start + ACUTE_LEAD
        b = a + length
        if b > iv.end:
            continue
        if out and a - out[-1] < ACUTE_SPACING:
            continue
        if len(mon_clean) and ((mon_clean["fired_at"] >= a - ACUTE_CLEAR) & (mon_clean["start"] <= b + ACUTE_CLEAR)).any():
            continue
        m = (t >= a) & (t < b)
        if not (m & rows["acc_x"].notna()).any() or not (m & rows["hr_device"].notna()).any():
            continue
        out.append(a)
    return out


# ------------------------------------------------------------------ 작업자 하나 (프로세스 하나)

@dataclass
class Job:
    case: str
    pid: str
    files: list
    config: str
    learning_rests: int
    cancelled: list
    severities: list
    kinds: list
    still_s: list
    moving_min: list
    pulse_s: list
    hr_over: float
    per_shift: int
    only: str
    hints: dict = field(default_factory=dict)


def _rest_row(sh: Shift, pid: str, r: dict, extra: dict) -> dict:
    return {"pid": pid, "shift": sh.sid, "date": sh.date, "rest_no": r["rest_no"], "slot": r["slot"],
            "rest_time": r["rest_time"], **extra}


METRICS = ["frac_1min", "frac_3min", "rmssd_ratio"]


def run_job(job: Job) -> dict:
    t_begin = time.time()
    cfg = load_config(job.config)
    by = cfg.birth_years.get(job.pid)
    st = RecoverySettings(learning_rests=job.learning_rests)
    bst = BaselineSettings(min_rests=max(st.learning_rests, 1))
    ctx = Ctx(cfg, st, bst, by, job.cancelled)
    log: list[str] = []

    with contextlib.redirect_stdout(io.StringIO()):
        days = [(date, rows) for who, pid, date, rec, rows in iter_days(cfg, [Path(f) for f in job.files])]
    shifts: list[tuple[Shift, pd.DataFrame]] = []
    for date, rows in days:
        found, warns = detect_shifts(rows, job.pid, date, job.hints.get(date))
        log += warns
        for sh in found:
            shifts.append((sh, rows[(rows["t"] >= sh.start) & (rows["t"] < sh.end)].reset_index(drop=True)))

    shift_rows, spec_rests, spec_mon, rec_trials, acute_trials = [], [], [], [], []
    state = State()
    for sh, rows in shifts:
        with contextlib.redirect_stdout(io.StringIO()):
            res = run_shift(ctx, rows, sh, state)
        ev, mon = res["ev"], res["mon"]
        had_bl = state.bl is not None
        hours = (sh.end - sh.start).total_seconds() / 3600
        shift_rows.append({"pid": job.pid, "shift": sh.sid, "date": sh.date, "start": sh.start, "end": sh.end,
                           "hours": round(hours, 2), "work_min": sh.work, "rest_min": sh.rest,
                           "windows_seen": sh.windows_seen, "windows_matched": sh.windows_matched,
                           "learned_before": state.learned, "learned_after": res["learned"], "baseline_before": had_bl,
                           "rests": len(ev), "candidates": int((ev["verdict"] == CANDIDATE).sum()) if len(ev) else 0,
                           "monitor_events": len(mon), "alert_shift": res["alert"], "if_cautions": len(res["cautions"]),
                           "notes": sh.notes})
        for r in ev.to_dict("records"):
            spec_rests.append(_rest_row(sh, job.pid, r, {
                "baseline_before": had_bl, "verdict": r["verdict"], "triggers": r.get("triggers", ""),
                "if_caution": r.get("if_caution", ""), "judgeable": r["judgeable"], "learning_count": r["learning_count"],
                **{k: r.get(k) for k in METRICS}}))
        for r in mon.to_dict("records"):
            spec_mon.append({"pid": job.pid, "shift": sh.sid, "date": sh.date, "kind": r["kind"], "rule": r["rule"],
                             "start": r["start"], "fired_at": r["fired_at"], "cancelled": r.get("cancelled", False)})

        # [2] 회복 저하 주입: 이 근무 앞의 기준선으로 판정된 '정상' 휴식마다
        if job.only in ("all", "recall") and had_bl and len(ev):
            for r in ev[ev["verdict"] == NORMAL].to_dict("records"):
                t0, dep = r["recovery_start"], r["departure_hr"]
                if pd.isna(t0) or pd.isna(dep):
                    continue
                t0 = pd.Timestamp(t0)
                t1 = t0 + pd.Timedelta(seconds=st.score_s + INJECT_TAIL_S)
                for s in job.severities:
                    inj = inject_recovery(rows, t0, t1, float(dep), s)
                    with contextlib.redirect_stdout(io.StringIO()):
                        r2 = run_shift(ctx, inj, sh, state)
                    hit = r2["ev"][r2["ev"]["rest_no"] == r["rest_no"]]
                    h = hit.iloc[0].to_dict() if len(hit) else {}
                    rec_trials.append(_rest_row(sh, job.pid, r, {
                        "severity": s, "verdict_before": r["verdict"], "verdict_after": h.get("verdict", "없음"),
                        "detected": h.get("verdict") == CANDIDATE, "triggers": h.get("triggers", ""),
                        **{f"{k}_before": r.get(k) for k in METRICS}, **{f"{k}_after": h.get(k) for k in METRICS},
                        **{f"{k}_change": (h.get(k) / r[k] - 1) if (pd.notna(r.get(k)) and r.get(k) and pd.notna(h.get(k)))
                           else np.nan for k in METRICS}}))
                log.append(f"  {job.pid} {sh.sid} 휴식 {r['rest_no']}: 회복 주입 {len(job.severities)}단계 끝")

        # [3] 상시 감시 사건 주입 (학습 기간과 상관없이)
        if job.only in ("all", "recall") and job.kinds:
            age = None if by is None else pd.Timestamp(sh.date).year - by
            level = None if age is None else 180 - age + job.hr_over
            plans = [("still", pd.Timedelta(seconds=x), x) for x in job.still_s] + \
                    [("moving", pd.Timedelta(minutes=x), x * 60) for x in job.moving_min] + \
                    [("pulse", pd.Timedelta(seconds=x), x) for x in job.pulse_s]
            for kind, length, secs in plans:
                if kind not in job.kinds or (kind != "pulse" and level is None):
                    continue
                starts = acute_slots(res["ivs"], mon, rows, length, job.per_shift)
                if not starts:
                    continue
                inj = rows
                for a in starts:
                    inj = inject_acute(inj, kind, a, a + length, level or 0)
                with contextlib.redirect_stdout(io.StringIO()):
                    r2 = run_shift(ctx, inj, sh, state, monitor_only=True)
                m2 = r2["mon"]
                for a in starts:
                    b = a + length
                    got = m2[(m2["kind"] == KIND_OF[kind]) & (m2["fired_at"] >= a - DETECT_BEFORE)
                             & (m2["fired_at"] <= b + DETECT_AFTER) & (m2["start"] >= a - DETECT_BEFORE)] if len(m2) else m2
                    g = got.sort_values("fired_at").iloc[0] if len(got) else None
                    acute_trials.append({"pid": job.pid, "shift": sh.sid, "date": sh.date, "kind": kind, "length_s": secs,
                                         "start": a, "detected": g is not None, "rule": None if g is None else g["rule"],
                                         "latency_s": None if g is None else (pd.Timestamp(g["fired_at"]) - a).total_seconds(),
                                         "hr_level": level if kind != "pulse" else None})
            log.append(f"  {job.pid} {sh.sid}: 상시 감시 주입 끝")

        state = advance(ctx, state, sh, res)

    log.append(f"{job.case} {job.pid}: 근무 {len(shifts)}개, {time.time() - t_begin:.0f}초")
    return {"case": job.case, "pid": job.pid, "shifts": pd.DataFrame(shift_rows), "spec_rests": pd.DataFrame(spec_rests),
            "spec_mon": pd.DataFrame(spec_mon), "rec": pd.DataFrame(rec_trials), "acute": pd.DataFrame(acute_trials),
            "log": log}


# ------------------------------------------------------------------ 요약

def wilson(k: int, n: int, z: float = 1.96) -> tuple[float, float]:
    if n == 0:
        return (np.nan, np.nan)
    p = k / n
    d = 1 + z * z / n
    c = (p + z * z / (2 * n)) / d
    h = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / d
    return (max(0.0, c - h), min(1.0, c + h))


def _rate(k: int, n: int) -> str:
    if n == 0:
        return "– (0건)"
    lo, hi = wilson(k, n)
    extra = f", 0건 상한 3/n = {3 / n:.1%}" if k == 0 else ""
    return f"{k}/{n} = {k / n:.1%} (95% {lo:.1%}~{hi:.1%}{extra})"


def summarize(case: str, shifts: pd.DataFrame, spec_rests: pd.DataFrame, spec_mon: pd.DataFrame, rec: pd.DataFrame,
              acute: pd.DataFrame) -> tuple[list[str], dict]:
    L: list[str] = [f"# {case}", ""]
    key: dict = {"경우": case}
    n_sh = len(shifts)
    hours = float(shifts["hours"].sum()) if n_sh else 0.0
    L.append(f"근무 {n_sh}개 · {hours:.1f}시간 · 작업자 {shifts['pid'].nunique() if n_sh else 0}명")
    if n_sh:
        bad = shifts[shifts["windows_matched"] < shifts["windows_seen"]]
        L.append(f"  예정 휴식 창과 안 맞은 덩어리가 있는 근무 {len(bad)}개 (근무목록.csv windows_seen·windows_matched)")
        for pid, g in shifts.groupby("pid"):
            first = g[g["baseline_before"]]
            L.append(f"  {pid}: 근무 {len(g)}개, 기준선이 처음 쓰인 근무 {first['shift'].iloc[0] if len(first) else '없음'}")
            key[f"{pid} 첫 판정 근무"] = first["shift"].iloc[0] if len(first) else "없음"
    L.append("")

    L.append("## [1] 특이도 (주입 없음, 평상시 데이터 = 모두 정상으로 가정)")
    if len(spec_rests):
        j = spec_rests[spec_rests["verdict"].isin([NORMAL, CANDIDATE])]
        k = int((j["verdict"] == CANDIDATE).sum())
        L.append(f"- 회복 판정 후보 (판정된 휴식 중): {_rate(k, len(j))}")
        key["회복 판정된 휴식"] = len(j)
        key["회복 후보"] = k
        key["회복 오알림률"] = round(k / len(j), 4) if len(j) else np.nan
        key["오알림 95% 상한"] = round(wilson(k, len(j))[1], 4) if len(j) else np.nan
        judged_shifts = shifts[shifts["baseline_before"]]
        if len(judged_shifts):
            L.append(f"- 기준선이 있던 근무 {len(judged_shifts)}개, 근무당 회복 후보 {k / len(judged_shifts):.2f}개")
            key["근무당 회복 후보"] = round(k / len(judged_shifts), 3)
        if k:
            trig = j.loc[j["verdict"] == CANDIDATE, "triggers"].fillna("").astype(str)
            L.append(f"  후보 근거: {trig.value_counts().to_dict()}")
        for pid, g in j.groupby("pid"):
            kk = int((g["verdict"] == CANDIDATE).sum())
            L.append(f"  {pid}: {_rate(kk, len(g))}")
        n_if = int(shifts["if_cautions"].sum()) if n_sh else 0
        L.append(f"- IF 주의 {n_if}번 (알리지 않음, 다음 휴식 기준만 10%로)")
    n_mon = len(spec_mon)
    n_mon_kept = int((~spec_mon["cancelled"].astype(bool)).sum()) if n_mon else 0
    L.append(f"- 상시 감시 후보 {n_mon}건 (그중 '괜찮아요' 취소로 준 것 {n_mon - n_mon_kept}건), 근무 시간당 "
             f"{(n_mon / hours) if hours else float('nan'):.3f}건")
    key["상시 감시 후보"] = n_mon
    key["상시 감시 시간당"] = round(n_mon / hours, 4) if hours else np.nan
    if n_mon:
        L.append(f"  종류: {spec_mon.groupby(['kind', 'rule']).size().to_dict()}")
    L.append("")

    L.append("## [2] 재현율 — 회복 저하 주입 ('정상' 휴식마다 하나씩)")
    if len(rec):
        L.append("| 크기 s | 잡음 | 1분 회복분율 변화(중앙) | 3분 회복분율 변화 | RMSSD 회복률 변화 | 근거 |")
        L.append("|---|---|---|---|---|---|")
        for s, g in rec.groupby("severity"):
            k = int(g["detected"].sum())
            ch = [g[f"{m}_change"].median() for m in METRICS]
            trig = g.loc[g["detected"], "triggers"].fillna("").astype(str).value_counts().to_dict()
            L.append(f"| {s:.0%} | {_rate(k, len(g))} | " + " | ".join("–" if pd.isna(c) else f"{c:+.0%}" for c in ch)
                     + f" | {trig} |")
            key[f"재현율 s={s:.0%}"] = round(k / len(g), 4)
        L.append(f"주입한 휴식 {rec[['pid', 'shift', 'rest_no']].drop_duplicates().shape[0]}개 · 작업자별 수: "
                 f"{rec[['pid', 'shift', 'rest_no']].drop_duplicates()['pid'].value_counts().to_dict()}")
    else:
        L.append("주입할 휴식 없음 (기준선이 생긴 뒤 '정상' 판정 휴식이 없음)")
    L.append("")

    L.append("## [3] 재현율 — 상시 감시 사건 주입")
    if len(acute):
        L.append("| 종류 | 길이 | 잡음 | 규칙 | 감지 지연(중앙·최대, 초) |")
        L.append("|---|---|---|---|---|")
        for (kind, secs), g in acute.groupby(["kind", "length_s"]):
            k = int(g["detected"].sum())
            lat = g.loc[g["detected"], "latency_s"]
            rules = g.loc[g["detected"], "rule"].value_counts().to_dict()
            L.append(f"| {kind} | {secs:g}초 | {_rate(k, len(g))} | {rules} | "
                     + (f"{lat.median():.0f} · {lat.max():.0f}" if len(lat) else "–") + " |")
            key[f"상시 {kind} {secs:g}초"] = round(k / len(g), 4)
    else:
        L.append("넣은 사건 없음")
    L.append("")
    L.append("한계: 주입한 이상은 실제 위험 상황이 아니다. 학생 4명·평상시 수집이라 '정상' 라벨은 가정이다. 같은 사람의 휴식이 "
             "여러 번이라 서로 독립이 아니므로 구간은 참고값이다.")
    return L, key


# ------------------------------------------------------------------ main

def parse_cancelled_list(values: list[str]) -> dict[str, list[pd.Timestamp]]:
    out: dict[str, list[pd.Timestamp]] = defaultdict(list)
    for a in values:
        m = re.fullmatch(r"([^:]+):(\d{4}-\d{2}-\d{2}T\d{2}:\d{2})", a)
        if not m:
            raise SystemExit(f"--cancelled-alert '{a}': 작업자:YYYY-MM-DDTHH:MM 꼴이어야 함")
        out[m.group(1)].append(pd.Timestamp(m.group(2)))
    return out


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="재현율·특이도 주입 실험 (실제 근무 데이터)")
    ap.add_argument("root", help="bio_data 폴더 (바로 아래 YYYYMMDD 폴더의 CSV 만 씀)")
    ap.add_argument("--start", nargs="+", required=True, metavar="YYYY-MM-DD", help="첫 날짜. 여러 개면 경우마다 따로")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/inject_eval)")
    ap.add_argument("--learning-rests", type=int, default=RecoverySettings().learning_rests)
    ap.add_argument("--cancelled-alert", action="append", default=[], metavar="작업자:YYYY-MM-DDTHH:MM")
    ap.add_argument("--severity", type=float, nargs="+", default=SEVERITIES, help="회복 저하 크기 (0~1)")
    ap.add_argument("--kinds", nargs="*", default=["still", "moving", "pulse"], choices=["still", "moving", "pulse"])
    ap.add_argument("--still-s", type=float, nargs="+", default=[30, 60, 90, 120])
    ap.add_argument("--moving-min", type=float, nargs="+", default=[3, 5, 7])
    ap.add_argument("--pulse-s", type=float, nargs="+", default=[30, 45, 60, 90, 120])
    ap.add_argument("--hr-over", type=float, default=10, help="최소 안전선 주입 심박 = (180 − 나이) + 이 값")
    ap.add_argument("--per-shift", type=int, default=3, help="근무 하나에 넣는 상시 감시 사건 수")
    ap.add_argument("--shift-hint", action="append", default=[], metavar="YYYY-MM-DD=n/m",
                    help="기준선은 있는데 휴식 창 PPG 가 없는 날의 시간표 (예: 2026-11-25=50/10)")
    ap.add_argument("--only", choices=["all", "spec", "recall"], default="all")
    ap.add_argument("--jobs", type=int, default=1)
    args = ap.parse_args(argv)
    for d in args.start:
        try:
            pd.Timestamp(d)
        except ValueError:
            ap.error(f"--start '{d}': YYYY-MM-DD 꼴이어야 함")
    if any(not 0 < s < 1 for s in args.severity):
        ap.error("--severity 는 0 과 1 사이")

    cfg = load_config(args.config)
    root = Path(args.root)
    out_root = Path(args.out) if args.out else cfg.reports_dir / "inject_eval"
    cancelled = parse_cancelled_list(args.cancelled_alert)
    hints = {}
    for h in args.shift_hint:
        m = re.fullmatch(r"(\d{4}-\d{2}-\d{2})=(\d+)/(\d+)", h)
        if not m:
            ap.error(f"--shift-hint '{h}': YYYY-MM-DD=n/m 꼴이어야 함")
        hints[m.group(1)] = (int(m.group(2)), int(m.group(3)))

    jobs: list[Job] = []
    for start in args.start:
        case = f"start_{start[5:7]}{start[8:10]}"
        by_pid: dict[str, list[str]] = defaultdict(list)
        for f in date_files(root, start):
            pid = file_participant(cfg, f)
            if pid is None:
                print(f"[경고] {f.name}: 참가자 매핑 없음 → 뺌")
                continue
            by_pid[pid].append(str(f))
        if not by_pid:
            print(f"{case}: {root} 에 {start} 이후 날짜 폴더 CSV 없음")
            continue
        print(f"{case}: " + ", ".join(f"{p} {len(v)}개" for p, v in sorted(by_pid.items())))
        for pid, files in sorted(by_pid.items()):
            jobs.append(Job(case, pid, files, args.config, args.learning_rests, cancelled.get(pid, []), args.severity,
                            args.kinds, args.still_s, args.moving_min, args.pulse_s, args.hr_over, args.per_shift, args.only, hints))
    if not jobs:
        return 1

    t0 = time.time()
    if args.jobs > 1:
        with ProcessPoolExecutor(max_workers=args.jobs) as ex:
            results = list(ex.map(run_job, jobs))
    else:
        results = [run_job(j) for j in jobs]

    keys = []
    for case in dict.fromkeys(r["case"] for r in results):
        rs = [r for r in results if r["case"] == case]
        cat = {k: pd.concat([r[k] for r in rs if len(r[k])], ignore_index=True) if any(len(r[k]) for r in rs)
               else pd.DataFrame() for k in ("shifts", "spec_rests", "spec_mon", "rec", "acute")}
        if cat["spec_mon"].empty:
            cat["spec_mon"] = pd.DataFrame(columns=["pid", "shift", "kind", "rule", "cancelled"])
        out = out_root / case
        out.mkdir(parents=True, exist_ok=True)
        for k, name in [("shifts", "근무목록"), ("spec_rests", "특이도_휴식"), ("spec_mon", "특이도_상시감시"),
                        ("rec", "재현율_회복"), ("acute", "재현율_상시")]:
            path = out / f"{name}.csv"
            if len(cat[k]):
                cat[k].to_csv(path, index=False, encoding="utf-8-sig")
            elif path.exists():
                path.unlink()   # 지난 실행의 파일을 섞지 않는다
        lines, key = summarize(case, cat["shifts"], cat["spec_rests"], cat["spec_mon"], cat["rec"], cat["acute"])
        logs = [x for r in rs for x in r["log"] if not x.startswith("  ")]
        text = "\n".join(lines + ["", "## 실행 기록"] + logs)
        (out / "요약.txt").write_text(text, encoding="utf-8")
        print("\n" + text)
        keys.append(key)
    if len(keys) > 1:
        cmp = pd.DataFrame(keys).set_index("경우").T
        cmp.to_csv(out_root / "비교.csv", encoding="utf-8-sig")
        print("\n# 경우 비교\n" + cmp.to_string())
    print(f"\n출력: {out_root} ({time.time() - t0:.0f}초)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

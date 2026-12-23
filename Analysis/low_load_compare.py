"""저부하 휴식 기대값 비교 — 부하 보정 β 때문에 기대값이 0 근처로 내려가는 휴식을 세고, 고칠 방법을 같은 데이터로 비교한다.
판정 코드(anomaly/)는 바꾸지 않는다. PR #276 리뷰 5번(P2 12-03 휴식 4: 회복을 50% 나쁘게 해도 못 잡음)에서 나온 일이다.

왜: 기대값 = 칸 값 + β × (출발 %HRR − 평균). β 가 양수면 부하가 낮은 휴식의 1분 회복 분율 기대값이 0 근처나 음수가 되고,
그러면 '기대 값 대비 20% 나쁨'이 거의 걸리지 않거나(기대값이 낮음) 작은 흔들림에도 걸린다(0 으로 나눔).

① build: 근무마다 기준선과 상관없는 값(휴식 요약·1분 요약·상시 감시·주입한 휴식 요약)을 한 번만 계산해 둔다.
   주입은 inject_eval.py 와 같은 inject_recovery 를 근무 시작 전에 학습이 끝난(learned ≥ 학습 기간) 근무의 판정 가능한
   휴식마다 크기 s 로 넣는다 (inject_eval.py 의 had_bl 과 같은 근무. 기준선이 없는 근무는 compare 에서 bl 이 없어 빠짐).
   주입한 휴식을 다시 판정할 때 그 근무의 상시 감시 알림 여부는 주입 전 값을 그대로 쓴다 (inject_eval.py 는 근무를
   통째로 다시 돌림). 방법끼리 비교하는 데는 같지만, 재현율을 inject_eval.py 결과와 직접 비교하지 않는다
② compare: 방법마다 근무를 처음부터 다시 흘린다(판정 → 학습. 후보는 학습에서 빠지므로 방법에 따라 기준선도 달라진다).
   now        지금 코드
   beta_off   β 없이 칸 값만 학습 (참고용)
   beta_neg   β 가 양수로 나온 지표는 β 없이 다시 학습. 지표가 모두 클수록 좋으므로 β > 0 은 '부하가 클수록 회복이 좋다'는
              뜻이고, 설계 의도(직전 부하가 높을수록 기대 회복을 낮춤, 사용시나리오)와 반대다
   drop<L>    출발 %HRR 이 L 미만인 휴식을 학습에서 뺌 (12개를 채울 때까지 기준선이 늦게 생길 수 있음)
   clamp<W>   출발 %HRR − 평균을 ±W 안으로 자름 (기대값이 움직이는 폭을 제한)
   floor<P>   판정 지표·3분 회복 분율의 기대값이 그 칸 값(평균 부하에서의 값)의 P% 아래로 안 내려가게 함
   낮은 기대값 = 1분 회복 분율 기대값이 그 칸 값의 절반 아래인 판정 휴식.

방법은 모두 12-22 전 코드(β 방향 검사 없음, PR #279 다음 PR 전)를 바탕으로 한다. 지금 baseline.py 는 방향이 반대인 β 를
끄므로(beta_neg 와 같음. 작을수록 좋은 반 회복 시간 β 만 다르고 판정에는 안 씀) method() 안에서 그 검사를 끈다.

재현율은 셋으로 낸다. 짝 = 지금(now)과 그 방법이 둘 다 '정상'으로 판정한 휴식(결과 문서 표의 '지금 → 그 방법 / 짝 n'),
공통 = 모든 방법이 원래 '정상'으로 판정한 휴식만(분모가 같아 나란히 비교), 자체 = 그 방법이 '정상'으로 판정한 휴식.

실행 (Analysis 폴더에서. 날짜 폴더는 YYYYMMDD·YYYY-MM-DD 둘 다 됨. 원본은 읽기만 함):
  .venv/bin/python low_load_compare.py build ../bio_data --start 2026-11-25 2026-11-26 --jobs 8 --cancelled-alert ...
  .venv/bin/python low_load_compare.py compare --start 2026-11-25 2026-11-26
출력 (<out>, 생체 값이 들어 있어 git 제외): cache/*.pkl, 휴식별.csv, 비교.csv
"""
from __future__ import annotations

import argparse
import contextlib
import io
import pickle
import sys
import time
from concurrent.futures import ProcessPoolExecutor, as_completed
from pathlib import Path

import numpy as np
import pandas as pd

import inject_eval as ie
from anomaly import baseline as B
from anomaly.recovery import CANDIDATE, NORMAL, RecoverySettings, recovery_events

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

METHODS = ["now", "beta_off", "beta_neg", "drop50", "drop55", "drop60", "clamp5", "clamp10", "clamp15", "floor50", "floor60", "floor70"]
FLOOR_METRICS = ("rmssd_ratio", "frac_1min", "frac_3min")
LOW_RATIO = 0.5
ORIG_EXPECTED, ORIG_TRAINING, ORIG_FIT, ORIG_WRONG = B.expected, B.training_rests, B._fit_metric, B.wrong_direction_beta


# ------------------------------------------------------------------ 방법

def slot_values(bl, slot: str) -> dict[str, float]:
    """평균 부하에서의 칸 값 (β 보정 전)."""
    return {k: bl.usual[k] + d for k, d in bl.delta.get(slot, {}).items()}


@contextlib.contextmanager
def method(name: str):
    """with 안에서만 anomaly.baseline 의 기대값·학습 휴식을 바꾼다."""
    kind = name.rstrip("0123456789")
    x = float(name[len(kind):] or 0)

    def expected(bl, slot, load):
        if kind == "clamp" and load is not None and not pd.isna(load) and not np.isnan(bl.load_mean):
            load = bl.load_mean + float(np.clip(load - bl.load_mean, -x, x))
        e = ORIG_EXPECTED(bl, slot, load)
        if kind == "floor" and e:
            base = slot_values(bl, slot)
            e = {k: max(v, base[k] * x / 100) if k in FLOOR_METRICS and base[k] > 0 else v for k, v in e.items()}
            if "rmssd_ratio" in e and "ln_rmssd_ratio" in e:   # 마할라노비스의 ln(RMSSD 회복률)도 같은 하한
                e["ln_rmssd_ratio"] = max(e["ln_rmssd_ratio"], base["ln_rmssd_ratio"] + np.log(x / 100))
        return e

    def training_rests(*a, **k):
        tr, why = ORIG_TRAINING(*a, **k)
        low = tr["departure_hrr_pct"] < x if len(tr) else pd.Series(dtype=bool)
        return (tr[~low].copy(), {**why, "낮은 부하": int(low.sum())}) if low.any() else (tr, why)

    def fit_metric(values, slots, centered, st):
        per_slot, b = ORIG_FIT(values, slots, centered, st)
        if b is not None and (kind == "beta_off" or (kind == "beta_neg" and b > 0)):
            return ORIG_FIT(values, slots, None, st)
        return per_slot, b

    if kind not in ("now", "beta_off", "beta_neg", "drop", "clamp", "floor"):
        raise ValueError(f"모르는 방법 {name}")
    B.expected = expected
    B.training_rests = training_rests if kind == "drop" else ORIG_TRAINING
    B._fit_metric = fit_metric if kind in ("beta_off", "beta_neg") else ORIG_FIT
    B.wrong_direction_beta = lambda metric, b: False   # 12-22 전 코드 = 비교의 '지금'
    try:
        yield
    finally:
        B.expected, B.training_rests, B._fit_metric = ORIG_EXPECTED, ORIG_TRAINING, ORIG_FIT
        B.wrong_direction_beta = ORIG_WRONG


# ------------------------------------------------------------------ ① build

def date_files(root: Path, start: str) -> list[Path]:
    s = start.replace("-", "")
    dirs = sorted((p.name.replace("-", ""), p) for p in root.iterdir() if p.is_dir())
    return [f for name, d in dirs if ie.DATE_DIR.match(name) and name >= s for f in sorted(d.glob("*.csv"))]


def build_one(start: str, pid: str, files: list[str], config: str, severities: list[float], cancelled: list,
              hints: dict, out: str) -> str:
    t_begin = time.time()
    cfg = ie.load_config(config)
    st = RecoverySettings()
    ctx = ie.Ctx(cfg, st, ie.BaselineSettings(min_rests=st.learning_rests), cfg.birth_years.get(pid), cancelled)
    if ctx.by is None:
        raise SystemExit(f"{pid}: 출생연도 없음 (config.local.yaml) → 출발 %HRR 을 못 구함")
    state, shifts, n_inj = ie.State(), [], 0
    with contextlib.redirect_stdout(io.StringIO()):
        for _, _, date, _, all_rows in ie.iter_days(cfg, [Path(f) for f in files]):
            for sh in ie.detect_shifts(all_rows, pid, date, hints.get(date))[0]:
                rows = all_rows[(all_rows["t"] >= sh.start) & (all_rows["t"] < sh.end)].reset_index(drop=True)
                fallback = ie.start_baseline_fallback(state.infos, ctx.bst)
                had_bl = state.learned >= st.learning_rests   # run_shift 전: inject_eval.py 의 had_bl 과 같은 근무 (PR #279 리뷰 2번)
                res = ie.run_shift(ctx, rows, sh, state)   # bl 은 늘 None: 기준선과 상관없는 값만 쓴다
                rests = ie.rests_from_schedule(res["ivs"])

                def events(r, only=None):
                    return recovery_events(r, rests if only is None else [rests[only]], res["ivs"], cfg.ibi, cfg.windows,
                                           birth_year=ctx.by, settings=st, accel_cfg=cfg.accel, fallback_baseline=fallback)
                raw = events(rows)
                inj = {}
                if had_bl:
                    for i, r in enumerate(raw.to_dict("records")):
                        if not r["judgeable"] or pd.isna(r["recovery_start"]) or pd.isna(r["departure_hr"]):
                            continue
                        t0 = pd.Timestamp(r["recovery_start"])
                        t1 = t0 + pd.Timedelta(seconds=st.score_s + ie.INJECT_TAIL_S)
                        for s in severities:
                            one = events(ie.inject_recovery(rows, t0, t1, float(r["departure_hr"]), s), i)
                            one["rest_no"] = r["rest_no"]
                            inj[(i, s)] = one
                            n_inj += 1
                shifts.append({"sh": sh, "raw": raw, "w": res["w"], "info": res["info"], "alert": res["alert"], "inj": inj})
                state.infos = state.infos + [res["info"]]
                state.learned = res["learned"]
    Path(out).write_bytes(pickle.dumps(shifts))
    return f"{start} {pid}: 근무 {len(shifts)}개, 주입 {n_inj}번, {time.time() - t_begin:.0f}초"


def build(args) -> int:
    cfg = ie.load_config(args.config)
    cancelled = ie.parse_cancelled_list(args.cancelled_alert)
    hints = {d: tuple(map(int, v.split("/"))) for d, v in (h.split("=") for h in args.shift_hint)}
    cache = Path(args.out) / "cache"
    cache.mkdir(parents=True, exist_ok=True)
    with ProcessPoolExecutor(max_workers=args.jobs) as ex:
        futs = []
        for start in args.start:
            by_pid: dict[str, list[str]] = {}
            for f in date_files(Path(args.root), start):
                pid = ie.file_participant(cfg, f)
                if pid:
                    by_pid.setdefault(pid, []).append(str(f))
            for pid, files in sorted(by_pid.items()):
                futs.append(ex.submit(build_one, start, pid, files, args.config, args.severity, cancelled.get(pid, []),
                                      hints, str(cache / f"{start}_{pid}.pkl")))
        for f in as_completed(futs):
            print(f.result(), flush=True)
    return 0


# ------------------------------------------------------------------ ② compare

def replay(shifts: list[dict], name: str, start: str, pid: str) -> list[dict]:
    """한 작업자의 근무를 방법 name 으로 처음부터 다시 판정·학습. 판정한 휴식마다 1행."""
    st = RecoverySettings()
    ctx = ie.Ctx(None, st, ie.BaselineSettings(min_rests=st.learning_rests), None, [])
    state, out = ie.State(), []
    with method(name):
        for s in shifts:
            sh, w, info, bl = s["sh"], s["w"], s["info"], state.bl
            cautions = B.if_cautions(w, bl, ctx.bst) if (bl is not None and len(w)) else []
            lunch = info["lunch_start"] if pd.notna(info["lunch_start"]) else None

            def judged(raw):
                ev, n = ie.apply_learning(raw, state.learned, st, skip_day=s["alert"])
                return B.judge_personal(B.mark_next_rest(ev, cautions, lunch), bl, st, ctx.bst), n
            ev, learned = judged(s["raw"])
            for i, r in enumerate(ev.to_dict("records")):
                if r["verdict"] not in (NORMAL, CANDIDATE) or bl is None:
                    continue
                e, base = B.expected(bl, r["slot"], r["departure_hrr_pct"]), slot_values(bl, r["slot"])
                row = {"start": start, "method": name, "pid": pid, "shift": sh.sid, "rest_no": r["rest_no"], "slot": r["slot"],
                       "load": r["departure_hrr_pct"], "load_mean": bl.load_mean, "beta_frac": bl.beta.get("frac_1min", 0.0),
                       "n_rests": bl.n_rests, "verdict": r["verdict"], "triggers": r["triggers"], "notes": r["notes"]}
                for k in st.rule_metrics:
                    row |= {k: r[k], f"exp_{k}": e.get(k, np.nan), f"slot_{k}": base.get(k, np.nan)}
                row["low_expected"] = bool(row["exp_frac_1min"] < LOW_RATIO * row["slot_frac_1min"])
                for (j, sev), one in s["inj"].items():
                    if j != i:
                        continue
                    parts = [s["raw"].iloc[:i], one, s["raw"].iloc[i + 1:]]
                    raw2 = pd.concat([p for p in parts if len(p)], ignore_index=True)
                    r2 = judged(raw2)[0].iloc[i]
                    row[f"hit_{sev:g}"] = r2["verdict"] == CANDIDATE
                out.append(row)
            state = ie.advance(ctx, state, sh, {"ev": ev, "w": w, "info": info, "learned": learned, "alert": s["alert"]})
    return out


def summarize(df: pd.DataFrame) -> pd.DataFrame:
    """방법마다 한 줄. 짝 = 지금(now)과 그 방법이 둘 다 '정상'으로 판정하고 주입한 휴식 (짝 지금·짝 방법은 그 휴식에서
    각각 후보가 된 수, 결과 문서 표의 '지금 → 그 방법 / 짝 n'). 공통 = 모든 방법이 '정상'으로 판정하고 주입한 휴식."""
    key = ["pid", "shift", "rest_no"]
    sev = sorted(c for c in df if c.startswith("hit_"))
    rows = []
    for start, d in df.groupby("start"):
        ok = d[(d["verdict"] == NORMAL) & d[sev[0]].notna()]
        n_of = ok.groupby(key).size()
        common = n_of[n_of == d["method"].nunique()].index
        now = ok[ok["method"] == "now"].set_index(key)
        for name in dict.fromkeys(d["method"]):
            g = d[d["method"] == name]
            own = g[(g["verdict"] == NORMAL) & g[sev[0]].notna()]
            com = own[own.set_index(key).index.isin(common)]
            mine = own.set_index(key)
            pair = mine.index.intersection(now.index)
            row = {"시작": start, "방법": name, "판정": len(g), "오알림": int((g["verdict"] == CANDIDATE).sum()),
                   "낮은 기대값": int(g["low_expected"].sum()), "자체 n": len(own), "공통 n": len(com), "짝 n": len(pair)}
            for c in sev:
                s = f"{float(c[4:]):.0%}"
                row[f"공통 {s}"], row[f"자체 {s}"] = int(com[c].sum()), int(own[c].sum())
                row[f"짝 지금 {s}"], row[f"짝 방법 {s}"] = int(now.loc[pair, c].sum()), int(mine.loc[pair, c].sum())
            rows.append(row)
    return pd.DataFrame(rows)


def compare(args) -> int:
    out, rows = Path(args.out), []
    with ProcessPoolExecutor(max_workers=args.jobs) as ex:
        futs = [ex.submit(replay, pickle.loads(p.read_bytes()), m, start, p.stem.split("_")[1])
                for start in args.start for m in args.methods for p in sorted((out / "cache").glob(f"{start}_*.pkl"))]
        for f in futs:
            rows += f.result()
    df = pd.DataFrame(rows)
    df.to_csv(out / "휴식별.csv", index=False, encoding="utf-8-sig")
    t = summarize(df)
    t.to_csv(out / "비교.csv", index=False, encoding="utf-8-sig")
    print(t.to_string(index=False))
    return 0


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="저부하 휴식 기대값 비교")
    sub = ap.add_subparsers(dest="cmd", required=True)
    b, c = sub.add_parser("build"), sub.add_parser("compare")
    b.add_argument("root")
    b.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    b.add_argument("--severity", type=float, nargs="+", default=ie.SEVERITIES)
    b.add_argument("--cancelled-alert", action="append", default=[], metavar="작업자:YYYY-MM-DDTHH:MM")
    b.add_argument("--shift-hint", action="append", default=[], metavar="YYYY-MM-DD=n/m")
    c.add_argument("--methods", nargs="+", default=METHODS)
    for p in (b, c):
        p.add_argument("--start", nargs="+", required=True)
        p.add_argument("--out", default="reports/low_load")
        p.add_argument("--jobs", type=int, default=4)
    args = ap.parse_args(argv)
    return build(args) if args.cmd == "build" else compare(args)


if __name__ == "__main__":
    raise SystemExit(main())

"""Kotlin 분석기 비교용 기준값 만들기 (step-plan 13단계 완료 기준 1번: 같은 CSV 에서 Python·Kotlin 중간 값·후보 판정 비교).

합성 (기본): 폰 phone/android/app/src/test/resources/analysis/ 에 쓴다. 모두 합성 데이터이고 실측 생체 데이터가 아니다.
  shift_day1·2.csv.gz      근무 시간표가 있는 합성 근무일 (tests/synth_shift.py)
  chain_day1~4.csv.gz      여러 날 이어 붙이기: 학습 기간 끝 → 개인 기준선(IF 포함) 학습 → IF 주의·추세 판정
  analysis_fixture.json    Python 결과: 1분 요약·휴식 요약·상시 감시·측정 불량·근무일 정보(CSV 층), 이어 붙인 날의 하루 결과와
                           학습한 기준선, 휴식 요약 이력 → 개인 기준선 학습·판정(표 층), Isolation Forest(sklearn 트리 내보내기),
                           F 분포 문턱값·최소제곱 예시(함수 층)
  Kotlin 쪽은 AnalyzerParityTest 가 같은 파일을 읽어 비교한다.
실측 (--real <폴더>): 워치·날짜마다 CSV 하나를 골라 reports/kotlin_parity/real_fixture.json(git 제외)에 쓴다. 수집 데이터는
  라벨로 정한 구간·휴식 목록을, 105/15 파일은 09:00–18:00 시간표 하루도 담는다. Kotlin 쪽은 AnalyzerRealDataTest.
무작위 (--random <시드...>): 8시간 근무 --days(기본 10)일을 시드마다 무작위로 만들어 reports/kotlin_parity/random_s<시드>/(git 제외)에
  CSV·기준값·날마다 학습한 sklearn 숲을 쓴다. 실측이 적어 우연히 맞은 것인지 보는 용도. Kotlin 쪽은 AnalyzerRandomDaysTest.
Python 분석 코드를 고치면 다시 만들고 Kotlin 테스트를 돌린다. 사용법·결과는 README "Kotlin 이식 비교".

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python kotlin_fixture.py
  .\\.venv\\Scripts\\python kotlin_fixture.py --real ../bio_data
  .\\.venv\\Scripts\\python kotlin_fixture.py --random 1 2 3 4 5
"""
from __future__ import annotations

import argparse
import gzip
import json
import re
import shutil
import sys
import tempfile
from pathlib import Path

import numpy as np
import pandas as pd

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))

from anomaly.baseline import (BaselineSettings, format_dropped, if_cautions, if_flags, judge_personal,  # noqa: E402
                              keep_window_minutes, learn_baseline, mahal_threshold, mark_next_rest, place_cautions,
                              start_baseline_fallback)
from anomaly.features import window_features  # noqa: E402
from anomaly.measurement_poor import measurement_poor  # noqa: E402
from anomaly.monitor import monitor_events  # noqa: E402
from anomaly.recovery import (AM, PM, POST_LUNCH, RecoverySettings, apply_learning, day_signals, is_true,  # noqa: E402
                              recovery_events, rests_from_labels, rests_from_schedule, workday_info)
from anomaly.schedule import REST_LATE, WORK, day_schedule, rest_times, segments_from_labels  # noqa: E402
from resilience.config import load_config  # noqa: E402
from resilience.loader import load_csv  # noqa: E402
from tests.synth_shift import DaySpec, RestSpec, make_shift_csv  # noqa: E402

OUT = ROOT.parent / "phone" / "android" / "app" / "src" / "test" / "resources" / "analysis"
BIRTH_YEAR = 1996
EPOCH = pd.Timestamp("1970-01-01")


def ms(t):
    if t is None or pd.isna(t):
        return None
    return int((pd.Timestamp(t) - EPOCH) // pd.Timedelta(milliseconds=1))


def num(v):
    if v is None:
        return None
    if isinstance(v, (bool, np.bool_)):
        return bool(v)
    if isinstance(v, (int, np.integer)):
        return int(v)
    try:
        f = float(v)
    except (TypeError, ValueError):
        return v
    return None if np.isnan(f) else f


def txt(v):
    return "" if v is None or (isinstance(v, float) and np.isnan(v)) else str(v)


EVENT_NUM = ["start_offset_s", "scored_s", "baseline_hr", "baseline_rmssd", "departure_hr", "departure_hrr_pct", "hr_1min",
             "hr_3min", "hrr60", "frac_1min", "frac_3min", "drop_1_3", "recovery_ibi_valid_ratio", "recovery_ibi_range_ratio",
             "recovery_rmssd", "rmssd_ratio", "half_recovery_s", "half_recovery_over_s", "rest_end_hr", "spo2",
             "score_acc_sd_median", "rest_acc_sd_median", "rest_active_ratio", "mahal_d2"]
EVENT_TXT = ["slot", "baseline_source", "departure_source", "hold_reason", "verdict", "alerted", "test_set", "notes",
             "triggers", "if_caution", "date"]


def events_json(ev: pd.DataFrame) -> list[dict]:
    out = []
    for r in ev.to_dict("records"):
        d = {"rest_no": int(r["rest_no"]), "rest_time": ms(r["rest_time"]), "recovery_start": ms(r.get("recovery_start")),
             "partial": bool(r["partial"]) if not pd.isna(r["partial"]) else False,
             "after_work": is_true(r.get("after_work", False)),
             "judgeable": bool(r["judgeable"]) if not pd.isna(r["judgeable"]) else False,
             "learning_count": None if pd.isna(r.get("learning_count", np.nan)) else int(r["learning_count"])}
        d.update({k: num(r.get(k)) for k in EVENT_NUM})
        d.update({k: txt(r.get(k)) for k in EVENT_TXT})
        if "shift" in r:   # 근무 단위 알림 제외 기준값에만 있음
            d["shift"] = txt(r["shift"])
        out.append(d)
    return out


MIN_NUM = ["hr_mean", "hr_rest", "hr_max", "hrr_pct", "rmssd", "ibi_valid_ratio", "acc_sd", "acc_log", "temp_mean"]
MIN_INT = ["hr_n", "ibi_n", "acc_bins", "grade", "temp_n", "measured_s"]


def minutes_json(w: pd.DataFrame) -> list[dict]:
    out = []
    for r in w.to_dict("records"):
        d = {"minute": ms(r["minute"]), "segment": r["segment"], "slot": r["slot"], "feature_set": r["feature_set"],
             "label": r["label"], "reason": r["reason"]}
        d.update({k: num(r[k]) for k in MIN_NUM})
        d.update({k: int(r[k]) for k in MIN_INT})
        out.append(d)
    return out


def info_json(info: dict) -> dict:
    return {"shift_start": ms(info["shift_start"]), "lunch_start": ms(info["lunch_start"]), "rests": int(info["rests"]),
            "baseline_hr": num(info["baseline_hr"]), "baseline_rmssd": num(info["baseline_rmssd"]),
            "counts": {k[2:]: int(v) for k, v in info.items() if k.startswith("n_")},
            "if_caution_dropped": txt(info.get("if_caution_dropped"))}


def baseline_json(bl) -> dict | None:
    if bl is None:
        return None
    d = bl.to_dict()
    d["if_minutes"] = {str(k): v for k, v in d.get("if_minutes", {}).items()}
    d["if_hr_median"] = {str(k): v for k, v in d.get("if_hr_median", {}).items()}
    d["if_hr_max"] = {str(k): v for k, v in d.get("if_hr_max", {}).items()}
    return d


# ------------------------------------------------------------------ 표 층: 휴식 요약 이력

def synth_history(rng: np.random.RandomState, days: list[str]) -> pd.DataFrame:
    """근무일마다 휴식 4번(AM, AM, POST_LUNCH, PM). 지표 = 칸 값 + 부하 기울기 + 잡음. 일부는 학습에서 빠지는 휴식."""
    slot_base = {AM: (0.62, 0.70, 0.90), POST_LUNCH: (0.55, 0.60, 0.84), PM: (0.58, 0.63, 0.86)}
    rows = []
    for di, d in enumerate(days):
        for k, slot in enumerate([AM, AM, POST_LUNCH, PM]):
            load = float(rng.uniform(32, 85))
            f1, rr, f3 = slot_base[slot]
            f1 += 0.002 * (load - 60) + rng.normal(0, 0.04)
            rr += -0.003 * (load - 60) + rng.normal(0, 0.06)
            f3 += 0.001 * (load - 60) + rng.normal(0, 0.03)
            t = pd.Timestamp(f"{d} {['09:50', '11:50', '14:50', '16:50'][k]}")
            row = {"date": d, "rest_no": k + 1, "slot": slot, "rest_time": t, "recovery_start": t + pd.Timedelta(seconds=20),
                   "scored_s": 310.0, "partial": False, "baseline_source": "근무 시작", "baseline_hr": 68 + rng.normal(0, 2),
                   "departure_hrr_pct": load, "frac_1min": f1, "rmssd_ratio": rr, "frac_3min": f3,
                   "hrr60": 30 + 0.3 * (load - 60) + rng.normal(0, 4), "drop_1_3": 12 + rng.normal(0, 3),
                   "half_recovery_s": 45 + rng.normal(0, 8), "rest_end_hr": 76 + (4 if slot != AM else 0) + rng.normal(0, 2),
                   "hold_reason": "", "verdict": "학습 중", "alerted": "없음", "test_set": "", "judgeable": True,
                   "notes": "", "if_caution": ""}
            rows.append(row)
    h = pd.DataFrame(rows)
    # 학습에서 빠지는 휴식들
    h.loc[3, ["judgeable", "verdict", "hold_reason", "alerted"]] = [False, "보류", "접촉", "없음"]
    h.loc[10, ["verdict", "alerted"]] = ["후보", "알림"]
    h.loc[17, "baseline_source"] = "대체"
    h.loc[22, "alerted"] = "취소"
    h["after_work"] = False
    h.loc[26, "after_work"] = True   # 작업 뒤 휴식: 학습에서 빠짐
    h.loc[30, "frac_3min"] = np.nan
    h.loc[41, "rmssd_ratio"] = np.nan
    for c in ["start_offset_s", "baseline_rmssd", "departure_hr", "hr_1min", "hr_3min", "recovery_ibi_valid_ratio",
              "recovery_ibi_range_ratio", "recovery_rmssd", "half_recovery_over_s", "spo2", "score_acc_sd_median",
              "rest_acc_sd_median", "rest_active_ratio", "learning_count"]:
        h[c] = np.nan
    return h


def judge_days(bl, rng: np.random.RandomState) -> list[dict]:
    """학습 뒤 근무일 6개를 개인 기준선으로 판정: 평소 / 회복 규칙·마할라노비스 / 추세 + IF 주의 넘기기 / 추세 첫 비율 0 / 과부하 날 / 시험 세트 섞인 평일."""
    out = []
    plans = {
        "2026-12-01": [(AM, 0.62, 0.70, 0.90, 60), (AM, 0.45, 0.70, 0.88, 55), (POST_LUNCH, 0.55, 0.60, 0.84, 62), (PM, 0.58, 0.63, 0.86, 58)],
        "2026-12-02": [(AM, 0.40, 0.42, 0.70, 66), (AM, 0.70, 0.75, 0.95, 70), (POST_LUNCH, 0.30, 0.65, 0.60, 61), (PM, 0.60, 0.60, 0.88, 50)],
        "2026-12-03": [(AM, 0.66, 0.72, 0.92, 60), (AM, 0.60, 0.66, 0.88, 60), (POST_LUNCH, 0.48, 0.52, 0.80, 60), (PM, 0.47, 0.50, 0.79, 60)],
        # 첫 휴식 1분 회복 분율 0 (1분 심박 = 출발 심박) → 추세 비율 첫 값 0 → 변화 −inf ("−inf%" 메모, PR #126 리뷰 1번)
        "2026-12-04": [(AM, 0.0, 0.70, 0.90, 60), (AM, -0.05, 0.70, 0.88, 60), (POST_LUNCH, -0.10, 0.62, 0.84, 60), (PM, 0.55, 0.60, 0.86, 60)],
        # 과부하 날: 12-03 과 같은 값, 둘째·셋째 휴식이 작업 뒤 → 작업 뒤 휴식 2번이라 추세 순서에 넣음 (11-23 팀 회의)
        "2026-12-05": [(AM, 0.66, 0.72, 0.92, 60), (AM, 0.60, 0.66, 0.88, 60), (POST_LUNCH, 0.48, 0.52, 0.80, 60), (PM, 0.47, 0.50, 0.79, 60)],
        # 평일: 같은 값, 둘째 휴식만 작업 뒤, 셋째는 작업 뒤이면서 시험 세트 → 과부하 날 아님 (PR #134 리뷰 2번)
        "2026-12-06": [(AM, 0.66, 0.72, 0.92, 60), (AM, 0.60, 0.66, 0.88, 60), (POST_LUNCH, 0.48, 0.52, 0.80, 60), (PM, 0.47, 0.50, 0.79, 60)],
    }
    cautions = {"2026-12-01": ["10:30"], "2026-12-02": ["11:00", "15:30"], "2026-12-03": ["09:10", "13:00"], "2026-12-04": [], "2026-12-05": [], "2026-12-06": []}
    for d, plan in plans.items():
        rows = []
        for k, (slot, f1, rr, f3, load) in enumerate(plan):
            t = pd.Timestamp(f"{d} {['09:50', '11:50', '14:50', '16:50'][k]}")
            rows.append({"rest_no": k + 1, "slot": slot, "rest_time": t, "recovery_start": t + pd.Timedelta(seconds=15),
                         "scored_s": 310.0, "partial": False, "baseline_source": "근무 시작", "baseline_hr": 69.0,
                         "departure_hrr_pct": float(load), "frac_1min": f1, "rmssd_ratio": rr, "frac_3min": f3,
                         "hrr60": 30.0, "drop_1_3": 12.0, "half_recovery_s": 45.0, "rest_end_hr": 77.0, "hold_reason": "",
                         "verdict": "", "alerted": "", "test_set": "", "judgeable": True, "notes": "기준값 없음 (정상/후보 판정 안 함)",
                         "date": d, "learning_count": 20, "after_work": False})
        ev = pd.DataFrame(rows)
        if d == "2026-12-02":   # 둘째 휴식(11:00 IF 주의를 받는 휴식)은 작업 뒤 휴식 → 주의를 다음 휴식으로 넘기고 추세에 안 넣음
            ev.loc[1, "after_work"] = True
        if d == "2026-12-05":
            ev.loc[[1, 2], "after_work"] = True
        if d == "2026-12-06":
            ev.loc[[1, 2], "after_work"] = True
            ev.loc[2, "test_set"] = "L2"
        if d == "2026-12-03":   # 첫 휴식은 판정 못 함 → 주의를 다음 휴식으로 넘김
            ev.loc[0, ["judgeable", "verdict", "hold_reason", "alerted"]] = [False, "보류", "박동 불규칙", "없음"]
        for c in EVENT_NUM:
            if c not in ev:
                ev[c] = np.nan
        cs = [pd.Timestamp(f"{d} {c}") for c in cautions[d]]
        lunch = pd.Timestamp(f"{d} 13:00")
        marked = mark_next_rest(ev, cs, lunch)
        _, dropped = place_cautions(ev, cs, lunch)
        judged = judge_personal(marked, bl, RecoverySettings(), BaselineSettings())
        out.append({"date": d, "lunch_at": ms(lunch), "cautions": [ms(c) for c in cs],
                    "dropped": [[ms(c), why] for c, why in dropped], "input": events_json(ev), "output": events_json(judged)})
    return out


# ------------------------------------------------------------------ IF 층: 1분 요약

def synth_minutes(rng: np.random.RandomState, days: list[str]) -> pd.DataFrame:
    rows = []
    hr_by_grade = {0: 84, 1: 94, 2: 112}
    acc_by_grade = {0: 25, 1: 150, 2: 420}
    for d in days:
        t0 = pd.Timestamp(f"{d} 09:00")
        base = 68 + rng.normal(0, 1.5)
        for i in range(240):
            g = int(rng.choice([0, 1, 2], p=[0.45, 0.35, 0.20]))
            seg = REST_LATE if i % 30 >= 26 else WORK
            slot = AM if i < 120 else (POST_LUNCH if i < 170 else PM)
            hr = hr_by_grade[g] + rng.normal(0, 4) + (6 if slot == POST_LUNCH else 0)
            rows.append({"date": d, "minute": t0 + pd.Timedelta(minutes=i), "segment": seg, "slot": slot, "grade": g,
                         "hr_mean": hr, "acc_log": float(np.log1p(acc_by_grade[g] * np.exp(rng.normal(0, 0.25)))),
                         "usable": i % 17 != 0, "day_baseline_hr": base, "day_baseline_fallback": d == days[3],
                         "test_set_minute": False})
    return pd.DataFrame(rows)


def test_day_minutes(rng: np.random.RandomState) -> pd.DataFrame:
    d = "2026-12-01"
    t0 = pd.Timestamp(f"{d} 09:00")
    rows = []
    for i in range(180):
        g = [0, 0, 1, 1, 2][i % 5]
        hr = {0: 84, 1: 94, 2: 112}[g] + rng.normal(0, 4)
        if 40 <= i < 52 or 120 <= i < 126:
            hr += 30   # 움직임에 비해 심박이 높음
        rows.append({"date": d, "minute": t0 + pd.Timedelta(minutes=i), "segment": WORK if i % 30 < 26 else REST_LATE,
                     "slot": AM if i < 120 else POST_LUNCH, "grade": g, "hr_mean": hr,
                     "acc_log": float(np.log1p({0: 25, 1: 150, 2: 420}[g] * np.exp(rng.normal(0, 0.25)))),
                     "usable": i % 23 != 0, "day_baseline_hr": 68.5, "day_baseline_fallback": False, "test_set_minute": False})
    return pd.DataFrame(rows)


def if_minutes_json(m: pd.DataFrame) -> list[dict]:
    return [{"date": r["date"], "minute": ms(r["minute"]), "segment": r["segment"], "slot": r["slot"], "grade": int(r["grade"]),
             "hr_mean": float(r["hr_mean"]), "acc_log": float(r["acc_log"]), "usable": bool(r["usable"]),
             "day_baseline_hr": float(r["day_baseline_hr"]), "day_baseline_fallback": bool(r["day_baseline_fallback"]),
             **({"shift": str(r["shift"])} if "shift" in r else {})}
            for r in m.to_dict("records")]


def export_forest(model) -> dict:
    trees = []
    for est, feats in zip(model.estimators_, model.estimators_features_):
        t = est.tree_
        feat = [int(feats[f]) if f >= 0 else int(f) for f in t.feature]   # 트리 특징 번호 → 원래 특징 번호
        trees.append({"left": t.children_left.tolist(), "right": t.children_right.tolist(), "feature": feat,
                      "threshold": t.threshold.tolist(), "n_node_samples": t.n_node_samples.tolist()})
    return {"max_samples": int(model.max_samples_), "offset": float(model.offset_), "trees": trees}


# ------------------------------------------------------------------ 하루 흐름 (Kotlin AnomalyDay 와 같은 순서)

VERDICT_NAMES = ["정상", "후보", "보류", "부하 미달", "휴식 미확인", "학습 중"]


def gzip_to(src: Path, dst: Path) -> None:
    """머리에 시각·파일 이름을 넣지 않아 같은 CSV 면 같은 바이트가 나온다 (다시 만들어도 git 에 바뀜이 생기지 않게)."""
    with open(src, "rb") as a, open(dst, "wb") as raw, gzip.GzipFile(filename="", mode="wb", fileobj=raw, compresslevel=9,
                                                                       mtime=0) as b:
        shutil.copyfileobj(a, b)


def monitor_json(mon: pd.DataFrame) -> list[dict]:
    return [{"kind": r["kind"], "rule": r["rule"], "start": ms(r["start"]), "fired_at": ms(r["fired_at"]), "end": ms(r["end"]),
             "segment": r["segment"], "threshold": num(r["threshold"]), "hr_peak": num(r["hr_peak"]),
             "measured_s": num(r["measured_s"]), "wall_s": num(r["wall_s"]), "acc_sd": num(r["acc_sd"])}
            for r in mon.to_dict("records")]


def poor_json(poor: pd.DataFrame) -> list[dict]:
    return [{"at": ms(r["at"]), "action": r["action"], "rest_no": None if pd.isna(r["rest_no"]) else int(r["rest_no"]),
             "streak": int(r["streak"]), "why": r["why"]} for r in poor.to_dict("records")]


def intervals_json(ivs) -> list[dict]:
    return [{"start": ms(iv.start), "end": ms(iv.end), "segment": iv.segment, "slot": iv.slot, "rest_at": ms(iv.rest_at)}
            for iv in ivs]


def schedule_day(cfg, rows_all: pd.DataFrame, day: str, start_hm: str, end_hm: str, work: int, rest: int, by: int | None,
                 learned_before: int, infos: list[dict], bl) -> tuple[dict, dict]:
    """시간표 하루: recovery_events.py --shift-start 와 같은 순서 (Kotlin AnomalyDay.run). 점심 경계는 그날 점심 시작
    (근무가 점심 전에 끝나면 없음. recovery_events.py 는 이때 라벨 방식의 12:00 을 쓰지만 폰에는 라벨 경계가 없다)."""
    st = RecoverySettings()
    bst = BaselineSettings(min_rests=max(st.learning_rests, 1))
    start, end = pd.Timestamp(f"{day} {start_hm}"), pd.Timestamp(f"{day} {end_hm}")
    ivs = day_schedule(start, work, rest, end)
    rows = rows_all[rows_all["t"] < end]
    sig = day_signals(rows, cfg.ibi)
    fallback = start_baseline_fallback(infos, bst)
    ev = recovery_events(rows, rests_from_schedule(ivs), ivs, cfg.ibi, cfg.windows, birth_year=by, settings=st, signals=sig,
                         accel_cfg=cfg.accel, fallback_baseline=fallback)
    w = window_features(rows, cfg.ibi, cfg.accel, intervals=ivs, birth_year=by, origin=start)
    mon = monitor_events(rows, cfg.ibi, cfg.accel, birth_year=by, minutes=w, intervals=ivs, signals=sig)
    raw_ev = ev.copy()
    ev, learned = apply_learning(ev, learned_before, st, skip_day=len(mon) > 0)
    info = workday_info(ivs, rows, ev, cfg.ibi, st, signals=sig, windows=cfg.windows)
    day_hr, sub = info["baseline_hr"], False
    if pd.isna(day_hr) and fallback is not None:
        day_hr, sub = fallback[0], bool(pd.notna(fallback[0]))
    w = w.assign(date=day, day_baseline_hr=day_hr, day_baseline_fallback=sub, test_set_minute=False)
    cautions = if_cautions(w, bl, bst) if (bl is not None and len(w)) else []
    lunch = info["lunch_start"] if pd.notna(info["lunch_start"]) else None
    _, dropped = place_cautions(ev, cautions, lunch)
    info["if_caution_dropped"] = format_dropped(dropped)
    ev = judge_personal(mark_next_rest(ev, cautions, lunch), bl, st, bst)
    poor = measurement_poor(ev, sig.beats, rows["t"].max() if len(rows) else None)
    info.update({f"n_{v}": int((ev["verdict"] == v).sum()) if len(ev) else 0 for v in VERDICT_NAMES})
    d = {"mode": "schedule", "date": day, "shift_start": ms(start), "shift_end": ms(end), "work_min": work, "rest_min": rest,
         "birth_year": by, "learned_before": learned_before, "learned_after": learned,
         "fallback": None if fallback is None else [num(fallback[0]), num(fallback[1])], "intervals": intervals_json(ivs),
         "n_rows": len(rows), "n_beats": len(sig.beats), "n_valid_beats": int(sig.beats["valid"].sum()) if len(sig.beats) else 0,
         "cautions": [ms(c) for c in cautions], "minutes": minutes_json(w), "events_raw": events_json(raw_ev),
         "events": events_json(ev), "monitor": monitor_json(mon), "poor": poor_json(poor), "info": info_json(info)}
    return d, {"raw_ev": raw_ev, "ev": ev, "w": w, "mon": mon, "poor": poor, "info": info}


def print_day(name: str, res: dict) -> None:
    ev, mon, poor = res["ev"], res["mon"], res["poor"]
    print(f"{name}: 1분 {len(res['w'])} · 휴식 {len(ev)} {ev['verdict'].tolist() if len(ev) else []} · 상시 감시 "
          f"{mon[['kind', 'rule']].values.tolist() if len(mon) else []} · 측정 불량 {poor['action'].tolist() if len(poor) else []}")


def chain_specs() -> list[DaySpec]:
    """여러 근무일을 이어 학습 기간 → 개인 기준선 학습(IF 포함) → 판정까지 가는 가상 근무일 4개 (09:00–13:10, 30분/10분).
    실측 수집은 사람마다 판정 가능한 휴식이 2~4개라 학습 기간(12번)이 끝나지 않아 이 흐름을 실측으로 볼 수 없다."""
    def rests(peaks, taus, jits, offs):
        return [RestSpec(off=o, peak=p, tau=t, jitter=j) for p, t, j, o in zip(peaks, taus, jits, offs)]
    return [
        DaySpec("2026-11-25", end="13:10", base_jitter=16,
                rests=rests([130, 136, 128, 140, 133, 131], [50, 58, 46, 62, 54, 49], [14, 17, 12, 16, 15, 13], [-20, -10, -30, 0, -15, -25])),
        DaySpec("2026-11-26", end="13:10", base_jitter=15,
                rests=rests([134, 129, 138, 131, 127, 136], [55, 48, 60, 52, 47, 57], [16, 13, 15, 12, 17, 14], [-15, -25, -5, -20, -30, -10])),
        # IF: 10:38 부터 6분 동안 움직임은 그대로 심박만 +28 → 다음 휴식(10:50) 기준 10%. 다섯째 휴식은 회복이 아주 느림
        DaySpec("2026-11-27", end="13:10", base_jitter=15, boost=[("10:38:00", 360, 28.0)],
                rests=rests([132, 135, 133, 130, 134, 131], [52, 56, 80, 50, 140, 53], [15, 14, 13, 16, 9, 15], [-20, -20, -20, -20, -20, -20])),
        # 회복이 휴식마다 느려짐(추세) + 맥박 신호 소실(상시 감시 알림 난 날 → 학습 셈에서 빠짐)
        DaySpec("2026-11-28", end="13:10", base_jitter=15, pulse_loss=[("11:40:00", 110)],
                rests=rests([133, 133, 133, 133, 133, 133], [50, 58, 72, 92, 118, 145], [15, 14, 13, 12, 11, 10], [-20, -20, -20, -20, -20, -20])),
    ]


def chain_days(cfg, tmp: Path, specs: list[DaySpec] | None = None, out: Path = OUT, by: int = BIRTH_YEAR,
               name: str = "chain_day{k}", export_models: bool = False) -> list[dict]:
    """recovery_events.py 의 작업자별 흐름 (Kotlin WorkerAnalyzer): 날마다 분석 → 근무 종료 뒤 학습 기간이 찼으면 기준선 학습."""
    st = RecoverySettings()
    bst = BaselineSettings(min_rests=max(st.learning_rests, 1))
    learned, bl = 0, None
    history, minutes, work_days, infos, alert = [], [], [], [], set()
    days_out = []
    for k, spec in enumerate(specs or chain_specs(), 1):
        stem = name.format(k=k)
        path, _ = make_shift_csv(tmp / f"{stem}.csv", spec)
        gzip_to(path, out / f"{stem}.csv.gz")
        d, res = schedule_day(cfg, load_csv(path).rows, spec.day, spec.start, spec.end, spec.work, spec.rest, by,
                              learned, infos, bl)
        learned = d["learned_after"]
        if len(res["mon"]):
            alert.add(spec.day)
        infos.append(res["info"])
        if len(res["ev"]):
            history.append(res["ev"].assign(date=spec.day))
        work_days.append(spec.day)
        minutes = keep_window_minutes(minutes + [res["w"]], work_days, bst)
        if learned >= st.learning_rests and history:
            new = learn_baseline(pd.concat(history, ignore_index=True), work_days,
                                 minutes=pd.concat(minutes, ignore_index=True) if minutes else None,
                                 alert_days=sorted(alert), settings=bst)
            if new is not None:
                bl = new
        d.update(file=f"{stem}.csv.gz", alert_days=sorted(alert), baseline_after=baseline_json(bl))
        if export_models:   # Kotlin 이 같은 sklearn 숲으로 이어 가게 (IF 는 난수가 달라 트리를 그대로 넘겨야 결과가 같다)
            d["models_after"] = {str(g): export_forest(m) for g, m in bl.models.items()} if bl is not None else {}
        days_out.append(d)
        print_day(f"이어 붙인 날 {k} {spec.day} ({spec.start}–{spec.end}, {spec.work}/{spec.rest})", res)
        if bl is not None:
            print(f"  기준선: 휴식 {bl.n_rests} · Σ {bl.mahal_n} · IF 분 {bl.if_minutes} · 판정 {res['ev'][['verdict', 'triggers', 'if_caution']].values.tolist()}")
    return days_out


# ------------------------------------------------------------------ 무작위 근무일 (git 에서 빠지는 reports/ 에만 씀)

SCHEDULES = [(50, 10), (100, 20), (60, 10), (80, 15), (110, 30), (30, 10)]   # 관리자 입력 범위 안 (n 30~110, m 10~30)


def _hms(t: pd.Timestamp) -> str:
    return t.strftime("%H:%M:%S")


def random_specs(seed: int, n_days: int = 10) -> tuple[list[DaySpec], int]:
    """8시간 근무(점심 1시간 포함 9시간) n_days 일을 무작위로 만든다. 실측이 적어 우연히 맞은 것인지 보려는 것이라
    휴식 회복 모양·품질·늦은 출발·걷지 않음·화장실, 작업 강도, 시간표, 상시 감시 사건(최소 안전선·맥박 소실·미착용)을
    날마다 섞는다. 같은 시드면 같은 날들이 나온다."""
    rng = np.random.RandomState(seed)
    by = int(rng.randint(1968, 2003))
    days = [str(d.date()) for d in pd.bdate_range("2026-12-01", periods=n_days)]
    specs = []
    for day in days:
        start = pd.Timestamp(f"{day} {rng.choice(['08:00', '08:30', '09:00'])}")
        end = start + pd.Timedelta(hours=9)
        work, rest = SCHEDULES[rng.choice(len(SCHEDULES), p=[0.35, 0.25, 0.15, 0.1, 0.1, 0.05])]
        n_rest = len(rest_times(day_schedule(start, work, rest, end)))
        rests = []
        for _ in range(n_rest):
            slow = rng.rand() < 0.1
            rests.append(RestSpec(
                off=int(rng.choice([rng.randint(-60, 31), 150])) if rng.rand() < 0.08 else int(rng.randint(-60, 31)),
                peak=float(np.clip(rng.normal(132, 7), 105, 158)),
                tau=float(rng.uniform(110, 170) if slow else np.clip(rng.lognormal(np.log(55), 0.2), 30, 95)),
                quality=str(rng.choice(["ok", "poor", "irregular"], p=[0.84, 0.09, 0.07])),
                walk=bool(rng.rand() > 0.05), toilet=bool(rng.rand() < 0.08),
                jitter=float(rng.uniform(7, 20))))
        pattern = [int(x) for x in rng.choice([0, 1, 2], size=int(rng.randint(6, 11)), p=[0.3, 0.4, 0.3])]
        work_hr = {0: float(rng.uniform(80, 88)), 1: float(rng.uniform(90, 99)), 2: float(rng.uniform(104, 120))}

        def at(lo_min: int = 20, hi_min: int = 20) -> str:
            span = int((end - start).total_seconds()) - (lo_min + hi_min) * 60
            return _hms(start + pd.Timedelta(minutes=lo_min) + pd.Timedelta(seconds=int(rng.randint(0, span))))

        high = [(at(), int(rng.randint(70, 700)))] if rng.rand() < 0.12 else []
        loss = [(at(), int(rng.randint(40, 160)))] if rng.rand() < 0.12 else []
        off = [(at(), int(rng.randint(60, 400)))] if rng.rand() < 0.12 else []
        boost = [(at(), int(rng.randint(240, 720)), float(rng.uniform(12, 32)))] if rng.rand() < 0.35 else []
        specs.append(DaySpec(day, start=start.strftime("%H:%M"), end=end.strftime("%H:%M"), work=int(work), rest=int(rest),
                             rests=rests, high_hr=high, pulse_loss=loss, off_wrist=off, boost=boost,
                             base_jitter=float(rng.uniform(11, 19)), work_pattern=pattern, work_hr=work_hr,
                             hr_shift=float(rng.normal(0, 3))))
    return specs, by


def random_main(seeds: list[int], n_days: int, out: Path) -> int:
    cfg = load_config(ROOT / "config.yaml")
    total: dict[str, int] = {}
    for seed in seeds:
        specs, by = random_specs(seed, n_days)
        folder = out / f"random_s{seed}"
        folder.mkdir(parents=True, exist_ok=True)
        print(f"=== 시드 {seed}: {n_days}일, 생년 {by}")
        with tempfile.TemporaryDirectory() as tmp:
            chain = chain_days(cfg, Path(tmp), specs, folder, by, name="day{k:02d}", export_models=True)
        verdicts: dict[str, int] = {}
        for d in chain:
            for e in d["events"]:
                v = e.get("verdict") or "(비움)"
                verdicts[v] = verdicts.get(v, 0) + 1
                total[v] = total.get(v, 0) + 1
        (folder / "random_fixture.json").write_text(json.dumps(
            {"note": "무작위 합성 근무일 (실측 아님). kotlin_fixture.py --random", "seed": seed, "birth_year": by,
             "chain": chain}, ensure_ascii=False, allow_nan=False), encoding="utf-8")
        print(f"  판정 {verdicts} · 알림 난 날 {chain[-1]['alert_days']}")
    print(f"전체 판정 {total}")
    return 0


# ------------------------------------------------------------------ 실측 CSV (git 에서 빠지는 reports/ 에만 씀)

# 옛 이름 `galaxy_watch_full_<날짜>_<워치>_<HHmm>-<HHmm>.csv`와 2026-11-26부터의 `HALO_<계정>_<날짜>_<HHmm>-<HHmm>.csv`.
FILE_RE = re.compile(r"galaxy_watch_full_(?P<date>\d{4}-\d{2}-\d{2})_(?P<who>.+?)_(?P<a>\d{4})-(?P<b>\d{4})(?P<suffix>.*)\.csv$")
HALO_FILE_RE = re.compile(r"HALO_(?P<who>[^_]+)_(?P<date>\d{4}-\d{2}-\d{2})_(?P<a>\d{4})-(?P<b>\d{4})(?P<suffix>.*)\.csv$")
FILE_GLOBS = ("galaxy_watch_full_*.csv", "HALO_*.csv")


def match_real_name(name: str) -> re.Match | None:
    """옛 이름·새 이름 중 맞는 쪽. 둘 다 `date`·`who`·`a`·`b`·`suffix` 칸이 있다."""
    return FILE_RE.match(name) or HALO_FILE_RE.match(name)


def pick_real_files(folder: Path) -> list[Path]:
    """워치(또는 계정)·날짜마다 파일 하나: 0시부터 받은 파일 중 가장 늦게 끝난 것 (같은 날을 여러 번 내보낸 파일은 앞 구간이 겹침)."""
    best: dict[tuple[str, str], tuple] = {}
    for f in sorted({f for g in FILE_GLOBS for f in folder.glob(g)}):
        m = match_real_name(f.name)
        if not m:
            continue
        date, watch, a, b, suffix = m.group("date", "who", "a", "b", "suffix")
        key = (a == "0000", b, suffix == "")
        if (date, watch) not in best or key > best[(date, watch)][0]:
            best[(date, watch)] = (key, f)
    return [v[1] for _, v in sorted(best.items())]


def label_day(cfg, rows: pd.DataFrame, date: str, by: int) -> tuple[dict, dict]:
    """라벨 방식 하루 (수집 데이터): 구간·휴식은 라벨로 정하고(Kotlin 에는 이 결과를 넘김) 나머지는 제품과 같은 함수."""
    st = RecoverySettings()
    bst = BaselineSettings(min_rests=max(st.learning_rests, 1))
    ivs, _ = segments_from_labels(rows, cfg.labels, cfg.windows, cfg.quality.get("label_break_s", 60), [])
    rests = rests_from_labels(ivs, st)
    sig = day_signals(rows, cfg.ibi)
    raw = recovery_events(rows, rests, ivs, cfg.ibi, cfg.windows, birth_year=by, settings=st, signals=sig, accel_cfg=cfg.accel)
    w = window_features(rows, cfg.ibi, cfg.accel, intervals=ivs, birth_year=by)
    mon = monitor_events(rows, cfg.ibi, cfg.accel, birth_year=by, minutes=w, intervals=ivs, signals=sig)
    ev, learned = apply_learning(raw, 0, st, skip_day=len(mon) > 0)
    lunch = pd.Timestamp(f"{date} {st.label_lunch_at}")
    ev = judge_personal(mark_next_rest(ev, [], lunch), None, st, bst)
    poor = measurement_poor(ev, sig.beats, rows["t"].max() if len(rows) else None)
    d = {"mode": "label", "date": date, "birth_year": by, "lunch_at": ms(lunch), "learned_after": learned,
         "intervals": intervals_json(ivs),
         "rests": [{"t": ms(r.t), "lo": ms(r.lo), "hi": ms(r.hi), "end": ms(r.end), "slot": r.slot, "search_hi": ms(r.search_hi),
                    "refind_lo": ms(r.refind_lo)}
                   for r in rests],
         "n_rows": len(rows), "n_beats": len(sig.beats), "n_valid_beats": int(sig.beats["valid"].sum()) if len(sig.beats) else 0,
         "minutes": minutes_json(w), "events_raw": events_json(raw), "events": events_json(ev), "monitor": monitor_json(mon),
         "poor": poor_json(poor)}
    return d, {"ev": ev, "w": w, "mon": mon, "poor": poor}


def real_main(folder: Path, out: Path, by: int) -> int:
    cfg = load_config(ROOT / "config.yaml")
    files = pick_real_files(folder)
    if not files:
        print(f"{folder}: galaxy_watch_full_*.csv 또는 HALO_*.csv 없음")
        return 1
    days = []
    for f in files:
        rec = load_csv(f)
        date = match_real_name(f.name).group("date")   # pick_real_files 가 맞는 이름만 돌려준다
        rows = rec.rows[rec.rows["t"].dt.date == pd.Timestamp(date).date()].reset_index(drop=True)
        entry, res = label_day(cfg, rows, date, by)
        entry["file"] = str(f.resolve())
        days.append(entry)
        print_day(f"{f.name} (라벨)", res)
        if "measure 105s" in rec.meta.get("measure_times", ""):   # 주말 105/15 시범: 제품 시간표를 씌운다
            d, res2 = schedule_day(cfg, rows, date, "09:00", "18:00", 50, 10, by, 0, [], None)
            d["file"] = str(f.resolve())
            days.append(d)
            print_day(f"{f.name} (시간표 09:00–18:00)", res2)
    out.mkdir(parents=True, exist_ok=True)
    path = out / "real_fixture.json"
    path.write_text(json.dumps({"note": "실측 생체 데이터에서 나온 값 — 저장소에 올리지 않음", "birth_year": by, "days": days},
                               ensure_ascii=False, allow_nan=False), encoding="utf-8")
    print(f"실측 기준값: {path} ({path.stat().st_size / 1024 / 1024:.1f}MB, 파일 {len(files)}개 · 하루 {len(days)}개)")
    return 0


# ------------------------------------------------------------------

def main() -> int:
    ap = argparse.ArgumentParser(description="Kotlin 분석기 비교용 기준값")
    ap.add_argument("--real", help="실측 CSV 폴더 (예: ../bio_data). 주면 실측 기준값만 reports/kotlin_parity/ 에 만든다")
    ap.add_argument("--birth-year", type=int, default=2000, help="실측 비교에 쓸 생년 (기본 2000, 비교용 임시값)")
    ap.add_argument("--random", type=int, nargs="+", metavar="SEED",
                    help="무작위 합성 근무일 시드 (여러 개 가능). reports/kotlin_parity/random_s<시드>/ 에 만든다")
    ap.add_argument("--days", type=int, default=10, help="--random 근무일 수 (기본 10)")
    args = ap.parse_args()
    if args.random:
        return random_main(args.random, args.days, ROOT / "reports" / "kotlin_parity")
    if args.real:
        return real_main(Path(args.real), ROOT / "reports" / "kotlin_parity", args.birth_year)
    cfg = load_config(ROOT / "config.yaml")
    OUT.mkdir(parents=True, exist_ok=True)
    fx: dict = {"birth_year": BIRTH_YEAR, "note": "합성 데이터 (실측 생체 데이터 아님). Analysis/kotlin_fixture.py 로 만듦"}

    # ---------- 함수 층
    fx["mahal_threshold"] = [{"n": n, "value": num(mahal_threshold(n, 3, 0.99))} for n in (3, 4, 5, 8, 12, 30, 50, 200)]
    rng = np.random.RandomState(3)
    X = np.column_stack([np.repeat([[1, 0, 0], [0, 1, 0], [0, 0, 1]], 6, axis=0), rng.normal(0, 12, 18)])
    y = X @ np.array([0.6, 0.5, 0.55, 0.004]) + rng.normal(0, 0.02, 18)
    fx["lstsq"] = {"x": X.tolist(), "y": y.tolist(), "coef": np.linalg.lstsq(X, y, rcond=None)[0].tolist()}

    # ---------- 표 층: 개인 기준선 학습·판정
    rng = np.random.RandomState(7)
    days = [str(d.date()) for d in pd.bdate_range("2026-11-02", periods=21)]
    hist = synth_history(rng, days)
    alert_days = [days[5]]
    bst = BaselineSettings(min_rests=12)
    bl = learn_baseline(hist, days, alert_days=alert_days, settings=bst)
    fx["history"] = {"work_days": days, "alert_days": alert_days, "events": events_json(hist),
                     "baseline": baseline_json(bl)}
    fx["judge_days"] = judge_days(bl, rng)

    # ---------- IF 층
    rng = np.random.RandomState(11)
    mdays = days[-10:]
    mins = synth_minutes(rng, mdays)
    bl_if = learn_baseline(hist, days, minutes=mins, alert_days=alert_days, settings=bst)
    td = test_day_minutes(rng)
    flags = if_flags(td, bl_if)
    fx["iforest"] = {"train": if_minutes_json(mins), "test": if_minutes_json(td),
                     "baseline": baseline_json(bl_if),
                     "models": {str(g): export_forest(m) for g, m in bl_if.models.items()},
                     "flags": [bool(x) for x in flags], "cautions": [ms(c) for c in if_cautions(td, bl_if, bst)]}

    # ---------- 근무 단위 알림 제외 (2026-11-27): 같은 날 근무가 둘이고 한 근무에만 상시 감시 알림
    # 폰 WorkerAnalyzer 는 휴식·1분 요약에 근무 표시(shift)를 붙이고 알림 난 근무만 뺀다. 날짜로 빼면 같은 날 다른 근무의
    # 정상 휴식까지 빠진다(SM-F711N 11-26). 휴식: days[8] 을 휴식 1~2(근무 #1, 알림) / 3~4(근무 #2) 로,
    # 1분 요약: mdays[2] 를 11:00 전(근무 #1, 알림) / 뒤(근무 #2) 로 나눈다. days[5] 는 하루 한 근무 알림(위 표 층과 같음)
    hs = hist.copy()
    hs["shift"] = hs["date"].astype(str)
    split = days[8]
    first = hs["date"].eq(split) & (hs["rest_no"] <= 2)
    hs.loc[first, "shift"] = f"{split}#1"
    hs.loc[hs["date"].eq(split) & ~first, "shift"] = f"{split}#2"
    msh = mins.copy()
    msh["shift"] = msh["date"].astype(str)
    mfirst = msh["date"].eq(mdays[2]) & (msh["minute"] < pd.Timestamp(f"{mdays[2]} 11:00"))
    msh.loc[mfirst, "shift"] = f"{mdays[2]}#1"
    msh.loc[msh["date"].eq(mdays[2]) & ~mfirst, "shift"] = f"{mdays[2]}#2"
    alert_shifts = [days[5], f"{split}#1", f"{mdays[2]}#1"]
    bl_s = learn_baseline(hs, days, minutes=msh, alert_shifts=alert_shifts, settings=bst)
    fx["history_shift"] = {"work_days": days, "alert_shifts": alert_shifts, "events": events_json(hs),
                           "minutes": if_minutes_json(msh), "baseline": baseline_json(bl_s)}

    # ---------- CSV 층
    specs = [
        DaySpec("2026-11-23", rests=[
            RestSpec(off=-20, peak=132, tau=50),
            RestSpec(off=-10, peak=135, quality="poor"),
            RestSpec(off=0, peak=138, quality="irregular"),
            RestSpec(off=-30, peak=130, quality="poor"),
            RestSpec(off=150, peak=128, tau=70),
            RestSpec(off=-20, peak=88, tau=40),
            RestSpec(off=-40, peak=140, tau=45, toilet=True)],
            high_hr=[("09:40:00", 150)], pulse_loss=[("11:05:00", 110)], off_wrist=[("13:10:00", 1800)]),
        DaySpec("2026-11-24", end="10:50", rests=[RestSpec(walk=False), RestSpec(off=-20, peak=134, tau=60)],
                off_wrist=[("09:00:00", 150)]),
    ]
    st = RecoverySettings()
    learned = 12   # 학습 기간은 끝난 작업자: 첫날은 기준선이 아직 없고, 둘째 날은 표 층 기준선으로 판정
    infos: list[dict] = []
    csv_days = []
    with tempfile.TemporaryDirectory() as tmp:
        for k, spec in enumerate(specs, 1):
            path, ivs = make_shift_csv(Path(tmp) / f"shift_day{k}.csv", spec)
            gzip_to(path, OUT / f"shift_day{k}.csv.gz")
            day_bl = bl if k == 2 else None   # 둘째 날은 표 층에서 학습한 개인 기준선으로 판정 (IF 없음)
            d, res = schedule_day(cfg, load_csv(path).rows, spec.day, spec.start, spec.end, spec.work, spec.rest,
                                  BIRTH_YEAR, learned, infos, day_bl)
            d.update(file=f"shift_day{k}.csv.gz", use_baseline=day_bl is not None)
            csv_days.append(d)
            if k == 1:   # 학습 기간 셈 경우들 (같은 휴식 요약에 앞까지 센 수·상시 감시 알림 난 날을 바꿔 가며)
                fx["learning"] = []
                for done, skip in ((0, False), (10, False), (11, True), (12, False)):
                    le, n_after = apply_learning(res["raw_ev"], done, st, skip_day=skip)
                    fx["learning"].append({"done_before": done, "skip_day": skip, "after": n_after, "events": events_json(le)})
            learned = d["learned_after"]
            infos.append(res["info"])
            print_day(spec.day, res)
        fx["chain"] = chain_days(cfg, Path(tmp))
    fx["csv_days"] = csv_days
    path = OUT / "analysis_fixture.json"
    path.write_text(json.dumps(fx, ensure_ascii=False, allow_nan=False), encoding="utf-8")
    print(f"기준값: {path} ({path.stat().st_size / 1024:.0f}KB)")
    print(f"개인 기준선: 휴식 {bl.n_rests}개 · 칸 {bl.slot_n} · β {bl.beta} · 끈 β {bl.beta_off} · Σ {bl.mahal_n}개 · 뺀 휴식 {bl.excluded}")
    print(f"IF: 분 수 {bl_if.if_minutes} · 표시 {int(flags.sum())}분 · 주의 {[f'{c:%H:%M}' for c in if_cautions(td, bl_if, bst)]}")
    for d in fx["judge_days"]:
        print(d["date"], [(r["verdict"], r["triggers"], r["if_caution"]) for r in d["output"]])
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

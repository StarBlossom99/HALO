"""두 모델 평가: 사람별로 하루씩 떼어 두고(leave-one-day-out) 나머지 날로 학습한다.

지표 (모두 떼어 둔 날 기준):
  outlier_rate   정상 구간 중 기준(학습 분위수)을 넘은 비율 (방향 무관)
  cand_rate      정상 구간 중 생체 이상 후보(기준 초과 + 위험 방향) 비율 = 구간 단위 오알람률
  alarms_per_h   정상 구간에 지속 조건(n/m분)을 걸었을 때 시간당 알림 수
  det_<시나리오> 이상 주입 구간 중 후보가 된 비율 (no_alert 시나리오는 '알리지 않은' 비율)
  episode_det    대표 시나리오를 연속 episode_len 분 넣었을 때 지속 조건이 그 안에서 울린 비율
"""
from __future__ import annotations

from dataclasses import dataclass, field
from pathlib import Path

import numpy as np
import pandas as pd

from resilience.config import Config, find_participant
from resilience.loader import load_csv, merge_recordings, parse_meta

from .features import WindowSettings, window_features
from .inject import SCENARIOS, inject
from .models import IForestModel, MahalanobisModel
from .rules import FEATURE_SETS, PersistenceRule, is_danger

MAIN_SCENARIO = {"STATIC": "recovery_delay", "MOVING": "overload"}
MODEL_NAMES = ("MAHA", "IF")


@dataclass
class ModelSettings:
    trim_percent: int = 5
    ridge: float = 1e-6
    q: float = 0.99
    maha_min_per_feature: int = 10
    if_trees: int = 100
    if_max_samples: int = 256
    if_min_samples: int = 50   # 초안 값. 운영 전환 기준(예: 휴게 구간 200개)은 8시간 데이터로 정함
    seed: int = 0
    persist_n: int = 3
    persist_m: int = 5
    episode_len: int = 5
    min_test: int = 10


@dataclass
class Models:
    maha: dict[tuple[str, int], MahalanobisModel] = field(default_factory=dict)
    iforest: dict[str, IForestModel] = field(default_factory=dict)


# ---------------------------------------------------------------- 데이터

def load_windows(paths: list[Path], cfg: Config, ws: WindowSettings | None = None) -> pd.DataFrame:
    """CSV 들 → 참가자·날짜별 1분 요약. 참가자를 알 수 없는 파일(config participants 에 없는 워치)은 건너뛴다."""
    by_pid: dict[str, list] = {}
    for p in sorted(paths):
        with open(p, encoding="utf-8-sig") as fh:
            meta = parse_meta(fh.readline())
        pid = find_participant(cfg, meta, p.name)
        if pid is None:
            print(f"  [건너뜀] {p.name}: config participants 에 없는 워치")
            continue
        by_pid.setdefault(pid, []).append(load_csv(p))
    out = []
    for pid, recs in by_pid.items():
        rows = merge_recordings(recs).rows
        for date, day_rows in rows.groupby(rows["t"].dt.date):
            w = window_features(day_rows.reset_index(drop=True), cfg.ibi, cfg.accel, ws)
            if len(w):
                out.append(w.assign(pid=pid, date=str(date)))
    if not out:
        return pd.DataFrame()
    return pd.concat(out, ignore_index=True)


# ---------------------------------------------------------------- 학습·판정

def _X(df: pd.DataFrame, fs: str) -> np.ndarray:
    return df[FEATURE_SETS[fs]["features"]].to_numpy(dtype=float)


def fit_models(train: pd.DataFrame, ms: ModelSettings) -> Models:
    m = Models()
    for (fs, grade), g in train.groupby(["feature_set", "grade"]):
        model = MahalanobisModel.fit(_X(g, fs), ms.trim_percent, ms.ridge, ms.q, ms.maha_min_per_feature)
        if model is not None:
            m.maha[(fs, int(grade))] = model
    for fs, g in train.groupby("feature_set"):
        model = IForestModel.fit(_X(g, fs), ms.if_trees, ms.if_max_samples, ms.seed, ms.q, ms.if_min_samples)
        if model is not None:
            m.iforest[fs] = model
    return m


def judge(models: Models, df: pd.DataFrame) -> pd.DataFrame:
    """구간마다 두 모델의 판정. <모델>_has 가 거짓이면 그 등급·세트에 모델이 없음(13-A 로 판정할 구간)."""
    out = df.copy()
    for name in MODEL_NAMES:
        out[f"{name}_has"] = False
        out[f"{name}_score"] = np.nan
        out[f"{name}_outlier"] = False
        out[f"{name}_danger"] = False
    for (fs, grade), g in df.groupby(["feature_set", "grade"]):
        X, signs = _X(g, fs), FEATURE_SETS[fs]["danger_signs"]
        for name, model in (("MAHA", models.maha.get((fs, int(grade)))), ("IF", models.iforest.get(fs))):
            if model is None:
                continue
            score = model.distance(X) if name == "MAHA" else model.score(X)
            out.loc[g.index, f"{name}_has"] = True
            out.loc[g.index, f"{name}_score"] = score
            out.loc[g.index, f"{name}_outlier"] = score > model.threshold
            out.loc[g.index, f"{name}_danger"] = is_danger(model.stats.z(X), signs)
    for name in MODEL_NAMES:
        out[f"{name}_cand"] = out[f"{name}_outlier"] & out[f"{name}_danger"]
    return out


def _minute_idx(s: pd.Series) -> np.ndarray:
    return (s.astype("int64") // 60_000_000_000).to_numpy()


def _alarm_edges(minutes: np.ndarray, flags: np.ndarray, n: int, m: int) -> int:
    rule, prev, edges = PersistenceRule(n, m), False, 0
    for mi, f in zip(minutes, flags):
        on = rule.update(int(mi), bool(f))
        edges += on and not prev
        prev = on
    return edges


def _episode_detect(minutes: np.ndarray, normal: np.ndarray, injected: np.ndarray, ms: ModelSettings) -> float:
    """연속 episode_len 분(빈 분 1개까지 허용)에 이상을 넣고, 앞 m−1 줄의 정상 판정과 이어서 지속 조건을 돌린다."""
    L, hits, total = ms.episode_len, 0, 0
    for s in range(0, len(minutes) - L + 1, L):
        if minutes[s + L - 1] - minutes[s] > L:
            continue
        rule, a = PersistenceRule(ms.persist_n, ms.persist_m), max(0, s - (ms.persist_m - 1))
        for i in range(a, s):
            rule.update(int(minutes[i]), bool(normal[i]))
        fired = any(rule.update(int(minutes[i]), bool(injected[i])) for i in range(s, s + L))
        hits += fired
        total += 1
    return hits / total if total else np.nan


def evaluate(windows: pd.DataFrame, ms: ModelSettings | None = None) -> pd.DataFrame:
    ms = ms or ModelSettings()
    use = windows[windows["usable"]]
    rows = []
    for pid, g in use.groupby("pid"):
        for day in sorted(g["date"].unique()):
            test, train = g[g["date"] == day], g[g["date"] != day]
            if len(test) < ms.min_test or train.empty:
                continue
            models = fit_models(train, ms)
            normal = judge(models, test)
            injected = {name: judge(models, inject(test, name)) for name in SCENARIOS}
            for fs in FEATURE_SETS:
                nt = normal[normal["feature_set"] == fs]
                for name in MODEL_NAMES:
                    sub = nt[nt[f"{name}_has"]].sort_values("minute")
                    if len(sub) < ms.min_test:
                        continue
                    minutes = _minute_idx(sub["minute"])
                    flags = sub[f"{name}_cand"].to_numpy()
                    rec = {"pid": pid, "test_day": day, "set": fs, "model": name,
                           "n_train": int((train["feature_set"] == fs).sum()), "n_test": len(sub),
                           "outlier_rate": float(sub[f"{name}_outlier"].mean()),
                           "cand_rate": float(flags.mean()),
                           "alarms_per_h": _alarm_edges(minutes, flags, ms.persist_n, ms.persist_m) / (len(sub) / 60)}
                    for sc_name, sc in SCENARIOS.items():
                        if sc["set"] != fs:
                            continue
                        inj = injected[sc_name]
                        inj = inj[inj[f"{name}_has"]]
                        c = inj[f"{name}_cand"]
                        rec[f"det_{sc_name}"] = float(c.mean() if sc["expect"] == "candidate" else (~c).mean())
                    main = injected[MAIN_SCENARIO[fs]].loc[sub.index, f"{name}_cand"].to_numpy()
                    rec["episode_det"] = _episode_detect(minutes, flags, main, ms)
                    rows.append(rec)
    return pd.DataFrame(rows)


def summarize(folds: pd.DataFrame) -> pd.DataFrame:
    """세트·모델별로 시험 구간 수로 가중 평균."""
    if folds.empty:
        return folds
    metric_cols = [c for c in folds.columns if c in ("outlier_rate", "cand_rate", "alarms_per_h", "episode_det")
                   or c.startswith("det_")]
    out = []
    for (fs, name), g in folds.groupby(["set", "model"]):
        w = g["n_test"].to_numpy(dtype=float)
        rec = {"set": fs, "model": name, "folds": len(g), "n_test": int(w.sum())}
        for c in metric_cols:
            v = g[c].to_numpy(dtype=float)
            ok = ~np.isnan(v)
            rec[c] = float(np.average(v[ok], weights=w[ok])) if ok.any() else np.nan
        out.append(rec)
    return pd.DataFrame(out)

"""가상 8시간 근무일 만들기 (운영 규모에서 두 모델을 시험하기 위한 정상 데이터).

지금 실측은 사람·날짜마다 쓸 수 있는 1분 구간이 수십 개뿐이라, 운영 환경(하루 8시간 × 10 근무일)을 흉내 낸다.
실측 1분 요약에서 사람·등급별 평균·공분산을 뽑아 쓰고(구간이 모자라면 기본값), 아래를 더한다.
  - 일정: 50분 작업(가벼움·활동 등급이 5~15분씩 섞임) + 10분 휴게, 4시간 뒤 점심 40분(정지)
  - 날마다 컨디션 차이(심박 ±2bpm, RMSSD ±8%), 하루 동안 피로로 심박 +3bpm까지 서서히 오름
  - 같은 블록 안의 1분끼리 비슷하게(AR(1), 0.7)
  - 품질 미달로 빠지는 구간 25%
실제 생리 반응(휴게 직후 회복 곡선 등)은 넣지 않았다. 결과는 '규모에 따른 동작 확인'이지 실제 성능 근거가 아니다.
"""
from __future__ import annotations

import numpy as np
import pandas as pd

from .rules import FEATURE_SETS

DEFAULTS = {  # (set, grade) → 평균, 표준편차, 상관
    ("STATIC", 0): ([78.0, 45.0], [6.0, 14.0], -0.5),
    ("MOVING", 1): ([95.0, float(np.log1p(150.0))], [9.0, 0.35], 0.3),
    ("MOVING", 2): ([112.0, float(np.log1p(600.0))], [12.0, 0.35], 0.3),
}
MIN_ROWS = 15


def _cov(sd, rho) -> np.ndarray:
    sd = np.asarray(sd, dtype=float)
    return np.array([[sd[0] ** 2, rho * sd[0] * sd[1]], [rho * sd[0] * sd[1], sd[1] ** 2]])


def profiles(real: pd.DataFrame | None) -> dict[str, dict]:
    """사람마다 (set, grade) → (평균, 공분산). 실측 구간이 MIN_ROWS 미만이면 기본값을 그 사람 심박 차이만큼 옮겨 쓴다."""
    out: dict[str, dict] = {}
    if real is None or real.empty:
        return {"S1": {k: (np.array(m), _cov(sd, r)) for k, (m, sd, r) in DEFAULTS.items()}}
    use = real[real["usable"]]
    for pid, g in use.groupby("pid"):
        hr_shift = float(g["hr_mean"].mean() - 90.0) if len(g) else 0.0
        prof = {}
        for key, (m, sd, r) in DEFAULTS.items():
            fs, grade = key
            sub = g[(g["feature_set"] == fs) & (g["grade"] == grade)]
            X = sub[FEATURE_SETS[fs]["features"]].to_numpy(dtype=float)
            if len(X) >= MIN_ROWS:
                prof[key] = (X.mean(axis=0), np.cov(X, rowvar=False) + 1e-6 * np.eye(2))
            else:
                mean = np.array(m)
                mean[0] += hr_shift
                prof[key] = (mean, _cov(sd, r))
        out[str(pid)] = prof
    return out


def _schedule(rng: np.random.Generator) -> list[tuple[str, int]]:
    """480분 일정: (set·grade 키, 분) 블록 목록."""
    blocks, t = [], 0
    while t < 480:
        if 240 <= t < 280:
            blocks.append((("STATIC", 0), 40))
            t += 40
            continue
        work = 50
        while work > 0:
            d = int(min(work, rng.integers(5, 16)))
            blocks.append((("MOVING", int(rng.choice([1, 2], p=[0.6, 0.4]))), d))
            work -= d
        blocks.append((("STATIC", 0), 10))
        t += 60
    return blocks


def simulate_days(prof: dict, pid: str, n_days: int, seed: int = 0, start: str = "2026-12-01",
                  drop: float = 0.25, ar: float = 0.7) -> pd.DataFrame:
    rng = np.random.default_rng(seed)
    rows = []
    for d in range(n_days):
        day0 = pd.Timestamp(start) + pd.Timedelta(days=d) + pd.Timedelta(hours=9)
        hr_day, rm_day = rng.normal(0, 2.0), float(np.exp(rng.normal(0, 0.08)))
        minute = 0
        for key, dur in _schedule(rng):
            mean, cov = prof[key]
            L = np.linalg.cholesky(cov)
            e = rng.standard_normal(2)
            for _ in range(dur):
                if minute >= 480:
                    break
                e = ar * e + np.sqrt(1 - ar ** 2) * rng.standard_normal(2)
                x = mean + L @ e
                hr = x[0] + hr_day + 3.0 * minute / 480
                fs, grade = key
                rec = {"minute": day0 + pd.Timedelta(minutes=minute), "hr_mean": hr, "grade": grade,
                       "feature_set": fs, "pid": pid, "date": str((day0 + pd.Timedelta(minutes=minute)).date())}
                if fs == "STATIC":
                    rec.update(rmssd=max(x[1] * rm_day, 3.0), acc_log=float(np.log1p(20.0)))
                else:
                    rec.update(rmssd=np.nan, acc_log=x[1])
                rec["acc_sd"] = float(np.expm1(rec["acc_log"]))
                if rng.random() >= drop:
                    rows.append(rec)
                minute += 1
    df = pd.DataFrame(rows)
    df["usable"], df["reason"], df["label"] = True, "", ""
    return df


def simulate(real: pd.DataFrame | None, n_days: int = 10, seed: int = 0) -> pd.DataFrame:
    parts = [simulate_days(p, pid, n_days, seed + i) for i, (pid, p) in enumerate(profiles(real).items())]
    return pd.concat(parts, ignore_index=True)

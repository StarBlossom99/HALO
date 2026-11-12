"""Kotlin 단위 테스트용 기준값(fixture) 만들기.

실측 생체 데이터는 저장소에 넣을 수 없으므로 고정 시드의 가상 데이터만 쓴다.
같은 입력으로 Python(numpy·sklearn)이 낸 값을 JSON 으로 남기고, Kotlin AnomalyModelsTest 가 같은 값을 내는지 본다.

사용:
  python -m anomaly.fixtures                       # 기본 위치(폰 테스트 리소스)에 씀
  python -m anomaly.fixtures <출력 파일 경로>
"""
from __future__ import annotations

import json
import sys
from pathlib import Path

import numpy as np

from .models import IForestModel, MahalanobisModel, export_trees
from .rules import FEATURE_SETS, is_danger, quantile

DEFAULT_OUT = (Path(__file__).resolve().parents[2]
               / "phone/android/app/src/test/resources/anomaly/anomaly_fixture.json")
FS = "STATIC"
SCENARIOS = {  # 이름 → (심박 더하기, RMSSD 곱하기)
    "normal": (0.0, 1.0),
    "recovery_delay": (15.0, 0.6),
    "hr_only": (20.0, 1.0),
    "rmssd_only": (0.0, 0.5),
    "sensor_combo": (15.0, 1.6),
}


def _normal(rng: np.random.Generator, n: int) -> np.ndarray:
    z1, z2 = rng.standard_normal(n), rng.standard_normal(n)
    hr = 80.0 + 5.0 * z1
    rm = np.maximum(40.0 + 10.0 * (-0.6 * z1 + 0.8 * z2), 5.0)
    return np.column_stack([hr, rm])


def build(seed: int = 20261112) -> dict:
    rng = np.random.default_rng(seed)
    train = _normal(rng, 400)
    test_rows, test_names = [], []
    for name, (add, mul) in SCENARIOS.items():
        x = _normal(rng, 60 if name == "normal" else 20)
        x[:, 0] += add
        x[:, 1] *= mul
        test_rows.append(x)
        test_names += [name] * len(x)
    test = np.vstack(test_rows)
    signs = FEATURE_SETS[FS]["danger_signs"]

    maha = MahalanobisModel.fit(train)
    m_dist = maha.distance(test)
    m_danger = is_danger(maha.stats.z(test), signs)

    small = IForestModel.fit(train, n_trees=25, max_samples=128, seed=7)
    s_score = small.score(test)
    default = IForestModel.fit(train, n_trees=100, max_samples=256, seed=0)
    d_score = default.score(test)
    d_danger = is_danger(default.stats.z(test), signs)

    qv = rng.normal(size=37) * 10
    qs = [0.0, 0.01, 0.5, 0.9, 0.99, 1.0]

    return {
        "note": "python -m anomaly.fixtures 로 만듦. 고정 시드 가상 데이터(실측 아님). 직접 고치지 말 것",
        "features": FEATURE_SETS[FS]["features"],
        "danger_signs": signs,
        "opposite_limit": 2.0,
        "train": train.tolist(),
        "test": test.tolist(),
        "test_scenario": test_names,
        "quantile": {"values": qv.tolist(), "q": qs, "expected": [quantile(qv, q) for q in qs]},
        "mahalanobis": {
            "trim_percent": 5, "ridge": 1e-6, "q": 0.99, "min_per_feature": 10,
            "mean": maha.mean.tolist(), "cov": maha.cov.tolist(), "threshold": maha.threshold,
            "n_kept": maha.n_kept, "test_distance": m_dist.tolist(),
            "test_candidate": ((m_dist > maha.threshold) & m_danger).tolist(),
        },
        "iforest_exported": {
            "n_trees": 25, "max_samples": small.max_samples, "seed": 7,
            "trees": export_trees(small.sk), "threshold": small.threshold,
            "stats_mean": small.stats.mean.tolist(), "stats_std": small.stats.std.tolist(),
            "test_score": s_score.tolist(),
        },
        "iforest_default": {
            "n_trees": 100, "max_samples": default.max_samples, "q": 0.99,
            "threshold": default.threshold, "test_score": d_score.tolist(),
            "test_candidate": ((d_score > default.threshold) & d_danger).tolist(),
        },
    }


def write(path: Path = DEFAULT_OUT) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(build(), ensure_ascii=False, separators=(",", ":")), encoding="utf-8")
    return path


if __name__ == "__main__":
    p = write(Path(sys.argv[1]) if len(sys.argv) > 1 else DEFAULT_OUT)
    print(f"저장: {p} ({p.stat().st_size / 1024:.0f} KB)")

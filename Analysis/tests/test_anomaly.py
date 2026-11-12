"""이상 탐지 초안(anomaly/) 테스트. 실측 CSV 없이 돈다."""
from __future__ import annotations

import json

import numpy as np
import pandas as pd
import pytest
from sklearn.covariance import EmpiricalCovariance

from anomaly import fixtures
from anomaly.evaluate import ModelSettings, evaluate, fit_models, judge
from anomaly.features import window_features
from anomaly.inject import SCENARIOS, inject
from anomaly.models import IForestModel, MahalanobisModel, average_path_length, export_trees, score_exported
from anomaly.rules import PersistenceRule, direction_score, is_danger, quantile
from anomaly.simulate import simulate
from resilience.config import DEFAULTS
from resilience.loader import load_csv
from tests.synth import make_csv


def _gauss(n, seed=0):
    rng = np.random.default_rng(seed)
    z1, z2 = rng.standard_normal(n), rng.standard_normal(n)
    return np.column_stack([80 + 5 * z1, 40 + 10 * (-0.6 * z1 + 0.8 * z2)])


# ---------------------------------------------------------------- 규칙

@pytest.mark.parametrize("q", [0.0, 0.01, 0.25, 0.5, 0.99, 1.0])
def test_quantile_matches_numpy_linear(q):
    v = np.random.default_rng(1).normal(size=41)
    assert quantile(v, q) == pytest.approx(float(np.quantile(v, q)), abs=1e-12)


def test_direction_examples_from_explainer():
    signs = [1, -1]
    assert direction_score([[2, -2]], signs)[0] == 4    # A: 위험 방향
    assert direction_score([[2, 2]], signs)[0] == 0     # B: 이상한 조합, 위험 방향 아님
    assert is_danger([[3, -3]], signs)[0]               # C
    assert not is_danger([[2, 2]], signs)[0]
    assert not is_danger([[3, 2.5]], signs)[0]          # 심박 ↑ 이지만 RMSSD 가 좋은 쪽으로 2σ 넘게 → 품질 확인
    assert is_danger([[3, 1.5]], signs)[0]


def test_moving_set_ignores_activity_direction():
    assert is_danger([[2, -5]], [1, 0])[0]              # 가속도가 평소보다 낮아도 심박 ↑ 면 위험 방향
    assert not is_danger([[-1, 5]], [1, 0])[0]


def test_persistence_needs_n_of_m_minutes():
    r = PersistenceRule(3, 5)
    assert [r.update(m, f) for m, f in [(0, 1), (1, 0), (2, 1), (3, 0), (4, 1)]] == [False, False, False, False, True]
    r = PersistenceRule(3, 5)
    assert not any(r.update(m, True) for m in (0, 5, 10))   # 5분 넘게 떨어진 이상 3개는 이어지지 않음


# ---------------------------------------------------------------- 마할라노비스

def test_mahalanobis_matches_sklearn_empirical_covariance():
    X = _gauss(300)
    m = MahalanobisModel.fit(X, trim_percent=0, ridge=0.0)
    sk = EmpiricalCovariance().fit(X)
    np.testing.assert_allclose(m.mean, sk.location_, rtol=1e-12)
    np.testing.assert_allclose(m.cov, sk.covariance_, rtol=1e-10)
    np.testing.assert_allclose(m.d2(X), sk.mahalanobis(X), rtol=1e-9)


def test_mahalanobis_trim_drops_far_rows_and_needs_min_samples():
    X = np.vstack([_gauss(200), [[200.0, 5.0]] * 5])   # 먼 점 5개 = 2.4%
    m = MahalanobisModel.fit(X, trim_percent=5)
    assert m.n_kept == 205 - 205 * 5 // 100
    assert m.mean[0] == pytest.approx(80, abs=1.5)      # 먼 점이 평균을 끌어올리지 않음
    assert MahalanobisModel.fit(_gauss(19)) is None     # 특징 2개 × 10 미만


def test_mahalanobis_flags_rate_near_quantile():
    m = MahalanobisModel.fit(_gauss(2000, 1))
    assert (m.distance(_gauss(2000, 2)) > m.threshold).mean() == pytest.approx(0.01, abs=0.01)


# ---------------------------------------------------------------- Isolation Forest

def test_average_path_length_matches_definition():
    assert list(average_path_length([0, 1, 2])) == [0.0, 0.0, 1.0]
    assert average_path_length([256])[0] == pytest.approx(10.2448, abs=1e-4)


def test_exported_trees_give_same_scores_as_sklearn():
    X = _gauss(300)
    m = IForestModel.fit(X, n_trees=20, max_samples=128, seed=3)
    T = np.vstack([_gauss(50, 9), [[120, 10], [60, 90]]])
    np.testing.assert_allclose(score_exported(export_trees(m.sk), m.max_samples, T), m.score(T), rtol=0, atol=1e-12)


def test_iforest_scores_far_point_higher():
    m = IForestModel.fit(_gauss(500), seed=0)
    assert m.score([[120, 10]])[0] > m.threshold > m.score([[80, 40]])[0]
    assert IForestModel.fit(_gauss(49)) is None


# ---------------------------------------------------------------- 1분 요약

def test_window_features_from_synthetic_set(tmp_path):
    rec = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",)))
    w = window_features(rec.rows, DEFAULTS["ibi"], DEFAULTS["accel"])
    base = w[w["label"] == "안정 앉음"]
    load = w[w["label"] == "기타"]
    assert (base["grade"] == 0).all() and (base["feature_set"] == "STATIC").all()
    full = load.iloc[:2]   # 부하 150초 = 꽉 찬 2분 + 휴식과 섞인 1분
    assert (full["grade"] == 2).all() and (full["feature_set"] == "MOVING").all()   # 부하 블록 10초 SD ≈ 565
    assert load["grade"].iloc[2] >= 1
    assert base["hr_mean"].iloc[1] == pytest.approx(70, abs=0.5)
    assert base["rmssd"].iloc[1] == pytest.approx(40, abs=2)                         # 지터 20 → RMSSD ≈ 40
    assert base["usable"].iloc[1]


def test_window_features_reports_exclusion_reason():
    t = pd.date_range("2026-11-12 09:00", periods=30, freq="1s")
    rows = pd.DataFrame({"t": t, "hr_device": 80.0, "hr_device_status": 1.0, "acc_x": np.nan, "acc_y": np.nan,
                         "acc_z": np.nan, "ibi_list": "", "ibi_status_list": "", "label_block": ""})
    w = window_features(rows, DEFAULTS["ibi"], DEFAULTS["accel"])
    assert w["reason"].iloc[0] == "acc_few" and not w["usable"].iloc[0]


# ---------------------------------------------------------------- 주입·평가

def test_inject_changes_only_its_feature_set():
    w = pd.DataFrame({"feature_set": ["STATIC", "MOVING"], "hr_mean": [80.0, 100.0], "rmssd": [40.0, np.nan]})
    out = inject(w, "recovery_delay")
    assert len(out) == 1 and out["hr_mean"].iloc[0] == 95 and out["rmssd"].iloc[0] == pytest.approx(24)
    assert set(SCENARIOS) >= {"recovery_delay", "sensor_combo", "overload"}


def test_evaluate_on_simulated_days_runs_and_controls_false_alarms():
    w = simulate(None, n_days=4, seed=1)
    folds = evaluate(w, ModelSettings(if_trees=30))
    assert set(folds["model"]) == {"MAHA", "IF"} and set(folds["set"]) == {"STATIC", "MOVING"}
    assert folds["cand_rate"].max() < 0.05
    assert (folds["det_hr_only"].dropna() > 0.5).all()        # 기본 프로필(심박 SD 6)에서 +20bpm
    j = judge(fit_models(w[w["date"] != "2026-12-01"], ModelSettings(if_trees=30)), w[w["date"] == "2026-12-01"])
    assert j["MAHA_has"].all() and j["IF_has"].all()


# ---------------------------------------------------------------- Kotlin 기준값

def test_phone_fixture_is_current():
    """폰 테스트 리소스가 지금 코드로 만든 값과 같은지 (코드를 고치면 python -m anomaly.fixtures 로 다시 만든다)."""
    if not fixtures.DEFAULT_OUT.exists():
        pytest.skip("폰 테스트 리소스 없음")
    saved, now = json.loads(fixtures.DEFAULT_OUT.read_text(encoding="utf-8")), fixtures.build()
    for key in ("mahalanobis", "iforest_default"):
        np.testing.assert_allclose(saved[key]["threshold"], now[key]["threshold"], rtol=1e-9)
        assert saved[key]["test_candidate"] == now[key]["test_candidate"]
    np.testing.assert_allclose(saved["iforest_exported"]["test_score"], now["iforest_exported"]["test_score"], atol=1e-12)

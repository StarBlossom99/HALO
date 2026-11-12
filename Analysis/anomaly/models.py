"""마할라노비스 거리와 Isolation Forest.

- 마할라노비스: numpy 로 직접 구현 (Kotlin MahalanobisModel.kt 와 같은 절차). sklearn EmpiricalCovariance 와 값이 같은지 테스트로 확인
- Isolation Forest: sklearn 을 기준으로 학습하고, 트리를 내보내(export_trees) Kotlin 이 같은 점수를 내는지 확인

점수 방향: 둘 다 '클수록 이상'. 마할라노비스 = 거리 D, Isolation Forest = s = 2^(−평균 경로 길이 / c(max_samples)) (0~1)
"""
from __future__ import annotations

from dataclasses import dataclass, field

import numpy as np
from sklearn.ensemble import IsolationForest

from .rules import quantile

EULER_GAMMA = 0.5772156649015329


def average_path_length(n) -> np.ndarray:
    """c(n): 샘플 n개짜리 이진 탐색 트리에서 실패한 검색의 평균 경로 길이 (sklearn _average_path_length 와 같음)."""
    n = np.asarray(n, dtype=float)
    out = np.zeros_like(n)
    big = n > 2
    out[n == 2] = 1.0
    out[big] = 2.0 * (np.log(n[big] - 1.0) + EULER_GAMMA) - 2.0 * (n[big] - 1.0) / n[big]
    return out


@dataclass
class FeatureStats:
    """위험 방향 판정용 특징별 평균·표준편차."""
    mean: np.ndarray
    std: np.ndarray

    def z(self, X) -> np.ndarray:
        X = np.atleast_2d(np.asarray(X, dtype=float))
        safe = np.where(self.std > 0, self.std, 1.0)
        return np.where(self.std > 0, (X - self.mean) / safe, 0.0)


# ---------------------------------------------------------------- 마할라노비스

def _estimate(X: np.ndarray, ridge: float) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """평균, 공분산(최대우도: n 으로 나눔, sklearn EmpiricalCovariance 와 같음) + 보정, 역행렬."""
    n, d = X.shape
    mean = X.mean(axis=0)
    diff = X - mean
    cov = diff.T @ diff / n
    if ridge > 0:
        cov = cov + ridge * float(np.mean(np.diag(cov))) * np.eye(d)
    return mean, cov, np.linalg.inv(cov)


def _d2(X: np.ndarray, mean: np.ndarray, inv: np.ndarray) -> np.ndarray:
    diff = np.atleast_2d(X) - mean
    return np.einsum("ij,jk,ik->i", diff, inv, diff)


@dataclass
class MahalanobisModel:
    mean: np.ndarray
    cov: np.ndarray
    inv: np.ndarray
    threshold: float  # 학습 데이터 거리 D 의 분위수
    n_train: int
    n_kept: int  # 다듬은 뒤 평균·공분산에 쓴 개수

    @property
    def stats(self) -> FeatureStats:
        return FeatureStats(self.mean, np.sqrt(np.diag(self.cov)))

    def d2(self, X) -> np.ndarray:
        return _d2(np.asarray(X, dtype=float), self.mean, self.inv)

    def distance(self, X) -> np.ndarray:
        return np.sqrt(np.maximum(self.d2(X), 0.0))

    @classmethod
    def fit(cls, X, trim_percent: int = 5, ridge: float = 1e-6, q: float = 0.99,
            min_per_feature: int = 10) -> "MahalanobisModel | None":
        """1) 전체로 평균·공분산 → 2) 거리가 먼 상위 trim_percent% 를 빼고 다시 계산 → 3) 전체 거리의 q 분위수가 기준.

        데이터가 특징 수 × min_per_feature 보다 적으면 None (그 등급은 13-A 로 판정).
        trim 개수는 정수 계산(n * trim_percent // 100)으로 Kotlin 과 똑같이 맞춘다.
        """
        X = np.asarray(X, dtype=float)
        n, d = X.shape
        if n < min_per_feature * d:
            return None
        mean0, _, inv0 = _estimate(X, ridge)
        order = np.argsort(_d2(X, mean0, inv0), kind="stable")
        kept = X[order[: n - n * trim_percent // 100]]
        mean, cov, inv = _estimate(kept, ridge)
        dist = np.sqrt(np.maximum(_d2(X, mean, inv), 0.0))
        return cls(mean, cov, inv, quantile(dist, q), n, len(kept))


# ---------------------------------------------------------------- Isolation Forest

def export_trees(sk: IsolationForest) -> list[dict]:
    """sklearn 트리를 배열로 내보낸다. 잎은 left == right == −1."""
    if sk._max_features != sk.n_features_in_:
        raise ValueError("max_features=1.0 (모든 특징) 일 때만 내보낼 수 있음")
    out = []
    for est in sk.estimators_:
        t = est.tree_
        out.append({
            "left": t.children_left.astype(int).tolist(),
            "right": t.children_right.astype(int).tolist(),
            "feature": t.feature.astype(int).tolist(),
            "threshold": t.threshold.astype(float).tolist(),
            "n_node_samples": t.n_node_samples.astype(int).tolist(),
        })
    return out


def score_exported(trees: list[dict], max_samples: int, X) -> np.ndarray:
    """내보낸 트리로 점수 계산 (Kotlin IsolationForestModel.score 와 같은 식).

    sklearn 은 입력을 float32 로 바꿔 비교하므로(x ≤ 기준값이면 왼쪽) 여기서도 float32 로 반올림한다.
    """
    X = np.atleast_2d(np.asarray(X, dtype=np.float32)).astype(np.float64)
    total = np.zeros(len(X))
    for tr in trees:
        left, right, feat, thr, ns = tr["left"], tr["right"], tr["feature"], tr["threshold"], tr["n_node_samples"]
        for i, x in enumerate(X):
            node, depth = 0, 0
            while left[node] != -1:
                node = left[node] if x[feat[node]] <= thr[node] else right[node]
                depth += 1
            total[i] += depth + float(average_path_length([ns[node]])[0])
    denom = len(trees) * float(average_path_length([max_samples])[0])
    return np.power(2.0, -total / denom) if denom > 0 else np.ones(len(X))


@dataclass
class IForestModel:
    sk: IsolationForest
    threshold: float  # 학습 데이터 점수의 분위수
    stats: FeatureStats
    n_train: int
    max_samples: int = field(default=256)

    def score(self, X) -> np.ndarray:
        return -self.sk.score_samples(np.atleast_2d(np.asarray(X, dtype=float)))

    @classmethod
    def fit(cls, X, n_trees: int = 100, max_samples: int = 256, seed: int = 0, q: float = 0.99,
            min_samples: int = 50) -> "IForestModel | None":
        X = np.asarray(X, dtype=float)
        if len(X) < min_samples:
            return None
        ms = min(max_samples, len(X))
        sk = IsolationForest(n_estimators=n_trees, max_samples=ms, contamination="auto",
                             max_features=1.0, bootstrap=False, random_state=seed).fit(X)
        m = cls(sk, 0.0, FeatureStats(X.mean(axis=0), X.std(axis=0)), len(X), ms)
        m.threshold = quantile(m.score(X), q)
        return m

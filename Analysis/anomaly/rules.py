"""판정 규칙: 특징 세트, 분위수, 위험 방향, 지속 조건.

Kotlin AnomalyRules.kt 와 정의가 같아야 한다 (같은 입력 → 같은 판정).
"""
from __future__ import annotations

import math
from collections import deque

import numpy as np

# 특징 세트. danger_signs: 그 특징이 커질 때 위험해지면 +1, 작아질 때 위험해지면 −1, 방향과 무관하면 0
#   STATIC(정지 등급): 심박 ↑, RMSSD ↓ 이 위험 방향
#   MOVING(가벼움·활동 등급): 같은 활동 강도에서 심박 ↑ 이 위험 방향. 가속도는 맥락이라 0
FEATURE_SETS: dict[str, dict] = {
    "STATIC": {"features": ["hr_mean", "rmssd"], "danger_signs": [1, -1]},
    "MOVING": {"features": ["hr_mean", "acc_log"], "danger_signs": [1, 0]},
}


def quantile(values, q: float) -> float:
    """선형 보간 분위수 (numpy.quantile 기본값과 같음). Kotlin AnomalyMath.quantile 과 같은 식."""
    s = np.sort(np.asarray(values, dtype=float))
    if len(s) == 0:
        raise ValueError("빈 배열의 분위수")
    pos = q * (len(s) - 1)
    lo = math.floor(pos)
    hi = min(lo + 1, len(s) - 1)
    return float(s[lo] + (s[hi] - s[lo]) * (pos - lo))


def direction_score(z, signs) -> np.ndarray:
    """위험 방향 점수 = Σ 부호 × z. 0보다 크면 위험 방향으로 벗어난 것.

    예) STATIC 에서 심박 +2σ, RMSSD −2σ → +4 (위험). 심박 +2σ, RMSSD +2σ → 0 (이상한 조합이지만 위험 방향 아님 → 품질 확인).
    """
    z = np.atleast_2d(np.asarray(z, dtype=float))
    return z @ np.asarray(signs, dtype=float)


def is_danger(z, signs, opposite_limit: float = 2.0) -> np.ndarray:
    """위험 방향인지: 방향 점수 > 0 이고, 어떤 신호도 반대(좋은) 방향으로 opposite_limit σ 넘게 벗어나지 않음.

    심박 ↑ 인데 RMSSD 도 크게 ↑ 처럼 생리적으로 함께 나오기 어려운 조합은 센서 이상일 가능성이 커서
    알리지 않고 품질 확인으로 돌린다 (부호 0 인 특징은 보지 않음).
    """
    z = np.atleast_2d(np.asarray(z, dtype=float))
    s = np.asarray(signs, dtype=float)
    signed = z[:, s != 0] * s[s != 0]
    return (direction_score(z, signs) > 0) & (signed.min(axis=1) > -opposite_limit)


class PersistenceRule:
    """지속 조건: 최근 m분(분 번호 기준) 안에 이상 구간이 n개 이상이면 참.

    빈 분(측정 없음)은 이상이 아닌 것으로 센다. Kotlin PersistenceRule 과 같다.
    """

    def __init__(self, n: int = 3, m: int = 5):
        if not (1 <= n <= m):
            raise ValueError("1 ≤ n ≤ m 이어야 함")
        self.n, self.m = n, m
        self._flagged: deque[int] = deque()

    def update(self, minute: int, flag: bool) -> bool:
        while self._flagged and self._flagged[0] <= minute - self.m:
            self._flagged.popleft()
        if flag:
            self._flagged.append(minute)
        return len(self._flagged) >= self.n

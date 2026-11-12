"""이상 데이터 만들기 (실제 이상 데이터가 없어서 정상 1분 요약을 고쳐서 만든다).

시나리오는 '같은 사람·같은 활동 강도에서 몸 상태만 나빠졌다'를 흉내 낸다. 가속도(활동 강도)는 그대로 둔다.
expect:
  candidate  생체 이상 후보가 되어야 함 (검출률 = 재현율)
  no_alert   이상하긴 하지만 위험 방향이 아님 → 알리지 않고 품질 확인으로 가야 함 (센서 이상 흉내)
"""
from __future__ import annotations

import pandas as pd

SCENARIOS: dict[str, dict] = {
    # 정지(휴게) 구간
    "recovery_delay":      {"set": "STATIC", "hr_add": 15.0, "rmssd_mul": 0.6, "expect": "candidate",
                            "desc": "회복 지연: 심박 +15, RMSSD ×0.6"},
    "mild_recovery_delay": {"set": "STATIC", "hr_add": 8.0, "rmssd_mul": 0.8, "expect": "candidate",
                            "desc": "가벼운 회복 지연: 심박 +8, RMSSD ×0.8"},
    "hr_only":             {"set": "STATIC", "hr_add": 20.0, "rmssd_mul": 1.0, "expect": "candidate",
                            "desc": "심박만 +20"},
    "rmssd_only":          {"set": "STATIC", "hr_add": 0.0, "rmssd_mul": 0.5, "expect": "candidate",
                            "desc": "RMSSD 만 ×0.5"},
    "sensor_combo":        {"set": "STATIC", "hr_add": 15.0, "rmssd_mul": 1.6, "expect": "no_alert",
                            "desc": "이상한 조합(센서 이상 흉내): 심박 +15, RMSSD ×1.6"},
    # 움직임(작업) 구간
    "overload":            {"set": "MOVING", "hr_add": 25.0, "rmssd_mul": 1.0, "expect": "candidate",
                            "desc": "같은 활동 강도에서 심박 +25"},
    "mild_overload":       {"set": "MOVING", "hr_add": 12.0, "rmssd_mul": 1.0, "expect": "candidate",
                            "desc": "같은 활동 강도에서 심박 +12"},
}


def inject(windows: pd.DataFrame, name: str) -> pd.DataFrame:
    """시나리오의 특징 세트에 속한 구간만 골라 고친 사본을 돌려준다 (scenario 열 추가)."""
    sc = SCENARIOS[name]
    out = windows[windows["feature_set"] == sc["set"]].copy()
    out["hr_mean"] = out["hr_mean"] + sc["hr_add"]
    if "rmssd" in out:
        out["rmssd"] = out["rmssd"] * sc["rmssd_mul"]
    out["scenario"] = name
    return out

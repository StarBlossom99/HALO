"""직업군 기준값 계산과 검증.

2026-11-16 팀 결정: 이번 과제의 앱은 직업군 기준선으로 판정하지 않는다. 개인 기준선이 쌓이기 전(학습 기간)에는
상시 감시만 알리고 회복 판정은 기록만 한다(anomaly/recovery.py apply_learning). 직업군 기준선은 서비스를 기업에
적용해 같은 현장 작업자 데이터가 충분히 모였다고 판단될 때 넣어, 학습 기간에도 회복 판정을 할 수 있게 한다.

이 코드는 그때 쓸 "만드는 방법"과, 지금 데이터로 직업군 기준선을 쓰지 않기로 한 근거(한 사람 빼기 검증의 오알림)를
만든다. 같은 현장 작업자들의 회복 지표 분포(평균·공분산)를 오프라인으로 계산해 앱에 고정값으로 넣는 방식이다.
지금 데이터는 회복탄력성 수집(학생 4명, 계단 + 5kg 박스)이라 실제 직업군을 대표하지 않는다.

입력은 휴식 요약(recovery.py) 행에 세트 정보(참가자·일차·세트 번호)를 붙인 표다.

조건 (수집계획 "비교 조건")
  평소        본 수집 오전 세트(D1_1 · D2_1 · D3_1)와 매일 한 세트(D4~)
  하루 피로   본 수집 오후 세트(D1_2 · D2_2)
  단기 피로   3일차 연속 세트(D3_2 ~ D3_4)

기준값
  - 판정에 쓸 수 있는 휴식(휴식 요약 judgeable) 중 '평소' 조건만 쓴다
  - 지표마다 사람별 평균을 먼저 구하고, 사람 평균들의 평균을 기준값으로 한다 (세트가 많은 사람이 끌고 가지 않게)
  - 공분산: 마할라노비스 특징(1분 회복분율 · ln(RMSSD 회복률) · 3분 회복분율, step-plan 13-B 5번)을 세트에서
    사람 평균을 뺀 잔차로 구한다 (사람 간 차이가 아니라 같은 사람 안에서 함께 흔들리는 정도)

검증 (한 사람 빼기, leave-one-person-out)
  - 한 사람을 빼고 나머지 사람들로 기준값을 만들어 그 사람의 휴식을 회복 규칙으로 판정한다. 처음 오는 작업자에게
    직업군 기준선을 쓰는 상황과 같다
  - 오알림 = '평소' 휴식이 후보, 놓침 = '피로' 휴식이 정상
"""
from __future__ import annotations

import numpy as np
import pandas as pd

from .recovery import DIRECTIONS, HOLD, LOW_LOAD, NO_REST, RecoverySettings, judge

USUAL, DAY_FATIGUE, SHORT_FATIGUE = "평소", "하루 피로", "단기 피로"
FATIGUE = (DAY_FATIGUE, SHORT_FATIGUE)
METRICS = list(DIRECTIONS)                               # rmssd_ratio, frac_1min, frac_3min, hrr60, drop_1_3, half_recovery_s
MAHAL_FEATURES = ["frac_1min", "ln_rmssd_ratio", "frac_3min"]


def condition_of(day: str, set_no: int, main_days: list[str]) -> str:
    """일차(D1 …)·세트 번호 → 조건. 본 수집 밖 일차(매일 한 세트)는 평소. 시범(D0·T·R)은 빈 문자열."""
    if not day or not day.startswith("D") or day == "D0":
        return ""
    if day not in main_days:
        return USUAL
    if set_no == 1:
        return USUAL
    if day == main_days[-1]:          # 3일차: 오전 1세트 + 연속 3세트
        return SHORT_FATIGUE
    return DAY_FATIGUE


def eligible(events: pd.DataFrame) -> pd.Series:
    """회복 규칙으로 판정할 수 있는 휴식 = 휴식 요약의 judgeable (휴식 미확인·보류·부하 미달·근무 시작 기준선 없음·
    판정 지표 없음이 아님). 학습 기간 셈과 같은 기준이다 (PR #81 검토)."""
    if "judgeable" in events:
        return events["judgeable"].fillna(False).astype(bool)
    return ~events["verdict"].isin([NO_REST, HOLD, LOW_LOAD])


def build_reference(sets: pd.DataFrame, metrics: list[str] | None = None) -> tuple[dict, pd.DataFrame, pd.DataFrame | None]:
    """'평소' 판정 가능 세트 → (기준값 {지표: 값}, 지표별 통계 표, 마할라노비스 특징 공분산 표).

    sets 열: participant, condition, 지표들. 기준값 = 사람별 평균의 평균.
    """
    metrics = metrics or METRICS
    usual = sets[(sets["condition"] == USUAL) & eligible(sets)].copy()
    usual["ln_rmssd_ratio"] = np.log(usual["rmssd_ratio"].where(usual["rmssd_ratio"] > 0))
    ref, rows = {}, []
    for k in metrics:
        v = usual[["participant", k]].dropna()
        per = v.groupby("participant")[k].mean()
        within = v.groupby("participant")[k].std(ddof=1)
        value = float(per.mean()) if len(per) else np.nan
        if not np.isnan(value):
            ref[k] = round(value, 4)
        rows.append({"metric": k, "reference": value, "n_sets": len(v), "n_people": len(per),
                     "between_people_sd": float(per.std(ddof=1)) if len(per) > 1 else np.nan,
                     "within_person_sd": float(within.mean()) if within.notna().any() else np.nan,
                     **{f"mean_{p}": float(m) for p, m in per.items()}})
    stats = pd.DataFrame(rows)

    feats = usual[["participant", *MAHAL_FEATURES]].dropna()
    cov = None
    if len(feats) > len(MAHAL_FEATURES):
        resid = feats[MAHAL_FEATURES] - feats.groupby("participant")[MAHAL_FEATURES].transform("mean")
        dof = len(feats) - feats["participant"].nunique()   # 사람마다 평균 1개씩 뺌
        if dof > 0:
            c = resid.to_numpy().T @ resid.to_numpy() / dof
            cov = pd.DataFrame(c, index=MAHAL_FEATURES, columns=MAHAL_FEATURES)
    return ref, stats, cov


def judge_all(sets: pd.DataFrame, reference: dict, st: RecoverySettings) -> pd.Series:
    """판정 가능 세트를 기준값으로 회복 규칙 판정. 판정 못 하는 세트는 원래 verdict 그대로."""
    out = sets["verdict"].copy()
    ok = eligible(sets)
    for i in sets.index[ok]:
        out[i] = judge(sets.loc[i].to_dict(), reference, st)[0]
    return out


def leave_one_person_out(sets: pd.DataFrame, st: RecoverySettings, metrics: list[str] | None = None) -> pd.DataFrame:
    """사람마다 그 사람을 뺀 기준값으로 그 사람 세트를 판정. 열 verdict_lopo, ref_people(기준값에 쓴 사람 수)."""
    out = sets.copy()
    out["verdict_lopo"], out["ref_people"] = "", 0
    for p in sets["participant"].unique():
        others = sets[sets["participant"] != p]
        ref, stats, _ = build_reference(others, metrics)
        mine = sets["participant"] == p
        out.loc[mine, "verdict_lopo"] = judge_all(sets[mine], ref, st)
        used = stats.set_index("metric").reindex(list(st.rule_metrics))["n_people"]
        out.loc[mine, "ref_people"] = int(used.min()) if used.notna().all() else 0
    return out


def confusion(sets: pd.DataFrame, col: str) -> pd.DataFrame:
    """조건 × 판정 개수와 오알림·놓침 비율."""
    t = pd.crosstab(sets["condition"], sets[col].replace("", "(비움)")).reindex([USUAL, *FATIGUE]).fillna(0).astype(int)
    for c in ["정상", "후보"]:
        if c not in t.columns:
            t[c] = 0
    judged = t["정상"] + t["후보"]
    t["판정"] = judged
    t["오알림"] = np.where(t.index == USUAL, t["후보"] / judged.replace(0, np.nan), np.nan)
    t["놓침"] = np.where(t.index.isin(FATIGUE), t["정상"] / judged.replace(0, np.nan), np.nan)
    return t

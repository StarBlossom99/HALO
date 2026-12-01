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
  작업 뒤     긴 작업 세트·과부하 날의 작업 20분 + 오르기 뒤 휴식(resilience.sets.is_after_work, 11-20~).
              부하가 달라 기준값에 넣지 않고 오알림·놓침에도 세지 않는다 (11-23, 그 전에는 '평소'로 섞였음)

기준값
  - 판정에 쓸 수 있는 휴식(휴식 요약 judgeable) 중 '평소' 조건만 쓴다
  - 지표마다 사람별 평균을 먼저 구하고, 사람 평균들의 평균을 기준값으로 한다 (세트가 많은 사람이 끌고 가지 않게)
  - 공분산: 마할라노비스 특징(1분 회복분율 · ln(RMSSD 회복률) · 3분 회복분율, step-plan 13-B 5번)을 세트에서
    사람 평균을 뺀 잔차로 구한다 (사람 간 차이가 아니라 같은 사람 안에서 함께 흔들리는 정도)

검증 (한 사람 빼기, leave-one-person-out)
  - 한 사람을 빼고 나머지 사람들로 기준값을 만들어 그 사람의 휴식을 회복 규칙으로 판정한다. 처음 오는 작업자에게
    직업군 기준선을 쓰는 상황과 같다
  - 오알림 = '평소' 휴식이 후보, 놓침 = '피로' 휴식이 정상

개인 기준선 비교 (자기 빼기, leave_one_rest_out)
  - 같은 사람의 다른 평소 휴식(판정 가능) 평균을 기준값으로 그 휴식을 판정한다. 다른 평소 휴식이 min_rests(3)개
    미만이면 비운다. 앱의 개인 기준선(baseline.py, 부하 보정·학습 12번)과 같지 않은 임시 비교다

회복 규칙 두 가지
  - judge (recovery.judge): 지금 코드의 RecoverySettings.rule_metrics (RMSSD 회복률·1분 회복분율, 하나라도 20% 나쁨)
  - judge_3min_first: 11-19 팀 결정(분석설계_결정사항 8-6). 3분 회복분율을 쓰고, 그 값이나 기준값이 없을 때만
    RMSSD 회복률. 2026-12-01 에 지금 규칙을 유지하기로 해(8-8) 여기 검증·비교에서만 쓴다
  - 판정 대상(기준값 세트·판정할 휴식)은 규칙마다 그 규칙의 지표(rule_metrics_of)로 고른다 (PR #141 리뷰). 휴식 요약의
    judgeable 은 recovery_events 의 rule_metrics 로 정해지므로, 두 규칙을 같이 볼 때는 두 규칙 지표를 합친
    rule_metrics 로 채점한 뒤(occupational_baseline.collect_sets) 규칙마다 다시 거른다. 그러지 않으면 3분 회복분율만
    있는 휴식이 11-19 규칙에서 빠지고, 1분 회복분율만 있는 휴식이 대상에 들어가 판정 없이 조용히 빠진다

하루 알림 환산 (alarms_per_day)
  - '평소' 판정 휴식 중 후보 비율 p × 하루 휴식 수 n = 하루 평균 알림, 1 − (1 − p)^n = 하루 한 번이라도 울릴 확률.
    휴식마다 따로 일어난다고 본 어림이다. 현장 시간표 1시간 40분 / 20분이면 n = 4 (1:40 · 3:40 · 6:40 · 8:40).
    여럿을 묶은 값은 '사람 평균'(사람별 비율의 평균)을 대표로 쓰고, '모두 합침'(휴식을 모두 합친 비율)도 같이 둔다
"""
from __future__ import annotations

from dataclasses import replace
from typing import Callable

import numpy as np
import pandas as pd

from .recovery import CANDIDATE, DIRECTIONS, HOLD, LOW_LOAD, NO_REST, NORMAL, RecoverySettings, judge

USUAL, DAY_FATIGUE, SHORT_FATIGUE, AFTER_WORK = "평소", "하루 피로", "단기 피로", "작업 뒤"
FATIGUE = (DAY_FATIGUE, SHORT_FATIGUE)
METRICS_3MIN_FIRST = ("frac_3min", "rmssd_ratio")        # judge_3min_first 가 쓰는 지표 (앞 것 우선)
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


def eligible(events: pd.DataFrame, rule_metrics: tuple[str, ...] | list[str] | None = None) -> pd.Series:
    """회복 규칙으로 판정할 수 있는 휴식 = 휴식 요약의 judgeable (휴식 미확인·보류·부하 미달·근무 시작 기준선 없음·
    판정 지표 없음이 아님). 학습 기간 셈과 같은 기준이다 (PR #81 검토).

    rule_metrics 를 주면 그 지표 중 하나라도 값이 있는 휴식만 남긴다 (규칙마다 판정 대상, 맨 위). judgeable 을
    이 지표들을 모두 포함한 rule_metrics 로 채점했어야 빠지는 휴식이 없다."""
    if "judgeable" in events:
        ok = events["judgeable"].fillna(False).astype(bool)
    else:
        ok = ~events["verdict"].isin([NO_REST, HOLD, LOW_LOAD])
    if rule_metrics:
        ok &= events.reindex(columns=list(rule_metrics)).notna().any(axis=1)
    return ok


def build_reference(sets: pd.DataFrame, metrics: list[str] | None = None,
                    rule_metrics: tuple[str, ...] | None = None) -> tuple[dict, pd.DataFrame, pd.DataFrame | None]:
    """'평소' 판정 가능 세트 → (기준값 {지표: 값}, 지표별 통계 표, 마할라노비스 특징 공분산 표).

    sets 열: participant, condition, 지표들. 기준값 = 사람별 평균의 평균. rule_metrics: 판정 대상을 고르는 규칙 지표
    (eligible, 없으면 judgeable 그대로).
    """
    metrics = metrics or METRICS
    usual = sets[(sets["condition"] == USUAL) & eligible(sets, rule_metrics)].copy()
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


JudgeFn = Callable[[dict, dict, RecoverySettings], tuple[str, str]]


def judge_3min_first(row: dict, reference: dict, st: RecoverySettings) -> tuple[str, str]:
    """11-19에 정했던 회복 규칙: 3분 회복분율, 그 값이나 기준값이 없을 때만 RMSSD 회복률. 기준 st.rule_drop (맨 위).

    2026-12-01 팀 결정으로 앱은 지금 규칙(recovery.judge)을 유지하므로(분석설계_결정사항 8-8) 판정에는 쓰지 않고,
    rule_compare.py 비교(그 결정의 근거)에만 쓴다.
    """
    ref3 = (reference or {}).get("frac_3min", np.nan)
    has = pd.notna(row.get("frac_3min")) and pd.notna(ref3) and ref3 != 0     # judge 는 기준값 0 을 건너뜀
    return judge(row, reference, replace(st, rule_metrics=("frac_3min",) if has else ("rmssd_ratio",)))


def rule_metrics_of(judge_fn: JudgeFn, st: RecoverySettings) -> tuple[str, ...]:
    """회복 규칙이 쓰는 지표 = 판정 대상을 고르는 기준 (맨 위)."""
    return METRICS_3MIN_FIRST if judge_fn is judge_3min_first else tuple(st.rule_metrics)


def judge_all(sets: pd.DataFrame, reference: dict, st: RecoverySettings, judge_fn: JudgeFn = judge) -> pd.Series:
    """그 규칙의 판정 대상 세트를 기준값으로 회복 규칙 판정. 대상이 아닌 세트는 원래 verdict 그대로."""
    out = sets["verdict"].copy()
    ok = eligible(sets, rule_metrics_of(judge_fn, st))
    for i in sets.index[ok]:
        out[i] = judge_fn(sets.loc[i].to_dict(), reference, st)[0]
    return out


def leave_one_person_out(sets: pd.DataFrame, st: RecoverySettings, metrics: list[str] | None = None,
                         judge_fn: JudgeFn = judge, col: str = "verdict_lopo", ref_col: str = "ref_people",
                         ref_metrics: tuple[str, ...] | None = None) -> pd.DataFrame:
    """사람마다 그 사람을 뺀 기준값으로 그 사람 세트를 판정. 열 col(기본 verdict_lopo)과
    ref_col(기준값에 쓴 사람 수: ref_metrics(기본 st.rule_metrics) 중 가장 적은 사람 수)."""
    out = sets.copy()
    out[col], out[ref_col] = "", 0
    ref_metrics = list(ref_metrics or st.rule_metrics)
    for p in sets["participant"].unique():
        others = sets[sets["participant"] != p]
        ref, stats, _ = build_reference(others, metrics, rule_metrics_of(judge_fn, st))
        mine = sets["participant"] == p
        out.loc[mine, col] = judge_all(sets[mine], ref, st, judge_fn)
        used = stats.set_index("metric").reindex(ref_metrics)["n_people"]
        out.loc[mine, ref_col] = int(used.min()) if used.notna().all() else 0
    return out


def leave_one_rest_out(sets: pd.DataFrame, st: RecoverySettings, judge_fn: JudgeFn = judge, col: str = "verdict_own",
                       min_rests: int = 3) -> pd.DataFrame:
    """개인 기준선 비교: 같은 사람의 다른 평소 판정 가능 휴식 평균으로 판정 (맨 위). 다른 평소 휴식이 min_rests 개
    미만이면 빈 문자열. 지표마다 값이 min_rests 개 이상일 때만 기준값에 넣는다(metric_compare.MIN_REF 와 같은 경계:
    3분 회복분율이 모자라면 judge_3min_first 가 RMSSD 회복률로 넘어감). 판정 못 하는 휴식은 원래 verdict 그대로."""
    out = sets.copy()
    out[col] = ""
    ok = eligible(sets, rule_metrics_of(judge_fn, st))
    usual = sets[ok & (sets["condition"] == USUAL)]
    for i in sets.index:
        if not ok[i]:
            out.at[i, col] = sets.at[i, "verdict"]
            continue
        own = usual[(usual["participant"] == sets.at[i, "participant"]) & (usual.index != i)]
        if len(own) < min_rests:
            continue
        ref = {k: float(own[k].mean()) for k in DIRECTIONS if k in own and own[k].notna().sum() >= min_rests}
        out.at[i, col] = judge_fn(sets.loc[i].to_dict(), ref, st)[0]
    return out


COMMON_MEAN = "공통 사람 평균"


def alarms_per_day(sets: pd.DataFrame, col: str, rests_per_day: int,
                   common: list[str] | None = None) -> pd.DataFrame:
    """'평소' 판정 휴식의 후보 비율 → 하루 알림 환산 (맨 위). 사람마다 한 줄(판정이 없어도 판정 0 으로 남김) +
    '사람 평균'(판정이 있는 사람 비율의 평균, build_reference 처럼 휴식이 많은 사람이 끌고 가지 않게) +
    '모두 합침'(휴식을 모두 합친 비율). common 을 주면 그 사람들만의 사람 평균 줄(COMMON_MEAN)을 더한다: 기준값
    방식끼리 비교할 때 두 방식 모두 판정이 있는 사람만 모아야 사람 집합이 같다 (PR #141 리뷰, 개인 기준선은 P4 가 빠짐)."""
    if rests_per_day < 1:
        raise ValueError(f"하루 휴식 수는 1 이상이어야 함: {rests_per_day}")
    v = sets.loc[sets["condition"] == USUAL, ["participant", col]]
    v = v[v[col].isin([NORMAL, CANDIDATE])]

    def line(p, n, c, rate):
        return {"participant": p, "판정": n, "후보": c, "비율": rate,
                "하루 평균": rate * rests_per_day, "하루 한 번이라도": 1 - (1 - rate) ** rests_per_day}

    out = []
    for p in sorted(sets["participant"].unique()):
        g = v[v["participant"] == p]
        n, c = len(g), int((g[col] == CANDIDATE).sum())
        out.append(line(p, n, c, c / n if n else np.nan))
    people = pd.DataFrame(out)
    judged = people[people["판정"] > 0]
    out.append(line("사람 평균", int(judged["판정"].sum()), int(judged["후보"].sum()),
                    float(judged["비율"].mean()) if len(judged) else np.nan))
    if common is not None:
        cm = judged[judged["participant"].isin(common)]
        out.append(line(COMMON_MEAN, int(cm["판정"].sum()), int(cm["후보"].sum()),
                        float(cm["비율"].mean()) if len(cm) else np.nan))
    n, c = len(v), int((v[col] == CANDIDATE).sum())
    out.append(line("모두 합침", n, c, c / n if n else np.nan))
    return pd.DataFrame(out)


def confusion(sets: pd.DataFrame, col: str) -> pd.DataFrame:
    """조건 × 판정 개수와 오알림·놓침 비율. '작업 뒤'는 있을 때만 줄을 두고 오알림·놓침은 비운다."""
    order = [USUAL, *([AFTER_WORK] if (sets["condition"] == AFTER_WORK).any() else []), *FATIGUE]
    t = pd.crosstab(sets["condition"], sets[col].replace("", "(비움)")).reindex(order).fillna(0).astype(int)
    for c in ["정상", "후보"]:
        if c not in t.columns:
            t[c] = 0
    judged = t["정상"] + t["후보"]
    t["판정"] = judged
    t["오알림"] = np.where(t.index == USUAL, t["후보"] / judged.replace(0, np.nan), np.nan)
    t["놓침"] = np.where(t.index.isin(FATIGUE), t["정상"] / judged.replace(0, np.nan), np.nan)
    return t

"""개인 기준선 학습 — step-plan 13단계 "만들 것: 13-B 개인 기준선" 4번(학습)·6번(피드백).

폰에서는 근무 종료 뒤 충전 중에 하루 한 번 돈다. 그날 학습한 기준선은 다음 근무일부터 쓴다
(학습 기간이 근무 중에 끝나도 그날 남은 휴식은 개인 기준선이 없어 판정을 비운다).

학습에 쓰는 휴식 (training_rests)
  - 휴식 요약(recovery.py)의 판정 가능한 휴식(judgeable)만: 휴식 미확인·보류·부하 미달·근무 시작 기준선 없음·
    판정 지표 없음은 뺀다
  - 알림이 난 휴식(alerted '알림'), 작업자가 취소한 휴식('취소')은 뺀다 (2026-11-13)
  - 상시 감시 알림(최소 안전선·맥박 신호 소실·SOS)이 난 날의 휴식은 모두 뺀다 (2026-11-16. 학습 기간에는 회복
    판정 알림이 없어 나쁜 휴식이 섞일 수 있음). 그 날짜는 부르는 쪽이 alert_days 로 준다
  - 기간: 최근 recent_days(20) 근무일 + 첫 anchor_days(28)일 장기 앵커. 최근 값만 쓰면 천천히 나빠지는 변화(피로 누적)를
    기준선이 따라가 못 잡으므로, 처음 4주를 늘 같이 넣는다

학습 순서 (step-plan 13-B 4번)
  ① 지표별 평소 값(usual)과 시간대 칸별 차이 δ, ② 직전 부하 보정 β 를 지표마다 한 번에 최소제곱으로 구한다:
       지표 = 칸 값[칸] + β × (출발 %HRR − 평균 출발 %HRR)
     usual = 학습 휴식의 지표 평균, δ[칸] = 칸 값[칸] − usual. 휴식이 min_slot_rests 개 미만인 칸은 δ 를 만들지 않는다
     (그 칸 휴식은 판정하지 않음. 다른 칸 값을 끌어다 쓰지 않는 것은 13-A 칸별 기준값과 같은 규칙).
     β 는 출발 %HRR 이 있는 휴식이 min_beta_rests 개 이상이고 그 SD 가 min_load_sd 이상일 때만 넣고, 아니면 0
     (부하가 고정된 수집 데이터에서는 기울기를 믿을 수 없음)
     기대 안정 심박 δ_hr[칸] = 그 칸 휴식의 (휴식 끝 심박 − 그날 근무 시작 기준선 HR) 중앙값, 상한 +10bpm.
     점심 뒤 기준선을 다시 재지 않으므로 Isolation Forest 의 "안정 대비 심박"에 쓴다. 회복 규칙은 지표 자체의 칸 δ 로
     보정하므로 이 값을 쓰지 않는다
  ③ 마할라노비스 공분산 Σ: 특징 1분 회복분율 · ln(RMSSD 회복률) · 3분 회복분율의 ①② 잔차로 (칸끼리 공유).
     문턱값은 학습 휴식이 mahal_min_n(50) 개 미만이면 χ²(3) 99% = 11.34, 이상이면 학습 휴식 d² 의 99% 분위
  ④ Isolation Forest 3개(활동 등급 0 정지 / 1 가벼움 / 2 활동): 학습 날짜의 작업·휴식 후반 1분 요약 중 usable 인 분으로.
     특징 = (심박 − 기대 안정 심박, acc_log). 등급마다 if_min_minutes 분 이상일 때만 만든다

판정(5번: 회복 규칙 · 마할라노비스 · 추세 · IF '주의')은 이 기준선을 읽어서 한다. 지금 코드에는 회복 규칙만
judge_personal 로 연결했다.
"""
from __future__ import annotations

from dataclasses import asdict, dataclass, field

import numpy as np
import pandas as pd

from .recovery import (ALERT_CANCELLED, ALERT_NONE, ALERT_SENT, CANDIDATE, DIRECTIONS, LEARNING, RecoverySettings,
                       judge)
from .schedule import REST_LATE, WORK

MAHAL_FEATURES = ["frac_1min", "ln_rmssd_ratio", "frac_3min"]
FIT_METRICS = [*DIRECTIONS, "ln_rmssd_ratio"]
GRADES = (0, 1, 2)
NO_REFERENCE_NOTE = "기준값 없음 (정상/후보 판정 안 함)"   # recovery.judge 가 기준값 없이 남기는 말


@dataclass
class BaselineSettings:
    min_rests: int = 12            # 학습 휴식이 이보다 적으면 기준선을 만들지 않음 (RecoverySettings.learning_rests 와 같게)
    recent_days: int = 20          # 최근 20 근무일
    anchor_days: int = 28          # 첫 4주 장기 앵커 (첫 근무일부터 달력 날짜)
    min_slot_rests: int = 3        # 칸 δ 를 만들 최소 휴식 수 (임시값)
    min_beta_rests: int = 10       # 부하 보정 β 를 넣을 최소 휴식 수 (임시값)
    min_load_sd: float = 5.0       # 출발 %HRR SD 가 이보다 작으면 β = 0 (임시값)
    delta_hr_cap: float = 10.0     # 기대 안정 심박 δ 상한 (+10bpm)
    mahal_min_n: int = 50          # 이보다 적으면 χ²(3) 99% 문턱값
    chi2_99: float = 11.34         # χ²(3) 99%
    mahal_quantile: float = 0.99
    if_min_minutes: int = 30       # 등급별 Isolation Forest 를 만들 최소 분 수 (임시값)
    if_trees: int = 100
    seed: int = 0


@dataclass
class PersonalBaseline:
    """한 작업자의 개인 기준선. models 는 Isolation Forest (YAML 로는 분 수만 남김)."""
    learned_through: str                       # 마지막으로 넣은 근무일 (이 날 근무 종료 뒤 학습)
    n_rests: int                               # 학습 휴식 수
    days: list[str]                            # 학습 휴식이 나온 근무일
    usual: dict[str, float]                    # 지표별 평소 값
    delta: dict[str, dict[str, float]]         # 칸 → 지표 → δ
    slot_n: dict[str, int]                     # 칸 → 학습 휴식 수 (δ 를 만든 칸만)
    load_mean: float                           # 평균 출발 %HRR (β 를 안 쓰면 NaN)
    beta: dict[str, float]                     # 지표 → β (지표 변화 / %HRR 1)
    delta_hr: dict[str, float]                 # 칸 → 기대 안정 심박 δ (bpm, 상한 적용)
    cov: list[list[float]] | None              # 마할라노비스 Σ (MAHAL_FEATURES 순서)
    mahal_n: int
    mahal_threshold: float
    if_minutes: dict[int, int] = field(default_factory=dict)
    models: dict = field(default_factory=dict, repr=False)
    excluded: dict[str, int] = field(default_factory=dict)   # 뺀 이유 → 휴식 수

    def to_dict(self) -> dict:
        d = asdict(self)
        d.pop("models")
        return _plain(d)


def _plain(v):
    """YAML 로 쓸 수 있게 numpy·NaN 을 파이썬 값으로."""
    if isinstance(v, dict):
        return {(int(k) if isinstance(k, np.integer) else k): _plain(x) for k, x in v.items()}
    if isinstance(v, (list, tuple)):
        return [_plain(x) for x in v]
    if isinstance(v, (np.floating, float)):
        return None if np.isnan(v) else round(float(v), 6)
    if isinstance(v, np.integer):
        return int(v)
    return v


def _dates(s: pd.Series) -> pd.Series:
    return pd.to_datetime(s).dt.normalize()


def training_rests(history: pd.DataFrame, work_days: list, alert_days=(),
                   st: BaselineSettings | None = None) -> tuple[pd.DataFrame, dict[str, int]]:
    """학습에 쓸 휴식과 뺀 이유별 개수. history: 한 작업자의 휴식 요약을 이어 붙인 표(date 열 포함).
    work_days: 그 작업자의 근무일 목록 (휴식이 없던 날도 근무일로 센다)."""
    st = st or BaselineSettings()
    if history.empty:
        return history.copy(), {}
    ev = history.copy()
    day = _dates(ev["date"])
    days = sorted(set(pd.to_datetime(pd.Series(list(work_days))).dt.normalize()))
    recent = set(days[-st.recent_days:])
    anchor_end = days[0] + pd.Timedelta(days=st.anchor_days) if days else None
    in_window = day.isin(recent) | (day < anchor_end if anchor_end is not None else False)
    alert = day.isin(set(pd.to_datetime(pd.Series(list(alert_days), dtype=object)).dt.normalize())) if len(alert_days) \
        else pd.Series(False, index=ev.index)
    judgeable = ev["judgeable"].fillna(False).astype(bool)
    alerted = ev["alerted"].isin([ALERT_SENT, ALERT_CANCELLED])

    reasons = [("판정 못 함 (휴식 미확인·보류·부하 미달·기준선 없음)", ~judgeable),
               ("상시 감시 알림이 난 날", alert),
               ("알림·취소된 휴식", alerted),
               ("학습 기간 밖 (최근 근무일·첫 4주 아님)", ~in_window)]
    keep = pd.Series(True, index=ev.index)
    excluded: dict[str, int] = {}
    for why, mask in reasons:   # 앞 이유에 걸린 휴식은 뒤에서 다시 세지 않는다
        hit = keep & mask
        if hit.any():
            excluded[why] = int(hit.sum())
        keep &= ~mask
    return ev[keep].copy(), excluded


def _fit(values: pd.Series, slots: pd.Series, load: pd.Series | None, ok_slots: list[str]) -> tuple[dict[str, float], float]:
    """지표 = 칸 값[칸] + β × (부하 − 평균) 최소제곱. load 가 None 이면 β 없이 칸 평균. (칸 값, β)"""
    m = values.notna() & slots.isin(ok_slots)
    if load is not None:
        m &= load.notna()
    v, s = values[m].to_numpy(float), slots[m]
    present = [k for k in ok_slots if (s == k).any()]
    if not len(v) or not present:
        return {}, 0.0
    X = np.column_stack([(s == k).to_numpy(float) for k in present])
    if load is not None:
        X = np.column_stack([X, load[m].to_numpy(float)])
    coef, *_ = np.linalg.lstsq(X, v, rcond=None)
    return dict(zip(present, coef[:len(present)])), (float(coef[-1]) if load is not None else 0.0)


def learn_baseline(history: pd.DataFrame, work_days: list, *, minutes: pd.DataFrame | None = None, alert_days=(),
                   settings: BaselineSettings | None = None) -> PersonalBaseline | None:
    """한 작업자의 휴식 요약 기록 → 개인 기준선. 학습 휴식이 min_rests 개 미만이면 None.

    history 열: date, slot, judgeable, alerted, baseline_hr, rest_end_hr, departure_hrr_pct, 지표들 (recovery.COLUMNS)
    minutes: 같은 작업자의 1분 요약(features.COLUMNS + date, day_baseline_hr). 없으면 Isolation Forest 를 만들지 않는다
    """
    st = settings or BaselineSettings()
    tr, excluded = training_rests(history, work_days, alert_days, st)
    if len(tr) < st.min_rests:
        return None
    tr["ln_rmssd_ratio"] = np.log(tr["rmssd_ratio"].where(tr["rmssd_ratio"] > 0))
    slots = tr["slot"].fillna("")
    counts = slots.value_counts()
    ok_slots = [k for k, n in counts.items() if n >= st.min_slot_rests]

    load = tr["departure_hrr_pct"]
    use_beta = load.notna().sum() >= st.min_beta_rests and load.std(ddof=1) >= st.min_load_sd
    load_mean = float(load[slots.isin(ok_slots)].mean()) if use_beta else np.nan
    centered = (load - load_mean) if use_beta else None

    usual, delta, beta = {}, {k: {} for k in ok_slots}, {}
    for k in FIT_METRICS:
        if tr[k].notna().sum() == 0:
            continue
        usual[k] = float(tr[k].mean())
        per_slot, b = _fit(tr[k], slots, centered, ok_slots)
        for s, v in per_slot.items():
            delta[s][k] = v - usual[k]
        if use_beta:
            beta[k] = b

    rise = (tr["rest_end_hr"] - tr["baseline_hr"]).groupby(slots).median()
    delta_hr = {s: min(float(v), st.delta_hr_cap) for s, v in rise.items() if s in ok_slots and pd.notna(v)}

    bl = PersonalBaseline(
        learned_through=str(_dates(history["date"]).max().date()), n_rests=len(tr),
        days=sorted({str(d.date()) for d in _dates(tr["date"])}), usual=usual,
        delta={s: v for s, v in delta.items() if v}, slot_n={s: int(counts[s]) for s in ok_slots},
        load_mean=load_mean, beta=beta, delta_hr=delta_hr, cov=None, mahal_n=0, mahal_threshold=st.chi2_99,
        excluded=excluded)

    # ③ 마할라노비스: 칸 값·β 를 뺀 잔차의 공분산 (칸끼리 공유)
    res = pd.DataFrame({k: tr[k] - expected_series(bl, tr, k) for k in MAHAL_FEATURES}).dropna()
    if len(res) > len(MAHAL_FEATURES):
        c = np.cov(res.to_numpy().T, ddof=1)
        if np.linalg.matrix_rank(c) == len(MAHAL_FEATURES):
            bl.cov, bl.mahal_n = c.tolist(), len(res)
            if len(res) >= st.mahal_min_n:
                inv = np.linalg.inv(c)
                d2 = np.einsum("ij,jk,ik->i", res.to_numpy(), inv, res.to_numpy())
                bl.mahal_threshold = float(np.quantile(d2, st.mahal_quantile))

    # ④ Isolation Forest (활동 등급별)
    if minutes is not None and len(minutes):
        bl.models, bl.if_minutes = _fit_iforests(minutes, _minute_days(work_days, alert_days, st), bl, st)
    return bl


def _minute_days(work_days, alert_days, st: BaselineSettings) -> set:
    """1분 요약을 쓸 날짜 = 학습 기간(최근 근무일 + 첫 4주) 안이고 상시 감시 알림이 없던 날."""
    days = sorted(set(pd.to_datetime(pd.Series(list(work_days))).dt.normalize()))
    if not days:
        return set()
    keep = set(days[-st.recent_days:]) | {d for d in days if d < days[0] + pd.Timedelta(days=st.anchor_days)}
    return keep - set(pd.to_datetime(pd.Series(list(alert_days), dtype=object)).dt.normalize())


def if_features(minutes: pd.DataFrame, bl: PersonalBaseline) -> pd.DataFrame:
    """Isolation Forest 특징: 심박 − 기대 안정 심박(그날 근무 시작 기준선 + δ_hr[칸], 칸 δ 가 없으면 0), acc_log."""
    exp_rest = minutes["day_baseline_hr"] + minutes["slot"].map(bl.delta_hr).fillna(0.0)
    return pd.DataFrame({"hr_excess": minutes["hr_mean"] - exp_rest, "acc_log": minutes["acc_log"]}, index=minutes.index)


def _fit_iforests(minutes: pd.DataFrame, train_days: set, bl: PersonalBaseline, st: BaselineSettings):
    from sklearn.ensemble import IsolationForest

    m = minutes[minutes["segment"].isin([WORK, REST_LATE]) & minutes["usable"].astype(bool)
                & _dates(minutes["date"]).isin(train_days)]
    X = if_features(m, bl)
    ok = X.notna().all(axis=1)
    models, counts = {}, {}
    for g in GRADES:
        xg = X[ok & (m["grade"] == g)]
        counts[g] = len(xg)
        if len(xg) >= st.if_min_minutes:
            models[g] = IsolationForest(n_estimators=st.if_trees, random_state=st.seed).fit(xg.to_numpy())
    return models, counts


def expected(bl: PersonalBaseline, slot: str, load: float | None) -> dict[str, float] | None:
    """그 칸·출발 %HRR 에서 기대하는 지표 값 {지표: 값}. 그 칸 δ 가 없으면 None (판정하지 않음)."""
    if slot not in bl.delta:
        return None
    out = {}
    for k, u in bl.usual.items():
        if k not in bl.delta[slot]:
            continue
        v = u + bl.delta[slot][k]
        b = bl.beta.get(k)
        if b and load is not None and not pd.isna(load) and not np.isnan(bl.load_mean):
            v += b * (load - bl.load_mean)
        out[k] = v
    return out


def expected_series(bl: PersonalBaseline, ev: pd.DataFrame, k: str) -> pd.Series:
    """expected 를 표 전체에. 칸 δ 가 없는 휴식은 NaN."""
    vals = []
    for slot, load in zip(ev["slot"].fillna(""), ev["departure_hrr_pct"]):
        e = expected(bl, slot, load)
        vals.append(e.get(k, np.nan) if e else np.nan)
    return pd.Series(vals, index=ev.index, dtype=float)


def mahalanobis_d2(bl: PersonalBaseline, row: dict) -> float:
    """휴식 1행의 마할라노비스 d² (잔차 = 값 − expected). Σ 나 특징이 없으면 NaN. 판정(5번)에 쓴다."""
    if bl.cov is None:
        return np.nan
    e = expected(bl, row.get("slot") or "", row.get("departure_hrr_pct"))
    if e is None:
        return np.nan
    r = dict(row)
    rr = r.get("rmssd_ratio")
    r["ln_rmssd_ratio"] = np.log(rr) if rr is not None and not pd.isna(rr) and rr > 0 else np.nan
    x = np.array([r.get(k, np.nan) - e.get(k, np.nan) for k in MAHAL_FEATURES], dtype=float)
    if np.isnan(x).any():
        return np.nan
    return float(x @ np.linalg.inv(np.array(bl.cov)) @ x)


def judge_personal(events: pd.DataFrame, bl: PersonalBaseline | None,
                   settings: RecoverySettings | None = None) -> pd.DataFrame:
    """학습 기간이 끝난 판정 가능한 휴식을 개인 기준선(그 칸·출발 부하의 기대 값)의 회복 규칙으로 판정한다.
    학습 중·판정 못 하는 휴식은 그대로 둔다. 기준선이 없으면(근무 종료 뒤 학습 전) verdict 를 비우고 이유를 적는다.
    오프라인이라 취소를 모르므로 후보 = '알림'."""
    st = settings or RecoverySettings()
    ev = events.copy()
    todo = ev["judgeable"].fillna(False).astype(bool) & ~ev["verdict"].eq(LEARNING) & ev["verdict"].fillna("").eq("")
    for i in ev.index[todo]:
        notes = [n for n in str(ev.at[i, "notes"] or "").split("; ") if n and n != NO_REFERENCE_NOTE]
        if bl is None:
            verdict, why = "", "개인 기준선 아직 없음 (근무 종료 뒤 학습, 다음 근무일부터 판정)"
        else:
            ref = expected(bl, ev.at[i, "slot"] or "", ev.at[i, "departure_hrr_pct"])
            if ref is None:
                verdict, why = "", f"이 시간대({ev.at[i, 'slot'] or '칸 없음'}) 개인 기준값 없음 (학습 휴식 {bl.slot_n.get(ev.at[i, 'slot'], 0)}개)"
            else:
                verdict, why = judge(ev.loc[i].to_dict(), ref, st)
                why = "개인 " + why if why.startswith("기준 대비") else why
        ev.at[i, "verdict"] = verdict
        ev.at[i, "alerted"] = ALERT_SENT if verdict == CANDIDATE else (ALERT_NONE if verdict else "")
        if why:
            notes.append(why)
        ev.at[i, "notes"] = "; ".join(notes)
    return ev

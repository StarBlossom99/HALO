"""개인 기준선 학습 — step-plan 13단계 "만들 것: 13-B 개인 기준선" 4번(학습)·6번(피드백).

폰에서는 근무 종료 2분 뒤 그날을 확정할 때 하루 한 번 돈다(충전 여부는 보지 않음, 1초 안팎이라 기다리지 않음 —
AnalysisRunner). 그날 학습한 기준선은 다음 근무일부터 쓴다
(학습 기간이 근무 중에 끝나도 그날 남은 휴식은 개인 기준선이 없어 판정을 비운다).

학습에 쓰는 휴식 (training_rests)
  - 휴식 요약(recovery.py)의 판정 가능한 휴식(judgeable)만: 휴식 미확인·보류·부하 미달·근무 시작 기준선 없음·
    판정 지표 없음은 뺀다
  - 시험 세트(recovery.py test_set: 수집 데이터에서 현황판에도 쓰지 않는 시범·가벼운 부하 L1·L2)는 뺀다.
    표준 부하가 아닌 시험이라 기준선을 흔들면 안 된다 (11-19 결정). 학습 기간 셈에서도 빠진다
  - 작업 뒤 휴식(recovery.py after_work: 긴 작업 세트·과부하 날의 작업 20분 + 오르기 뒤 회복, 11-20~)은 뺀다.
    넣을지는 팀 결정 대기라 그동안 평소 세트 기준선과 섞지 않는다. 학습 기간 셈에서도 빠진다. 판정은 기록하되 시험 세트처럼
    추세 규칙 순서·IF 주의에는 넣지 않는다 (PR #123 리뷰 1번, judge_personal)
  - 대체 기준선(근무 시작 기준선을 못 재 앞 근무일 값으로 계산, recovery.py baseline_source)으로 계산한 휴식은 뺀다.
    지표가 그날 실제 안정 상태가 아니라 다른 날 값에 기대기 때문이다. 학습 기간 셈(apply_learning)에서도 빠진다
  - 알림이 난 휴식(alerted '알림'), 작업자가 취소한 휴식('취소')은 뺀다 (2026-11-13). 후보(verdict '후보')도 알림이
    안 갔어도 뺀다 (폰은 중복 알림을 막아 후보인데 alerted 가 '없음'인 휴식이 생길 수 있음, PR #87 리뷰)
  - 상시 감시 알림(최소 안전선·맥박 신호 소실·SOS)이 난 근무의 휴식은 모두 뺀다 (2026-11-16. 학습 기간에는 회복
    판정 알림이 없어 나쁜 휴식이 섞일 수 있음). 학습 기간 셈(recovery.apply_learning skip_day)과 같은 단위인 근무로 뺀다
    (2026-11-27: 날짜로 빼면 같은 날 다른 근무의 정상 휴식까지 빠져 셈은 12번인데 기준선이 안 생김, SM-F711N 11-26).
    부르는 쪽이 둘 중 하나로 준다: history·minutes 에 근무를 가리키는 shift 열을 두고 그 근무를 alert_shifts 로 주거나
    (폰 WorkerAnalyzer), 하루 한 근무인 데이터(수집 CSV 한 파일 = 하루)는 그 날짜를 alert_days 로 준다
  - 기간: 최근 recent_days(20) 근무일 + 첫 anchor_days(28)일 장기 앵커. 최근 값만 쓰면 천천히 나빠지는 변화(피로 누적)를
    기준선이 따라가 못 잡으므로, 처음 4주를 늘 같이 넣는다

학습 순서 (step-plan 13-B 4번)
  ① 지표별 평소 값(usual)과 시간대 칸별 차이 δ, ② 직전 부하 보정 β 를 지표마다 한 번에 최소제곱으로 구한다:
       지표 = 칸 값[칸] + β × (출발 %HRR − 평균 출발 %HRR)
     usual = 학습 휴식의 지표 평균, δ[칸] = 칸 값[칸] − usual. 그 지표 값이 있는 휴식이 min_slot_rests 개 미만인 칸은
     그 지표의 δ 를 만들지 않는다 (지표마다 센다. 그 칸 휴식은 그 지표로 판정하지 않음. 다른 칸 값을 끌어다 쓰지 않는
     것은 13-A 칸별 기준값과 같은 규칙).
     β 는 실제로 β 를 구하는 휴식(지표 값·출발 %HRR 이 있고 δ 를 만드는 칸의 휴식)이 min_beta_rests 개 이상이고
     그 출발 %HRR SD 가 min_load_sd 이상일 때만 넣고, 아니면 0 (부하가 고정된 수집 데이터에서는 기울기를 믿을 수 없음.
     PR #87 리뷰: 켜는 조건을 학습 휴식 전체로 세면 δ 없는 칸의 휴식 몇 개로 β 가 켜져 기대 값이 1 을 넘음).
     β 를 넣으면 출발 %HRR 이 없는 휴식은 그 지표의 칸 값에서 빠지므로 칸 휴식 수도 그 휴식들로 다시 센다.
     β 의 방향이 설계와 반대인 지표(클수록 좋은 지표의 β > 0, 작을수록 좋은 지표의 β < 0 = '부하가 클수록 회복이 좋다')는
     β 없이 칸 값만으로 다시 맞추고, 끈 β 값을 beta_off 에 남긴다 (2026-12-22 PR #279 팀 동의. 설계는 '직전 부하가 높을수록
     기대 회복을 낮춤'인데 실제 1분 회복 분율 β 가 양수로 학습돼, 부하가 낮으면 기대값이 0 근처·높으면 너무 높았음.
     비교는 low_load_compare.py, 결과는 docs/분석관련문서/저부하_기대값_비교_결과(1219).md)
     기대 안정 심박 δ_hr[칸] = 그 칸 휴식의 (휴식 끝 심박 − 그날 근무 시작 기준선 HR) 중앙값, 상한 +10bpm.
     점심 뒤 기준선을 다시 재지 않으므로 Isolation Forest 의 "안정 대비 심박"에 쓴다. 회복 규칙은 지표 자체의 칸 δ 로
     보정하므로 이 값을 쓰지 않는다
  ③ 마할라노비스 공분산 Σ: 특징 1분 회복분율 · ln(RMSSD 회복률) · 3분 회복분율의 ①② 잔차로 (칸끼리 공유).
     문턱값은 학습 휴식 수 n 에 맞춘 F 분포(Hotelling 예측 구간) 99%: p(n+1)(n−1) / (n(n−p)) × F(0.99; p, n−p), p = 3
     (n = 12 → 27.8, 30 → 15.3, 50 → 13.5, n 이 커지면 χ²(3) 99% = 11.34 로 다가감). Σ 를 n 개로 추정한 값이라 새 휴식의
     d² 는 χ² 가 아니라 F 를 따른다. 처음 쓴 χ² 문턱값은 n = 12 에서 정상 휴식의 약 9.7% 가, 50개 이상에서 쓴 학습 d² 99% 분위는
     약 5% 가 넘었다 (목표 1%, PR #87·#95 리뷰). 칸 δ·β 까지 추정한 잔차라 실제로는 조금 더 보수적이어야 한다
  ④ Isolation Forest 3개(활동 등급 0 정지 / 1 가벼움 / 2 활동): 학습 날짜의 작업·휴식 후반 1분 요약 중 usable 인 분으로.
     특징 = (심박 − 기대 안정 심박, acc_log). 등급마다 if_min_minutes 분 이상일 때만 만든다.
     근무 시작 기준선 HR 을 못 재 대체 기준선으로 계산한 날(1분 요약 day_baseline_fallback)의 분은 뺀다. 휴식을 빼는
     것과 같은 이유다: hr_excess 가 그날 실제 안정 심박이 아니라 다른 날 값에 기댄다 (PR #100 리뷰). 그날 IF 주의는
     대체 기준선으로 그대로 본다. 수집 데이터의 시험 날(시범 D0·T1·T2)과 표준 날 시험 세트(L1·L2) 구간의 분
     (1분 요약 test_set_minute)도 뺀다. 휴식에서 시험 세트를 빼는 것과 같은 이유다 (PR #106 리뷰)

판정 (step-plan 13-B 5번, judge_personal) — 셋 중 하나라도 걸리면 후보(VITAL_ANOMALY 10초 취소)
  기대 값 = 그 휴식 칸·출발 %HRR 의 expected (칸 값 + β 보정). 그 칸 δ 가 없으면 셋 다 보지 않는다
  회복 규칙 (메인)   판정 지표(RecoverySettings.rule_metrics) 하나라도 기대 값 대비 rule_drop(20%) 이상 나쁨
  마할라노비스       특징 3개의 잔차(값 − 기대 값) d² 가 문턱값(mahal_threshold)을 넘고, 위험 방향일 때만.
                     위험 방향 = 표준화 잔차(잔차 ÷ √Σ 대각) 합이 음수 (세 특징 모두 클수록 좋음. 평소보다 회복이 좋은
                     쪽으로 벗어난 휴식은 알리지 않음). Σ 가 없거나(학습 휴식 4개 미만 등) 특징이 비면 보지 않는다
  추세 규칙          그날 개인 기준선으로 판정한 휴식이 trend_min_rests(3)번 이상일 때, 판정 지표 하나라도
                     연속 trend_drops(2)번 나빠지고 그 지표 값이 있는 그날 첫 판정 휴식보다 trend_drop(15%) 이상 나쁨.
                     칸마다 기대 값이 다르므로(오후는 원래 낮음) 값 대신 '값 ÷ 기대 값'으로 비교한다.
                     걸린 뒤에도 계속 떨어지면 휴식마다 다시 건다 (같은 날 추세 알림을 한 번만 낼지는 폰 알림 단계
                     CancelRules 와 함께 정함, PR #95 리뷰)
  Isolation Forest '주의' (작업 중 감시, if_cautions · mark_next_rest) — 혼자서는 알림 없음
                     작업(WORK) 1분 요약마다 그 활동 등급의 모델이 이상(predict −1)으로 보거나 hr_excess 가 그 등급
                     작업 분의 최댓값을 넘고, 심박이 그 등급 작업 분의 중앙값보다 높으면(움직임에 비해 심박이 높음)
                     표시한다. 모델은 작업·휴식 후반 분으로 학습하지만 중앙값·최댓값은 표시하는 분과 같은 작업 분으로만
                     구한다 (휴식 후반 분이 섞이면 정지 등급 중앙값이 0 가까이 내려가 평범한 작업 분도 '높음'이 됨,
                     PR #97 추가 리뷰). 그 등급 작업 분이 없으면 표시하지 않는다. 최댓값 규칙은 Isolation Forest 점수가 학습 범위 밖에서 더 커지지 않아(범위 끝 값과
                     같은 잎에 들어감) 아주 높은 심박을 정상으로 볼 수 있어서 둔다. 최근 caution_window_min(5)분 중
                     caution_min_flags(3)분이 표시되면 '주의'. 이어지는 주의 분은 한 번으로 친다.
                     주의가 난 뒤 첫 휴식은 회복 규칙 기준을 rule_drop(20%) 대신 caution_rule_drop(10%)로 낮춘다.
                     그 휴식을 개인 기준선으로 판정하지 못하면(보류·부하 미달·휴식 미확인·학습 중·그 칸 기준값 없음)
                     주의를 같은 날 다음 판정 휴식으로 넘긴다 (작업 중 심박이 높았는데 휴식도 못 잰 경우라 주의를 버리지
                     않음, PR #97 리뷰). 그날 판정 휴식이 더 없으면 다음 날로 넘기지 않는다.
                     점심을 넘기지 않는다: 점심 전에 난 주의는 오전(AM) 휴식에만 쓰고, 오전 휴식에서 넘기던 주의도
                     점심 뒤 휴식(POST_LUNCH·PM)에 오면 버린다. 사양의 '다음 휴식'은 바로 이어지는 짧은 휴식이고,
                     점심 1시간을 이미 쉬었기 때문이다 (PR #97 추가 리뷰 1번). 점심 경계는 시간표 방식이면 점심 시작,
                     라벨 방식이면 칸을 나누는 label_lunch_at(12:00)이다 (recovery_events 가 mark_next_rest 에 준다).
                     넘긴 휴식과 받은 휴식 모두 if_caution 에 넘어온 주의 시각까지 적는다.
                     등급 모델이 없거나(학습 분 부족) usable 이 아닌 분은 표시하지 않는다
  열: mahal_d2 (마할라노비스 d², 못 구하면 빈칸), triggers (걸린 규칙 '회복 규칙;마할라노비스;추세', 없으면 빈칸),
      if_caution (이 휴식 앞에 난 IF 주의 시각 'HH:MM', 여럿이면 ',' 로 이음. 앞 휴식에서 넘어온 주의도 이 휴식에 적음.
      없으면 빈칸)
"""
from __future__ import annotations

from dataclasses import asdict, dataclass, field, replace

import numpy as np
import pandas as pd

from .recovery import (ALERT_CANCELLED, ALERT_NONE, ALERT_SENT, CANDIDATE, DIRECTIONS, NO_REFERENCE_NOTE,
                       RecoverySettings, is_true, judge)
from .schedule import AM, REST_LATE, WORK

MAHAL_FEATURES = ["frac_1min", "ln_rmssd_ratio", "frac_3min"]
FIT_METRICS = [*DIRECTIONS, "ln_rmssd_ratio"]
BETA_EPS = 1e-9   # 이보다 작은 β 는 방향을 따지지 않음 (계산 오차, wrong_direction_beta)
GRADES = (0, 1, 2)


@dataclass
class BaselineSettings:
    min_rests: int = 12            # 학습 휴식이 이보다 적으면 기준선을 만들지 않음 (RecoverySettings.learning_rests 와 같게)
    recent_days: int = 20          # 최근 20 근무일
    fallback_days: int = 5         # 대체 기준선 = 앞 근무일 중 근무 시작 기준선을 잰 최근 5일의 중앙값 (임시값)
    anchor_days: int = 28          # 첫 4주 장기 앵커 (첫 근무일부터 달력 날짜)
    min_slot_rests: int = 3        # 칸 δ 를 만들 최소 휴식 수 (임시값)
    min_beta_rests: int = 10       # 부하 보정 β 를 넣을 최소 휴식 수 (임시값)
    min_load_sd: float = 10.0      # 출발 %HRR SD 가 이보다 작으면 β = 0 (임시값. 처음 5 → PR #87 리뷰로 10:
                                   # 부하를 고정한 본 수집에서도 출발 심박 측정 오차·날마다 차이로 사람별 SD 1.5~7.7)
    delta_hr_cap: float = 10.0     # 기대 안정 심박 δ 상한 (+10bpm)
    mahal_level: float = 0.99      # 마할라노비스 문턱값의 F 분포 예측 구간 수준 (정상 휴식이 넘는 비율 1 − 이 값)
    if_min_minutes: int = 30       # 등급별 Isolation Forest 를 만들 최소 분 수 (임시값)
    if_trees: int = 100
    if_contamination: float = 0.05  # 학습 분 중 이상으로 볼 비율 (임시값, sklearn 기본 'auto' 대신 정해 둠).
                                    # 1분 요약은 자기상관이 있어 표시된 분이 몰려 '5분 중 3분'을 쉽게 채운다. 32세트로
                                    # 정할 때 평상시 날 주의 횟수를 같이 본다 (PR #97 추가 리뷰 3번)
    seed: int = 0
    caution_window_min: int = 5    # IF 주의: 최근 5분 중
    caution_min_flags: int = 3     # 3분이 표시되면
    caution_rule_drop: float = 0.10  # 주의 뒤 첫 휴식의 회복 규칙 기준 (20% → 10%)
    trend_min_rests: int = 3       # 추세 규칙: 그날 판정 휴식이 이만큼 있어야 봄
    trend_drops: int = 2           # 연속 하락 횟수
    trend_drop: float = 0.15       # 그날 첫 판정 휴식 대비 이만큼 나쁨 (임시값)
    trend_overload_after_work: int = 2  # 과부하 날: 그날 작업 뒤 휴식이 이만큼 이상이면 작업 뒤 휴식도 추세 순서에 넣음
                                        # (11-23 팀 회의. 평일 긴 작업 세트는 1번이라 해당 없음). 0 이면 끔


RULE, MAHAL, TREND = "회복 규칙", "마할라노비스", "추세"


@dataclass
class PersonalBaseline:
    """한 작업자의 개인 기준선. models 는 Isolation Forest (YAML 로는 분 수만 남김)."""
    learned_through: str                       # 마지막 근무일 (이 날 근무 종료 뒤 학습. 휴식이 없던 날도 근무일)
    n_rests: int                               # 학습 휴식 수
    days: list[str]                            # 학습 휴식이 나온 근무일
    usual: dict[str, float]                    # 지표별 평소 값
    delta: dict[str, dict[str, float]]         # 칸 → 지표 → δ
    slot_n: dict[str, int]                     # 칸 → 학습 휴식 수 (δ 가 없는 칸도. '칸 값 없음' 메모에 씀)
    load_mean: float                           # β 의 기준 출발 %HRR (β 를 쓰는 지표가 없으면 NaN)
    beta: dict[str, float]                     # 지표 → β (지표 변화 / %HRR 1)
    delta_hr: dict[str, float]                 # 칸 → 기대 안정 심박 δ (bpm, 상한 적용)
    cov: list[list[float]] | None              # 마할라노비스 Σ (MAHAL_FEATURES 순서)
    mahal_n: int
    mahal_threshold: float
    if_minutes: dict[int, int] = field(default_factory=dict)
    if_hr_median: dict[int, float] = field(default_factory=dict)   # 등급 → 작업 분 hr_excess 중앙값 ('심박이 높음' 기준)
    if_hr_max: dict[int, float] = field(default_factory=dict)      # 등급 → 작업 분 hr_excess 최댓값 (넘으면 이상)
    models: dict = field(default_factory=dict, repr=False)
    excluded: dict[str, int] = field(default_factory=dict)   # 뺀 이유 → 휴식 수
    beta_off: dict[str, float] = field(default_factory=dict)   # 방향이 반대라 끈 지표 → 끈 β 값 (학습 기록에 남겨 나중에 다시 봄)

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
        # 유효숫자 10자리. 소수 자리로 자르면 1e-5 크기 공분산이 몇 % 틀어져 Kotlin 의 d² 가 달라짐 (PR #87 리뷰)
        return None if np.isnan(v) else float(f"{float(v):.10g}")
    if isinstance(v, np.integer):
        return int(v)
    return v


def _dates(s: pd.Series) -> pd.Series:
    return pd.to_datetime(s).dt.normalize()


def _day_set(days) -> set:
    return set(pd.to_datetime(pd.Series(list(days), dtype=object)).dt.normalize()) if len(days) else set()


def window_days(work_days, st: BaselineSettings) -> set:
    """학습 기간의 근무일 = 최근 recent_days 근무일 + 첫 근무일부터 anchor_days 일(장기 앵커).
    휴식(training_rests)과 1분 요약(Isolation Forest)이 같은 기간을 쓰도록 여기서만 정한다 (PR #87 리뷰)."""
    days = sorted(_day_set(work_days))
    if not days:
        return set()
    return set(days[-st.recent_days:]) | {d for d in days if d < days[0] + pd.Timedelta(days=st.anchor_days)}


def start_baseline_fallback(days: list[dict], settings: BaselineSettings | None = None) -> tuple[float, float] | None:
    """대체 기준선 (step-plan 13단계 "근무 시작 기준선" 2번): 본인 앞 근무일들의 근무 시작 기준선 대표값.
    days: 그날보다 앞선 근무일 정보(workday_info)를 시간 순서로. 쓰는 값은 baseline_hr·baseline_rmssd 이고, 둘 다
    그날 실제로 잰 근무 시작 기준선이다(대체 값은 근무일 정보에 넣지 않으므로 대체의 대체는 생기지 않음).
    HR 과 RMSSD 를 따로, 그 값을 잰 최근 fallback_days 근무일의 중앙값으로 한다. 잰 날이 하나도 없으면 None
    (첫날 → 그날 회복 판정 보류, 3번). 개인 기준선 학습 기간과 상관없이 첫 근무일 다음 날부터 쓸 수 있다."""
    st = settings or BaselineSettings()

    def recent(k):
        v = pd.to_numeric(pd.Series([d.get(k) for d in days], dtype=object), errors="coerce").dropna()
        return float(v.iloc[-st.fallback_days:].median()) if len(v) else np.nan

    hr, rm = recent("baseline_hr"), recent("baseline_rmssd")
    return None if np.isnan(hr) and np.isnan(rm) else (hr, rm)


def training_rests(history: pd.DataFrame, work_days: list, alert_days=(),
                   st: BaselineSettings | None = None, *, alert_shifts=()) -> tuple[pd.DataFrame, dict[str, int]]:
    """학습에 쓸 휴식과 뺀 이유별 개수. history: 한 작업자의 휴식 요약을 이어 붙인 표(date 열 포함).
    work_days: 그 작업자의 근무일 목록 (휴식이 없던 날도 근무일로 센다).
    alert_days: 상시 감시 알림이 난 날짜(하루 한 근무인 데이터), alert_shifts: 알림이 난 근무(history 의 shift 값)."""
    st = st or BaselineSettings()
    if history.empty:
        return history.copy(), {}
    ev = history.copy()
    day = _dates(ev["date"])
    in_window = day.isin(window_days(work_days, st))
    alert = day.isin(_day_set(alert_days)) | _in_shifts(ev, alert_shifts)
    judgeable = ev["judgeable"].fillna(False).astype(bool)
    alerted = ev["alerted"].isin([ALERT_SENT, ALERT_CANCELLED]) | ev["verdict"].eq(CANDIDATE)

    src = ev["baseline_source"].fillna("") if "baseline_source" in ev else pd.Series("근무 시작", index=ev.index)
    substitute = ~src.isin(["근무 시작", ""])
    test = ev["test_set"].fillna("").astype(str).ne("") if "test_set" in ev else pd.Series(False, index=ev.index)
    after = ev["after_work"].map(is_true) if "after_work" in ev else pd.Series(False, index=ev.index)
    reasons = [("판정 못 함 (휴식 미확인·보류·부하 미달·기준선 없음)", ~judgeable),
               ("시험 세트 (시범·가벼운 부하 L1·L2)", test),
               ("작업 뒤 휴식 (긴 작업 세트·과부하 날)", after),
               ("대체 기준선으로 계산한 휴식", substitute),
               ("상시 감시 알림이 난 근무", alert),
               ("후보·알림·취소된 휴식", alerted),
               ("학습 기간 밖 (최근 근무일·첫 4주 아님)", ~in_window)]
    keep = pd.Series(True, index=ev.index)
    excluded: dict[str, int] = {}
    for why, mask in reasons:   # 앞 이유에 걸린 휴식은 뒤에서 다시 세지 않는다
        hit = keep & mask
        if hit.any():
            excluded[why] = int(hit.sum())
        keep &= ~mask
    return ev[keep].copy(), excluded


def _in_shifts(df: pd.DataFrame, shifts) -> pd.Series:
    """df 의 줄이 근무 shifts 중 하나에 속하는지. shift 열이 없거나 shifts 가 비면 모두 거짓."""
    shifts = set(shifts)
    if not shifts or "shift" not in df:
        return pd.Series(False, index=df.index)
    return df["shift"].astype(str).isin({str(x) for x in shifts})


def _ok_slots(slots: pd.Series, m: pd.Series, st: BaselineSettings) -> list[str]:
    """m 인 휴식이 min_slot_rests 개 이상인 칸."""
    n = slots[m].value_counts()
    return [k for k, c in n.items() if c >= st.min_slot_rests]


def _beta_ok(load: pd.Series, m: pd.Series, st: BaselineSettings) -> bool:
    """β 를 구하는 휴식 m 이 min_beta_rests 개 이상이고 출발 %HRR SD 가 min_load_sd 이상인지."""
    return int(m.sum()) >= st.min_beta_rests and float(load[m].std(ddof=1)) >= st.min_load_sd


def beta_rests(values: pd.Series, slots: pd.Series, load: pd.Series, st: BaselineSettings) -> pd.Series:
    """지표 하나에서 β 를 구하는 휴식: 지표 값과 출발 %HRR 이 둘 다 있고, 그 휴식으로 센 칸이 δ 를 만드는(min_slot_rests 개 이상) 휴식.
    주간 현황판(week_board.py)도 이 셈을 쓴다 (PR #200 리뷰)."""
    hb = values.notna() & load.notna()
    return hb & slots.isin(_ok_slots(slots, hb, st))


def beta_on(values: pd.Series, slots: pd.Series, load: pd.Series, st: BaselineSettings) -> bool:
    """그 지표의 β 를 켜는지: β 를 구하는 휴식이 min_beta_rests 개 이상이고 출발 %HRR SD 가 min_load_sd 이상."""
    m = beta_rests(values, slots, load, st)
    return bool(m.any()) and _beta_ok(load, m, st)


def _fit_metric(values: pd.Series, slots: pd.Series, centered: pd.Series | None,
                st: BaselineSettings) -> tuple[dict[str, float], float | None]:
    """지표 하나: 지표 = 칸 값[칸] + β × (출발 %HRR − load_mean) 최소제곱. (칸 값, β 또는 None)

    칸은 그 지표 값이 있는 휴식으로 세고(PR #87 리뷰 3번), β 를 켤지는 실제로 β 를 구하는 휴식으로 정한다(1번).
    β 를 켜면 출발 %HRR 이 없는 휴식이 빠지므로 칸을 그 휴식으로 다시 세고, 그래도 조건이 맞을 때만 쓴다."""
    has = values.notna()
    ok = _ok_slots(slots, has, st)
    use_beta = False
    if centered is not None:
        hb = has & centered.notna()
        if beta_on(values, slots, centered, st):
            ok, has, use_beta = _ok_slots(slots, hb, st), hb, True
    m = has & slots.isin(ok)
    if not m.any():
        return {}, None
    s = slots[m]
    X = np.column_stack([(s == k).to_numpy(float) for k in ok])
    if use_beta:
        X = np.column_stack([X, centered[m].to_numpy(float)])
    coef, *_ = np.linalg.lstsq(X, values[m].to_numpy(float), rcond=None)
    return dict(zip(ok, coef[:len(ok)])), (float(coef[-1]) if use_beta else None)


def wrong_direction_beta(metric: str, b: float | None) -> bool:
    """β 가 설계와 반대 방향인지: 클수록 좋은 지표(DIRECTIONS +1, ln_rmssd_ratio)는 β > 0, 작을수록 좋은 지표는 β < 0.
    그런 β 는 '부하가 클수록 회복이 좋다'는 뜻이라 쓰지 않는다 (PR #279). |β| ≤ BETA_EPS 는 계산 오차로 보고 따지지 않는다
    (값이 모두 같은 지표의 β 는 ±1e-17 쯤이 되고, 부호가 Python·Kotlin 의 계산 순서에 따라 달라짐)."""
    return b is not None and b * DIRECTIONS.get(metric, 1) > BETA_EPS


def learn_baseline(history: pd.DataFrame, work_days: list, *, minutes: pd.DataFrame | None = None, alert_days=(),
                   alert_shifts=(), settings: BaselineSettings | None = None) -> PersonalBaseline | None:
    """한 작업자의 휴식 요약 기록 → 개인 기준선. 학습 휴식이 min_rests 개 미만이면 None.

    history 열: date, slot, judgeable, alerted, baseline_hr, rest_end_hr, departure_hrr_pct, 지표들 (recovery.COLUMNS)
    minutes: 같은 작업자의 1분 요약(features.COLUMNS + date, day_baseline_hr). 없으면 Isolation Forest 를 만들지 않는다
    """
    st = settings or BaselineSettings()
    tr, excluded = training_rests(history, work_days, alert_days, st, alert_shifts=alert_shifts)
    if len(tr) < st.min_rests:
        return None
    # 빈 휴식 요약이 섞여 숫자 열이 object 가 됐으면 되돌린다. 원인(빈 표 이어 붙이기)은 recovery_events 가 막고,
    # 여기서는 열 목록 없이 모든 열을 다시 추론해 새 숫자 열도 따라오게 한다 (PR #97 추가 리뷰 6번)
    tr = tr.infer_objects()
    tr["ln_rmssd_ratio"] = np.log(tr["rmssd_ratio"].where(tr["rmssd_ratio"] > 0))
    slots = tr["slot"].fillna("")
    counts = slots.value_counts()

    # β 의 기준 부하는 지표와 상관없이 하나로 둔다 (칸 값이 이 부하에서의 값이 되므로 expected 와 같은 값을 쓰면 됨)
    load = tr["departure_hrr_pct"]
    load_mean = float(load.mean()) if load.notna().any() else np.nan
    centered = (load - load_mean) if load.notna().any() else None

    usual, delta, beta, beta_off = {}, {}, {}, {}
    for k in FIT_METRICS:
        if tr[k].notna().sum() == 0:
            continue
        usual[k] = float(tr[k].mean())
        per_slot, b = _fit_metric(tr[k], slots, centered, st)
        if wrong_direction_beta(k, b):   # β 없이 다시 맞춤 (출발 %HRR 이 없는 휴식도 칸 값에 다시 들어감)
            beta_off[k] = b
            per_slot, b = _fit_metric(tr[k], slots, None, st)
        for s, v in per_slot.items():
            delta.setdefault(s, {})[k] = v - usual[k]
        if b is not None:
            beta[k] = b
    if not beta:
        load_mean = np.nan

    rise = tr["rest_end_hr"] - tr["baseline_hr"]
    rise_ok = _ok_slots(slots, rise.notna(), st)
    delta_hr = {s: min(float(v), st.delta_hr_cap) for s, v in rise.groupby(slots).median().items()
                if s in rise_ok and pd.notna(v)}

    bl = PersonalBaseline(
        learned_through=str(max(_day_set(work_days) or set(_dates(history["date"]))).date()), n_rests=len(tr),
        days=sorted({str(d.date()) for d in _dates(tr["date"])}), usual=usual,
        delta={s: v for s, v in delta.items() if v}, slot_n={s: int(n) for s, n in counts.items()},
        load_mean=load_mean, beta=beta, delta_hr=delta_hr, cov=None, mahal_n=0, mahal_threshold=np.nan,
        excluded=excluded, beta_off=beta_off)

    # ③ 마할라노비스: 칸 값·β 를 뺀 잔차의 공분산 (칸끼리 공유)
    res = pd.DataFrame({k: tr[k] - expected_series(bl, tr, k) for k in MAHAL_FEATURES}).dropna()
    if len(res) > len(MAHAL_FEATURES):
        c = np.cov(res.to_numpy().T, ddof=1)
        if np.linalg.matrix_rank(c) == len(MAHAL_FEATURES):
            bl.cov, bl.mahal_n = c.tolist(), len(res)
            bl.mahal_threshold = mahal_threshold(len(res), len(MAHAL_FEATURES), st.mahal_level)

    # ④ Isolation Forest (활동 등급별)
    if minutes is not None and len(minutes):
        bl.models, bl.if_minutes, bl.if_hr_median, bl.if_hr_max = _fit_iforests(minutes[~_in_shifts(minutes, alert_shifts)],
                                                                            window_days(work_days, st) - _day_set(alert_days), bl, st)
    return bl


def if_features(minutes: pd.DataFrame, bl: PersonalBaseline) -> pd.DataFrame:
    """Isolation Forest 특징: 심박 − 기대 안정 심박(그날 근무 시작 기준선 + δ_hr[칸], 칸 δ 가 없으면 0), acc_log."""
    exp_rest = minutes["day_baseline_hr"] + minutes["slot"].map(bl.delta_hr).fillna(0.0)
    return pd.DataFrame({"hr_excess": minutes["hr_mean"] - exp_rest, "acc_log": minutes["acc_log"]}, index=minutes.index)


def mahal_threshold(n: int, p: int = len(MAHAL_FEATURES), level: float = 0.99) -> float:
    """Σ 를 n 개 휴식으로 추정했을 때 새 휴식 d² 의 예측 구간 문턱값 (Hotelling T², F 분포). n ≤ p 면 NaN."""
    from scipy.stats import f

    if n <= p:
        return np.nan
    return float(p * (n + 1) * (n - 1) / (n * (n - p)) * f.ppf(level, p, n - p))


def _fit_iforests(minutes: pd.DataFrame, train_days: set, bl: PersonalBaseline, st: BaselineSettings):
    from sklearn.ensemble import IsolationForest

    measured = (~minutes["day_baseline_fallback"].fillna(False).astype(bool) if "day_baseline_fallback" in minutes
                else pd.Series(True, index=minutes.index))   # 대체 기준선 날은 뺀다 (맨 위 ④)
    if "test_set_minute" in minutes:   # 시험 날·시험 세트 구간의 분도 뺀다 (맨 위 ④, PR #106 리뷰)
        measured &= ~minutes["test_set_minute"].fillna(False).astype(bool)
    m = minutes[minutes["segment"].isin([WORK, REST_LATE]) & minutes["usable"].astype(bool)
                & _dates(minutes["date"]).isin(train_days) & measured]
    X = if_features(m, bl)
    ok = X.notna().all(axis=1)
    models, counts, medians, maxima = {}, {}, {}, {}
    work = m["segment"].eq(WORK)
    for g in GRADES:
        sel = ok & (m["grade"] == g)
        xg = X[sel]
        counts[g] = len(xg)
        if len(xg) >= st.if_min_minutes:
            models[g] = IsolationForest(n_estimators=st.if_trees, contamination=st.if_contamination,
                                        random_state=st.seed).fit(xg.to_numpy())
            hw = X.loc[sel & work, "hr_excess"]   # 기준은 표시하는 분(작업)과 같은 분으로
            if len(hw):
                medians[g], maxima[g] = float(hw.median()), float(hw.max())
    return models, counts, medians, maxima


def if_flags(minutes: pd.DataFrame, bl: PersonalBaseline) -> pd.Series:
    """작업(WORK) 1분마다 '움직임에 비해 심박이 높음' 표시 (True/False). minutes 는 day_baseline_hr 열이 있는 하루 1분 요약.
    (그 등급 모델이 이상(−1) 또는 hr_excess 가 작업 분 최댓값 초과) 이고 hr_excess 가 작업 분 중앙값보다 높을 때만 True.
    그 등급 작업 분 중앙값이 없으면(학습 분이 휴식 후반뿐) 표시하지 않는다."""
    flags = pd.Series(False, index=minutes.index)
    if not bl.models or minutes.empty:
        return flags
    m = minutes[minutes["segment"].eq(WORK) & minutes["usable"].astype(bool)]
    X = if_features(m, bl)
    ok = X.notna().all(axis=1)
    for g, model in bl.models.items():
        xg = X[ok & (m["grade"] == g)]
        if xg.empty:
            continue
        hx = xg["hr_excess"].to_numpy()
        odd = (model.predict(xg.to_numpy()) == -1) | (hx > bl.if_hr_max.get(g, np.inf))
        high = hx > bl.if_hr_median.get(g, np.inf)
        flags.loc[xg.index] = odd & high
    return flags


def if_cautions(minutes: pd.DataFrame, bl: PersonalBaseline, settings: BaselineSettings | None = None) -> list[pd.Timestamp]:
    """하루 1분 요약 → IF '주의' 시각 목록. 최근 caution_window_min 분(지금 분 포함, 시각으로 셈) 중 표시된 분이
    caution_min_flags 개 이상이면 그 분에 주의. 주의가 이어지는 동안은 첫 분 하나만 남긴다."""
    st = settings or BaselineSettings()
    flags = if_flags(minutes, bl)
    if not flags.any():
        return []
    # 시각 기준 rolling 창 (now − 5분, now] = 지금 분 포함 최근 5분. 폰도 '최근 5분 창 안의 수'로 센다 (PR #97 추가 리뷰 5번)
    s = pd.Series(flags.to_numpy(dtype=float), index=pd.DatetimeIndex(pd.to_datetime(minutes["minute"]))).sort_index()
    hit = s.rolling(f"{st.caution_window_min}min").sum() >= st.caution_min_flags
    start = hit & ~hit.shift(fill_value=False)
    return [pd.Timestamp(x) for x in hit.index[start.to_numpy()]]


def keep_window_minutes(frames: list[pd.DataFrame], work_days: list, st: BaselineSettings) -> list[pd.DataFrame]:
    """날짜별 1분 요약 목록에서 학습 기간(window_days) 안의 날짜만 남긴다. learn_baseline 도 그 날짜만 쓰므로 결과는
    같고, 날마다 다시 학습할 때 쌓이는 양만 줄인다 (PR #87 리뷰 7번·#97 리뷰)."""
    keep = window_days(work_days, st)
    return [f for f in frames if len(f) and _dates(f["date"]).iloc[0] in keep]


CAUTION_LUNCH, CAUTION_LAST = "점심 전", "마지막 휴식 뒤"   # 휴식에 적지 못한 주의의 이유


def place_cautions(events: pd.DataFrame, cautions: list[pd.Timestamp], lunch_at: pd.Timestamp | None = None
                   ) -> tuple[dict, list[tuple[pd.Timestamp, str]]]:
    """주의마다 적을 휴식을 정한다: 주의 뒤 첫 휴식(rest_time ≥ 주의 시각). lunch_at(점심 경계)을 주면 그 전에 난
    주의는 그 전 휴식에만 (점심을 넘기지 않음, 맨 위 설명). ({휴식 index: [주의]}, [(못 적은 주의, 이유)])
    못 적은 주의는 버리지만 콘솔·근무일 요약(if_caution_dropped)에 남긴다 (PR #101 리뷰)."""
    placed: dict = {}
    dropped: list[tuple[pd.Timestamp, str]] = []
    times = pd.to_datetime(events["rest_time"]) if len(events) else pd.Series(dtype="datetime64[ns]")
    for c in cautions:
        nxt = times[times >= c]
        why = CAUTION_LAST
        if lunch_at is not None and not pd.isna(lunch_at) and c < lunch_at:
            if len(nxt) and not (nxt < lunch_at).any():
                why = CAUTION_LUNCH
            nxt = nxt[nxt < lunch_at]
        if len(nxt):
            placed.setdefault(nxt.idxmin(), []).append(c)
        else:
            dropped.append((c, why))
    return placed, dropped


def format_dropped(dropped: list[tuple[pd.Timestamp, str]]) -> str:
    """못 적은 주의 → 'HH:MM(점심 전),HH:MM(마지막 휴식 뒤)'. 없으면 ''."""
    return ",".join(f"{c:%H:%M}({why})" for c, why in dropped)


def mark_next_rest(events: pd.DataFrame, cautions: list[pd.Timestamp],
                   lunch_at: pd.Timestamp | None = None) -> pd.DataFrame:
    """주의가 난 뒤 첫 휴식의 if_caution 열에 주의 시각 'HH:MM' 을 적는다 (어느 휴식인지는 place_cautions)."""
    ev = events.copy()
    ev["if_caution"] = ""
    if ev.empty or not cautions:
        return ev
    placed, _ = place_cautions(ev, cautions, lunch_at)
    for i, cs in placed.items():
        ev.at[i, "if_caution"] = ",".join(f"{c:%H:%M}" for c in cs)
    return ev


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


def _mahal_residual(bl: PersonalBaseline, row: dict) -> np.ndarray | None:
    """특징 3개의 잔차(값 − expected). Σ·칸 값·특징 중 하나라도 없으면 None."""
    if bl.cov is None:
        return None
    e = expected(bl, row.get("slot") or "", row.get("departure_hrr_pct"))
    if e is None:
        return None
    r = dict(row)
    rr = r.get("rmssd_ratio")
    r["ln_rmssd_ratio"] = np.log(rr) if rr is not None and not pd.isna(rr) and rr > 0 else np.nan
    x = np.array([r.get(k, np.nan) - e.get(k, np.nan) for k in MAHAL_FEATURES], dtype=float)
    return None if np.isnan(x).any() else x


def mahalanobis_d2(bl: PersonalBaseline, row: dict) -> float:
    """휴식 1행의 마할라노비스 d² (잔차 = 값 − expected). Σ 나 특징이 없으면 NaN."""
    x = _mahal_residual(bl, row)
    return np.nan if x is None else float(x @ np.linalg.inv(np.array(bl.cov)) @ x)


def mahalanobis_worse(bl: PersonalBaseline, row: dict) -> bool:
    """위험 방향인지: 표준화 잔차(잔차 ÷ √Σ 대각) 합이 음수. 세 특징 모두 클수록 좋은 지표다."""
    x = _mahal_residual(bl, row)
    if x is None:
        return False
    return bool((x / np.sqrt(np.diag(np.array(bl.cov)))).sum() < 0)


def _trend_hit(points: list[tuple[float, float]], k: str, bst: BaselineSettings) -> str:
    """points: 그날 판정 휴식의 (값, 기대 값) 순서대로, 마지막이 지금 휴식. 걸리면 이유, 아니면 ''."""
    def ok(v, e):
        return v is not None and e is not None and not pd.isna(v) and not pd.isna(e) and e != 0

    # 판정 휴식 수는 모두 세고, 하락은 그 지표 값이 있는 휴식끼리 본다. 지금 휴식에 값이 없으면 보지 않는다
    if len(points) < bst.trend_min_rests or not ok(*points[-1]):
        return ""
    ratios = [v / e for v, e in points if ok(v, e)]
    if len(ratios) < bst.trend_drops + 1:
        return ""
    d = DIRECTIONS.get(k, 1)
    tail = ratios[-(bst.trend_drops + 1):]
    falling = all((b - a) * d < 0 for a, b in zip(tail, tail[1:]))
    change = (ratios[-1] - ratios[0]) / abs(ratios[0]) * d
    if falling and round(change, 9) <= -bst.trend_drop:
        return f"{k} {bst.trend_drops}번 연속 하락, 첫 휴식 대비 {change:+.0%}"
    return ""


def judge_personal(events: pd.DataFrame, bl: PersonalBaseline | None,
                   settings: RecoverySettings | None = None,
                   baseline_settings: BaselineSettings | None = None) -> pd.DataFrame:
    """학습 기간이 끝난 판정 가능한 휴식을 개인 기준선으로 판정한다 (회복 규칙 · 마할라노비스 · 추세, 맨 위 설명).
    events 는 한 작업자의 하루 휴식 요약(시간 순)이다. 추세 규칙이 그날 판정한 휴식만 보기 때문이다.
    학습 중·판정 못 하는 휴식은 그대로 둔다. 기준선이 없으면(근무 종료 뒤 학습 전) verdict 를 비우고 이유를 적는다.
    오프라인이라 취소를 모르므로 후보 = '알림'. mahal_d2·triggers 열은 늘 만든다 (CSV 열을 날마다 같게).
    시험 세트(test_set, 수집 데이터만)는 회복 규칙·마할라노비스로 판정해 기록하되, 추세 규칙의 판정 휴식 순서에 넣지 않고
    IF 주의도 받지 않는다(다음 판정 휴식으로 넘김). 부하가 표준과 달라 기대 값 대비 비율이 달라지기 때문이다 (PR #106 리뷰).
    작업 뒤 휴식(after_work, 긴 작업 세트의 작업 20분 + 오르기 뒤 회복, 수집 데이터만)도 같은 이유로 똑같이 다룬다
    (PR #123 리뷰 1번: 표준 세트로 배운 기준선과 비교하면 원래 느린 회복이 추세 후보를 만들 수 있음).
    예외로 과부하 날(그날 작업 뒤 휴식이 trend_overload_after_work 번 이상)은 작업 뒤 휴식도 추세 순서에 넣는다
    (11-23 팀 회의: 과부하 날로 추세 규칙을 시험한다). 학습·IF 주의에서 빼는 것은 그대로다."""
    st = settings or RecoverySettings()
    bst = baseline_settings or BaselineSettings()
    ev = events.copy()
    # 시험 세트 휴식은 추세에 넣지 않으므로 과부하 날을 셀 때도 뺀다. 안 빼면 평일 긴 작업 세트(작업 뒤 1번) + 부하 긴
    # 시험 세트 휴식 1번으로 과부하 날이 된다 (PR #134 리뷰 2번)
    if "after_work" in ev:
        test_col = ev["test_set"] if "test_set" in ev else pd.Series("", index=ev.index)
        plain = ~test_col.map(lambda v: isinstance(v, str) and v != "")
        n_after = int((ev["after_work"].map(is_true) & plain).sum())
    else:
        n_after = 0
    overload = bst.trend_overload_after_work > 0 and n_after >= bst.trend_overload_after_work
    if "mahal_d2" not in ev:
        ev["mahal_d2"] = np.nan
    for col in ("triggers", "if_caution"):
        if col not in ev:
            ev[col] = ""
        ev[col] = ev[col].fillna("")
    todo = ev["judgeable"].fillna(False).astype(bool) & ev["verdict"].fillna("").eq("")   # 학습 중·보류 등은 verdict 가 있음
    judged: list[tuple[dict, dict]] = []   # 그날 판정한 휴식 (행, 기대 값), 추세 규칙용
    carry: list[str] = []                  # 판정 못 한 휴식에서 넘어온 IF 주의 시각 (PR #97 리뷰)
    carry_am = False                       # 넘기는 주의가 오전 휴식에서 왔는지 (점심을 넘기지 않음, PR #97 추가 리뷰)
    for i in ev.index:
        slot_i = ev.at[i, "slot"] if "slot" in ev else ""
        slot_i = "" if pd.isna(slot_i) else slot_i
        if carry and carry_am and slot_i != AM:
            ev.at[i, "notes"] = "; ".join([n for n in str(ev.at[i, "notes"] or "").split("; ") if n]
                                          + [f"점심 전 IF 주의 {','.join(carry)} → 점심 뒤로 넘기지 않음"])
            carry = []
        test_i = "test_set" in ev and isinstance(ev.at[i, "test_set"], str) and ev.at[i, "test_set"] != ""
        after_i = "after_work" in ev and is_true(ev.at[i, "after_work"])
        odd_i = "시험 세트라" if test_i else ("작업 뒤 휴식이라" if after_i else "")   # 부하가 표준과 다른 휴식 (이유 문구)
        own = [c for c in str(ev.at[i, "if_caution"]).split(",") if c]
        tags = carry + [c for c in own if c not in carry]
        ref = None
        if todo[i] and bl is not None:
            row = ev.loc[i].to_dict()
            ref = expected(bl, row.get("slot") or "", row.get("departure_hrr_pct"))
        if ref is None:   # 이 휴식은 개인 기준선으로 판정하지 않음 → 주의는 다음 휴식으로 넘김
            if tags:
                carry, carry_am = tags, slot_i == AM
                ev.at[i, "if_caution"] = ",".join(tags)
                ev.at[i, "notes"] = "; ".join([n for n in str(ev.at[i, "notes"] or "").split("; ") if n]
                                              + [f"IF 주의 {','.join(tags)} → 이 휴식은 판정 못 해 다음 휴식으로 넘김"])
            if not todo[i]:
                continue
        elif odd_i and tags:   # 시험 세트·작업 뒤 휴식은 주의를 받지 않고 다음 판정 휴식으로 넘긴다 (PR #106·#123 리뷰)
            carry, carry_am = tags, slot_i == AM
            ev.at[i, "if_caution"] = ",".join(tags)
            ev.at[i, "notes"] = "; ".join([n for n in str(ev.at[i, "notes"] or "").split("; ") if n]
                                          + [f"IF 주의 {','.join(tags)} → {odd_i} 다음 휴식으로 넘김"])
            tags = []
        else:
            carry = []
            ev.at[i, "if_caution"] = ",".join(tags)
        notes = [n for n in str(ev.at[i, "notes"] or "").split("; ") if n and n != NO_REFERENCE_NOTE]
        hits: list[str] = []
        if bl is None:
            verdict, why = "", ["개인 기준선 아직 없음 (근무 종료 뒤 학습, 다음 근무일부터 판정)"]
        else:
            if ref is None:
                verdict, why = "", [f"이 시간대({row.get('slot') or '칸 없음'}) 개인 기준값 없음 "
                                    f"(학습 휴식 {bl.slot_n.get(row.get('slot') or '', 0)}개)"]
            else:
                rst = st
                why = []
                if tags:   # IF 주의 뒤 첫 판정 휴식: 회복 규칙 기준을 낮춘다
                    rst = replace(st, rule_drop=min(st.rule_drop, bst.caution_rule_drop))
                    why.append(f"IF 주의 {','.join(tags)} → 회복 규칙 기준 {rst.rule_drop:.0%}")
                verdict, w = judge(row, ref, rst)
                if not verdict and tags:   # 판정 지표를 못 구했으면 주의도 다음 휴식으로 넘긴다
                    carry, carry_am = tags, slot_i == AM
                    why.append(f"IF 주의 {','.join(tags)} → 판정 지표를 못 구해 다음 휴식으로 넘김")
                if verdict == CANDIDATE:
                    hits.append(RULE)
                    why.append("개인 " + w)
                elif w:
                    why.append(w)
                d2 = mahalanobis_d2(bl, row)
                ev.at[i, "mahal_d2"] = d2
                if verdict and not np.isnan(d2) and d2 > bl.mahal_threshold and mahalanobis_worse(bl, row):
                    hits.append(MAHAL)
                    why.append(f"마할라노비스 d² {d2:.1f} > {bl.mahal_threshold:.2f}")
                trend_odd = odd_i and not (after_i and not test_i and overload)   # 과부하 날의 작업 뒤 휴식은 넣음
                if verdict and trend_odd:   # 시험 세트·작업 뒤 휴식은 부하가 달라 추세 순서에 넣지 않는다 (PR #106·#123 리뷰)
                    why.append(f"{odd_i} 추세 규칙에 안 넣음")
                elif verdict:   # 판정 지표를 구한 휴식만 추세에 넣는다
                    if odd_i:
                        why.append(f"과부하 날(작업 뒤 휴식 {n_after}번)이라 작업 뒤 휴식도 추세 규칙에 넣음")
                    judged.append((row, ref))
                    for k in st.rule_metrics:
                        t = _trend_hit([(r.get(k), e.get(k)) for r, e in judged], k, bst)
                        if t:
                            hits.append(TREND)
                            why.append("추세: " + t)
                            break
                if hits:
                    verdict = CANDIDATE
        ev.at[i, "verdict"] = verdict
        ev.at[i, "alerted"] = ALERT_SENT if verdict == CANDIDATE else (ALERT_NONE if verdict else "")
        ev.at[i, "triggers"] = ";".join(hits)
        ev.at[i, "notes"] = "; ".join(notes + why)
    return ev

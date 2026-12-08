"""휴식 요약(recovery_events) 만들기 — step-plan 13단계 3-1번, 회복 판정과 학습 기간.

휴식 창마다 1행. 회복 시작·출발 심박·회복 지표·품질·판정을 구한다. 폰 Kotlin 이식의 기준이다.
회복 시작(walk_stop)·출발 심박(departure_peak)·1분·3분 심박(hr_at)·회복 비율(recovery_fraction)·절반 회복 시간
(time_to_target)은 계단 세트 분석(resilience/metrics.py)과 같은 함수를 쓴다. 지표 정의는 분석설계_결정사항 2절.

13-A 판정과 직업군 기준값은 이 파일의 정의(근무 시작 기준선 뒤 90초 중앙값 등)로 만든다. 계단 세트 분석의
세트요약·현황판 값(set_metrics, 세트마다 안정 앉음 마지막 3분 평균)은 문헌 비교·현황판용이라 기준값을 만드는 데 쓰지 않는다
(PR #79 리뷰: 같은 세트도 1분 회복 비율이 0.66 / 0.67 처럼 달라 기준값과 판정 값이 다른 정의면 판정이 기운다).

휴식 하나를 채점하는 순서 (step-plan 13단계 "만들 것: 13-A", 앞에서 걸리면 뒤는 보지 않음)
  1. 휴식 창 HR 줄의 절반 이상이 미착용(−3) → '보류', 보류 이유 '미착용' (MEASUREMENT_POOR 로 세지 않음).
     워치를 벗으면 가속도도 끊겨 회복 시작을 못 찾으므로 회복 시작보다 먼저 본다 (PR #79 리뷰)
  2. 회복 시작 = 휴식 창(T − 2분 ~ T + 7분) 안에서 걷기가 끝나고 60초(walk_still_s) 동안 다시 걷지 않은 첫 지점
     (2초 가속도 SD > 300 이 2칸 이상 이어진 구간의 끝). 그런 지점이 없으면 마지막 걷기 끝. 걷기가 없으면 '휴식 미확인'.
     라벨 휴식(계단 세트)은 버튼 + 60초까지만 찾는다 (rests_from_labels)
     수집 분석 안전망(recovery_events.py --search-before-min, 2026-11-25)을 켜면 시간표 휴식도 창에 걷기가 없을 때 창 앞
     몇 분 안 마지막 걷기 끝을 쓴다 (notes "창 앞에서 찾음"). 제품 규칙이 아니므로 제품 성능을 셀 때는 그 휴식을 뺀다
  3. 채점 구간 = 회복 시작 ~ min(회복 시작 + 5분 10초, 휴식 창 끝). 회복 시작이 T + 1분 50초보다 늦으면 남은 시간만
     채점한다(부분 채점, partial). 남은 시간이 hr_1min_s + hr_1min_halfwidth_s(65초) 미만이면 1분 심박을 못 구하므로 '휴식 미확인'
  4. 채점 구간 유효 IBI 70% 미만 → '보류', 보류 이유 '접촉'(상태·범위 통과도 70% 미만) /
     '박동 불규칙'(상태·범위는 통과했는데 ±20% 급변에서 떨어짐). 이 비율은 회복 시작 + 60초(quality_skip_s)부터 센다
     (2026-12-08, quality_gate): 강한 부하 뒤 워치가 IBI 를 늦게 잡는 첫 1분은 RMSSD(+2분~)에도 안 쓰는데 보류만 냈다.
     건너뛰고 60초(quality_min_s)도 안 남는 부분 채점은 채점 구간 전체로 센다. 지표와 recovery_ibi_valid_ratio 열은 그대로
  5. 근무 시작 기준선이 없음(기준선 구간 없음 / 유효 HR 없음) → 대체 기준선(fallback_baseline: 본인 앞 근무일들의
     근무 시작 기준선 중앙값, anomaly/baseline.py start_baseline_fallback)이 있으면 그것으로 계산하고 baseline_source '대체',
     notes "대체 기준선". 기준선 HR 은 있고 RMSSD 만 없으면 RMSSD 만 대체(baseline_source 'RMSSD 대체').
     대체 기준선도 없으면(첫날 등) verdict 빈칸, notes "근무 시작 기준선 없음 → 회복 판정 보류" (step-plan 13단계
     "근무 시작 기준선" 2·3번). 품질 보류가 아니라 MEASUREMENT_POOR 로 세지 않는다.
     대체 기준선으로 계산한 휴식은 판정은 하지만 학습 기간 셈과 개인 기준선 학습에는 넣지 않는다 (판정 지표가 그날
     실제 안정 상태가 아닌 다른 날 값에 기대므로)
  6. 출발 %HRR < 30 (직전 작업이 가벼움) → '부하 미달'
  7. 그 휴식 시간대 칸(slot)의 기준값(reference) 대비 판정 지표 하나라도 20% 이상 나쁨 → '후보', 아니면 '정상'.
     기준값이 없거나, 그 칸의 기준값이 없거나, 판정 지표를 하나도 못 구하면 verdict 를 비우고 notes 에 이유를 적는다.
     다른 칸 값을 끌어다 쓰지 않는다 (PR #79 리뷰: 근무 시작 기준선과 비교하면 오후 회복 비율이 20% 가까이 낮게 나와,
     직업군 기준값도 오전 / 점심 직후 / 오후 칸마다 둔다)

학습 기간 (2026-11-16 팀 결정, step-plan 13단계)
  개인 기준선이 쌓이기 전에는 회복 판정으로 알리지 않는다. 판정 가능한 휴식(judgeable: 위 1~6에 걸리지 않고 판정 지표를
  하나 이상 구함)이 learning_rests 번 쌓일 때까지는 verdict 를 '학습 중', alerted 를 '없음'으로 두고 지표만 기록한다
  (apply_learning, PR #81 검토). 기준값이 없거나 그 칸 기준값이 없어 비운 휴식은 센다(학습 기간에는 기준값이 없는 게
  보통). 그동안 알림은 상시 감시(최소 안전선·맥박 소실·SOS·기기 사유)만 낸다. 직업군 기준선은 기업에 적용해 현장 데이터가 충분히 모인 뒤에 쓴다 (anomaly/reference.py)
  alerted 는 앱의 10초 취소 흐름 결과다. 오프라인에서는 취소를 알 수 없으므로 후보 = '알림', 나머지 = '없음'으로 둔다

열 (휴식 1행)
  rest_no, slot            그날 몇 번째 휴식, 시간대 칸(AM / POST_LUNCH / PM). 라벨 휴식은 버튼 시각으로 정한다
                           (label_lunch_at 12:00 전 = AM, 그 뒤 첫 휴식 = POST_LUNCH, 다음부터 = PM, rests_from_labels)
  rest_time                휴식 시각 T (시간표) / 휴식 버튼 시각 (라벨)
  recovery_start, start_offset_s   회복 시작과 T 에서 떨어진 초 (앞이면 음수)
  scored_s, partial        채점한 초, 부분 채점 여부
  baseline_source          기준선 출처: '근무 시작' / '대체'(HR·RMSSD 모두 대체 기준선) / 'RMSSD 대체' / ''(기준선 없음·그 전에 끝남)
  baseline_hr, baseline_rmssd      그날 첫 기준선 구간 마지막 90초 (근무 시작 기준선). 라벨 방식도 세트마다의 안정 앉음이 아니라
                           첫 것 하나와 비교한다 (제품 규칙, 분석설계 8-3). 오후 보정(시간대 칸 δ)은 13-B
  departure_hr, departure_source, departure_hrr_pct   출발 심박(회복 시작 −10 ~ +30초 최고), 출처 hr / ibi, 출발 %HRR
  hr_1min, hr_3min         회복 시작 +60초 / +180초 ±5초 유효 HR 중앙값
  hrr60                    출발 심박 − hr_1min
  frac_1min, frac_3min     (출발 − hr_1min) / (출발 − 기준선), (출발 − hr_3min) / (출발 − 기준선). 상승폭 10bpm 미만이면 빈칸
  drop_1_3                 hr_1min − hr_3min
  recovery_ibi_valid_ratio, recovery_ibi_range_ratio   채점 구간 박동 중 유효(±20% 통과) / 상태·범위 통과 비율.
                           채점 구간 전체 값이다. 품질 보류는 회복 +60초부터 센 값(quality_gate)으로 하므로, 이 값이 70% 미만이어도
                           보류가 아닐 수 있다 (2026-12-08)
  recovery_rmssd, rmssd_ratio      회복 2분 ~ 채점 끝 RMSSD, ÷ 기준선 RMSSD
  half_recovery_s          (출발 − 기준선)의 절반만큼 내려온 시각까지 초. 못 내려오면 빈칸
  half_recovery_over_s     심박이 채점 끝 30초까지 찍혔는데 절반까지 못 내려왔을 때 채점한 초 ("310초 초과" = 310).
                           심박이 끝까지 없어 모르는 경우는 빈칸 + notes
  rest_end_hr              휴식 끝 30초 유효 HR 중앙값
  spo2                     휴식 안 성공한 마지막 SpO2 (status 2, 값 > 0. 폰 WatchVitals 와 같음). 판정에 안 씀
  score_acc_sd_median, rest_acc_sd_median   채점 구간 / 휴식 전체(T − 2분 ~ 휴식 끝)의 10초 가속도 SD 중앙값
  rest_active_ratio        휴식 전체 10초 칸 중 '활동'(SD ≥ accel.grade_edges 뒤 값, 1분 요약 등급 2) 비율.
                           조용히 쉰 휴식과 돌아다닌 휴식을 가르는 기록용, 판정에 안 씀 (PR #79 리뷰)
  hold_reason, verdict, alerted, notes
  test_set                 시험 세트이면 그 세트 ID 나 일차 (예: P1_L2_1, T1). 수집 데이터에서 현황판에도 쓰지 않는
                           일차(config excel.skip_days: 시범·가벼운 부하 L1·L2)다. 판정은 그대로 하지만 학습 기간 셈과
                           개인 기준선 학습에는 넣지 않는다 (11-19 결정: 표준 부하가 아닌 시험 세트가 기준선을 흔들지 않게).
                           부르는 쪽(recovery_events.py)이 채운다. 제품에는 없다
  after_work               '작업 뒤' 휴식인지 (True/False). 수집 데이터에서 부하 블록이 windows.after_work_load_s(기본 600초)
                           이상인 세트의 휴식이다 (11-20~ 긴 작업 세트: 작업 20분 + 오르기 뒤 회복, 과부하 날). 표준 세트·연속
                           세트의 부하(오르기 1분 40초~3분 20초)는 걸리지 않는다. 판정·추세 순서에는 넣되, 학습 기간 셈과
                           개인 기준선 학습에는 넣을지 팀이 정할 때까지 넣지 않는다 (수집계획 '아직 정할 것').
                           부르는 쪽(recovery_events.py)이 채운다. 제품에는 없다
  judgeable                판정 가능한 휴식인지 (위 순서 1~6에 걸리지 않고 판정 지표를 하나 이상 구함). 학습 기간 셈과 직업군
                           기준값 세트 고르기에 쓴다. 기준값이 없어 verdict 를 비운 휴식도 True
  learning_count           이 휴식까지 쌓인 판정 가능한 휴식 수 (apply_learning)
"""
from __future__ import annotations

from dataclasses import dataclass, field

import numpy as np
import pandas as pd

from resilience.ibi import apply_filters, extract_beats, ratios, rmssd
from resilience.metrics import (ACC_GRADE_EDGES, OFF_BODY_STATUS, _between, acc_std_bins, baseline_hr_or_ibi,
                                NO_ACC, REFIND, departure_peak, departure_window, hr_at, hr_series, load_hrr_pct, recovery_fraction,
                                recovery_start, refind_note, time_to_target)

from .schedule import AM, BASELINE, LUNCH, PM, POST_LUNCH, REST_LATE, REST_WINDOW, SLOTS, SPO2, WORK, Interval

NORMAL, CANDIDATE, HOLD, LOW_LOAD, NO_REST = "정상", "후보", "보류", "부하 미달", "휴식 미확인"
LEARNING = "학습 중"
NO_REFERENCE_NOTE = "기준값 없음 (정상/후보 판정 안 함)"   # judge 가 기준값 없이 남기는 말 (baseline.judge_personal 이 지움)
VERDICTS = [NORMAL, CANDIDATE, HOLD, LOW_LOAD, NO_REST, LEARNING]
HOLD_CONTACT, HOLD_IRREGULAR, HOLD_OFF_WRIST = "접촉", "박동 불규칙", "미착용"
ALERT_NONE, ALERT_CANCELLED, ALERT_SENT = "없음", "취소", "알림"
EARLY_GAP_S = 3   # 수집 안전망: 창 앞에서 찾은 걷기 끝 ~ 휴식 창 시작 사이에 가속도가 이 초 넘게 비면 측정 쉼으로 적는다


def acc_gaps(rows: pd.DataFrame, start: pd.Timestamp, end: pd.Timestamp, min_gap_s: float = EARLY_GAP_S) -> tuple[int, float]:
    """start ~ end 사이 가속도가 min_gap_s 넘게 빈 곳 (개수, 합한 초).

    start 바로 뒤와 end 를 걸친 빈 곳도 센다: start 와 end 뒤 첫 가속도 줄(없으면 end)을 양 끝으로 넣는다.
    """
    t = rows.loc[rows["acc_x"].notna() & (rows["t"] > start), "t"].sort_values()
    inside, after = t[t <= end], t[t > end]
    edges = pd.concat([pd.Series([start]), inside, pd.Series([after.iloc[0] if len(after) else end])], ignore_index=True)
    d = edges.diff().dt.total_seconds().iloc[1:]
    big = d[d > min_gap_s]
    return int(len(big)), float(big.sum())

# 판정 지표의 좋은 방향 (+1 = 클수록 좋음, −1 = 작을수록 좋음)
DIRECTIONS = {"rmssd_ratio": 1, "frac_1min": 1, "frac_3min": 1, "hrr60": 1, "drop_1_3": 1, "half_recovery_s": -1}

COLUMNS = ["rest_no", "slot", "rest_time", "recovery_start", "start_offset_s", "scored_s", "partial",
           "baseline_source", "baseline_hr", "baseline_rmssd", "departure_hr", "departure_source", "departure_hrr_pct",
           "hr_1min", "hr_3min", "hrr60", "frac_1min", "frac_3min", "drop_1_3",
           "recovery_ibi_valid_ratio", "recovery_ibi_range_ratio", "recovery_rmssd", "rmssd_ratio",
           "half_recovery_s", "half_recovery_over_s", "rest_end_hr", "spo2",
           "score_acc_sd_median", "rest_acc_sd_median", "rest_active_ratio",
           "hold_reason", "verdict", "alerted", "test_set", "after_work", "judgeable", "learning_count", "notes"]
# if_caution_dropped: 휴식에 적지 못한 IF 주의 'HH:MM(점심 전)' 등 (baseline.place_cautions, 개인 기준선 판정 때만)
DAY_COLUMNS = ["shift_start", "baseline_hr", "baseline_rmssd", "lunch_start", "rests",
               *[f"n_{v}" for v in VERDICTS], "if_caution_dropped"]


@dataclass(frozen=True)
class Rest:
    """채점할 휴식 하나."""
    t: pd.Timestamp        # 휴식 시각 T
    lo: pd.Timestamp       # 회복 시작을 찾는 창 시작 (T − 2분)
    hi: pd.Timestamp       # 휴식 창 끝 = 채점 상한 (T + 7분, 라벨 휴식은 휴식 블록 끝이 더 이르면 그 시각)
    end: pd.Timestamp      # 휴식 끝 (T + m / 휴식 블록 끝). 휴식 끝 심박·SpO2 를 여기까지 본다
    slot: str = ""
    search_hi: pd.Timestamp | None = None   # 회복 시작을 찾는 창 끝. 없으면 hi (시간표 휴식)
    refind_lo: pd.Timestamp | None = None   # 라벨 휴식: 창에 걷기가 없을 때 다시 찾는 시작 = 바로 앞 부하 블록 시작
                                            # (metrics.recovery_start, 세트 분석 anchor_recovery 와 같은 규칙, PR #135 리뷰).
                                            # 시간표 휴식은 None (T − 2분 창 그대로, 제품 규칙). 수집 분석 안전망
                                            # (rests_from_schedule early_search_s, recovery_events.py --search-before-min)일 때만
                                            # 창 시작 − early_search_s
    early: bool = False                     # 수집 안전망으로 만든 시간표 휴식 (refind_lo 가 창 앞). 제품에는 없다


@dataclass
class RecoverySettings:
    score_s: int = 310               # 회복 시작부터 5분 10초 채점
    min_score_s: int | None = None   # 채점할 시간이 이보다 짧으면 휴식 미확인. None = hr_1min_s + hr_1min_halfwidth_s (65초):
                                     # 1분 심박(+60초 ±5초)을 못 구하면 HRR60·1분 회복 비율이 비어 판정을 못 함 (PR #79 리뷰)
    window_before_s: int = 120       # 라벨 휴식의 창: 버튼 − 2분 ~
    window_after_s: int = 420        # ~ 버튼 + 7분
    label_search_after_s: int = 60   # 라벨 휴식은 회복 시작을 버튼 + 60초까지만 찾는다 (계단 세트 analyze.py 의 anchor_after_s 와 같음).
                                     # 끝까지 찾으면 회복 5분 뒤 걸어 나간 시각이 '마지막 걷기'로 잡힌다 (11-13 P2·P4 오전)
    baseline_tail_s: int = 90        # 기준선 = 구간 마지막 90초
    rest_end_s: int = 30             # 휴식 끝 심박 = 끝 30초
    min_hrr_pct: float = 30.0        # 출발 %HRR 이 이보다 작으면 부하 미달
    ibi_min_valid: float = 0.7       # 채점 구간 유효 IBI 비율 하한 (아니면 보류)
    quality_skip_s: int = 60         # 품질 보류의 유효 IBI 는 회복 시작 + 이 초부터 센다 (2026-12-08). 계단처럼 강한 부하 뒤에는
                                     # 워치가 앉은 뒤 30~55초 IBI 를 못 잡는데, 그 구간 IBI 는 RMSSD(+2분~)에도 안 쓰면서 보류만 냈다.
                                     # 지표 계산과 recovery_ibi_valid_ratio 열(채점 구간 전체)은 그대로다. 0 이면 예전처럼 전체로
    quality_min_s: int = 60          # 건너뛰고 남는 구간이 이보다 짧으면(부분 채점) 건너뛰지 않고 채점 구간 전체로 본다
    off_wrist_ratio: float = 0.5     # 휴식 창 HR 줄 중 미착용 비율이 이 이상이면 보류(미착용)
    rule_metrics: tuple[str, ...] = ("rmssd_ratio", "frac_1min")   # 회복 규칙 판정 지표 (임시, 32세트로 정함)
    rule_drop: float = 0.20          # 기준값 대비 이만큼 나쁘면 후보 (임시값)
    spo2_ok_status: int = 2          # SDK SpO2 측정 완료 (폰 WatchVitals.SPO2_STATUS_VALID)
    label_lunch_at: str = "12:00"    # 라벨 휴식의 칸: 이 시각 전 = 오전, 뒤 첫 휴식 = 점심 직후, 그다음 = 오후.
                                     # 제품 시간표 방식(schedule.py: 점심 끝 ~ 점심 뒤 첫 휴식 끝 = POST_LUNCH)과 같은 뜻.
                                     # 15:30 긴 작업 세트는 표준 부분 휴식이 점심 직후, 작업 뒤 휴식이 오후다 (PR #123 리뷰 2번:
                                     # 11-20에 17:00 시각 기준으로 바꿨다가 되돌림)
    learning_rests: int = 12         # 학습 기간 = 판정 가능한 휴식 이만큼 (임시값: 하루 휴식이 기본값 50분/10분이면 약 8번이라
                                     # 하루 반, 현장 시간표 1시간 40분/20분이면 4번이라 3근무일.
                                     # 매일 한 세트 데이터로 기준선이 안정되는 휴식 수를 보고 정한다)


def quality_gate(score_beats: pd.DataFrame, stop: pd.Timestamp, score_end: pd.Timestamp,
                 st: RecoverySettings) -> tuple[dict, bool]:
    """품질 보류에 쓰는 유효 IBI 비율 (ratios 결과, 건너뛰었나). score_beats 는 채점 구간(stop ~ score_end) 박동.
    회복 시작 + quality_skip_s 부터 센다. 건너뛰고 남는 구간이 quality_min_s 보다 짧으면 채점 구간 전체로 센다 (2026-12-08)."""
    skip = pd.Timedelta(seconds=max(0, st.quality_skip_s))
    if skip > pd.Timedelta(0) and score_end - (stop + skip) >= pd.Timedelta(seconds=st.quality_min_s):
        return ratios(_between(score_beats, stop + skip, score_end)), True
    return ratios(score_beats), False


def is_true(v) -> bool:
    """True/False 열 값 하나. 휴식 요약 CSV 를 다시 읽으면 문자열 'True'·'False' 나 빈칸(옛 파일)이 온다."""
    return bool(v) if isinstance(v, (bool, np.bool_)) else str(v).strip().lower() == "true"


def rests_from_schedule(intervals: list[Interval], early_search_s: int = 0) -> list[Rest]:
    """day_schedule 구간에서 휴식 목록. T 는 휴식 창에 담긴 rest_at. 휴식 끝 = 휴식 창 뒤로 이어지는 SpO2(T + 7분부터 45초)·
    휴식 후반 구간의 끝 (점심·근무 끝에서 잘리면 거기까지).

    early_search_s > 0 (수집 분석 안전망, 2026-11-25): 휴식 창(T − 2분 ~)에 걷기가 하나도 없으면 창 시작 − early_search_s
    부터 마지막 걷기의 끝을 회복 시작으로 다시 찾는다 (refind_lo, 라벨 휴식의 다시 찾기와 같은 함수). 계단을 계획보다
    일찍 끝내 휴식 창이 열리기 전에 앉은 휴식을 살리려는 것이다 (11-24 HALO 시범 P4: 1초 차이로 휴식 미확인).
    바로 앞 구간(작업) 시작보다 앞은 보지 않는다. 제품(폰 DayPlan·Kotlin 분석기)은 0 그대로다."""
    early = pd.Timedelta(seconds=max(0, early_search_s))
    out = []
    for i, iv in enumerate(intervals):
        if iv.segment != REST_WINDOW:
            continue
        end, j = iv.end, i + 1
        while j < len(intervals) and intervals[j].segment in (SPO2, REST_LATE) and intervals[j].start == end:
            end, j = intervals[j].end, j + 1
        t = iv.rest_at if iv.rest_at is not None else iv.start + pd.Timedelta(minutes=2)
        refind_lo = None
        if early > pd.Timedelta(0):
            refind_lo = iv.start - early
            if i > 0:
                refind_lo = max(refind_lo, intervals[i - 1].start)
            if refind_lo >= iv.start:
                refind_lo = None
        out.append(Rest(t, iv.start, iv.end, end, iv.slot, refind_lo=refind_lo, early=refind_lo is not None))
    return out


def rests_from_labels(intervals: list[Interval], st: RecoverySettings | None = None) -> list[Rest]:
    """segments_from_labels 구간에서 휴식 목록. '휴식' 버튼 시각을 T 로 보고, 창은 T − 2분 ~ min(T + 7분, 블록 끝).
    칸은 시간표 방식처럼 붙인다: label_lunch_at 전 = AM, 그 뒤 첫 휴식 = POST_LUNCH, 다음부터 = PM (PR #79 리뷰, PR #123 리뷰 2번)."""
    st = st or RecoverySettings()
    out = []
    after_lunch = 0
    works = sorted((iv for iv in intervals if iv.segment == WORK), key=lambda iv: iv.start)
    for iv in sorted((iv for iv in intervals if iv.segment == REST_WINDOW), key=lambda iv: iv.start):
        t = iv.start
        if t < pd.Timestamp(f"{t.date()} {st.label_lunch_at}"):
            slot = AM
        else:
            slot = POST_LUNCH if after_lunch == 0 else PM
            after_lunch += 1
        hi = min(t + pd.Timedelta(seconds=st.window_after_s), iv.end)
        search_hi = min(t + pd.Timedelta(seconds=st.label_search_after_s), iv.end)
        # 다시 찾기 시작 = 이 휴식 바로 앞 부하 블록 시작 (세트 분석의 s.load_win[0] 과 같은 블록, segments_from_labels)
        load = [w for w in works if w.start < t]
        out.append(Rest(t, t - pd.Timedelta(seconds=st.window_before_s), hi, iv.end, slot, search_hi,
                        load[-1].start if load else None))
    return out


@dataclass
class _Baseline:
    start: pd.Timestamp | None = None
    hr: float = np.nan
    rmssd: float = np.nan
    notes: list[str] = field(default_factory=list)


def baseline_before(t: pd.Timestamp, intervals: list[Interval], hr: pd.DataFrame, beats: pd.DataFrame,
                    tail_s: int, min_pairs: int, min_ratio: float = 0.5) -> _Baseline:
    """그날 첫 BASELINE 구간(= 근무 시작 기준선)의 마지막 tail_s 초 HR 중앙값·RMSSD. t 전에 끝나야 한다. 없으면 빈 값.
    hr 은 hr_series 전체(usable 열). 유효 워치 HR 비율이 min_ratio(windows.baseline_hr_min_ratio) 미만이면 같은 구간
    유효 박동의 IBI 심박 중앙값을 쓴다 (세트요약과 같은 baseline_hr_or_ibi, PR #80 리뷰).

    제품은 근무 시작 때 한 번만 재고, 오전 휴식은 이것과, 점심 뒤는 시간대 칸 δ(13-B)로 보정해 비교한다 (분석설계 8-3).
    계단 수집은 세트마다 '안정 앉음'을 재지만 수집 프로토콜일 뿐이라 첫 것 하나만 쓴다 (PR #79 리뷰).
    """
    bases = [iv for iv in intervals if iv.segment == BASELINE]
    if not bases or min(bases, key=lambda iv: iv.start).end > t:
        return _Baseline(notes=["앞에 기준선 구간 없음"])
    iv = min(bases, key=lambda iv: iv.start)
    a = max(iv.start, iv.end - pd.Timedelta(seconds=tail_s))
    hw = hr[(hr["t"] >= a) & (hr["t"] < iv.end)]
    bw = _between(beats, a, iv.end)
    r, _ = rmssd(bw, min_pairs)
    h, src, ratio = baseline_hr_or_ibi(hw, bw[bw["valid"]], min_ratio, "median")
    b = _Baseline(iv.start, h, r)
    if src == "ibi":
        b.notes.append(f"기준선 유효 워치 HR {ratio:.0%} → 기준선 HR 은 IBI 심박")
    elif not src:
        b.notes.append("기준선 유효 HR 없음")
    return b


def _check_metrics(ref, where: str) -> dict[str, float]:
    if not isinstance(ref, dict) or not ref:
        raise ValueError(f"{where}: '지표: 값' 꼴이어야 함 (예: rmssd_ratio: 0.6), 받은 것: {ref!r}")
    out = {}
    for k, v in ref.items():
        if k not in DIRECTIONS:
            raise ValueError(f"{where} '{k}': 모르는 지표 (가능: {', '.join(DIRECTIONS)})")
        if isinstance(v, bool) or not isinstance(v, (int, float)) or not np.isfinite(v) or v == 0:
            raise ValueError(f"{where} '{k}': {v!r} — 0 이 아닌 수여야 함")
        out[k] = float(v)
    return out


def check_reference(ref) -> tuple[dict[str, dict[str, float]], bool]:
    """--reference YAML 내용 검사 (PR #79 리뷰). 돌려주는 값: ({칸: {지표: 값}}, 칸별 파일인지).

    칸별: {AM: {rmssd_ratio: 0.6, ...}, POST_LUNCH: {...}, PM: {...}}. 칸 이름은 AM / POST_LUNCH / PM, 일부 칸만 있어도 된다.
    칸 없이 {지표: 값} 만 쓴 파일은 모든 칸에 같은 값을 쓴다 (부르는 쪽이 "칸별 기준값 아님" 경고를 찍는다).
    틀리면 ValueError."""
    if not isinstance(ref, dict) or not ref:
        raise ValueError(f"기준값 파일은 칸별 '{SLOTS[0]}: {{지표: 값}}' 또는 '지표: 값' 꼴이어야 함, 받은 것: {ref!r}")
    keys = set(ref)
    if keys & set(SLOTS):
        bad = keys - set(SLOTS)
        if bad:
            raise ValueError(f"기준값 파일: 칸이 아닌 키 {sorted(bad)} (칸은 {', '.join(SLOTS)}, 칸과 지표를 섞어 쓰지 않음)")
        return {k: _check_metrics(v, f"기준값 {k}") for k, v in ref.items()}, True
    flat = _check_metrics(ref, "기준값")
    return {k: dict(flat) for k in SLOTS}, False


def _by_slot(reference: dict | None) -> dict[str, dict] | None:
    """reference 를 {칸: {지표: 값}} 으로. 이미 칸별이면 그대로, 칸 없는 {지표: 값} 이면 모든 칸에 같은 값."""
    if not reference:
        return None
    if set(reference) <= set(SLOTS):
        return reference
    return {k: reference for k in SLOTS}


@dataclass
class DaySignals:
    """하루 워치 HR(hr_series)과 필터한 박동. 휴식 요약과 근무일 정보가 한 번만 만들어 같이 쓴다 (PR #79 리뷰)."""
    hr: pd.DataFrame
    beats: pd.DataFrame


def day_signals(rows: pd.DataFrame, ibi_cfg: dict) -> DaySignals:
    return DaySignals(hr_series(rows), apply_filters(extract_beats(rows), **ibi_cfg))


def judge(row: dict, reference: dict | None, st: RecoverySettings) -> tuple[str, str]:
    """회복 규칙: 판정 지표 중 하나라도 기준값 대비 rule_drop 이상 나쁘면 후보. (verdict, note)"""
    if not reference:
        return "", NO_REFERENCE_NOTE
    worse, used = [], []
    for k in st.rule_metrics:
        v, ref = row.get(k), reference.get(k)
        if ref is None or v is None or pd.isna(v) or pd.isna(ref) or ref == 0:
            continue
        used.append(k)
        change = (v - ref) / abs(ref) * DIRECTIONS.get(k, 1)   # 음수 = 나빠짐
        # 정확히 20% 나쁜 값(기준 0.7, 값 0.56 → −0.19999999999999987)이 소수 오차로 빠지지 않게 (PR #79 리뷰)
        if round(change, 9) <= -st.rule_drop:
            worse.append(f"{k} {change:+.0%}")
    if not used:
        return "", "판정 지표를 못 구함"
    return (CANDIDATE, "기준 대비 " + ", ".join(worse)) if worse else (NORMAL, "")


def recovery_events(rows: pd.DataFrame, rests: list[Rest], intervals: list[Interval], ibi_cfg: dict,
                    windows: dict, *, birth_year: int | None = None, reference: dict | None = None,
                    settings: RecoverySettings | None = None, signals: DaySignals | None = None,
                    accel_cfg: dict | None = None, baseline_note: str = "",
                    fallback_baseline: tuple[float, float] | None = None) -> pd.DataFrame:
    """원시 줄 + 휴식 목록 → 휴식 1행.

    intervals: 기준선 구간을 찾는 데 쓴다 (day_schedule 또는 segments_from_labels)
    windows: config windows (walk_std, walk_still_s, peak_*, hr_1min_s 등 계단 세트 분석과 같은 값)
    reference: 판정 지표 기준값. 칸별 {칸: {지표: 값}} (직업군 기준선, check_reference 로 검사), 또는 칸 없는 {지표: 값}
               (모든 칸에 같은 값). 없으면 verdict 의 정상/후보를 비운다. 휴식은 자기 칸(slot)의 값과만 비교한다
    signals: day_signals 결과. 없으면 여기서 만든다 (workday_info 와 같이 쓰면 한 번만 만든다)
    accel_cfg: config accel (bin_s·min_samples·grade_edges). 휴식 가속도 기록 열에만 쓴다
    baseline_note: 기준선을 쓴 휴식의 notes 에 붙일 말 (예: 첫 세트를 '제외'로 빼서 남은 첫 기준선을 씀)
    fallback_baseline: 대체 기준선 (HR, RMSSD). 근무 시작 기준선을 재지 못했을 때만 쓴다 (맨 위 순서 5)
    """
    st = settings or RecoverySettings()
    W = windows
    ref_by_slot = _by_slot(reference)
    sig = signals or day_signals(rows, ibi_cfg)
    hr, beats = sig.hr, sig.beats
    hr_ok = hr[hr["usable"]]
    spo2 = pd.to_numeric(rows["spo2"], errors="coerce") if "spo2" in rows else pd.Series(np.nan, index=rows.index)
    spo2_st = pd.to_numeric(rows["spo2_status"], errors="coerce") if "spo2_status" in rows else spo2 * np.nan
    spo2_rows = rows.loc[spo2.gt(0) & spo2_st.eq(st.spo2_ok_status), ["t"]].assign(v=spo2)
    half = W["hr_1min_halfwidth_s"]
    min_score = st.min_score_s if st.min_score_s is not None else W["hr_1min_s"] + half
    acfg = {**{"bin_s": 10, "min_samples": 25}, **(accel_cfg or {})}
    active_sd = float((acfg.get("grade_edges") or ACC_GRADE_EDGES)[1])
    acc = acc_std_bins(rows, acfg["bin_s"], acfg["min_samples"])

    out = []
    for no, r in enumerate(rests, 1):
        notes: list[str] = []
        row = {c: np.nan for c in COLUMNS}
        row.update(rest_no=no, slot=r.slot, rest_time=r.t, recovery_start=pd.NaT, partial=False, baseline_source="", test_set="", after_work=False,
                   departure_source="", hold_reason="", verdict="", alerted="", notes="", judgeable=False)

        # 휴식 끝 심박·SpO2·휴식 가속도는 판정과 상관없이 남긴다
        tail = hr_ok[(hr_ok["t"] >= r.end - pd.Timedelta(seconds=st.rest_end_s)) & (hr_ok["t"] < r.end)]["hr_device"]
        row["rest_end_hr"] = float(tail.median()) if len(tail) else np.nan
        sp = spo2_rows[(spo2_rows["t"] >= r.lo) & (spo2_rows["t"] < r.end)]
        row["spo2"] = float(sp["v"].iloc[-1]) if len(sp) else np.nan
        ra = acc[(acc.index >= r.lo) & (acc.index < r.end)]
        if len(ra):
            row["rest_acc_sd_median"] = float(ra.median())
            row["rest_active_ratio"] = float((ra >= active_sd).mean())

        def finish(verdict: str, why: str = "", hold: str = ""):
            row["verdict"], row["hold_reason"] = verdict, hold
            row["alerted"] = ALERT_SENT if verdict == CANDIDATE else (ALERT_NONE if verdict else "")
            if why:
                notes.append(why)
            row["notes"] = "; ".join(notes)
            out.append(row)

        # 1. 미착용: 벗으면 가속도도 끊겨 회복 시작을 못 찾으므로 먼저 본다 (PR #79 리뷰)
        win_hr = _between(hr, r.lo, r.hi)
        if len(win_hr) and win_hr["hr_device_status"].eq(OFF_BODY_STATUS).mean() >= st.off_wrist_ratio:
            finish(HOLD, "휴식 창 대부분 미착용", HOLD_OFF_WRIST)
            continue

        # 2. 회복 시작
        # 라벨 휴식은 창에 걷기가 없으면 부하 블록 마지막 걷기로 다시 찾는다 (세트 분석과 같은 함수, PR #135 리뷰)
        stop, how = recovery_start(rows, r.lo, r.search_hi or r.hi, W, r.refind_lo)
        if stop is None:
            finish(NO_REST, "휴식 창 안에 가속도 없음 (회복 시작을 찾지 않음)" if how == NO_ACC
                   else "휴식 창 안에서 걷기가 끝난 시각을 못 찾음")
            continue
        if how == REFIND and r.early:
            notes.append(f"휴식 창 {(r.lo - stop).total_seconds():.0f}초 전 걷기 끝 → 창 앞에서 찾음 "
                         "(수집 안전망 --search-before-min, 제품은 휴식 미확인)")
            # 창 앞은 작업 구간(105초 측정 / 15초 쉼)이라 걷기 끝부터 창 시작까지 측정 쉼이 끼면 그동안 걸었어도
            # 가속도가 없어 안 보인다. 그러면 실제보다 이른 시각이 회복 시작이 된다 (PR #178 리뷰 2번)
            n_gap, gap_s = acc_gaps(rows, stop, r.lo)
            if n_gap:
                notes.append(f"걷기 끝부터 휴식 창 시작까지 가속도 빈 곳 {n_gap}곳(합 {gap_s:.0f}초, 측정 쉼)"
                             " → 그동안 걸었으면 회복 시작이 실제보다 이를 수 있음")
        elif how == REFIND:
            notes.append(refind_note((r.t - stop).total_seconds()))
        row["recovery_start"] = stop
        row["start_offset_s"] = (stop - r.t).total_seconds()
        score_end = min(stop + pd.Timedelta(seconds=st.score_s), r.hi)
        scored = (score_end - stop).total_seconds()
        row["scored_s"], row["partial"] = scored, scored < st.score_s
        sa = acc[(acc.index >= stop) & (acc.index < score_end)]
        if len(sa):
            row["score_acc_sd_median"] = float(sa.median())
        if scored < min_score:
            finish(NO_REST, f"회복 시작 뒤 {scored:.0f}초만 남음 (1분 심박에 {min_score:.0f}초 필요)")
            continue
        if row["partial"]:
            notes.append(f"부분 채점 {scored:.0f}초")

        # 3. 지표
        base = baseline_before(stop, intervals, hr, beats, st.baseline_tail_s, ibi_cfg.get("min_pairs", 10),
                               W.get("baseline_hr_min_ratio", 0.5))
        notes.extend(n for n in base.notes if n.startswith("기준선 유효 워치 HR"))
        src = "근무 시작" if not np.isnan(base.hr) else ""
        if fallback_baseline is not None:   # 대체 기준선 (step-plan 13단계 "근무 시작 기준선" 2번)
            f_hr, f_rmssd = fallback_baseline
            if np.isnan(base.hr) and not np.isnan(f_hr):
                why = ", ".join(base.notes) or "기준선 값 없음"
                base.hr, base.rmssd, src = f_hr, f_rmssd, "대체"
                notes.append(f"대체 기준선 (근무 시작 기준선 없음: {why}; 앞 근무일 중앙값, 학습에 안 셈)")
            elif src and np.isnan(base.rmssd) and not np.isnan(f_rmssd):
                base.rmssd, src = f_rmssd, "RMSSD 대체"
                notes.append("기준선 RMSSD 만 대체 (근무 시작 RMSSD 없음; 앞 근무일 중앙값, 학습에 안 셈)")
        row["baseline_source"] = src
        row["baseline_hr"], row["baseline_rmssd"] = base.hr, base.rmssd
        if baseline_note and base.start is not None:
            notes.append(baseline_note)
        la, lb, ibi_lb = departure_window(stop, W, end=score_end)
        dp = departure_peak(hr, beats, la, lb, stop, W, ibi_lb)
        dep = dp["peak"]
        row["departure_hr"], row["departure_source"] = dep, dp["source"]
        if dp["why"] == "late":
            notes.append("출발 심박은 IBI 심박 (워치 HR 늦게 잡힘)")
        elif dp["why"] == "low":
            notes.append(f"출발 심박은 IBI 심박 (워치 최고가 IBI 심박보다 {W.get('peak_watch_low_bpm', 25)}bpm 넘게 낮음)")
        row["departure_hrr_pct"] = load_hrr_pct(dep, base.hr, int(birth_year) if birth_year else None, stop.year)

        hw = _between(hr, stop, score_end)
        for key, sec in (("hr_1min", W["hr_1min_s"]), ("hr_3min", W.get("hr_3min_s", 180))):
            c = stop + pd.Timedelta(seconds=sec)
            row[key] = hr_at(hw, c, half) if c + pd.Timedelta(seconds=half) <= score_end else np.nan
        row["hrr60"] = dep - row["hr_1min"]
        min_rise = W.get("frac_min_rise_bpm", 10)
        row["frac_1min"] = recovery_fraction(dep, row["hr_1min"], base.hr, min_rise)
        row["frac_3min"] = recovery_fraction(dep, row["hr_3min"], base.hr, min_rise)
        row["drop_1_3"] = row["hr_1min"] - row["hr_3min"]

        bb = _between(beats, stop, score_end)
        q = ratios(bb)
        row["recovery_ibi_valid_ratio"], row["recovery_ibi_range_ratio"] = q["ratio_valid"], q["ratio_status_range"]
        rr = _between(bb, stop + pd.Timedelta(seconds=W["recovery_rmssd_start_s"]), score_end)
        row["recovery_rmssd"], _ = rmssd(rr, ibi_cfg.get("min_pairs", 10))
        row["rmssd_ratio"] = row["recovery_rmssd"] / base.rmssd if base.rmssd and not np.isnan(base.rmssd) else np.nan

        if not np.isnan(dep) and not np.isnan(base.hr):
            target = dep - (dep - base.hr) * W["recovered_fraction"]
            t_half = time_to_target(hw, stop, target, dp["time"], dp["source"], W)
            row["half_recovery_s"] = t_half
            if np.isnan(t_half):
                # (가) 심박이 끝까지 찍혔는데 못 내려옴 → "N초 초과" / (나) 끝 무렵 유효 HR 이 없음 → 모름 (PR #79 리뷰)
                end_ok = hr_ok[(hr_ok["t"] >= score_end - pd.Timedelta(seconds=st.rest_end_s)) & (hr_ok["t"] < score_end)]
                if len(end_ok):
                    row["half_recovery_over_s"] = scored
                else:
                    notes.append("심박이 끝까지 없어 절반 회복 모름")

        # 4. 판정 (품질은 회복 시작 + quality_skip_s 부터, quality_gate)
        g, skipped = quality_gate(bb, stop, score_end, st)
        valid = g["ratio_valid"]
        if g["n_beats"] == 0 or not (valid >= st.ibi_min_valid):
            contact = g["n_beats"] == 0 or not (g["ratio_status_range"] >= st.ibi_min_valid)
            where = f" (회복 +{st.quality_skip_s}초부터)" if skipped else ""
            finish(HOLD, f"유효 IBI {0 if g['n_beats'] == 0 else valid:.0%}{where}", HOLD_CONTACT if contact else HOLD_IRREGULAR)
            continue
        if np.isnan(base.hr):
            # 품질 보류가 아니다 (MEASUREMENT_POOR 로 세지 않음). 대체 기준선도 없을 때만 온다 (첫날 등)
            finish("", f"근무 시작 기준선 없음 ({', '.join(base.notes) or '기준선 값 없음'}) → 회복 판정 보류")
            continue
        if np.isnan(row["departure_hrr_pct"]):
            notes.append("출발 %HRR 없음 (출발 심박·생년 중 빈 값) → 부하 확인 안 함")
        elif row["departure_hrr_pct"] < st.min_hrr_pct:
            finish(LOW_LOAD, f"출발 %HRR {row['departure_hrr_pct']:.0f}%")
            continue
        # 여기까지 오고 판정 지표를 하나라도 구했으면 판정 가능 (기준값 유무와 상관없음, 학습 기간 셈·기준값 세트에 씀)
        row["judgeable"] = any(pd.notna(row.get(k)) for k in st.rule_metrics)
        if ref_by_slot is not None and not ref_by_slot.get(r.slot):
            finish("", f"이 시간대({r.slot or '칸 없음'}) 기준값 없음 → 정상/후보 판정 안 함")
            continue
        verdict, why = judge(row, ref_by_slot.get(r.slot) if ref_by_slot else None, st)
        finish(verdict, why)

    return pd.DataFrame(out, columns=COLUMNS)


def apply_learning(events: pd.DataFrame, done_before: int, settings: RecoverySettings | None = None,
                   skip_day: bool = False) -> tuple[pd.DataFrame, int]:
    """학습 기간 적용. events 는 한 작업자의 휴식 요약(시간 순), done_before 는 그 전까지 쌓인 판정 가능한 휴식 수.
    판정 가능한 휴식(judgeable)만 센다. 학습 기간 안의 판정 가능한 휴식은 verdict '학습 중', alerted '없음'.
    휴식 미확인·보류·부하 미달·근무 시작 기준선 없음·판정 지표 없음은 세지 않고 그대로 둔다 (PR #81 검토: verdict 빈칸만으로는
    '기준값 없음'(세야 함)과 '기준선 없음'(세면 안 됨)을 가를 수 없음).
    (바뀐 표, 이 표까지 쌓인 판정 가능한 휴식 수) 를 돌려준다. learning_count 열 = 이 휴식까지 쌓인 수.
    skip_day: 상시 감시 알림(최소 안전선·맥박 신호 소실·SOS)이 난 날 (2026-11-16). 그날 휴식은 세지 않고, 학습 기간 중이면
    '학습 중'으로 기록만 한다 (기준선 학습에서도 뺀다, anomaly/baseline.py training_rests).
    대체 기준선으로 계산한 휴식(baseline_source 가 '근무 시작'이 아님)과 시험 세트(test_set, 수집 데이터만),
    작업 뒤 휴식(after_work, 수집 데이터만, 11-20)도 같은 방식으로 세지 않는다."""
    st = settings or RecoverySettings()
    ev = events.copy()
    n = done_before
    for i in ev.index:
        if not bool(ev.at[i, "judgeable"]):
            ev.at[i, "learning_count"] = n
            continue
        substitute = "baseline_source" in ev and ev.at[i, "baseline_source"] not in ("근무 시작", "", None) \
            and not pd.isna(ev.at[i, "baseline_source"])
        test = "test_set" in ev and isinstance(ev.at[i, "test_set"], str) and ev.at[i, "test_set"] != ""
        after = "after_work" in ev and is_true(ev.at[i, "after_work"])
        if skip_day or substitute or test or after:
            ev.at[i, "learning_count"] = n
            if n < st.learning_rests:
                ev.at[i, "verdict"], ev.at[i, "alerted"] = LEARNING, ALERT_NONE
                why = ("상시 감시 알림이 난 날" if skip_day else "대체 기준선" if substitute
                       else f"시험 세트({ev.at[i, 'test_set']})" if test else "작업 뒤 휴식")
                note = f"학습 {n}/{st.learning_rests} ({why}이라 안 셈, 알림 없음)"
                ev.at[i, "notes"] = note if not ev.at[i, "notes"] else f"{note}; {ev.at[i, 'notes']}"
            continue
        n += 1
        ev.at[i, "learning_count"] = n
        if n <= st.learning_rests:
            ev.at[i, "verdict"], ev.at[i, "alerted"] = LEARNING, ALERT_NONE
            note = f"학습 {n}/{st.learning_rests} (알림 없음)"
            ev.at[i, "notes"] = note if not ev.at[i, "notes"] else f"{note}; {ev.at[i, 'notes']}"
    return ev, n


def workday_info(intervals: list[Interval], rows: pd.DataFrame, events: pd.DataFrame, ibi_cfg: dict,
                 settings: RecoverySettings | None = None, signals: DaySignals | None = None,
                 windows: dict | None = None) -> dict:
    """근무일 정보 1행: 시작 기준선(첫 BASELINE 구간 마지막 90초 HR·RMSSD), 점심 시작, 휴식 수, 판정별 수."""
    st = settings or RecoverySettings()
    sig = signals or day_signals(rows, ibi_cfg)
    bases = sorted((iv for iv in intervals if iv.segment == BASELINE), key=lambda iv: iv.start)
    lunch = [iv for iv in intervals if iv.segment == LUNCH]
    info = {c: np.nan for c in DAY_COLUMNS}
    info.update(shift_start=bases[0].start if bases else pd.NaT, lunch_start=lunch[0].start if lunch else pd.NaT,
                rests=len(events))
    if bases:
        b = baseline_before(bases[0].end, intervals, sig.hr, sig.beats, st.baseline_tail_s,
                            ibi_cfg.get("min_pairs", 10), (windows or {}).get("baseline_hr_min_ratio", 0.5))
        info["baseline_hr"], info["baseline_rmssd"] = b.hr, b.rmssd
    for v in VERDICTS:
        info[f"n_{v}"] = int((events["verdict"] == v).sum()) if len(events) else 0
    return info

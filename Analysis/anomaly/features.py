"""1분 구간 요약(window_features) 만들기.

step-plan 13단계 3번 '구간 요약'의 Python 버전이다. 원시 CSV → 1분마다 한 줄, 모든 측정 모드에서.
IBI 필터·가속도 SD 는 회복 지표 분석(resilience)과 같은 함수·설정을 쓴다. 폰 Kotlin 이식의 기준이다.

열:
  minute         구간 시작 시각. origin(근무 시작)을 주면 그 시각부터 1분씩, 없으면 시계 분.
                 센서 줄이 있는 첫 분 ~ 마지막 분을 빠짐없이 1분 간격으로 깐다 (줄이 없는 분도 no_data 행으로 남음)
  segment        측정 모드 BASELINE / WORK / REST_WINDOW / SPO2 / REST_LATE / LUNCH (schedule.py). 그 분과 가장 많이
                 겹치는 구간의 모드이고, 어느 구간에도 걸리지 않으면 빈 문자열
  slot           시간대 칸 AM / POST_LUNCH / PM (schedule.py). 점심·라벨로 만든 구간은 빈 문자열
  hr_mean, hr_n  워치 HR(status 1, > 0) 평균과 개수
  hr_rest        안정 심박 = 그 분 이전 가장 최근 BASELINE 구간 마지막 90초의 유효 HR 중앙값
                 (제품: 근무 시작 기준선 2분 중 뒤 90초. 수집 데이터: '안정 앉음' 블록의 마지막 90초)
  hr_max         예측 최대 심박 = 208 − 0.7 × 나이 (Tanaka 2001, 2026-11-16 팀 결정). 나이 = 그 분의 연도 − 생년
  hrr_pct        %HRR = (hr_mean − hr_rest) ÷ (hr_max − hr_rest) × 100. 생년이나 안정 심박이 없으면 빈칸.
                 0 아래·100 위로 나올 수 있고 자르지 않는다
  rmssd          1분 RMSSD (resilience.ibi.minute_rmssd: 이웃 유효 쌍을 뒤 박동의 분에 넣음, 쌍 min_pairs 이상)
  ibi_n, ibi_valid_ratio
  acc_sd, acc_bins  10초 칸 가속도 크기 SD 의 중앙값과 칸 수
  acc_log        ln(1 + acc_sd). 마할라노비스가 한 덩어리 분포를 가정하므로 꼬리가 긴 SD 를 눌러 준다
  grade          활동 강도 등급 0 정지 / 1 가벼움 / 2 활동 (acc_sd < 60 / < 300 / 그 이상, config accel.grade_edges),
                 칸이 모자라면 −1
  feature_set    STATIC(정지) / MOVING(가벼움·활동)
  temp_mean, temp_n  피부 온도(temp_object, temp_status 0) 평균과 개수. 105/15 에서는 약 2분에 한 번 들어와
                 절반쯤의 분이 빈칸이다 (앞 값으로 채우지 않음). 기록만 하고 판정·usable 에 쓰지 않는다
  measured_s     그 분 안에서 가속도 줄(acc_x·acc_y·acc_z 중 하나라도 값)이 들어온 초 수 (측정 휴식 15초·끊김을 가린다).
                 PPG 줄로 세지 않는 이유: 새 앱은 작업·휴식 후반·점심(105/15)에 PPG 센서는 켜되 원시 PPG 를 보내지 않고
                 (폰 DayPlan.kt rawPpg=false), SpO2 구간에는 PPG 를 끈다. 가속도는 워치가 측정하는 모든 구간에 오고 15초
                 쉼에는 센서가 모두 꺼져 빠진다. 기존 앱에서 쉼 동안 가속도를 남긴 데이터(rest_keep=acc, Watch6)는 쉼도 센다
                 세 축 중 하나만 있어도 세지만, 워치는 세 축을 한 줄에 함께 보내 실제로는 셋이 함께 온다(회복 분석의
                 resilience/metrics.acc_std_bins 는 셋이 모두 있는 줄만 씀. 결과는 같음)
  label          구간에서 가장 많은 label_block (참고용, 판정에 쓰지 않음)
  reason         분석 제외 사유(';' 구분). 빈 문자열이면 사용 가능
                   no_data    그 분에 센서 줄(가속도·PPG·HR·피부 온도)이 하나도 없음 (연결 끊김·배터리 같은 부가 줄만 옴). 다른 사유는 안 붙임
                   off_wrist  그 분 HR 줄의 절반 이상이 status −3(미착용)
                   acc_few    10초 가속도 칸이 모자라 등급을 정할 수 없음
                   hr_few     유효 HR 이 hr_min_samples 개 미만
                   rmssd_na / ibi_low  정지 분인데 RMSSD 가 없거나 유효 IBI 70% 미만
  usable         reason == ""

EDA 는 범위에서 뺐고(2026-11-09), SpO2 는 측정이 드물어 넣지 않는다.
"""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import pandas as pd

from resilience.ibi import apply_filters, extract_beats, minute_rmssd
from resilience.metrics import ACC_GRADE_EDGES, OFF_BODY_STATUS, acc_std_bins, hr_series, tanaka_hr_max  # noqa: F401 (다시 내보냄)

from .schedule import BASELINE, Interval

COLUMNS = ["minute", "segment", "slot", "hr_mean", "hr_n", "hr_rest", "hr_max", "hrr_pct", "rmssd", "ibi_n",
           "ibi_valid_ratio", "acc_sd", "acc_bins", "acc_log", "grade", "feature_set", "temp_mean", "temp_n",
           "measured_s", "label", "reason", "usable"]


@dataclass
class WindowSettings:
    hr_min_samples: int = 20          # 1분에 유효 HR 이 이보다 적으면 제외 (105초 측정 + 15초 휴식이면 최대 약 52~60개)
    acc_min_bins: int = 2             # 10초 칸이 이보다 적으면 활동 등급을 정할 수 없음
    grade_edges: tuple[float, float] = ACC_GRADE_EDGES  # 10초 SD 중앙값: 정지 < 60 ≤ 가벼움 < 300 ≤ 활동 (from_config 는 accel.grade_edges)
    ibi_min_valid_ratio: float = 0.7  # 정지 구간 RMSSD 를 믿으려면 유효 IBI 70% 이상 (분석설계 7절)
    rest_tail_s: int = 90             # 안정 심박 = 기준선 구간 마지막 90초 (측정 사양: 기준선 2분 중 뒤 90초)
    off_wrist_ratio: float = 0.5      # 그 분 HR 줄 중 status −3 이 이 비율 이상이면 미착용
    temp_ok_status: int = 0           # 피부 온도 유효 상태 코드 (step-plan 13단계 신호 품질)

    def __post_init__(self):
        self.grade_edges = check_grade_edges(self.grade_edges)

    @classmethod
    def from_config(cls, accel_cfg: dict, **kw) -> "WindowSettings":
        """config accel.grade_edges 를 읽는다 (없으면 기본 경계)."""
        e = accel_cfg.get("grade_edges")
        return cls(grade_edges=ACC_GRADE_EDGES if e is None else e, **kw)


def check_grade_edges(e) -> tuple[float, float]:
    """[정지 상한, 가벼움 상한] 두 수이고 0 < 앞 값 < 뒤 값인가. 틀리면 TypeError 대신 같은 안내 문구 (PR #77 3차 리뷰).
    SD 는 0 이상이라 앞 값이 0 이하이면 정지(STATIC) 분이 하나도 나오지 않는다."""
    msg = f"grade_edges {e!r}: [정지 상한, 가벼움 상한] 두 수이고 0 < 앞 값 < 뒤 값이어야 함 (예: [60, 300])"
    if not isinstance(e, (list, tuple)) or len(e) != 2:
        raise ValueError(msg)
    try:
        a, b = float(e[0]), float(e[1])
    except (TypeError, ValueError):
        raise ValueError(msg) from None
    if not 0 < a < b:
        raise ValueError(msg)
    return a, b


def _mode(s: pd.Series) -> str:
    s = s[s != ""]
    return s.mode().iloc[0] if len(s) else ""


def _floor(t, origin: pd.Timestamp | None, seconds: int = 60):
    """시각을 칸 시작으로 내린다. origin 이 있으면 그 시각부터 seconds 초 칸, 없으면 시계 기준."""
    if origin is None:
        return t.dt.floor(f"{seconds}s") if isinstance(t, pd.Series) else t.floor(f"{seconds}s")
    step = pd.Timedelta(seconds=seconds)
    return origin + ((t - origin) // step) * step


def assign_intervals(minutes: pd.Series, intervals: list[Interval]) -> pd.DataFrame:
    """각 1분 칸과 가장 많이 겹치는 구간의 segment·slot. 어느 구간에도 안 걸리면 빈 문자열."""
    starts = pd.DatetimeIndex(minutes).as_unit("ns")   # pandas 3 은 기본 단위가 us 라 Timestamp.value(ns)와 맞춘다
    best = np.zeros(len(starts))
    seg = np.full(len(starts), "", dtype=object)
    slot = np.full(len(starts), "", dtype=object)
    ends = starts + pd.Timedelta(minutes=1)
    for iv in intervals:
        lo = np.maximum(starts.asi8, pd.Timestamp(iv.start).as_unit("ns").value)
        hi = np.minimum(ends.asi8, pd.Timestamp(iv.end).as_unit("ns").value)
        ov = np.clip(hi - lo, 0, None).astype(float)
        win = ov > best
        best[win], seg[win], slot[win] = ov[win], iv.segment, iv.slot
    return pd.DataFrame({"segment": seg, "slot": slot}, index=minutes.index)


def rest_hr_by_minute(minutes: pd.Series, hr_ok: pd.DataFrame, intervals: list[Interval], tail_s: int) -> pd.Series:
    """각 분의 안정 심박: 그 분 시작 이전에 끝난(또는 그 분에 끝나는) 가장 최근 BASELINE 구간의 마지막 tail_s 초 HR 중앙값."""
    out = pd.Series(np.nan, index=minutes.index)
    tail = pd.Timedelta(seconds=tail_s)
    for iv in sorted((iv for iv in intervals if iv.segment == BASELINE), key=lambda iv: iv.end):
        a = max(iv.start, iv.end - tail)
        v = hr_ok.loc[(hr_ok["t"] >= a) & (hr_ok["t"] < iv.end), "hr_device"]
        if len(v) == 0:
            continue   # 기준선 HR 이 모두 무효면 앞 기준선 값을 그대로 쓴다
        out[minutes + pd.Timedelta(minutes=1) > iv.end] = float(v.median())
    return out


def _acc_minutes(rows: pd.DataFrame, accel_cfg: dict, origin: pd.Timestamp | None) -> pd.DataFrame:
    """1분 칸별 10초 가속도 SD 중앙값(acc_sd)과 칸 수(acc_bins). index = 1분 칸 시작."""
    acc = acc_std_bins(rows, accel_cfg["bin_s"], accel_cfg["min_samples"], origin=origin)
    if len(acc):
        return acc.groupby(_floor(acc.index, origin)).agg(acc_sd="median", acc_bins="count")
    return pd.DataFrame(columns=["acc_sd", "acc_bins"])


def _grades(acc_sd: pd.Series, acc_bins: pd.Series, st: WindowSettings) -> np.ndarray:
    """활동 등급 0 정지 / 1 가벼움 / 2 활동, 10초 칸이 acc_min_bins 보다 적으면 −1."""
    acc_sd = acc_sd.astype(float)
    grade = np.digitize(acc_sd, st.grade_edges)
    return np.where(acc_sd.notna() & (acc_bins >= st.acc_min_bins), grade, -1).astype(int)


def activity_grades(rows: pd.DataFrame, accel_cfg: dict, settings: WindowSettings | None = None, *,
                    origin: pd.Timestamp | None = None) -> pd.DataFrame:
    """1분 요약의 활동 등급만 (minute, grade). window_features 의 grade 와 같은 값이다.
    상시 감시(최소 안전선 STILL)에 등급만 필요할 때 1분 요약 전체를 구하지 않으려고 둔다 (PR #116 리뷰 5번).
    가속도 칸이 없는 분은 행이 없다 (monitor._grade_of 가 −1 로 본다)."""
    st = settings or WindowSettings.from_config(accel_cfg)
    if origin is not None:
        origin = pd.Timestamp(origin)
        rows = rows[rows["t"] >= origin]
    acc_g = _acc_minutes(rows, accel_cfg, origin) if len(rows) else pd.DataFrame(columns=["acc_sd", "acc_bins"])
    if acc_g.empty:
        return pd.DataFrame({"minute": pd.DatetimeIndex([]), "grade": pd.Series(dtype=int)})
    return pd.DataFrame({"minute": pd.DatetimeIndex(acc_g.index), "grade": _grades(acc_g["acc_sd"], acc_g["acc_bins"], st)})


def window_features(rows: pd.DataFrame, ibi_cfg: dict, accel_cfg: dict,
                    settings: WindowSettings | None = None, *, intervals: list[Interval] | None = None,
                    birth_year: int | None = None, origin: pd.Timestamp | None = None) -> pd.DataFrame:
    """원시 줄 → 1분 요약.

    intervals: 모드 구간 (schedule.day_schedule 또는 segments_from_labels). 없으면 segment·slot·hr_rest 가 빈칸
    birth_year: 생년. 없으면 hr_max·hrr_pct 가 빈칸
    origin: 1분 칸을 나누는 기준 시각 (근무 시작). 없으면 시계 분. origin 이전 줄은 쓰지 않는다
    """
    st = settings or WindowSettings.from_config(accel_cfg)   # settings 를 안 주면 accel_cfg 의 grade_edges
    if origin is not None:
        origin = pd.Timestamp(origin)
        rows = rows[rows["t"] >= origin]
    if rows.empty:
        return pd.DataFrame(columns=COLUMNS)

    hr_all = hr_series(rows)
    hr = hr_all[hr_all["usable"]]
    hr_g = hr.groupby(_floor(hr["t"], origin))["hr_device"].agg(hr_mean="mean", hr_n="count")
    off = hr_all["hr_device_status"].eq(OFF_BODY_STATUS).groupby(_floor(hr_all["t"], origin)).mean().rename("off_ratio")

    acc_g = _acc_minutes(rows, accel_cfg, origin)

    beats = apply_filters(extract_beats(rows), **ibi_cfg)
    if len(beats):
        ibi_g = beats.groupby(_floor(beats["t"], origin)).agg(ibi_n=("valid", "size"), ibi_valid_ratio=("valid", "mean"))
        ibi_g["ibi_valid_ratio"] = ibi_g["ibi_valid_ratio"].astype(float)
        ibi_g = ibi_g.join(minute_rmssd(beats, ibi_cfg.get("min_pairs", 10), origin).rename("rmssd"), how="outer")
    else:
        ibi_g = pd.DataFrame(columns=["rmssd", "ibi_n", "ibi_valid_ratio"])

    temp_obj = pd.to_numeric(rows["temp_object"], errors="coerce") if "temp_object" in rows else pd.Series(np.nan, index=rows.index)
    temp_st = pd.to_numeric(rows["temp_status"], errors="coerce") if "temp_status" in rows else pd.Series(np.nan, index=rows.index)
    ok_temp = temp_obj.notna() & temp_st.eq(st.temp_ok_status)
    temp_g = temp_obj[ok_temp].groupby(_floor(rows.loc[ok_temp, "t"], origin)).agg(temp_mean="mean", temp_n="count")

    # 잰 초는 가속도 줄로 센다. 새 앱은 105/15 구간에 원시 PPG 를 보내지 않아 PPG 줄로 세면 작업 분이 0초가 된다
    acc_cols = [c for c in ("acc_x", "acc_y", "acc_z") if c in rows]
    acc_t = rows.loc[rows[acc_cols].notna().any(axis=1), "t"] if acc_cols else rows["t"].iloc[:0]
    acc_sec = pd.Series(_floor(acc_t, origin, 1).unique())
    measured = acc_sec.groupby(_floor(acc_sec, origin)).count().rename("measured_s") if len(acc_sec) else pd.Series(dtype=int, name="measured_s")

    row_min = _floor(rows["t"], origin)
    # 센서 줄이 있는 첫 분 ~ 마지막 분을 빠짐없이 깐다. 줄이 없는 분(연결 끊김)도 행으로 남겨 "5분 중 3분" 같은
    # 지속 규칙이 빠진 분을 건너뛰지 않게 한다 (PR #77 리뷰)
    # 피부 온도 줄만 온 분(측정 쉼)도 센서 줄이 있는 분이다 (PR #77 2차 리뷰)
    sensor_cols = [c for c in ("acc_x", "ppg_green", "ppg_green_status", "hr_device", "hr_device_status") if c in rows]
    has_sensor = rows[sensor_cols].notna().any(axis=1) | temp_obj.notna()
    if not has_sensor.any():
        return pd.DataFrame(columns=COLUMNS)
    sensor_min = row_min[has_sensor]
    minutes = pd.date_range(sensor_min.min(), sensor_min.max(), freq="1min")
    no_data = minutes.difference(pd.DatetimeIndex(sensor_min.unique()))
    w = (pd.DataFrame(index=minutes).join(hr_g).join(off).join(acc_g).join(ibi_g).join(temp_g).join(measured))
    w.index.name = "minute"
    w = w.reset_index()
    labels = rows.groupby(row_min)["label_block"].agg(_mode)
    w["label"] = w["minute"].map(labels).fillna("")

    for c in ["hr_n", "acc_bins", "ibi_n", "temp_n", "measured_s"]:
        w[c] = w[c].fillna(0).astype(int)
    w["acc_sd"] = w["acc_sd"].astype(float)
    w["acc_log"] = np.log1p(w["acc_sd"])
    w["grade"] = _grades(w["acc_sd"], w["acc_bins"], st)
    w["feature_set"] = np.select([w["grade"] == 0, w["grade"] > 0], ["STATIC", "MOVING"], "")

    # 모드·칸, 안정 심박, %HRR
    ivs = intervals or []
    seg = assign_intervals(w["minute"], ivs)
    w["segment"], w["slot"] = seg["segment"], seg["slot"]
    w["hr_rest"] = rest_hr_by_minute(w["minute"], hr, ivs, st.rest_tail_s)
    if birth_year:
        w["hr_max"] = tanaka_hr_max(w["minute"].dt.year - int(birth_year)).astype(float)
    else:
        w["hr_max"] = np.nan
    w["hrr_pct"] = (w["hr_mean"] - w["hr_rest"]) / (w["hr_max"] - w["hr_rest"]) * 100

    reasons = []
    empty = set(no_data)
    for r in w.itertuples(index=False):
        if r.minute in empty:
            reasons.append("no_data")
            continue
        why = []
        if r.off_ratio >= st.off_wrist_ratio:
            why.append("off_wrist")
        if r.grade < 0:
            why.append("acc_few")
        if r.hr_n < st.hr_min_samples:
            why.append("hr_few")
        if r.grade == 0:
            if pd.isna(r.rmssd):
                why.append("rmssd_na")
            if not (r.ibi_valid_ratio >= st.ibi_min_valid_ratio):
                why.append("ibi_low")
        reasons.append(";".join(why))
    w["reason"] = reasons
    w["usable"] = w["reason"] == ""
    return w[COLUMNS]

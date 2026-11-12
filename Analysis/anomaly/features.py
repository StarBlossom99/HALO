"""1분 구간 요약(window_features) 만들기.

step-plan 13단계 3번 '구간 요약'의 Python 초안이다. 원시 CSV → 1분마다 한 줄.
IBI 필터·가속도 SD 는 회복 지표 분석(resilience)과 같은 함수·설정을 쓴다.

열:
  minute         구간 시작 시각(분 단위)
  hr_mean, hr_n  워치 HR(status 1, > 0) 평균과 개수
  rmssd          구간 안 유효 IBI 로 계산한 RMSSD (이웃 유효 쌍 min_pairs 이상)
  ibi_n, ibi_valid_ratio
  acc_sd, acc_bins  10초 칸 가속도 크기 SD 의 중앙값과 칸 수
  acc_log        ln(1 + acc_sd). 마할라노비스가 한 덩어리 분포를 가정하므로 꼬리가 긴 SD 를 눌러 준다
  grade          활동 강도 등급 0 정지 / 1 가벼움 / 2 활동 (acc_sd 기준)
  feature_set    STATIC(정지) / MOVING(가벼움·활동)
  label          구간에서 가장 많은 label_block (참고용, 판정에 쓰지 않음)
  reason         분석 제외 사유(';' 구분). 빈 문자열이면 사용 가능
  usable         reason == ""

피부 온도는 외부 환경 영향이 커서 이 초안의 판정 입력에서 뺐다(팀 결정 필요). SpO2·EDA 는 범위 밖.
"""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import pandas as pd

from resilience.ibi import apply_filters, extract_beats, rmssd
from resilience.metrics import acc_std_bins, hr_series

COLUMNS = ["minute", "hr_mean", "hr_n", "rmssd", "ibi_n", "ibi_valid_ratio", "acc_sd", "acc_bins", "acc_log",
           "grade", "feature_set", "label", "reason", "usable"]


@dataclass
class WindowSettings:
    hr_min_samples: int = 20          # 1분에 유효 HR 이 이보다 적으면 제외 (105초 측정 + 15초 휴식이면 최대 약 52~60개)
    acc_min_bins: int = 2             # 10초 칸이 이보다 적으면 활동 등급을 정할 수 없음
    grade_edges: tuple[float, float] = (60.0, 300.0)  # 10초 SD: 정지 < 60 ≤ 가벼움 < 300 ≤ 활동 (accel.movement_std, windows.walk_std)
    ibi_min_valid_ratio: float = 0.7  # 정지 구간 RMSSD 를 믿으려면 유효 IBI 70% 이상 (분석설계 7절)


def _mode(s: pd.Series) -> str:
    s = s[s != ""]
    return s.mode().iloc[0] if len(s) else ""


def window_features(rows: pd.DataFrame, ibi_cfg: dict, accel_cfg: dict,
                    settings: WindowSettings | None = None) -> pd.DataFrame:
    st = settings or WindowSettings()
    if rows.empty:
        return pd.DataFrame(columns=COLUMNS)

    hr = hr_series(rows)
    hr = hr[hr["usable"]]
    hr_g = hr.groupby(hr["t"].dt.floor("min"))["hr_device"].agg(hr_mean="mean", hr_n="count")

    acc = acc_std_bins(rows, accel_cfg["bin_s"], accel_cfg["min_samples"])
    if len(acc):
        acc_g = acc.groupby(acc.index.floor("min")).agg(acc_sd="median", acc_bins="count")
    else:
        acc_g = pd.DataFrame(columns=["acc_sd", "acc_bins"])

    beats = apply_filters(extract_beats(rows), **ibi_cfg)
    ibi_rows = []
    if len(beats):
        for m, b in beats.groupby(beats["t"].dt.floor("min")):
            value, _ = rmssd(b, ibi_cfg.get("min_pairs", 10))
            ibi_rows.append({"minute": m, "rmssd": value, "ibi_n": len(b), "ibi_valid_ratio": float(b["valid"].mean())})
    ibi_g = pd.DataFrame(ibi_rows, columns=["minute", "rmssd", "ibi_n", "ibi_valid_ratio"]).set_index("minute")

    minutes = hr_g.index.union(acc_g.index)
    if len(minutes) == 0:
        return pd.DataFrame(columns=COLUMNS)
    w = pd.DataFrame(index=minutes).join(hr_g).join(acc_g).join(ibi_g)
    w.index.name = "minute"
    w = w.reset_index()
    labels = rows.groupby(rows["t"].dt.floor("min"))["label_block"].agg(_mode)
    w["label"] = w["minute"].map(labels).fillna("")

    for c in ["hr_n", "acc_bins", "ibi_n"]:
        w[c] = w[c].fillna(0).astype(int)
    w["acc_log"] = np.log1p(w["acc_sd"].astype(float))
    grade = np.digitize(w["acc_sd"].astype(float), st.grade_edges)
    w["grade"] = np.where(w["acc_sd"].notna() & (w["acc_bins"] >= st.acc_min_bins), grade, -1).astype(int)
    w["feature_set"] = np.select([w["grade"] == 0, w["grade"] > 0], ["STATIC", "MOVING"], "")

    reasons = []
    for r in w.itertuples(index=False):
        why = []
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

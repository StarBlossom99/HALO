"""weekend_pilot.py 의 13단계 사양 근거 계산 단위 테스트 (PR #72 리뷰)."""
from __future__ import annotations

import sys
from pathlib import Path

import numpy as np
import pandas as pd

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import weekend_pilot as wp  # noqa: E402

DAY = pd.Timestamp("2026-11-14")


def t(hm: str, s: int = 0) -> pd.Timestamp:
    h, m = map(int, hm.split(":"))
    return DAY + pd.Timedelta(hours=h, minutes=m, seconds=s)


# ---- 기록표 ----

def test_label_minutes_uses_start_inclusive_end_exclusive():
    log = [(t("10:00"), "식사"), (t("10:30"), "걷기"), (t("11:00"), "종료")]
    idx = pd.DatetimeIndex([t("10:00"), t("10:29"), t("10:30"), t("10:59"), t("11:00")])
    assert wp.label_minutes(idx, log) == ["식사", "식사", "걷기", "걷기", ""]


def test_log_not_increasing_catches_12_hour_times():
    # 오후 2:30을 12시간제로 적으면 02:30으로 읽혀 앞 시각보다 작아진다
    assert wp.log_not_increasing([t("10:55"), t("11:53"), t("02:30")])
    assert not wp.log_not_increasing([t("10:55"), t("11:53"), t("14:30")])
    assert wp.log_not_increasing([t("10:00"), t("10:00")])  # 같은 시각도 잡는다


# ---- 1분 RMSSD ----

def _beats(ibis, start="10:00", seg=None, valid=None):
    ts, cur = [], t(start)
    for ibi in ibis:
        cur = cur + pd.Timedelta(milliseconds=ibi)
        ts.append(cur)
    n = len(ibis)
    return pd.DataFrame({"t": ts, "ibi": ibis, "seq": np.arange(n),
                         "seg": seg if seg is not None else np.zeros(n, int),
                         "valid": valid if valid is not None else np.ones(n, bool)})


def test_minute_rmssd_alternating_ibi():
    b = _beats([800, 820] * 30)  # 이웃 차이 ±20ms → RMSSD 20
    r = wp.minute_rmssd(b, min_pairs=8)
    assert len(r) >= 1
    assert np.allclose(r.dropna().to_numpy(), 20.0)


def test_minute_rmssd_skips_pairs_across_segments_and_invalid_beats():
    ibis = [800, 820] * 10
    seg = np.array([0] * 10 + [1] * 10)
    valid = np.ones(20, bool)
    valid[5] = False
    b = _beats(ibis, seg=seg, valid=valid)
    # 구간 경계(9→10)와 무효 박동 앞뒤(4→6)는 이웃 쌍이 아니다: 19쌍 중 4·5, 5·6, 9·10 빠져 16쌍
    v = b[b["valid"]].sort_values("seq")
    adjacent = (v["seq"].diff() == 1) & (v["seg"].diff() == 0)
    assert int(adjacent.sum()) == 16
    r = wp.minute_rmssd(b, min_pairs=8)
    assert np.allclose(r.dropna().to_numpy(), 20.0)


def test_minute_rmssd_needs_min_pairs():
    b = _beats([800, 820] * 3)  # 5쌍
    assert wp.minute_rmssd(b, min_pairs=8).empty


# ---- 시각 기준 창 ----

def test_after_active_is_time_based_across_removed_minutes():
    # 10:00 '활동' → 10:01 '정지' → (충전으로 뺀 40분) → 10:42 '정지'
    idx = pd.DatetimeIndex([t("10:00"), t("10:01"), t("10:42")])
    grade = pd.Series(["활동", "정지", "정지"], index=idx)
    aa = wp.after_active(grade, 3)
    assert aa.tolist() == [False, True, False]  # 행 개수 기준이면 10:42도 True가 됐다
    assert wp.after_active(grade, 10).tolist() == [False, True, False]


def test_caution_is_time_based():
    idx = pd.DatetimeIndex([t("10:00"), t("10:01"), t("10:30"), t("10:31"), t("10:32")])
    flags = pd.Series([True, True, True, False, False], index=idx)
    # 10:30은 5분 창 안에 걸린 분이 1개뿐 → 주의 아님 (행 개수 기준이면 3개로 '주의')
    assert not wp.caution(flags).any()
    flags2 = pd.Series([True, True, True], index=pd.DatetimeIndex([t("10:00"), t("10:02"), t("10:04")]))
    assert wp.caution(flags2).tolist() == [False, False, True]


def test_after_sustained_rest_only_after_sustained_activity_and_not_active_minutes():
    idx = pd.date_range(t("10:00"), t("10:30"), freq="1min", inclusive="left")
    g = pd.Series("정지", index=idx)
    g[t("10:02")] = "활동"                      # 짧은 '활동' 1분 → 제외 안 함
    for mm in range(10, 15):                     # 10:10~10:14 지속 활동 (5분 중 5분)
        g[t(f"10:{mm:02d}")] = "활동"
    ex = wp.after_sustained_rest(g, win=5, k=4, excl=10)
    assert not ex[t("10:03")]                    # 짧은 활동 뒤
    assert not ex[t("10:14")]                    # '활동' 분 자체는 빼지 않음 (활동 등급 IF는 그대로)
    assert ex[t("10:15")] and ex[t("10:23")]     # 지속 활동 뒤 정지 분
    # '지속 활동' 판정은 그 분까지 5분 창이라 10:15(앞 5분 중 4분 활동)까지 켜진다 → 10:25까지 제외, 10:26부터 다시 셈
    assert ex[t("10:25")]
    assert not ex[t("10:26")]


# ---- 맥박 소실 간격 ----

def _ppg_seconds(a: pd.Timestamp, b: pd.Timestamp, off: list[tuple[pd.Timestamp, pd.Timestamp]] = ()):
    idx = pd.date_range(a, b, freq="1s", inclusive="left")
    s = pd.Series(True, index=idx)
    for oa, ob in off:
        s[(s.index >= oa) & (s.index < ob)] = False
    return s


def test_pulse_gaps_wall_measured_and_acc():
    ev = pd.DatetimeIndex([t("10:00", 0), t("10:00", 50), t("10:01", 0)])  # 50초 간격 1개
    ppg = _ppg_seconds(t("10:00"), t("10:02"), off=[(t("10:00", 20), t("10:00", 35))])  # 15초 측정 쉼
    sd10 = pd.Series(20.0, index=pd.date_range(t("10:00"), t("10:02"), freq="10s"))
    G = wp.pulse_gaps(ev, sd10, ppg, pd.DatetimeIndex([]))
    assert len(G) == 1
    assert G.loc[0, "wall_s"] == 50
    assert G.loc[0, "measured_s"] == 35  # 벽시계 50초 중 측정 쉼 15초는 안 셈
    assert G.loc[0, "acc"] == 20.0


def test_pulse_gaps_skips_off_wrist_and_marks_missing_acc():
    ev = pd.DatetimeIndex([t("10:00"), t("10:01"), t("10:05"), t("10:06")])
    ppg = _ppg_seconds(t("10:00"), t("10:07"))
    sd10 = pd.Series(20.0, index=pd.date_range(t("10:05"), t("10:07"), freq="10s"))  # 10:00~10:05엔 가속도 없음
    off = pd.DatetimeIndex([t("10:02")])  # 10:01~10:05 간격은 미착용과 겹침
    G = wp.pulse_gaps(ev, sd10, ppg, off)
    assert G["start"].tolist() == [t("10:00"), t("10:05")]
    assert np.isnan(G.loc[0, "acc"])  # 가속도가 없으면 정지로 세지 않고 따로 센다
    assert G.loc[1, "acc"] == 20.0


def test_grade_edges_put_60_in_light_like_still_sd():
    sd = pd.Series([0.0, 59.9, 60.0, 299.9, 300.0])
    g = pd.cut(sd, wp.GRADE_EDGES, labels=wp.GRADES, right=False)
    assert g.tolist() == ["정지", "정지", "가벼움", "가벼움", "활동"]
    assert (sd < wp.STILL_SD).tolist() == (g == "정지").tolist()

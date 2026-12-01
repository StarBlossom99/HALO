"""상시 감시(anomaly/monitor.py: 최소 안전선·맥박 신호 소실) 테스트. 실측 CSV 없이 돈다."""
from __future__ import annotations

import math

import numpy as np
import pandas as pd
import pytest

from anomaly.features import activity_grades, window_features
from anomaly.monitor import (LONG, MEASURED, MIN_SAFETY, PULSE_LOSS, STILL, WALL, MonitorSettings, alert_dates,
                             min_safety_line, monitor_events, pulse_loss)
from anomaly.schedule import SPO2, WORK, Interval

T0 = pd.Timestamp("2026-11-19 09:00:00")
BIRTH = 2000                      # 2026년 나이 26 → 기준 154bpm
ACCEL = {"bin_s": 10, "min_samples": 25}
IBI = {"min_ms": 300, "max_ms": 2000, "max_change": 0.20, "max_chunk_gap_s": 5}


def make_rows(seconds: int, hr=lambda s: 80.0, hr_status=lambda s: 1, moving=lambda s: False,
              acc_on=lambda s: True, ibi_ok=lambda s: False) -> pd.DataFrame:
    """1초마다 HR 줄, 5Hz 가속도 줄, (ibi_ok 인 초에는) IBI 한 줄. 값이 None 이면 그 초 HR 줄을 넣지 않는다."""
    recs = []
    for s in range(seconds):
        t = T0 + pd.Timedelta(seconds=s)
        if acc_on(s):
            amp = 800 if moving(s) else 15
            for i in range(5):
                recs.append({"t": t + pd.Timedelta(milliseconds=200 * i), "acc_x": 10.0, "acc_y": 20.0,
                             "acc_z": 4000 + amp * math.sin((s * 5 + i) * 1.3)})
        v = hr(s)
        if v is not None:
            recs.append({"t": t + pd.Timedelta(milliseconds=500), "hr_device": float(v), "hr_device_status": float(hr_status(s))})
        if ibi_ok(s):
            recs.append({"t": t + pd.Timedelta(milliseconds=900), "ibi_list": "800", "ibi_status_list": "0"})
    df = pd.DataFrame(recs).sort_values("t", ignore_index=True)
    for c in ("acc_x", "acc_y", "acc_z", "hr_device", "hr_device_status"):
        if c not in df:
            df[c] = np.nan
    for c in ("ibi_list", "ibi_status_list", "label_block"):
        df[c] = df[c].fillna("") if c in df else ""
    return df


def grades(seconds: int, grade: int) -> pd.DataFrame:
    return pd.DataFrame({"minute": pd.date_range(T0, periods=seconds // 60 + 1, freq="1min"), "grade": grade})


# ---------------------------------------------------------------- 최소 안전선

def test_long_rule_fires_once_after_5_minutes_with_rest_gaps():
    # 작업(활동 등급 2) 중 HR 170 > 154. 2분마다 측정 쉼 15초(HR 줄 없음)가 있어도 이어 센다
    n = 12 * 60
    rows = make_rows(n, hr=lambda s: None if s % 120 >= 105 else 170, moving=lambda s: True)
    ev = min_safety_line(rows, BIRTH, grades(n, 2), accel_cfg=ACCEL)
    assert len(ev) == 1
    r = ev.iloc[0]
    assert (r.kind, r.rule, r.threshold) == (MIN_SAFETY, LONG, 154)
    assert 300 <= r.wall_s < 302 and r.start == T0 + pd.Timedelta(milliseconds=500)


def test_long_rule_needs_5_minutes():
    n = 4 * 60
    rows = make_rows(n, hr=lambda s: 170, moving=lambda s: True)
    assert min_safety_line(rows, BIRTH, grades(n, 2)).empty


def test_value_at_or_below_threshold_breaks_run():
    # 8분 중 4분째 한 번 기준과 같음 → 앞뒤 줄 모두 5분이 안 됨
    n = 8 * 60
    rows = make_rows(n, hr=lambda s: 154 if s == 240 else 170, moving=lambda s: True)   # 기준과 같으면 '넘음'이 아님
    assert min_safety_line(rows, BIRTH, grades(n, 2)).empty


def test_still_rule_fires_after_1_minute():
    n = 3 * 60
    rows = make_rows(n, hr=lambda s: 160 if s >= 30 else 90)
    ev = min_safety_line(rows, BIRTH, grades(n, 0), accel_cfg=ACCEL)
    assert len(ev) == 1 and ev.iloc[0].rule == STILL
    assert ev.iloc[0].fired_at == T0 + pd.Timedelta(seconds=90, milliseconds=500)
    assert ev.iloc[0].acc_sd < 60


def test_still_count_restarts_on_active_minute():
    # 분마다 등급이 활동 → 가벼움을 번갈아 오면 정지·가벼움 표본이 이어서 1분이 되지 않는다 (줄은 5분 안 됨)
    n = 4 * 60
    rows = make_rows(n, hr=lambda s: 165)
    g = grades(n, 0)
    g["grade"] = [2 if i % 2 == 0 else 1 for i in range(len(g))]
    assert min_safety_line(rows, BIRTH, g).empty


def test_unknown_grade_is_not_still():
    n = 3 * 60
    rows = make_rows(n, hr=lambda s: 160)
    assert min_safety_line(rows, BIRTH, grades(n, -1)).empty
    assert min_safety_line(rows, BIRTH, None).empty    # 1분 요약이 없으면 STILL 규칙이 돌지 않음


def test_long_gap_breaks_run():
    # 4분 넘음 → 유효 HR 90초 없음(움직임 오류) → 3분 반 넘음: max_gap_s 60 을 넘어 두 줄로 끊겨 5분이 안 됨
    n = 9 * 60
    rows = make_rows(n, hr=lambda s: 170, hr_status=lambda s: -2 if 240 <= s < 330 else 1, moving=lambda s: True)
    assert min_safety_line(rows, BIRTH, grades(n, 2)).empty
    # 같은 데이터라도 끊는 기준을 늘리면 이어 센다 (체크리스트 B-5 비교용)
    ev = min_safety_line(rows, BIRTH, grades(n, 2), settings=MonitorSettings(max_gap_s=120))
    assert list(ev["rule"]) == [LONG]


def test_off_wrist_breaks_run():
    n = 9 * 60
    rows = make_rows(n, hr=lambda s: 170, hr_status=lambda s: -3 if s == 270 else 1, moving=lambda s: True)
    assert min_safety_line(rows, BIRTH, grades(n, 2)).empty


def test_no_birth_year_skips_min_safety():
    rows = make_rows(12 * 60, hr=lambda s: 200)
    assert min_safety_line(rows, None, grades(12 * 60, 0)).empty


# ---------------------------------------------------------------- 맥박 신호 소실

def test_pulse_loss_measured_60s_when_still():
    # 가만히 있는데 60초부터 HR 이 신호 약함(−10)이고 IBI 도 없음 → 마지막 유효 값 뒤 잰 시간 60초에 후보
    rows = make_rows(240, hr_status=lambda s: 1 if s < 60 or s >= 200 else -10, ibi_ok=lambda s: s < 60)
    ev = pulse_loss(rows, IBI, ACCEL, [Interval(T0, T0 + pd.Timedelta(minutes=10), WORK)])
    assert len(ev) == 1
    r = ev.iloc[0]
    assert (r.kind, r.rule, r.measured_s, r.segment) == (PULSE_LOSS, MEASURED, 60, WORK)
    # 마지막 IBI 줄은 59.9초(800ms 한 박) → 박동은 줄 시각부터 앞으로 놓여 60.7초 (resilience/ibi.extract_beats)
    assert r.start == T0 + pd.Timedelta(seconds=60, milliseconds=700)
    assert r.end == T0 + pd.Timedelta(seconds=200, milliseconds=500)


def test_short_gap_or_moving_is_not_pulse_loss():
    short = make_rows(240, hr_status=lambda s: -10 if 60 <= s < 110 else 1)
    assert pulse_loss(short, IBI, ACCEL).empty
    moving = make_rows(240, hr_status=lambda s: -10 if 60 <= s < 200 else 1, moving=lambda s: 60 <= s < 200)
    assert pulse_loss(moving, IBI, ACCEL).empty


def test_off_wrist_gap_is_not_pulse_loss():
    rows = make_rows(240, hr_status=lambda s: -3 if 60 <= s < 200 else 1)
    assert pulse_loss(rows, IBI, ACCEL).empty


def test_wall_rule_when_acc_stops():
    # 가속도가 40초 뒤 끊기면(측정 쉼처럼) 잰 시간이 60초에 닿지 않아 벽시계 90초에 후보
    rows = make_rows(240, hr_status=lambda s: 1 if s < 60 or s >= 200 else -10, acc_on=lambda s: not (100 <= s < 200))
    ev = pulse_loss(rows, IBI, ACCEL)
    assert list(ev["rule"]) == [WALL] and ev.iloc[0].wall_s == 90 and ev.iloc[0].measured_s == 40


def test_spo2_time_is_not_wall_clock():
    rows = make_rows(240, hr_status=lambda s: 1 if s < 60 or s >= 200 else -10, acc_on=lambda s: not (100 <= s < 200))
    spo2 = Interval(T0 + pd.Timedelta(seconds=100), T0 + pd.Timedelta(seconds=145), SPO2)
    ev = pulse_loss(rows, IBI, ACCEL, [spo2])
    # 마지막 유효 HR 은 59.5초. SpO2 45초를 벽시계에서 빼므로 후보가 그만큼 늦게 난다 (빼지 않으면 149초)
    assert pulse_loss(rows, IBI, ACCEL).iloc[0].fired_at == T0 + pd.Timedelta(seconds=59 + 90)
    assert ev.iloc[0].fired_at == T0 + pd.Timedelta(seconds=59 + 90 + 45)


def test_spo2_seconds_are_not_measured_time():
    # PR #116 리뷰 1번. 휴식 중 SpO2 45초(100~145초): PPG 가 꺼져 HR 줄이 없고, 가속도는 계속 들어오며 작업자는
    # 가만히 앉아 있다. PPG 를 다시 켠 뒤 HR 이 잡히기까지 30초(CLAUDE.md: 멈춘 뒤 20~40초) 걸려 175초에 돌아온다.
    # 마지막 유효 HR(99.5초) ~ 175.5초 간격 76초 중 SpO2 를 뺀 잰 시간은 약 31초라 후보가 아니어야 한다
    spo2 = Interval(T0 + pd.Timedelta(seconds=100), T0 + pd.Timedelta(seconds=145), SPO2)

    def hr_back_at(back):
        return dict(hr=lambda s: None if 100 <= s < 145 else 80,
                    hr_status=lambda s: 1 if s < 100 or s >= back else -10)

    assert pulse_loss(make_rows(240, **hr_back_at(175)), IBI, ACCEL, [spo2]).empty
    # HR 이 끝내 안 돌아오면(300초) SpO2 를 뺀 잰 시간 60초에 후보가 나야 한다 — SpO2 뒤 59초 이후
    ev = pulse_loss(make_rows(360, **hr_back_at(300)), IBI, ACCEL, [spo2])
    assert list(ev["rule"]) == [MEASURED] and ev.iloc[0].measured_s == 60
    assert ev.iloc[0].fired_at >= spo2.end + pd.Timedelta(seconds=59)


def test_no_data_seconds_are_not_pulse_loss():
    # PR #116 리뷰 2번. 앉아 쉬다가 마지막 유효 HR(59.5초) 뒤 가속도·HR(−10) 줄이 15초 들어오고,
    # 워치와 폰 연결이 5분 끊겨(75~375초) 센서 줄이 하나도 없다가 다시 들어온다.
    # 줄이 없는 시간은 연결 끊김(기기 사유)이라 맥박 신호 소실 후보가 아니어야 한다
    gone = lambda s: 75 <= s < 375
    rows = make_rows(480, hr=lambda s: None if gone(s) else 80,
                     hr_status=lambda s: 1 if s < 60 or s >= 375 else -10,
                     acc_on=lambda s: not gone(s))
    assert pulse_loss(rows, IBI, ACCEL).empty
    # 끊기기 전에 이미 잰 시간 60초가 찼으면 그 후보는 그대로 낸다. 간격은 끊기기 전 마지막 줄에서 닫힌다
    gone = lambda s: 150 <= s < 450
    rows = make_rows(540, hr=lambda s: None if gone(s) else 80,
                     hr_status=lambda s: 1 if s < 60 or s >= 450 else -10,
                     acc_on=lambda s: not gone(s))
    ev = pulse_loss(rows, IBI, ACCEL)
    assert list(ev["rule"]) == [MEASURED] and ev.iloc[0].fired_at == T0 + pd.Timedelta(seconds=119)
    assert ev.iloc[0].end == T0 + pd.Timedelta(seconds=149, milliseconds=800)


def test_trailing_gap_until_end_of_data():
    rows = make_rows(200, hr_status=lambda s: 1 if s < 60 else -10)
    ev = pulse_loss(rows, IBI, ACCEL)
    assert len(ev) == 1 and pd.isna(ev.iloc[0].end)


# ---------------------------------------------------------------- 합치기

def test_monitor_events_and_alert_dates():
    n = 3 * 60
    rows = make_rows(n, hr=lambda s: 160 if s < 100 else 80, hr_status=lambda s: -10 if s >= 100 else 1)
    ev = monitor_events(rows, IBI, ACCEL, birth_year=BIRTH, minutes=grades(n, 0))
    assert list(ev["kind"]) == [MIN_SAFETY, PULSE_LOSS]
    assert ev["fired_at"].is_monotonic_increasing
    assert alert_dates(ev) == {"2026-11-19"}
    assert alert_dates(ev.iloc[:0]) == set()


# ---------------------------------------------------------------- PR #116 리뷰 3~9번

def test_still_sd_follows_config_grade_edges():
    # 1분 요약 등급과 같은 정지 경계를 쓴다 (리뷰 3번). make_rows 의 정지 가속도는 10초 SD 약 10.7
    assert MonitorSettings.from_config({"grade_edges": [40, 300]}).still_sd == 40
    assert MonitorSettings.from_config({}).still_sd == MonitorSettings().still_sd == 60
    rows = make_rows(200, hr_status=lambda s: 1 if s < 60 else -10)
    assert len(pulse_loss(rows, IBI, ACCEL)) == 1
    assert pulse_loss(rows, IBI, {**ACCEL, "grade_edges": [5, 300]}).empty   # 경계 5 → SD 10.7 은 움직임
    with pytest.raises(ValueError):
        MonitorSettings.from_config({"grade_edges": [300, 60]})


def test_activity_grades_match_window_features():
    # 등급만 구해도 1분 요약 grade 와 같다 (리뷰 5번). 정지 → 움직임 → 가속도 끊김
    n = 5 * 60
    rows = make_rows(n, moving=lambda s: 120 <= s < 200, acc_on=lambda s: not (230 <= s < 300))
    origin = T0 + pd.Timedelta(seconds=7)
    for o in (None, origin):
        w = window_features(rows, IBI, ACCEL, origin=o)
        g = activity_grades(rows, ACCEL, origin=o)
        want = w.loc[w["grade"] >= 0, ["minute", "grade"]].reset_index(drop=True)
        got = g.loc[g["grade"] >= 0].reset_index(drop=True)
        pd.testing.assert_frame_equal(got, want, check_dtype=False)
        # 등급이 −1 인 분은 activity_grades 에 없거나 −1 → 최소 안전선에서는 같은 뜻
        assert set(g["minute"]) <= set(w["minute"])
    assert activity_grades(rows.iloc[:0], ACCEL).empty


def test_monitor_events_reuses_day_signals(monkeypatch):
    # signals 를 넘기면 박동 추출·필터를 다시 돌리지 않고 결과는 같다 (리뷰 6번)
    import anomaly.recovery as recovery
    n = 3 * 60
    rows = make_rows(n, hr=lambda s: 160 if s < 100 else 80, hr_status=lambda s: -10 if s >= 100 else 1,
                     ibi_ok=lambda s: s < 100)
    sig = recovery.day_signals(rows, IBI)
    want = monitor_events(rows, IBI, ACCEL, birth_year=BIRTH, minutes=grades(n, 0))

    def boom(*a, **k):
        raise AssertionError("박동을 다시 추출함")
    import anomaly.monitor as monitor
    for mod, name in ((recovery, "extract_beats"), (recovery, "hr_series"), (monitor, "hr_series"), (monitor, "day_signals")):
        monkeypatch.setattr(mod, name, boom)
    got = monitor_events(rows, IBI, ACCEL, birth_year=BIRTH, minutes=grades(n, 0), signals=sig)
    pd.testing.assert_frame_equal(got, want)


def test_off_wrist_between_uses_open_interval():
    # 미착용 줄이 줄 끝 표본과 같은 시각이면 '사이'가 아니다 (searchsorted 로 바꾼 뒤에도 a < t < b, 리뷰 7번)
    from anomaly.monitor import _off_between
    off = np.sort(np.array(["2026-11-19T09:00:10", "2026-11-19T09:00:30"], dtype="datetime64[ns]"))
    t = lambda s: np.datetime64(f"2026-11-19T09:00:{s:02d}", "ns")
    assert not _off_between(off, t(10), t(30))
    assert _off_between(off, t(9), t(11)) and _off_between(off, t(20), t(31))
    assert not _off_between(off, t(11), t(29)) and not _off_between(off[:0], t(0), t(59))


def test_sd10_without_accel_config_keeps_a_time_index():
    """가속도 설정이 없을 때 빈 결과도 acc_std_bins 처럼 시각 인덱스 (시각과 비교해도 TypeError 가 나지 않음, PR #126 리뷰 5번)."""
    from anomaly.monitor import _sd10
    sd = _sd10(pd.DataFrame({"t": pd.to_datetime([])}), None)
    assert sd.empty and isinstance(sd.index, pd.DatetimeIndex)
    assert sd[sd.index >= pd.Timestamp("2026-11-23 09:00")].empty

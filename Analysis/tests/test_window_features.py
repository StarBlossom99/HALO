"""1분 구간 요약(anomaly/features.py)·하루 시간표(anomaly/schedule.py) 테스트. 실측 CSV 없이 돈다."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from anomaly.features import COLUMNS, WindowSettings, assign_intervals, tanaka_hr_max, window_features
from anomaly.schedule import (AM, BASELINE, LUNCH, PM, POST_LUNCH, REST_LATE, REST_WINDOW, SPO2, WORK, Interval,
                              ScheduleSettings, day_schedule, rest_times, segments_from_labels)
from resilience.config import DEFAULTS, apply_label_fixes, load_config, parse_label_fix
from resilience.ibi import minute_rmssd
from resilience.loader import load_csv
from tests.synth import make_csv

D = "2026-11-17"


def ts(hm: str) -> pd.Timestamp:
    return pd.Timestamp(f"{D} {hm}")


# ---------------------------------------------------------------- 하루 시간표

def test_default_schedule_rest_times_and_lunch():
    iv = day_schedule(ts("08:00"), shift_end=ts("18:00"))
    # 기본값 50분 / 10분(관리자 입력 전 초기값, 2026-11-16): 오전 4번, 점심(12:00~13:00) 뒤 13:50부터 한 시간마다
    assert [f"{t:%H:%M}" for t in rest_times(iv)] == ["08:50", "09:50", "10:50", "11:50",
                                                      "13:50", "14:50", "15:50", "16:50", "17:50"]
    assert [i.slot for i in iv if i.segment == REST_WINDOW][3:6] == [AM, POST_LUNCH, PM]
    lunch = [i for i in iv if i.segment == LUNCH]
    assert len(lunch) == 1 and (lunch[0].start, lunch[0].end) == (ts("12:00"), ts("13:00"))
    assert iv[0] == Interval(ts("08:00"), ts("08:02"), BASELINE, AM)
    # 이어 붙인 구간이 빈틈·겹침 없이 근무 시작 ~ 끝을 덮는다
    assert all(a.end == b.start for a, b in zip(iv, iv[1:]))
    assert iv[-1].end == ts("18:00")


def test_field_schedule_100_20():
    # 이 과제의 현장 시간표 1시간 40분 / 20분 (팀이 2시간 주기로 맞춘 값, 2026-11-16): 1:40 · 3:40 (오전), 6:40, 8:40
    iv = day_schedule(ts("08:00"), 100, 20, ts("18:00"))
    assert [f"{t:%H:%M}" for t in rest_times(iv)] == ["09:40", "11:40", "14:40", "16:40"]


def test_rest_window_and_late_bounds():
    iv = day_schedule(ts("08:00"), 105, 15, ts("18:00"))
    first_rw = next(i for i in iv if i.segment == REST_WINDOW)
    first_sp = next(i for i in iv if i.segment == SPO2)
    first_rl = next(i for i in iv if i.segment == REST_LATE)
    assert (first_rw.start, first_rw.end) == (ts("09:43"), ts("09:52"))   # T − 2분 ~ T + 7분
    # 폰 DayPlan.kt 처럼 T + 7분부터 45초 SpO2, 휴식 후반은 T + 7:45 ~ T + m
    assert (first_sp.start, first_sp.end) == (ts("09:52"), ts("09:52:45"))
    assert (first_rl.start, first_rl.end) == (ts("09:52:45"), ts("10:00"))


def test_slots_after_lunch():
    iv = day_schedule(ts("08:00"), 105, 15, ts("18:00"))
    rw = [i for i in iv if i.segment == REST_WINDOW]
    assert [i.slot for i in rw] == [AM, AM, POST_LUNCH, PM]
    # 점심 뒤 첫 휴식 끝까지는 POST_LUNCH, 그 뒤 작업은 PM
    after = [i for i in iv if i.start >= ts("13:00")]
    assert [i.slot for i in after if i.end <= ts("15:00")] == [POST_LUNCH] * 4   # 작업·휴식 창·SpO2·휴식 후반
    assert all(i.slot == PM for i in after if i.start >= ts("15:00"))


def test_rest_skipped_when_window_crosses_lunch():
    # n 60 / m 15: 휴식 9:00, 10:15, 11:30 → 11:30 + 7분 = 11:37 ≤ 12:00 이라 들어감, 그다음 12:45 는 점심 뒤 주기
    iv = day_schedule(ts("08:00"), 60, 15, ts("14:30"))
    assert [f"{t:%H:%M}" for t in rest_times(iv)] == ["09:00", "10:15", "11:30", "14:00"]
    # n 105 / m 30: 두 번째 휴식 T = 10:15 + 1:45 = 12:00 → 창 끝 12:07 이 점심을 넘어 건너뜀
    iv = day_schedule(ts("08:00"), 105, 30, ts("13:30"))
    assert [f"{t:%H:%M}" for t in rest_times(iv)] == ["09:45"]
    assert [i.segment for i in iv if ts("10:15") <= i.start < ts("13:00")] == [WORK, LUNCH]


def test_rest_late_clipped_at_lunch():
    # n 105 / m 20: 휴식 9:45 (끝 10:05), 11:50 → 창 끝 11:57 ≤ 12:00 이라 들어가고, 후반(~12:10)은 점심 시작에서 자름
    iv = day_schedule(ts("08:00"), 105, 20, ts("13:30"))
    late = [i for i in iv if i.segment == REST_LATE]
    assert [f"{t:%H:%M}" for t in rest_times(iv)][:2] == ["09:45", "11:50"]
    assert (late[1].start, late[1].end) == (ts("11:57:45"), ts("12:00"))


def test_schedule_rejects_too_short_rest():
    with pytest.raises(ValueError):
        day_schedule(ts("08:00"), 105, 5)


def test_schedule_horizon_12h_like_dayplan():
    # 끝을 안 주면 폰 DayPlan.HORIZON_MIN 처럼 근무 시작 + 12시간까지. 끝을 더 늦게 주면 자르지 않고 오류 (PR #77 3차 리뷰)
    assert day_schedule(ts("08:00"))[-1].end == ts("20:00")
    assert day_schedule(ts("08:00"), shift_end=ts("20:00"))[-1].end == ts("20:00")
    with pytest.raises(ValueError, match="12시간"):
        day_schedule(ts("08:00"), shift_end=ts("23:00"))
    with pytest.raises(ValueError, match="6시간"):   # 문구는 horizon_min 에서 만든다
        day_schedule(ts("08:00"), shift_end=ts("15:00"), settings=ScheduleSettings(horizon_min=360))
    # 휴식 창 시작이 12시간을 넘는 휴식은 만들지 않음 (DayPlan: t − 2 >= HORIZON 이면 멈춤)
    assert all(t - pd.Timedelta(minutes=2) < ts("20:00") for t in rest_times(day_schedule(ts("08:00"))))


def test_schedule_rejects_end_before_start():
    with pytest.raises(ValueError):
        day_schedule(ts("09:00"), shift_end=ts("08:00"))


def test_rest_times_follow_custom_settings():
    # 휴식 창 앞쪽을 3분으로 바꿔도 T 는 그대로 (전에는 기본 설정 2분으로 되돌려 계산해 1분 일렀음)
    iv = day_schedule(ts("08:00"), 105, 15, ts("12:00"), settings=ScheduleSettings(window_before_s=180))
    assert [f"{t:%H:%M}" for t in rest_times(iv)] == ["09:45", "11:45"]
    assert next(i for i in iv if i.segment == REST_WINDOW).start == ts("09:42")


# ---------------------------------------------------------------- 1분 칸에 모드 붙이기

def test_assign_intervals_uses_largest_overlap():
    minutes = pd.Series(pd.to_datetime([f"{D} 09:00", f"{D} 09:01", f"{D} 09:02"]))
    iv = [Interval(ts("09:00"), ts("09:01:40"), BASELINE, AM), Interval(ts("09:01:40"), ts("09:03"), WORK, AM)]
    got = assign_intervals(minutes, iv)
    assert list(got["segment"]) == [BASELINE, BASELINE, WORK]   # 09:01 은 기준선 40초 > 작업 20초
    assert list(assign_intervals(minutes, [])["segment"]) == ["", "", ""]


# ---------------------------------------------------------------- 1분 요약 (합성 세트: 기준선 3분 HR 70 → 부하 → 휴식)

def test_window_features_from_synthetic_set(tmp_path):
    rec = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",)))
    w = window_features(rec.rows, DEFAULTS["ibi"], DEFAULTS["accel"])
    assert list(w.columns) == COLUMNS
    base = w[w["label"] == "안정 앉음"]
    load = w[w["label"] == "기타"]
    assert (base["grade"] == 0).all() and (base["feature_set"] == "STATIC").all()
    full = load.iloc[:2]   # 부하 150초 = 꽉 찬 2분 + 휴식과 섞인 1분
    assert (full["grade"] == 2).all() and (full["feature_set"] == "MOVING").all()   # 부하 블록 10초 SD ≈ 565
    assert load["grade"].iloc[2] >= 1
    assert base["hr_mean"].iloc[1] == pytest.approx(70, abs=0.5)
    assert base["rmssd"].iloc[1] == pytest.approx(40, abs=2)                         # 지터 20 → RMSSD ≈ 40
    assert base["usable"].iloc[1]
    # 모드 구간을 안 주면 segment·%HRR 은 빈칸
    assert (w["segment"] == "").all() and w["hrr_pct"].isna().all()


def test_label_segments_and_hrr(tmp_path):
    rec = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",)))
    iv, _ = segments_from_labels(rec.rows, DEFAULTS["labels"])
    assert [i.segment for i in iv] == [BASELINE, WORK, REST_WINDOW] and all(i.slot == "" for i in iv)
    w = window_features(rec.rows, DEFAULTS["ibi"], DEFAULTS["accel"], intervals=iv, birth_year=1996)
    assert list(w["segment"].iloc[:3]) == [BASELINE] * 3
    # 기준선 끝 09:03 이전 분은 안정 심박 없음, 그 뒤는 기준선 마지막 90초 HR 70
    assert w["hr_rest"].iloc[:3].isna().all()
    after = w[w["minute"] >= pd.Timestamp("2026-11-10 09:03")]
    assert (after["hr_rest"] == 70).all()
    hr_max = tanaka_hr_max(2026 - 1996)                                                   # 187
    assert hr_max == pytest.approx(187.0)
    peak = w[w["minute"] == pd.Timestamp("2026-11-10 09:04")].iloc[0]                    # 부하 2분째, HR 115~130
    assert peak["segment"] == WORK
    assert peak["hrr_pct"] == pytest.approx((peak["hr_mean"] - 70) / (hr_max - 70) * 100)
    assert 30 < peak["hrr_pct"] < 45                                                   # (≈115 − 70) ÷ (187 − 70)


def test_schedule_origin_aligns_minutes(tmp_path):
    # 근무 시작 09:00:20 이면 1분 칸도 :20 초부터 나뉘고 그 전 줄은 버린다
    rec = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00",)))
    start = pd.Timestamp("2026-11-10 09:00:20")
    iv = day_schedule(start, 105, 15, pd.Timestamp("2026-11-10 09:12"))
    w = window_features(rec.rows, DEFAULTS["ibi"], DEFAULTS["accel"], intervals=iv, birth_year=1996, origin=start)
    assert w["minute"].iloc[0] == start and (w["minute"].dt.second == 20).all()
    assert list(w["segment"].iloc[:3]) == [BASELINE, BASELINE, WORK]
    assert (w["slot"] == AM).all()


def test_window_features_reports_exclusion_reason():
    t = pd.date_range("2026-11-12 09:00", periods=30, freq="1s")
    rows = pd.DataFrame({"t": t, "hr_device": 80.0, "hr_device_status": 1.0, "acc_x": np.nan, "acc_y": np.nan,
                         "acc_z": np.nan, "ppg_green_status": np.nan, "ibi_list": "", "ibi_status_list": "",
                         "label_block": ""})
    w = window_features(rows, DEFAULTS["ibi"], DEFAULTS["accel"])
    assert w["reason"].iloc[0] == "acc_few" and not w["usable"].iloc[0]


def _still_rows(n_s=60, status=1.0, **extra):
    t = pd.date_range("2026-11-12 09:00", periods=n_s * 5, freq="200ms")
    rows = pd.DataFrame({"t": t, "acc_x": 10.0, "acc_y": 20.0, "acc_z": 4000 + 15 * np.sin(np.arange(len(t)) * 1.3),
                         "hr_device": np.nan, "hr_device_status": np.nan, "ppg_green_status": 0.0,
                         "ibi_list": "", "ibi_status_list": "", "label_block": ""})
    sec = rows["t"].dt.microsecond == 0
    rows.loc[sec, "hr_device"] = 0.0 if status == -3 else 80.0
    rows.loc[sec, "hr_device_status"] = status
    for k, v in extra.items():
        rows[k] = v
    return rows


def test_off_wrist_reason():
    w = window_features(_still_rows(status=-3.0), DEFAULTS["ibi"], DEFAULTS["accel"])
    assert w["reason"].iloc[0].split(";")[0] == "off_wrist" and not w["usable"].iloc[0]
    assert w["measured_s"].iloc[0] == 60


def test_measured_s_counts_acc_rows_without_ppg():
    """새 앱 작업 모드(105/15): 원시 PPG 를 보내지 않아도 가속도가 온 초를 세고, 15초 쉼(센서 모두 꺼짐)은 빠진다."""
    rows = _still_rows(ppg_green_status=np.nan)
    rest = (rows["t"] >= pd.Timestamp("2026-11-12 09:00:45")) & (rows["t"] < pd.Timestamp("2026-11-12 09:01:00"))
    rows = rows[~rest].reset_index(drop=True)
    w = window_features(rows, DEFAULTS["ibi"], DEFAULTS["accel"])
    assert w["measured_s"].iloc[0] == 45


def test_measured_s_ignores_ppg_only_rows():
    """PPG 줄만 있고 가속도가 없는 초는 세지 않는다 (잰 초의 기준은 가속도)."""
    rows = _still_rows()
    rows[["acc_x", "acc_y", "acc_z"]] = np.nan
    w = window_features(rows, DEFAULTS["ibi"], DEFAULTS["accel"])
    assert w["measured_s"].iloc[0] == 0


def test_skin_temperature_only_status_zero():
    rows = _still_rows(temp_object="", temp_status="")
    rows.loc[[0, 100], ["temp_object", "temp_status"]] = [["32.0", "0"], ["33.0", "0"]]
    rows.loc[200, ["temp_object", "temp_status"]] = ["20.0", "-1"]   # 상태 0 이 아니면 버림
    w = window_features(rows, DEFAULTS["ibi"], DEFAULTS["accel"])
    assert w["temp_mean"].iloc[0] == pytest.approx(32.5) and w["temp_n"].iloc[0] == 2
    # 피부 온도는 usable 에 영향 없음
    no_temp = window_features(_still_rows(), DEFAULTS["ibi"], DEFAULTS["accel"])
    assert no_temp["temp_mean"].isna().all() and no_temp["temp_n"].iloc[0] == 0
    assert w["reason"].iloc[0] == no_temp["reason"].iloc[0]


# ---------------------------------------------------------------- 라벨 구간 (PR #77 리뷰)

def test_label_segments_end_at_last_labeled_row(tmp_path):
    # 휴식 블록 뒤 라벨이 꺼진 시간은 REST_WINDOW 가 아니다 (전에는 다음 라벨 시작까지 늘어남)
    rec = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00", "15:00:00")))
    iv, _ = segments_from_labels(rec.rows, DEFAULTS["labels"])
    rests = [i for i in iv if i.segment == REST_WINDOW]
    assert len(rests) == 2
    assert rests[0].end < pd.Timestamp("2026-11-10 09:11:01")          # 휴식 330초 끝 ≈ 09:11:00
    rows = rec.rows
    last_rest = rows.loc[(rows["label_block"] == "휴식") & (rows["t"] < pd.Timestamp("2026-11-10 12:00")), "t"].max()
    assert rests[0].end == last_rest + pd.Timedelta(milliseconds=1)


def test_label_segments_follow_skip_memos(tmp_path):
    # 아침 실내 자전거(skip_memos)는 세트 분석처럼 빠지고, 그 앞 기준선·뒤 휴식도 모드를 받지 않는다
    rec = load_csv(make_csv(tmp_path / "s.csv", starts=("07:00:00", "09:00:00"), memos={0: "실내 자전거"}))
    labels = {**DEFAULTS["labels"], "skip_memos": ["실내자전거"]}
    iv, _ = segments_from_labels(rec.rows, labels)
    assert [i.segment for i in iv] == [BASELINE, WORK, REST_WINDOW]
    assert all(i.start >= pd.Timestamp("2026-11-10 09:00") for i in iv)
    w = window_features(rec.rows, DEFAULTS["ibi"], DEFAULTS["accel"], intervals=iv)
    bike = w[w["minute"] < pd.Timestamp("2026-11-10 08:00")]
    assert (bike["segment"] == "").all() and bike["hr_rest"].isna().all()


def test_apply_label_fixes_shared_helper():
    t = pd.date_range("2026-11-12 09:00", periods=10, freq="1s")
    rows = pd.DataFrame({"t": t, "label_block": "안정 앉음"})
    fix = parse_label_fix("P1 2026-11-12 09:00:03 09:00:06 기타")
    other = parse_label_fix("P2 2026-11-12 09:00:03 09:00:06 기타")
    out, applied = apply_label_fixes(rows, [fix, other], "P1", "2026-11-12")
    assert list(out["label_block"].iloc[2:7]) == ["안정 앉음", "기타", "기타", "기타", "안정 앉음"]
    assert applied == [(fix, 3)]                                         # 고른 보정과 바뀐 줄 수를 돌려줌
    same, none = apply_label_fixes(rows, [fix], "P2", "2026-11-12")
    assert same is rows and none == []                                   # 다른 참가자 보정은 안 씀


def test_label_segments_skip_excluded_sets(tmp_path):
    # set_overrides '제외' 세트는 세트 분석처럼 모드를 받지 않아, 그 기준선이 뒤 분의 안정 심박이 되지 않는다
    rec = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00", "11:00:00")))
    iv, gone = segments_from_labels(rec.rows, DEFAULTS["labels"], exclude_at=[pd.Timestamp("2026-11-10 09:05")])
    assert [i.segment for i in iv] == [BASELINE, WORK, REST_WINDOW]
    assert all(i.start >= pd.Timestamp("2026-11-10 11:00") for i in iv)
    assert [sw.number for sw in gone] == [1]                             # 실제로 뺀 세트를 돌려줌
    _, none = segments_from_labels(rec.rows, DEFAULTS["labels"], exclude_at=[pd.Timestamp("2026-11-10 13:00")])
    assert none == []                                                    # 아무 세트에도 안 걸린 시각


def test_label_segments_exclude_first_chained_set(tmp_path):
    # 연속 세트의 첫 세트를 빼면 뒤 세트가 이어받은 그 기준선도 BASELINE 으로 다시 들어가지 않는다 (PR #77 3차 리뷰)
    rec = load_csv(make_csv(tmp_path / "c.csv", starts=("09:00:00", "09:11:00", "09:19:00"), no_baseline=(1, 2)))
    iv, gone = segments_from_labels(rec.rows, DEFAULTS["labels"], exclude_at=[pd.Timestamp("2026-11-10 09:01")])
    assert [sw.number for sw in gone] == [1]
    assert BASELINE not in [i.segment for i in iv]
    assert [i.segment for i in iv] == [WORK, REST_WINDOW, WORK, REST_WINDOW]
    w = window_features(rec.rows, DEFAULTS["ibi"], DEFAULTS["accel"], intervals=iv)
    assert w["hr_rest"].isna().all()                                     # 뒤 분의 안정 심박이 되지 않음


def test_label_segments_exclude_uses_anchored_recovery(tmp_path):
    # 휴식 버튼을 1분 먼저 누르고 마저 걸은 세트: 세트 분석은 회복을 걷기 멈춘 시각(09:05:30)부터 5분으로 옮긴다.
    # '제외' 시각 09:10 은 옮긴 회복(~09:10:30) 안이라 세트 분석처럼 이 세트가 빠져야 한다 (PR #77 3차 리뷰)
    rec = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00", "11:00:00")))
    rows = rec.rows.copy()
    early = (rows["t"] >= pd.Timestamp("2026-11-10 09:04:30")) & (rows["t"] < pd.Timestamp("2026-11-10 09:05:30"))
    rows.loc[early, "label_block"] = "휴식"
    from resilience.sets import find_blocks, find_sets
    button, _ = find_sets(find_blocks(rows), DEFAULTS["labels"], DEFAULTS["windows"])
    at = pd.Timestamp("2026-11-10 09:10")
    assert not button[0].covers(at)                                      # 버튼 기준이면 09:09:30 에 끝남
    _, gone = segments_from_labels(rows, DEFAULTS["labels"], exclude_at=[at])
    assert [sw.number for sw in gone] == [1]


def test_excluded_overrides_pick_pid_date_and_exclude_only():
    from resilience.config import parse_set_override
    from window_features import excluded_overrides
    ovr = [parse_set_override(t) for t in ("P1 2026-11-10 09:05 제외", "P1 2026-11-10 11:05 P1_D1_9",
                                           "P2 2026-11-10 09:05 제외", "P1 2026-11-11 09:05 제외")]
    assert [o.text for o in excluded_overrides(ovr, "P1", "2026-11-10")] == ["P1 2026-11-10 09:05 제외"]
    assert excluded_overrides(ovr, None, "2026-11-10") == []


@pytest.mark.parametrize("argv", [["x.csv", "--shift-start", "08:00", "--shift-end", "21:00"],
                                  ["x.csv", "--shift-end", "18:00"],
                                  ["x.csv", "--shift-start", "09:00", "--shift-end", "08:00"]])
def test_cli_rejects_bad_schedule_options(argv, capsys):
    from window_features import main
    with pytest.raises(SystemExit) as e:
        main(argv)
    err = capsys.readouterr().err
    assert e.value.code == 2 and ("시간표 옵션" in err or "--shift-end" in err)


# ---------------------------------------------------------------- 1분 격자·no_data (PR #77 리뷰)

def test_minute_grid_has_no_holes():
    a, b = _still_rows(), _still_rows()
    b["t"] = b["t"] + pd.Timedelta(minutes=3)                         # 09:01~09:02 는 줄이 하나도 없음
    extra = pd.DataFrame({"t": [pd.Timestamp("2026-11-12 09:01:30")], "battery": [80.0],   # 배터리 줄만 온 분
                          "ibi_list": [""], "ibi_status_list": [""], "label_block": [""]})
    rows = pd.concat([a, extra, b], ignore_index=True)
    w = window_features(rows, DEFAULTS["ibi"], DEFAULTS["accel"])
    assert list(w["minute"].dt.strftime("%H:%M")) == ["09:00", "09:01", "09:02", "09:03"]
    assert list(w["reason"].iloc[1:3]) == ["no_data", "no_data"] and not w["usable"].iloc[1:3].any()
    assert w["measured_s"].iloc[1] == 0


# ---------------------------------------------------------------- 설정 (PR #77 리뷰)

def test_grade_edges_from_config():
    accel = {**DEFAULTS["accel"], "grade_edges": [10, 20]}
    ws = WindowSettings.from_config(accel)
    assert ws.grade_edges == (10.0, 20.0)
    w = window_features(_still_rows(), DEFAULTS["ibi"], DEFAULTS["accel"], ws)
    assert w["grade"].iloc[0] == 1     # 정지 흔들림 SD ≈ 10 이상 → 경계를 낮추면 가벼움
    # settings 를 생략해도 accel_cfg 의 경계를 따른다
    assert window_features(_still_rows(), DEFAULTS["ibi"], accel)["grade"].iloc[0] == 1


@pytest.mark.parametrize("edges", [[300, 60], [60], [60, 60], 60, None, [0, 300], [-5, 300], ["a", 300]])
def test_grade_edges_rejects_bad_values(edges):
    # 잘못된 값은 TypeError 가 아니라 같은 안내 문구의 ValueError (PR #77 3차 리뷰)
    with pytest.raises(ValueError, match="grade_edges"):
        WindowSettings(grade_edges=edges)
    if edges is not None:   # config 에 빈칸(None)이면 기본 경계
        with pytest.raises(ValueError, match="grade_edges"):
            WindowSettings.from_config({**DEFAULTS["accel"], "grade_edges": edges})


def test_temperature_only_minute_is_not_no_data():
    a = _still_rows()
    t = pd.DataFrame({"t": [pd.Timestamp("2026-11-12 09:01:20")], "temp_object": ["33.0"], "temp_status": ["0"],
                      "ibi_list": [""], "ibi_status_list": [""], "label_block": [""]})
    b = _still_rows()
    b["t"] = b["t"] + pd.Timedelta(minutes=2)
    w = window_features(pd.concat([a, t, b], ignore_index=True), DEFAULTS["ibi"], DEFAULTS["accel"])
    row = w[w["minute"] == pd.Timestamp("2026-11-12 09:01")].iloc[0]
    assert row["reason"] != "no_data" and row["temp_n"] == 1


def test_all_invalid_ibi_keeps_ibi_columns():
    # 유효 IBI 가 0개여도 빈 RMSSD 가 시각 인덱스라 ibi_n·ibi_valid_ratio 가 분 격자에 붙는다
    rows = _still_rows()
    sec = rows["t"].dt.microsecond == 0
    rows.loc[sec, "ibi_list"] = "800;820;800;820"
    rows.loc[sec, "ibi_status_list"] = "-1;-1;-1;-1"
    assert isinstance(minute_rmssd(pd.DataFrame({"t": [], "ibi": [], "seq": [], "seg": [], "valid": []}).astype(
        {"valid": bool}), 10).index, pd.DatetimeIndex)
    w = window_features(rows, DEFAULTS["ibi"], DEFAULTS["accel"])
    assert w["ibi_n"].iloc[0] > 0 and w["ibi_valid_ratio"].iloc[0] == 0 and pd.isna(w["rmssd"].iloc[0])


def test_birth_years_from_local_config(tmp_path):
    cfg = tmp_path / "config.yaml"
    cfg.write_text("participants:\n  P1: ['abcd1234']\nlocal_config: config.local.yaml\n", encoding="utf-8")
    assert load_config(cfg).birth_years == {}
    local = tmp_path / "config.local.yaml"
    # 로컬 파일에서는 birth_years 만 읽는다: 다른 키(labels 등)는 무시
    local.write_text("birth_years:\n  P1: 1990\nlabels:\n  skip_memos: [계단]\n", encoding="utf-8")
    got = load_config(cfg)
    assert got.birth_years == {"P1": 1990} and got.labels["skip_memos"] == []
    local.write_text("birth_years:\n  P1: 19xx\n", encoding="utf-8")
    with pytest.raises(ValueError, match="숫자"):
        load_config(cfg)
    local.write_text("birth_years:\n  P1: 1800\n", encoding="utf-8")
    with pytest.raises(ValueError, match="범위"):
        load_config(cfg)
    # 비워 둔 참가자(P1:)는 건너뛴다: 그 참가자 %HRR 만 빈칸이고 설정 읽기는 된다 (PR #77 3차 리뷰)
    local.write_text("birth_years:\n  P1:\n", encoding="utf-8")
    assert load_config(cfg).birth_years == {}


def test_minute_rmssd_origin_and_boundary_pairs():
    # 박동 800/820 번갈아 → RMSSD 20. 분 경계를 넘는 쌍도 뒤 박동의 분에 들어간다
    n = 150
    ibis = np.array([800, 820] * (n // 2), float)
    t = pd.Timestamp("2026-11-12 09:00:20") + pd.to_timedelta(np.cumsum(ibis), unit="ms")
    beats = pd.DataFrame({"t": t, "ibi": ibis, "seq": np.arange(n), "seg": 0, "valid": True})
    clock = minute_rmssd(beats, 10)
    shifted = minute_rmssd(beats, 10, origin=pd.Timestamp("2026-11-12 09:00:20"))
    assert np.allclose(clock.to_numpy(), 20.0) and (clock.index.second == 0).all()
    assert (shifted.index.second == 20).all()


def _morning_baseline_only(tmp_path, short_s: float | None = None):
    """09:00 세트의 부하·휴식 줄을 지워 '오전 기준선 3분만 + 15:00 세트'인 날을 만든다 (11-18~ 수·금).
    short_s 를 주면 오전 기준선 라벨을 그 초만 남긴다."""
    rows = load_csv(make_csv(tmp_path / "s.csv", starts=("09:00:00", "15:00:00"))).rows
    t0 = pd.Timestamp("2026-11-10 09:00")
    cut = t0 + pd.Timedelta(seconds=short_s if short_s is not None else 180)
    keep = (rows["t"] < cut) | (rows["t"] >= pd.Timestamp("2026-11-10 15:00"))
    return rows[keep].reset_index(drop=True)


def test_standalone_morning_baseline_becomes_first_baseline(tmp_path):
    rows = _morning_baseline_only(tmp_path)
    iv, _ = segments_from_labels(rows, DEFAULTS["labels"])
    assert [i.segment for i in iv] == [BASELINE, BASELINE, WORK, REST_WINDOW]
    assert iv[0].start == pd.Timestamp("2026-11-10 09:00") and iv[0].end < pd.Timestamp("2026-11-10 09:03:01")
    # 휴식 요약의 근무 시작 기준선 = 오전 것 (합성 기준선 HR 70)
    from anomaly.recovery import recovery_events, rests_from_labels, workday_info
    ev = recovery_events(rows, rests_from_labels(iv), iv, DEFAULTS["ibi"], DEFAULTS["windows"])
    assert ev.iloc[0]["baseline_hr"] == 70
    assert workday_info(iv, rows, ev, DEFAULTS["ibi"])["shift_start"] == pd.Timestamp("2026-11-10 09:00")


def test_short_standalone_baseline_is_ignored(tmp_path):
    rows = _morning_baseline_only(tmp_path, short_s=60)   # 라벨 1분만 → standalone_baseline_min_s(120) 미만
    iv, _ = segments_from_labels(rows, DEFAULTS["labels"])
    assert [i.segment for i in iv] == [BASELINE, WORK, REST_WINDOW]
    assert iv[0].start >= pd.Timestamp("2026-11-10 15:00")

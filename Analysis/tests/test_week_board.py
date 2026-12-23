"""주간 수집 현황판(week_board.py)과 날짜별 근무 시각(--day-shift) 테스트. 실측 CSV 없이 돈다."""
from __future__ import annotations

import argparse

import openpyxl
import pandas as pd
import pytest

from tests.synth import make_csv
from anomaly.schedule import rest_times
from window_features import add_schedule_args, check_schedule_args, day_intervals


def _args(*argv):
    ap = argparse.ArgumentParser()
    add_schedule_args(ap)
    args = ap.parse_args(list(argv))
    check_schedule_args(ap, args)
    return args


def test_day_shift_overrides_one_date():
    args = _args("--shift-start", "08:50", "--shift-end", "17:50", "--day-shift", "2026-11-25=09:30-18:30")
    assert args.day_shifts == {"2026-11-25": ("09:30", "18:30", None, None)}
    rows = pd.DataFrame({"t": pd.to_datetime(["2026-11-25 10:00", "2026-11-25 18:00"])})
    iv, kept, start, _ = day_intervals(None, args, "2026-11-25", rows)
    assert start == pd.Timestamp("2026-11-25 09:30") and iv[-1].end == pd.Timestamp("2026-11-25 18:30")
    assert len(kept) == 2   # 18:00 줄은 그날 종료(18:30) 전이라 남는다 (기본 17:50 이면 잘림)
    _, _, start2, _ = day_intervals(None, args, "2026-11-26", rows.assign(t=rows["t"] + pd.Timedelta(days=1)))
    assert start2 == pd.Timestamp("2026-11-26 08:50")


def test_day_shift_without_end_uses_shift_end():
    args = _args("--shift-start", "08:50", "--shift-end", "17:50", "--day-shift", "2026-11-25=09:30")
    iv, _, _, _ = day_intervals(None, args, "2026-11-25", pd.DataFrame({"t": pd.to_datetime(["2026-11-25 10:00"])}))
    assert iv[-1].end == pd.Timestamp("2026-11-25 17:50")


def test_day_shift_work_rest_per_date():
    # 11-26: 오후 13:50 시작 40 / 10. 작업 시간이 달라도 휴식마다 잰 회복이라 다른 날(50 / 10)과 한 실행에서 학습을 이어 센다
    args = _args("--shift-start", "08:50", "--shift-end", "17:30",
                 "--day-shift", "2026-11-25=09:30-17:30", "--day-shift", "2026-11-26=13:50:20-17:30@40/10")
    assert args.day_shifts["2026-11-26"] == ("13:50:20", "17:30", 40, 10)
    rows = pd.DataFrame({"t": pd.to_datetime(["2026-11-26 14:00"])})
    iv, _, _, _ = day_intervals(None, args, "2026-11-26", rows)
    assert rest_times(iv)[:4] == [pd.Timestamp(f"2026-11-26 {t}") for t in ("14:30:20", "15:20:20", "16:10:20", "17:00:20")]
    iv25, _, _, _ = day_intervals(None, args, "2026-11-25", rows.assign(t=pd.to_datetime(["2026-11-25 10:00"])))
    assert rest_times(iv25)[0] == pd.Timestamp("2026-11-25 10:20")   # @n/m 없는 날은 --work-min 50
    # 시작만 주고 n/m 만 바꿀 수도 있다 (종료는 --shift-end)
    a2 = _args("--shift-start", "08:50", "--shift-end", "17:30", "--day-shift", "2026-11-27=08:50@30/10")
    assert a2.day_shifts["2026-11-27"] == ("08:50", None, 30, 10)


@pytest.mark.parametrize("bad", [["--day-shift", "2026-11-25=09:30"],                        # --shift-start 없음
                                 ["--shift-start", "08:50", "--day-shift", "2026-11-25=09:30@40"],      # m 빠짐
                                 ["--shift-start", "08:50", "--day-shift", "2026-11-25=09:30@40/5"],    # m 이 휴식 창보다 짧음
                                 ["--shift-start", "08:50", "--day-shift", "2026-11-25=09:30@3/10"],    # n 이 기준선 + 창 앞(4분)보다 짧음
                                 ["--shift-start", "08:50", "--day-shift", "2026-11-25=09:30@0/10"],    # 0 도 기본값으로 바꾸지 않고 오류
                                 ["--shift-start", "08:50", "--day-shift", "2026-11-25=09:30@400/10"],  # n 이 입력 범위(≤ 110)를 넘음
                                 ["--shift-start", "08:50", "--day-shift", "2026-11-25=09:30@50/40"],   # m 이 입력 범위(≤ 30)를 넘음
                                 ["--shift-start", "08:50", "--work-min", "120"],                      # 전체 n 도 같음
                                 ["--shift-start", "08:50", "--day-shift", "11-25=09:30"],   # 날짜 꼴
                                 ["--shift-start", "08:50", "--day-shift", "2026-11-25=09:30-09:00"],   # 종료가 이름
                                 ["--shift-start", "08:50", "--day-shift", "2026-11-25=09:30",
                                  "--day-shift", "2026-11-25=10:00"]])                           # 같은 날 두 번
def test_day_shift_errors(bad):
    with pytest.raises(SystemExit):
        _args(*bad)


def test_cancelled_alert_parse_and_match():
    # 11-25 결정 (나): 작업자가 취소한 상시 감시 알림은 그날을 학습에서 빼지 않는다
    from recovery_events import CANCEL_MATCH_MIN, mark_cancelled, parse_cancelled
    ap = argparse.ArgumentParser()
    got = parse_cancelled(ap, ["P2:2026-11-25T12:13", "P2:2026-11-25 15:01:30"])
    assert got == {"P2": [pd.Timestamp("2026-11-25 12:13"), pd.Timestamp("2026-11-25 15:01:30")]}
    mon = pd.DataFrame({"fired_at": pd.to_datetime(["2026-11-25 12:13:24", "2026-11-25 14:00:00"])})
    assert mark_cancelled(mon, got["P2"]).tolist() == [True, False]
    late = pd.DataFrame({"fired_at": [pd.Timestamp("2026-11-25 12:13") + pd.Timedelta(minutes=CANCEL_MATCH_MIN, seconds=1)]})
    assert mark_cancelled(late, got["P2"]).tolist() == [False]
    with pytest.raises(SystemExit):
        parse_cancelled(ap, ["P2-2026-11-25T12:13"])


def test_cancelled_alert_in_both_runs():
    # 2026-12-01 팀 결정(폰 PR #237): 폰도 작업자가 취소한 맥박 신호 소실은 그날을 학습 제외로 세지 않으므로
    # 취소 목록은 제품 기준에도 넘긴다(종류는 recovery_events.forgiven_incidents 가 가림). 창 앞 안전망은 수집 기준에만
    from week_board import events_argv
    args = argparse.Namespace(inputs=["data/2026-11-25"], config="config.yaml", shift_start="08:50", shift_end=None,
                              work_min=50, rest_min=10, day_shift=[], no_iforest=False, search_before_min=3.0,
                              cancelled_alert=["P2:2026-11-25T12:13"])
    prod, net = events_argv(args), events_argv(args, collection=True)
    assert prod[prod.index("--cancelled-alert") + 1] == "P2:2026-11-25T12:13"
    assert "--search-before-min" not in prod
    assert net[net.index("--cancelled-alert") + 1] == "P2:2026-11-25T12:13"
    assert net[net.index("--search-before-min") + 1] == "3"
    assert "--learning-rests" not in prod   # 옛 Namespace(옵션 없음)도 그대로 돎
    args.learning_rests = 11   # 앱이 11-24 시범 휴식을 더 센 P1·P2 (12-07 P1 폰 기록으로 확인)
    assert events_argv(args)[events_argv(args).index("--learning-rests") + 1] == "11"


def test_only_cancelled_pulse_loss_is_forgiven():
    # 2026-12-01 팀 결정: 취소한 맥박 신호 소실만 봐주고, 최소 안전선은 취소해도·취소 안 한 맥박 신호 소실은 그날을 뺀다
    from anomaly.monitor import MIN_SAFETY, PULSE_LOSS
    from recovery_events import forgiven_incidents
    mon = pd.DataFrame({"kind": [PULSE_LOSS, MIN_SAFETY, PULSE_LOSS], "cancelled": [True, True, False]})
    assert forgiven_incidents(mon).tolist() == [True, False, False]
    assert forgiven_incidents(mon.drop(columns="cancelled")).tolist() == [False, False, False]   # 취소 목록 없음


def test_week_board_smoke(tmp_path):
    # 합성 세트 2개(09:00, 09:40 시작, 휴식 09:05:30·09:45:30) = 근무 시작 08:35:30, 30분 / 10분 시간표의 T1·T2
    from week_board import main
    src = tmp_path / "in"
    src.mkdir()
    make_csv(src / "s.csv", starts=("09:00:00", "09:40:00"))
    out = tmp_path / "out"
    assert main([str(src), "--shift-start", "08:35:30", "--shift-end", "10:30", "--work-min", "30", "--rest-min", "10",
                 "--no-iforest", "--out", str(out)]) == 0
    wb = openpyxl.load_workbook(out / "주간현황판.xlsx")
    assert wb.sheetnames == ["휴식판", "학습", "근무일", "휴식목록", "읽는 법"]
    ws = wb["휴식판"]
    head = [c.value for c in ws[1]]
    t1 = ws.cell(row=2, column=head.index("T1") + 1).value
    assert "시작 −0:00" in t1 and "IBI 90%" in t1   # 회복 시작 = T, 합성 회복 유효 IBI 약 90%
    assert "기준선 없음" in t1                       # 근무 시작(08:35:30) 2분에 데이터가 없음
    assert (out / "제품").is_dir() and (out / "안전망").is_dir()


def test_learning_table_beta_counts_only_delta_slots():
    """β 조건은 baseline.py 처럼 δ 를 만드는 칸(3개 이상)의 휴식만 센다. P2 11-27처럼 8 / 1 / 2 면 8 < 10 이라 꺼짐."""
    from anomaly.baseline import BaselineSettings
    from anomaly.recovery import RecoverySettings
    from week_board import learning_table

    slots = ["AM"] * 8 + ["POST_LUNCH"] + ["PM"] * 2
    load = [30, 45, 60, 75, 35, 50, 65, 80, 40, 55, 70]
    prod = pd.DataFrame({"participant": "P2", "judgeable": True, "learning_count": range(1, 12), "slot": slots,
                         "departure_hrr_pct": load, "hrr60": 20.0, "frac_1min": 0.3})
    row = learning_table(prod, prod, RecoverySettings(), BaselineSettings()).iloc[0]
    assert row["부하 보정 β 켜짐 조건"].startswith("아직 (휴식이 가장 많은")
    assert ": 8/10" in row["부하 보정 β 켜짐 조건"]
    assert row["출발 %HRR 평균"] == round(sum(load) / len(load), 1)   # 평균은 δ 칸만이 아니라 학습 휴식 전체 (리뷰 2번)
    prod2 = prod.assign(slot=["AM"] * 11)
    assert learning_table(prod2, prod2, RecoverySettings(), BaselineSettings()).iloc[0]["부하 보정 β 켜짐 조건"] \
        == "충족 2/2 지표 (frac_1min, hrr60)"


def test_learning_table_beta_is_per_metric():
    """리뷰 1번 예: 오전 칸 출발 %HRR 10개·SD 12 이상인데 hrr60 이 2개 비면 hrr60 β 휴식은 8개라 꺼지고 다른 지표만 켜짐.
    baseline.py learn_baseline 의 β 와 같은 지표가 켜지는지 함께 본다. 1분 회복분율은 부하가 클수록 작게 둔다
    (클수록 커지면 방향이 반대라 learn_baseline 이 끔, PR #279 다음 PR)"""
    from anomaly.baseline import BaselineSettings, learn_baseline
    from anomaly.recovery import RecoverySettings
    from week_board import learning_table

    load = [30, 45, 60, 75, 35, 50, 65, 80, 40, 55]
    hrr = [10, 15, 20, 25, 12, 18, 22, 28, None, None]
    prod = pd.DataFrame({"participant": "P2", "judgeable": True, "learning_count": range(1, 11), "slot": "AM",
                         "departure_hrr_pct": load, "hrr60": hrr, "frac_1min": [(100 - x) / 100 for x in load]})
    cell = learning_table(prod, prod, RecoverySettings(), BaselineSettings()).iloc[0]["부하 보정 β 켜짐 조건"]
    assert cell == "충족 1/2 지표 (frac_1min)"
    hist = prod.assign(date=pd.Timestamp("2026-11-30"), alerted="", verdict="정상", baseline_hr=70.0, rest_end_hr=80.0,
                       **{k: float("nan") for k in ("rmssd_ratio", "frac_3min", "drop_1_3", "half_recovery_s")})
    bl = learn_baseline(hist, [pd.Timestamp("2026-11-30")], settings=BaselineSettings(min_rests=10))
    assert set(bl.beta) == {"frac_1min"}


def test_learning_table_uses_learned_baseline_after_learning(tmp_path):
    """학습이 끝난 뒤 칸 수·β·'칸 δ 모자람'은 학습 셈이 아니라 실제 개인 기준선으로 (12-07).
    학습 셈으로는 오전 12·오후 3이지만 기준선은 알림 난 휴식을 빼 오전 11, β 로 다시 세어 오후 δ 가 없을 수 있다."""
    import yaml
    from anomaly.baseline import BaselineSettings
    from anomaly.recovery import RecoverySettings
    from week_board import learned_baselines, learning_table

    prod = pd.DataFrame({"participant": "P3", "judgeable": True, "learning_count": range(1, 16),
                         "slot": ["AM"] * 12 + ["PM"] * 3, "departure_hrr_pct": 50.0, "hrr60": 20.0, "frac_1min": 0.3})
    old = learning_table(prod, prod, RecoverySettings(), BaselineSettings()).iloc[0]
    assert (old["오전 칸"], old["오후 칸"]) == (12, 3) and "칸 δ 모자람: 점심 직후)" in old["상태"]

    bdir = tmp_path / "개인기준선"
    bdir.mkdir()
    (bdir / "P3.yaml").write_text(yaml.safe_dump({"slot_n": {"AM": 11, "PM": 3}, "beta": {"hrr60": -0.7},
                                                  "beta_off": {"frac_1min": 0.004}, "delta": {"AM": {"hrr60": 0.0}}}, allow_unicode=True), encoding="utf-8")
    row = learning_table(prod, prod, RecoverySettings(), BaselineSettings(), learned_baselines(tmp_path)).iloc[0]
    assert (row["오전 칸"], row["점심 직후 칸"], row["오후 칸"]) == (11, 0, 3)
    assert row["부하 보정 β 켜짐 조건"] == "켜짐 1개 지표 (hrr60) · 방향 반대로 끔 1개 (frac_1min)"
    assert row["상태"].endswith("(칸 δ 모자람: 점심 직후, 오후)")
    assert learned_baselines(tmp_path / "없음") == {}

    # 학습 중인 사람은 지난 실행의 yaml 이 남아 있어도 학습 셈 값 (PR #267 리뷰)
    few = prod.head(5)
    row = learning_table(few, few, RecoverySettings(), BaselineSettings(), learned_baselines(tmp_path)).iloc[0]
    assert (row["오전 칸"], row["오후 칸"]) == (5, 0) and row["상태"] == "학습 중: 7번 남음"
    assert row["부하 보정 β 켜짐 조건"] != "켜짐 1개 지표 (hrr60)"


def test_run_events_clears_old_baselines(tmp_path, monkeypatch):
    """같은 --out 으로 다시 돌릴 때 지난 실행의 휴식요약·개인기준선이 남지 않게 (PR #267 리뷰)."""
    import week_board

    (tmp_path / "개인기준선").mkdir()
    old_files = [tmp_path / "P3_2026-11-25_휴식요약.csv", tmp_path / "개인기준선" / "P3.yaml"]
    for f in old_files:
        f.write_text("x", encoding="utf-8")
    monkeypatch.setattr(week_board.recovery_events, "main", lambda argv: 0)
    week_board.run_events([], tmp_path, tmp_path / "log.txt")
    assert not any(f.exists() for f in old_files)

"""개인 기준선 학습(anomaly/baseline.py) 테스트. 휴식 요약 표를 직접 만들어 정답을 안다."""
from __future__ import annotations

import numpy as np
import pandas as pd
import pytest

from anomaly.baseline import (NO_REFERENCE_NOTE, wrong_direction_beta, BaselineSettings, expected, format_dropped, if_cautions, if_flags,
                              judge_personal, learn_baseline, mahal_threshold, mark_next_rest, place_cautions,
                              mahalanobis_d2, training_rests)
from anomaly.recovery import (ALERT_CANCELLED, ALERT_NONE, ALERT_SENT, CANDIDATE, LEARNING, NORMAL, RecoverySettings,
                              apply_learning)
from anomaly.schedule import AM, PM, POST_LUNCH, REST_LATE, WORK
from tests.synth import make_csv


def rest(date, slot=AM, frac_1min=0.6, rmssd_ratio=0.6, frac_3min=0.9, load=60.0, **kw):
    r = {"date": date, "slot": slot, "judgeable": True, "verdict": "", "alerted": "", "notes": NO_REFERENCE_NOTE,
         "frac_1min": frac_1min, "rmssd_ratio": rmssd_ratio, "frac_3min": frac_3min, "hrr60": 40.0, "drop_1_3": 20.0,
         "half_recovery_s": 50.0, "departure_hrr_pct": load, "baseline_hr": 70.0, "rest_end_hr": 76.0}
    r.update(kw)
    return r


def days(n, start="2026-11-02"):
    return [str(d.date()) for d in pd.date_range(start, periods=n)]


def history(rows):
    return pd.DataFrame(rows)


# ---------------------------------------------------------------- 학습에 쓰는 휴식 (6번 피드백)

def test_training_rests_excludes_feedback_and_alert_days():
    d = days(3)
    ev = history([rest(d[0]), rest(d[0], judgeable=False), rest(d[1], alerted=ALERT_SENT),
                  rest(d[1], alerted=ALERT_CANCELLED), rest(d[1], alerted=ALERT_NONE), rest(d[2]), rest(d[2])])
    tr, why = training_rests(ev, d, alert_days=[d[2]])
    assert len(tr) == 2   # d0 판정 가능 1 + d1 알림 없음 1
    assert why == {"판정 못 함 (휴식 미확인·보류·부하 미달·기준선 없음)": 1, "상시 감시 알림이 난 근무": 2,
                   "후보·알림·취소된 휴식": 2}


def test_alert_shift_excludes_only_that_shift_on_same_date():
    """같은 날 근무가 둘이고 한 근무에만 상시 감시 알림이 났으면 그 근무의 휴식만 뺀다 (2026-11-27, SM-F711N 11-26:
    오전 근무 SOS 로 오후 근무 정상 휴식 4번이 빠져 학습 셈 12인데 기준선이 안 생김). 날짜로 주면 예전처럼 둘 다 뺀다."""
    d = days(2)
    ev = history([rest(d[0], shift="s1"), rest(d[0], shift="s1"),           # 오전 근무: 알림 남
                  rest(d[0], shift="s2"), rest(d[0], shift="s2"), rest(d[0], shift="s2"),   # 오후 근무: 알림 없음
                  rest(d[1], shift="s3")])
    tr, why = training_rests(ev, d, alert_shifts=["s1"])
    assert len(tr) == 4 and set(tr["shift"]) == {"s2", "s3"}
    assert why == {"상시 감시 알림이 난 근무": 2}
    tr_day, why_day = training_rests(ev, d, alert_days=[d[0]])
    assert len(tr_day) == 1 and why_day == {"상시 감시 알림이 난 근무": 5}
    # shift 열이 없으면 alert_shifts 는 아무것도 빼지 않는다
    assert len(training_rests(ev.drop(columns="shift"), d, alert_shifts=["s1"])[0]) == 6


def test_alert_shift_minutes_left_out_of_isolation_forest():
    d = days(4)
    rng = np.random.default_rng(0)
    m = pd.DataFrame({"date": np.repeat(d, 20), "shift": np.repeat(["a", "b", "c", "d"], 20), "segment": WORK, "slot": AM,
                      "usable": True, "grade": 0, "hr_mean": 90 + rng.normal(0, 3, 80),
                      "acc_log": 3 + rng.normal(0, 0.3, 80), "day_baseline_hr": 70.0})
    m.loc[m.index[:10], "shift"] = "a0"   # 첫날 앞 10분은 알림 난 다른 근무
    hist = history([rest(x, shift=s) for x, s in zip(d, "abcd")])
    bl = learn_baseline(hist, d, minutes=m, alert_shifts=["a0"], settings=BaselineSettings(min_rests=4, if_min_minutes=30))
    assert bl.n_rests == 4 and bl.if_minutes[0] == 70
    bl_day = learn_baseline(hist, d, minutes=m, alert_days=[d[0]], settings=BaselineSettings(min_rests=3, if_min_minutes=30))
    assert bl_day.n_rests == 3 and bl_day.if_minutes[0] == 60


def test_training_window_is_recent_20_work_days_plus_first_4_weeks():
    # 근무일 60일(매일). 첫 28일(앵커) + 마지막 20일만 쓰고, 그 사이 12일은 뺀다
    d = days(60)
    tr, why = training_rests(history([rest(x) for x in d]), d)
    used = sorted(tr["date"])
    assert len(tr) == 48 and used[:28] == d[:28] and used[28:] == d[-20:]
    assert why == {"학습 기간 밖 (최근 근무일·첫 4주 아님)": 12}


def test_too_few_rests_gives_no_baseline():
    d = days(3)
    assert learn_baseline(history([rest(x) for x in d]), d, settings=BaselineSettings(min_rests=4)) is None


# ---------------------------------------------------------------- ① 평소 값·칸 δ  ② 부하 보정 β

def test_usual_and_slot_delta():
    d = days(4)
    rows = [rest(x, AM, frac_1min=0.6) for x in d] + [rest(x, PM, frac_1min=0.4) for x in d] + [rest(d[0], POST_LUNCH)]
    bl = learn_baseline(history(rows), d, settings=BaselineSettings(min_rests=4, min_slot_rests=3))
    assert bl.usual["frac_1min"] == pytest.approx((0.6 * 5 + 0.4 * 4) / 9)
    assert bl.usual["frac_1min"] + bl.delta[AM]["frac_1min"] == pytest.approx(0.6)
    assert bl.usual["frac_1min"] + bl.delta[PM]["frac_1min"] == pytest.approx(0.4)
    assert bl.slot_n == {AM: 4, PM: 4, POST_LUNCH: 1} and POST_LUNCH not in bl.delta   # 휴식 1개뿐인 칸은 δ 없음 (개수는 남김)
    assert expected(bl, POST_LUNCH, 60) is None
    assert expected(bl, PM, 60)["frac_1min"] == pytest.approx(0.4)
    assert bl.beta == {}   # 부하가 모두 같으면 β 없음


def test_load_correction_beta():
    # 1분 회복분율 = 0.4 − 0.005 × (%HRR − 60) (부하가 클수록 회복분율이 작음 = 설계 방향), 칸 하나
    d = days(12)
    loads = np.linspace(40, 80, 12)
    rows = [rest(x, AM, frac_1min=0.4 - 0.005 * (h - 60), load=h) for x, h in zip(d, loads)]
    bl = learn_baseline(history(rows), d, settings=BaselineSettings(min_rests=10))
    assert bl.beta["frac_1min"] == pytest.approx(-0.005)
    assert "frac_1min" not in bl.beta_off
    assert bl.load_mean == pytest.approx(60)
    assert expected(bl, AM, 70)["frac_1min"] == pytest.approx(0.35)


def test_wrong_direction_beta_is_turned_off_and_recorded():
    # PR #279: 1분 회복분율이 부하가 클수록 커지면(β > 0) β 없이 칸 값만 쓰고 끈 β 를 남긴다.
    # 반 회복 시간은 작을수록 좋은 지표라 부하가 클수록 길어지는 β > 0 이 설계 방향 → 그대로 쓴다
    d = days(12)
    loads = np.linspace(40, 80, 12)
    rows = [rest(x, AM, frac_1min=0.4 + 0.005 * (h - 60), half_recovery_s=45 + 0.5 * (h - 60), load=h)
            for x, h in zip(d, loads)]
    rows.append(rest(d[0], AM, frac_1min=0.4, half_recovery_s=np.nan, load=np.nan))   # β 를 끄면 칸 값에 다시 들어감
    bl = learn_baseline(history(rows), d, settings=BaselineSettings(min_rests=10))
    assert "frac_1min" not in bl.beta and bl.beta_off["frac_1min"] == pytest.approx(0.005)
    assert bl.beta["half_recovery_s"] == pytest.approx(0.5) and "half_recovery_s" not in bl.beta_off
    assert bl.slot_n[AM] == 13
    e70, e30 = expected(bl, AM, 70), expected(bl, AM, 30)
    assert e70["frac_1min"] == e30["frac_1min"] == pytest.approx(0.4)   # 부하가 낮아도 기대값이 0 근처로 내려가지 않음
    assert e70["half_recovery_s"] == pytest.approx(50.0)
    assert bl.to_dict()["beta_off"] == {"frac_1min": pytest.approx(0.005)}
    assert wrong_direction_beta("frac_1min", 0.01) and not wrong_direction_beta("frac_1min", -0.01)
    assert wrong_direction_beta("half_recovery_s", -0.5) and not wrong_direction_beta("half_recovery_s", 0.5)
    assert wrong_direction_beta("ln_rmssd_ratio", 0.01) and not wrong_direction_beta("frac_1min", None)
    assert not wrong_direction_beta("half_recovery_s", -1e-17)   # 값이 모두 같은 지표의 계산 오차
    assert expected(bl, AM, None)["frac_1min"] == pytest.approx(0.4)   # 부하를 모르면 보정 안 함


def test_delta_hr_capped_at_10bpm():
    d = days(4)
    rows = [rest(x, AM, rest_end_hr=76) for x in d] + [rest(x, PM, rest_end_hr=95) for x in d]
    bl = learn_baseline(history(rows), d, settings=BaselineSettings(min_rests=4))
    assert bl.delta_hr == {AM: 6.0, PM: 10.0}


# ---------------------------------------------------------------- ③ 마할라노비스

def _noisy(n, seed=1):
    rng = np.random.default_rng(seed)
    d = days(n)
    return d, history([rest(x, AM, frac_1min=0.6 + rng.normal(0, 0.05), rmssd_ratio=float(np.exp(np.log(0.6) + rng.normal(0, 0.2))),
                            frac_3min=0.9 + rng.normal(0, 0.03)) for x in d])


def test_mahalanobis_covariance_and_threshold():
    d, ev = _noisy(20)
    bl = learn_baseline(ev, d, settings=BaselineSettings(min_rests=12))
    assert bl.mahal_n == 20 and np.array(bl.cov).shape == (3, 3)
    assert bl.mahal_threshold == pytest.approx(mahal_threshold(20))   # 학습 휴식 수에 맞춘 F 분포 문턱값
    usual = rest(d[0], AM, frac_1min=bl.usual["frac_1min"], rmssd_ratio=float(np.exp(bl.usual["ln_rmssd_ratio"])),
                 frac_3min=bl.usual["frac_3min"])
    assert mahalanobis_d2(bl, usual) == pytest.approx(0, abs=1e-6)
    assert mahalanobis_d2(bl, {**usual, "frac_1min": 0.3}) > bl.mahal_threshold
    assert np.isnan(mahalanobis_d2(bl, {**usual, "rmssd_ratio": np.nan}))

    d, ev = _noisy(60)
    bl = learn_baseline(ev, d, settings=BaselineSettings(min_rests=12, recent_days=60))
    assert bl.mahal_n == 60 and bl.mahal_threshold == pytest.approx(mahal_threshold(60))   # 50개 이상도 같은 식


# ---------------------------------------------------------------- ④ Isolation Forest

def test_isolation_forest_per_grade():
    d = days(4)
    rng = np.random.default_rng(0)
    m = pd.DataFrame({"date": np.repeat(d, 20), "segment": [WORK, REST_LATE] * 40, "slot": AM, "usable": True,
                      "grade": np.repeat([0, 1, 0, 2], 20), "hr_mean": 90 + rng.normal(0, 3, 80),
                      "acc_log": 3 + rng.normal(0, 0.3, 80), "day_baseline_hr": 70.0})
    bl = learn_baseline(history([rest(x) for x in d]), d, minutes=m,
                        settings=BaselineSettings(min_rests=4, if_min_minutes=30))
    assert bl.if_minutes == {0: 40, 1: 20, 2: 20}
    assert set(bl.models) == {0}   # 30분 이상인 등급만
    bl2 = learn_baseline(history([rest(x) for x in d]), d, minutes=m, alert_days=[d[0], d[2]],
                         settings=BaselineSettings(min_rests=2, if_min_minutes=30))
    assert bl2.if_minutes[0] == 0   # 상시 감시 알림 날의 분은 쓰지 않음
    assert "models" not in bl.to_dict() and bl.to_dict()["if_minutes"] == {0: 40, 1: 20, 2: 20}


# ---------------------------------------------------------------- 판정 연결

def test_judge_personal():
    d = days(4)
    bl = learn_baseline(history([rest(x, AM) for x in d]), d, settings=BaselineSettings(min_rests=4))
    ev = pd.DataFrame([rest(d[0], AM, frac_1min=0.45), rest(d[0], AM, frac_1min=0.55), rest(d[0], PM),
                       rest(d[0], AM, verdict=LEARNING, alerted=ALERT_NONE, notes="학습 1/12"),
                       rest(d[0], AM, judgeable=False, verdict="보류", alerted=ALERT_NONE, notes="")])
    out = judge_personal(ev, bl, RecoverySettings())
    assert list(out["verdict"]) == [CANDIDATE, NORMAL, "", LEARNING, "보류"]
    assert list(out["alerted"]) == [ALERT_SENT, ALERT_NONE, "", ALERT_NONE, ALERT_NONE]
    assert out["notes"][0] == "개인 기준 대비 frac_1min -25%"   # '기준값 없음' 말은 지움
    assert "이 시간대(PM) 개인 기준값 없음" in out["notes"][2]
    none = judge_personal(ev, None, RecoverySettings())
    assert none["verdict"][0] == "" and "개인 기준선 아직 없음" in none["notes"][0]


def test_alert_day_rests_not_counted_for_learning():
    ev = pd.DataFrame([rest("2026-11-02") for _ in range(3)]).assign(learning_count=np.nan)
    out, n = apply_learning(ev, 1, RecoverySettings(learning_rests=12), skip_day=True)
    assert n == 1 and list(out["learning_count"]) == [1, 1, 1]
    assert set(out["verdict"]) == {LEARNING} and "안 셈" in out["notes"][0]
    out, n = apply_learning(ev, 12, RecoverySettings(learning_rests=12), skip_day=True)
    assert set(out["verdict"]) == {""}   # 학습이 끝났으면 그날도 판정 대상 (셈만 안 함)


# ---------------------------------------------------------------- CLI

def test_cli_learns_after_shift_and_judges_next_days(tmp_path, capsys):
    from recovery_events import main
    (tmp_path / "in").mkdir()
    for i, day in enumerate(days(4, "2026-11-10")):
        make_csv(tmp_path / "in" / f"d{i}.csv", day=day, starts=("09:00:00", "14:00:00"))
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\n", encoding="utf-8")
    out = tmp_path / "o"
    assert main([str(tmp_path / "in"), "--config", str(cfg), "--out", str(out), "--learning-rests", "1",
                 "--no-iforest"]) == 0
    files = sorted(out.glob("*_휴식요약.csv"))
    ev = [pd.read_csv(f, keep_default_na=False) for f in files]
    assert list(ev[0]["verdict"]) == [LEARNING, ""] and "개인 기준선 아직 없음" in ev[0]["notes"][1]
    assert list(ev[1]["verdict"]) == ["", ""] and "개인 기준값 없음" in ev[1]["notes"][0]   # 칸마다 휴식 3개 전
    assert list(ev[3]["verdict"]) == [NORMAL, NORMAL]   # 3일치(칸마다 3개)로 학습한 뒤
    assert (out / "개인기준선").is_dir() and len(list((out / "개인기준선").glob("*.yaml"))) == 1
    assert "개인 기준선 학습 (근무 종료 뒤)" in capsys.readouterr().out


# ---------------------------------------------------------------- PR #87 리뷰 재현

def test_beta_not_switched_on_by_rests_outside_fitted_slots():
    # 1번: AM 휴식 12개는 부하가 거의 같고(60 ± 0.3), 부하가 크게 다른 PM 휴식 2개는 δ 를 만들지 않는 칸.
    # β 를 구하는 휴식(AM)의 부하 SD 가 5 미만이므로 β 를 켜지 않아야 한다 (전에는 켜져 기대 값 1.68)
    rng = np.random.default_rng(0)
    d = days(14)
    rows = [rest(x, AM, frac_1min=0.6 + rng.normal(0, 0.05), load=60 + rng.normal(0, 0.3)) for x in d[:12]]
    rows += [rest(d[12], PM, load=20.0), rest(d[13], PM, load=100.0)]
    bl = learn_baseline(history(rows), d, settings=BaselineSettings(min_rests=12))
    assert bl.beta == {} and np.isnan(bl.load_mean)
    assert expected(bl, AM, 70)["frac_1min"] == pytest.approx(np.mean([r["frac_1min"] for r in rows[:12]]))


def test_slot_rest_count_is_per_metric():
    # 3번: AM 휴식 4개 중 frac_1min 값이 있는 휴식은 1개뿐 → AM 의 frac_1min 칸 값을 만들지 않는다
    d = days(4)
    rows = [rest(d[0], AM, frac_1min=0.9)] + [rest(x, AM, frac_1min=np.nan) for x in d[1:]]
    bl = learn_baseline(history(rows), d, settings=BaselineSettings(min_rests=4))
    e = expected(bl, AM, 60)
    assert "frac_1min" not in e and "rmssd_ratio" in e
    out = judge_personal(pd.DataFrame([rest(d[0], AM, frac_1min=0.65)]), bl, RecoverySettings())
    assert out["verdict"][0] == NORMAL   # 전에는 0.9 하나와 비교해 −28% 로 후보


def test_slot_rest_count_with_beta_drops_rests_without_load():
    # 3번(β): 부하가 다양한 AM 휴식 12개 중 출발 %HRR 이 있는 휴식은 PM 2개뿐이면, PM 칸 값은 만들지 않는다
    d = days(14)
    loads = np.linspace(40, 80, 12)
    rows = [rest(x, AM, frac_1min=0.4 - 0.005 * (h - 60), load=h) for x, h in zip(d[:12], loads)]
    rows += [rest(d[12], PM, frac_1min=0.3, load=np.nan), rest(d[13], PM, frac_1min=0.3, load=np.nan),
             rest(d[13], PM, frac_1min=0.3, load=50.0)]
    bl = learn_baseline(history(rows), d, settings=BaselineSettings(min_rests=10))
    assert bl.beta["frac_1min"] == pytest.approx(-0.005)
    assert PM not in bl.delta   # 부하가 있는 PM 휴식은 1개뿐


def test_no_slot_value_note_counts_rests():
    # 4번: 학습 휴식 2개인 칸의 '칸 값 없음' 메모가 0개가 아니라 2개
    d = days(4)
    bl = learn_baseline(history([rest(x, AM) for x in d] + [rest(d[0], PM), rest(d[1], PM)]), d,
                        settings=BaselineSettings(min_rests=4))
    out = judge_personal(pd.DataFrame([rest(d[2], PM)]), bl, RecoverySettings())
    assert "이 시간대(PM) 개인 기준값 없음 (학습 휴식 2개)" in out["notes"][0]


def test_yaml_keeps_small_covariance_precise():
    # 5번: 1e-5 크기 공분산이 소수 6자리 반올림으로 틀어지지 않는다
    d, ev = _noisy(20)
    bl = learn_baseline(ev, d, settings=BaselineSettings(min_rests=12))
    bl.cov = [[1.234567e-5, 2.5e-6, 0.0], [2.5e-6, 4.4e-3, 1e-7], [0.0, 1e-7, 9.87654321e-6]]
    cov = bl.to_dict()["cov"]
    assert np.allclose(cov, bl.cov, rtol=1e-9, atol=0)


@pytest.mark.parametrize("bad", ["2026-11-12", "P1:11/12", "P1:2026-13-01", "P1:2026-11-12x", ":2026-11-12"])
def test_cli_rejects_bad_alert_day(bad, tmp_path):
    # 2번: 꼴이 틀린 --alert-day 는 CSV 를 읽기 전에 멈춘다
    from recovery_events import main
    with pytest.raises(SystemExit) as e:
        main([str(tmp_path), "--alert-day", bad])
    assert e.value.code == 2


def test_cli_warns_unknown_alert_day_worker(tmp_path, capsys):
    from recovery_events import main
    (tmp_path / "in").mkdir()
    make_csv(tmp_path / "in" / "d0.csv", day="2026-11-10", starts=("09:00:00",))
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\n", encoding="utf-8")
    assert main([str(tmp_path / "in"), "--config", str(cfg), "--out", str(tmp_path / "o"), "--no-iforest",
                 "--alert-day", "NOBODY:2026-11-10"]) == 0
    assert "--alert-day 작업자 'NOBODY' 가 데이터에 없음" in capsys.readouterr().out


def test_candidate_without_alert_is_not_trained():
    # 폰에서 중복 알림을 막아 후보인데 alerted 가 '없음'인 휴식도 학습에서 뺀다 (PR #87 리뷰)
    d = days(2)
    ev = history([rest(d[0]), rest(d[0], verdict=CANDIDATE, alerted=ALERT_NONE), rest(d[1])])
    tr, why = training_rests(ev, d)
    assert len(tr) == 2 and why == {"후보·알림·취소된 휴식": 1}


def test_beta_off_for_fixed_load_noise():
    # 부하를 고정한 본 수집처럼 출발 %HRR SD 가 7~8 (측정 오차·날마다 차이)이면 β 를 켜지 않는다 (SD 기준 10, PR #87 리뷰)
    rng = np.random.default_rng(3)
    d = days(12)
    z = np.linspace(-1, 1, 12)
    loads = 60 + z / z.std(ddof=1) * 7.7   # SD 7.7 (본 수집 P1)
    rows = [rest(x, AM, frac_1min=0.6 + rng.normal(0, 0.05), load=h) for x, h in zip(d, loads)]
    sd = float(np.std([r["departure_hrr_pct"] for r in rows], ddof=1))
    assert 5 <= sd < 10   # 처음 기준(5)이면 켜졌을 흔들림
    bl = learn_baseline(history(rows), d, settings=BaselineSettings(min_rests=12))
    assert bl.beta == {}

# ---------------------------------------------------------------- 5번 판정: 마할라노비스 · 추세 규칙

def _flat(slots=(AM,), n=4, **vals):
    """칸마다 같은 값 휴식 n개 → Σ 없음(잔차 0), 기대 값 = 그 값."""
    d = days(n)
    return learn_baseline(history([rest(x, s, **vals.get(s, {})) for x in d for s in slots]), d,
                          settings=BaselineSettings(min_rests=n))


def test_mahalanobis_candidate_only_when_worse():
    d, ev = _noisy(20)
    bl = learn_baseline(ev, d, settings=BaselineSettings(min_rests=12))
    e = expected(bl, AM, 60)
    rr = float(np.exp(e["ln_rmssd_ratio"]))
    # 회복 규칙(20%)에는 안 걸리지만 1분·3분 회복분율이 함께 낮음 → d² 가 문턱값을 넘고 위험 방향
    worse = rest(d[0], AM, frac_1min=e["frac_1min"] - 0.09, rmssd_ratio=rr, frac_3min=e["frac_3min"] - 0.1)
    better = rest(d[0], AM, frac_1min=e["frac_1min"] + 0.09, rmssd_ratio=rr, frac_3min=e["frac_3min"] + 0.1)
    assert mahalanobis_d2(bl, worse) > bl.mahal_threshold and mahalanobis_d2(bl, better) > bl.mahal_threshold
    out = judge_personal(pd.DataFrame([worse, better]), bl, RecoverySettings())
    assert list(out["verdict"]) == [CANDIDATE, NORMAL]
    assert list(out["triggers"]) == ["마할라노비스", ""]
    assert "마할라노비스 d²" in out["notes"][0] and out["alerted"][0] == ALERT_SENT
    assert out["mahal_d2"][1] > bl.mahal_threshold   # 좋은 쪽으로 벗어나도 d² 는 기록


def test_mahalanobis_skipped_without_covariance():
    bl = _flat()
    assert bl.cov is None
    out = judge_personal(pd.DataFrame([rest("2026-11-02", AM, frac_1min=0.45)]), bl, RecoverySettings())
    assert out["verdict"][0] == CANDIDATE and out["triggers"][0] == "회복 규칙" and np.isnan(out["mahal_d2"][0])


def test_rule_and_mahalanobis_both_listed():
    d, ev = _noisy(20)
    bl = learn_baseline(ev, d, settings=BaselineSettings(min_rests=12))
    e = expected(bl, AM, 60)
    r = rest(d[0], AM, frac_1min=e["frac_1min"] * 0.5, rmssd_ratio=float(np.exp(e["ln_rmssd_ratio"])),
             frac_3min=e["frac_3min"] - 0.1)
    out = judge_personal(pd.DataFrame([r]), bl, RecoverySettings())
    assert out["triggers"][0] == "회복 규칙;마할라노비스"


@pytest.mark.parametrize("values, hit", [
    ([0.60, 0.56, 0.50], True),           # 두 번 연속 하락, 첫 휴식 대비 −17%
    ([0.60, 0.50], False),                # 판정 휴식 2번뿐
    ([0.60, 0.58, 0.56], False),          # 연속 하락이지만 −7%
    ([0.60, 0.50, 0.55, 0.50], False),    # 마지막 두 번 중 한 번은 오름
    ([0.60, 0.62, 0.56, 0.50], True),     # 첫 판정 휴식(0.60) 대비 −17%, 끝 두 번 하락
])
def test_trend_rule(values, hit):
    bl = _flat()   # 기대 값 0.6, Σ 없음 → 회복 규칙(−20%)·마할라노비스는 안 걸림
    out = judge_personal(pd.DataFrame([rest("2026-11-02", AM, frac_1min=v) for v in values]), bl, RecoverySettings())
    assert out["verdict"].iloc[-1] == (CANDIDATE if hit else NORMAL)
    assert (out["triggers"].iloc[-1] == "추세") == hit
    assert list(out["verdict"].iloc[:-1]) == [NORMAL] * (len(values) - 1)
    if hit:
        assert "추세: frac_1min 2번 연속 하락, 첫 휴식 대비 -17%" in out["notes"].iloc[-1]


def test_trend_compares_with_slot_expected_values():
    # 오후 칸 기대 값이 원래 낮음(0.4): 오전 0.6 → 오후 0.42 → 0.41 은 값으로는 −32% 지만 기대 값 대비로는 하락 아님
    bl = _flat(slots=(AM, PM), **{AM: {"frac_1min": 0.6}, PM: {"frac_1min": 0.4}})
    ev = pd.DataFrame([rest("2026-11-02", AM, frac_1min=0.6), rest("2026-11-02", PM, frac_1min=0.42),
                       rest("2026-11-02", PM, frac_1min=0.41)])
    assert list(judge_personal(ev, bl, RecoverySettings())["verdict"]) == [NORMAL] * 3


def test_trend_ignores_learning_and_unjudged_rests():
    bl = _flat()
    ev = pd.DataFrame([rest("2026-11-02", AM, frac_1min=0.6, verdict=LEARNING, alerted=ALERT_NONE),
                       rest("2026-11-02", AM, frac_1min=0.56), rest("2026-11-02", AM, judgeable=False, verdict="보류"),
                       rest("2026-11-02", AM, frac_1min=0.50)])
    out = judge_personal(ev, bl, RecoverySettings())
    assert list(out["verdict"]) == [LEARNING, NORMAL, "보류", NORMAL]   # 판정 휴식 2번뿐 → 추세 안 봄


def test_judge_columns_exist_without_baseline():
    out = judge_personal(pd.DataFrame([rest("2026-11-02")]), None, RecoverySettings())
    assert "mahal_d2" in out and out["triggers"][0] == ""


# ---------------------------------------------------------------- 5번 판정: Isolation Forest '주의'

def _if_baseline():
    """정지 등급(0) 작업 분 60개(심박 90 ± 3, 근무 시작 기준선 70)로 학습한 기준선. 1·2 등급 모델은 없음."""
    d = days(4)
    rng = np.random.default_rng(0)
    m = pd.DataFrame({"date": np.repeat(d, 15), "segment": WORK, "slot": AM, "usable": True, "grade": 0,
                      "hr_mean": 90 + rng.normal(0, 3, 60), "acc_log": 3 + rng.normal(0, 0.3, 60), "day_baseline_hr": 70.0})
    return learn_baseline(history([rest(x) for x in d]), d, minutes=m,
                          settings=BaselineSettings(min_rests=4, if_min_minutes=30))


def _day_minutes(hr, start="2026-11-06 09:00", grade=0, segment=WORK):
    n = len(hr)
    return pd.DataFrame({"minute": pd.date_range(start, periods=n, freq="min"), "segment": segment, "slot": AM,
                         "usable": True, "grade": grade, "hr_mean": hr, "acc_log": 3.0, "day_baseline_hr": 70.0})


def test_if_flags_only_high_heart_rate_for_movement():
    bl = _if_baseline()
    assert set(bl.models) == {0} and bl.if_hr_median[0] == pytest.approx(90 - 76, abs=1.5)   # 90 − (70 + δ_hr 6)
    m = _day_minutes([90, 130, 50])   # 평소 / 움직임에 비해 높음 / 낮음(이상이지만 위험 방향 아님)
    # 130 은 학습 범위(약 97) 밖이라 IF 점수만으로는 범위 끝 값과 같아 정상으로 나온다 → 최댓값 규칙이 잡는다
    assert bl.models[0].predict([[130 - 76, 3.0]])[0] == 1 and 130 - 76 > bl.if_hr_max[0]
    assert list(if_flags(m, bl)) == [False, True, False]
    assert not if_flags(_day_minutes([130], segment=REST_LATE), bl).any()   # 작업 중만 본다
    assert not if_flags(_day_minutes([130], grade=2), bl).any()             # 그 등급 모델 없음
    assert not if_flags(_day_minutes([130]).assign(usable=False), bl).any()


def test_if_median_and_max_use_work_minutes_only():
    # 모델은 작업 + 휴식 후반으로 학습하지만, '심박이 높음' 기준(중앙값·최댓값)은 작업 분으로만 (PR #97 추가 리뷰 2번)
    d = days(4)
    rng = np.random.default_rng(1)
    work = pd.DataFrame({"date": np.repeat(d, 10), "segment": WORK, "slot": AM, "usable": True, "grade": 0,
                         "hr_mean": 90 + rng.normal(0, 2, 40), "acc_log": 3.0, "day_baseline_hr": 70.0})
    late = work.assign(segment=REST_LATE, hr_mean=74 + rng.normal(0, 1, 40))   # 휴식 후반: 안정 심박 근처
    bl = learn_baseline(history([rest(x) for x in d]), d, minutes=pd.concat([work, late], ignore_index=True),
                        settings=BaselineSettings(min_rests=4, if_min_minutes=30))
    assert bl.if_minutes[0] == 80
    assert bl.if_hr_median[0] == pytest.approx(float((work["hr_mean"] - 76).median()))
    assert bl.if_hr_max[0] == pytest.approx(float((work["hr_mean"] - 76).max()))
    # 휴식 후반만 있는 등급은 모델이 있어도 기준이 없어 표시하지 않는다
    only_late = learn_baseline(history([rest(x) for x in d]), d, minutes=late.assign(grade=1),
                               settings=BaselineSettings(min_rests=4, if_min_minutes=30))
    assert 1 in only_late.models and 1 not in only_late.if_hr_median
    assert not if_flags(_day_minutes([130], grade=1), only_late).any()


def test_iforest_skips_fallback_baseline_days():
    # 근무 시작 기준선을 못 재 대체 기준선으로 hr_excess 를 구한 날의 분은 IF 학습에서 뺀다 (PR #100 리뷰)
    d = days(4)
    m = pd.DataFrame({"date": np.repeat(d, 15), "segment": WORK, "slot": AM, "usable": True, "grade": 0,
                      "hr_mean": 90.0, "acc_log": 3.0, "day_baseline_hr": 70.0,
                      "day_baseline_fallback": np.repeat([False, False, False, True], 15)})
    bl = learn_baseline(history([rest(x) for x in d]), d, minutes=m,
                        settings=BaselineSettings(min_rests=4, if_min_minutes=30))
    assert bl.if_minutes[0] == 45
    no_col = learn_baseline(history([rest(x) for x in d]), d, minutes=m.drop(columns="day_baseline_fallback"),
                            settings=BaselineSettings(min_rests=4, if_min_minutes=30))
    assert no_col.if_minutes[0] == 60   # 열이 없으면(예전 1분 요약) 모두 씀


def test_learned_through_is_last_work_day():
    # 휴식이 없던 근무일(라벨 없는 주말 등) 뒤에 학습해도 마지막 근무일을 적는다 (PR #97 추가 리뷰 4번)
    d = days(6)
    bl = learn_baseline(history([rest(x) for x in d[:4]]), d, settings=BaselineSettings(min_rests=4))
    assert bl.learned_through == d[-1]


def test_if_caution_three_of_five_minutes_once_per_run():
    bl = _if_baseline()
    hr = [90] * 20
    for i in (1, 3, 5, 6, 14, 15, 16):   # 1·3·5 → 5분에 주의(그 뒤 이어지는 주의는 한 번), 14·15·16 → 16분에 다시
        hr[i] = 130
    m = _day_minutes(hr)
    assert if_cautions(m, bl) == [pd.Timestamp("2026-11-06 09:05"), pd.Timestamp("2026-11-06 09:16")]
    assert if_cautions(_day_minutes([130, 90, 90, 90, 130] + [90] * 5), bl) == []   # 5분 안에 2분뿐


def test_caution_marks_only_next_rest():
    ev = pd.DataFrame([rest("2026-11-06", rest_time=pd.Timestamp(t)) for t in ("2026-11-06 09:00", "2026-11-06 10:00",
                                                                             "2026-11-06 11:00")])
    out = mark_next_rest(ev, [pd.Timestamp("2026-11-06 09:05"), pd.Timestamp("2026-11-06 09:16"),
                              pd.Timestamp("2026-11-06 11:30")])
    assert list(out["if_caution"]) == ["", "09:05,09:16", ""]   # 마지막 휴식 뒤 주의는 다음 날로 넘기지 않음


def test_caution_lowers_rule_threshold_to_10_percent():
    bl = _flat()   # 기대 frac_1min 0.6
    r = rest("2026-11-02", AM, frac_1min=0.51)   # −15%: 평소에는 정상, 주의 뒤에는 후보
    out = judge_personal(pd.DataFrame([r, {**r, "if_caution": "09:05"}]), bl, RecoverySettings())
    assert list(out["verdict"]) == [NORMAL, CANDIDATE]
    assert list(out["triggers"]) == ["", "회복 규칙"]
    assert "IF 주의 09:05 → 회복 규칙 기준 10%" in out["notes"][1]
    alone = judge_personal(pd.DataFrame([{**rest("2026-11-02", AM), "if_caution": "09:05"}]), bl, RecoverySettings())
    assert alone["verdict"][0] == NORMAL and alone["alerted"][0] == ALERT_NONE   # 주의만으로는 알림 없음


def test_cli_with_iforest_writes_caution_column(tmp_path):
    from recovery_events import main
    (tmp_path / "in").mkdir()
    for i, day in enumerate(days(4, "2026-11-10")):
        make_csv(tmp_path / "in" / f"d{i}.csv", day=day, starts=("09:00:00", "14:00:00"))
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\n", encoding="utf-8")
    out = tmp_path / "o"
    assert main([str(tmp_path / "in"), "--config", str(cfg), "--out", str(out), "--learning-rests", "1"]) == 0
    ev = pd.read_csv(sorted(out.glob("*_휴식요약.csv"))[-1], keep_default_na=False)
    assert "if_caution" in ev and list(ev["verdict"]) == [NORMAL, NORMAL]


def test_learn_baseline_survives_day_without_rests():
    # 휴식이 없던 날(주말 등)의 빈 휴식 요약이 섞여 열이 object 가 돼도 학습한다
    from anomaly.recovery import COLUMNS
    d = days(4)
    empty = pd.DataFrame(columns=[*COLUMNS, "date"])
    h = pd.concat([empty, history([rest(x) for x in d])], ignore_index=True)
    assert h["rmssd_ratio"].dtype == object
    bl = learn_baseline(h, d, settings=BaselineSettings(min_rests=4))
    assert bl.usual["frac_1min"] == pytest.approx(0.6)


@pytest.mark.parametrize("n, want", [(12, 27.8), (20, 18.3), (30, 15.3), (50, 13.5)])
def test_mahal_threshold_f_distribution(n, want):
    # Hotelling 예측 구간 99% (p = 3). 학습 휴식이 적을수록 χ²(3) 99% = 11.34 보다 훨씬 높다 (PR #87·#95 리뷰)
    assert mahal_threshold(n) == pytest.approx(want, abs=0.1)
    assert mahal_threshold(100000) == pytest.approx(11.34, abs=0.01)   # n 이 크면 χ² 로 다가감
    assert np.isnan(mahal_threshold(3))


def test_mahal_threshold_false_alarm_near_one_percent():
    # 정상 분포에서 Σ 를 n = 12 개로 추정했을 때 새 정상 휴식이 문턱값을 넘는 비율이 약 1% (χ² 문턱값이면 약 10%)
    rng = np.random.default_rng(7)
    n, p, trials = 12, 3, 4000
    over_f = over_chi = 0
    for _ in range(trials):
        x = rng.normal(size=(n, p))
        c = np.cov(x.T, ddof=1)
        r = rng.normal(size=p) - x.mean(axis=0)
        d2 = float(r @ np.linalg.inv(c) @ r)
        over_f += d2 > mahal_threshold(n, p)
        over_chi += d2 > 11.34
    assert over_f / trials < 0.02 and over_chi / trials > 0.07


def test_caution_carries_to_next_judged_rest():
    # 주의 뒤 첫 휴식을 판정하지 못하면(보류·학습 중·칸 기준값 없음) 같은 날 다음 판정 휴식에서 기준을 낮춘다 (PR #97 리뷰)
    bl = _flat(slots=(POST_LUNCH,))   # POST_LUNCH 기대 frac_1min 0.6, PM 칸 기준값 없음
    r = rest("2026-11-02", POST_LUNCH, frac_1min=0.51)   # −15%
    ev = pd.DataFrame([{**rest("2026-11-02", POST_LUNCH), "judgeable": False, "verdict": "보류",
                        "alerted": ALERT_NONE, "notes": "", "if_caution": "13:05"},
                       {**rest("2026-11-02", PM), "if_caution": "14:30"},   # 칸 기준값 없음 → 또 넘김
                       {**r, "slot": POST_LUNCH}, r])
    out = judge_personal(ev, bl, RecoverySettings())
    assert list(out["verdict"]) == ["보류", "", CANDIDATE, NORMAL]   # 넘어온 주의는 한 휴식에만 쓴다
    assert "다음 휴식으로 넘김" in out["notes"][0] and "다음 휴식으로 넘김" in out["notes"][1]
    # 넘긴 휴식에도 넘어온 시각까지 적는다 (판정 지표를 못 구해 넘긴 경우와 같게, PR #97 승인 리뷰)
    assert list(out["if_caution"][:2]) == ["13:05", "13:05,14:30"]
    assert out["if_caution"][2] == "13:05,14:30" and "IF 주의 13:05,14:30 → 회복 규칙 기준 10%" in out["notes"][2]
    assert out["if_caution"][3] == ""


def test_caution_not_carried_over_lunch():
    # 점심 전 주의는 점심 뒤 휴식에 쓰지 않는다 (PR #97 추가 리뷰 1번): 표시도, 넘기기도
    ev = pd.DataFrame([rest("2026-11-06", rest_time=pd.Timestamp(t)) for t in ("2026-11-06 10:00", "2026-11-06 13:50")])
    lunch = pd.Timestamp("2026-11-06 12:00")
    out = mark_next_rest(ev, [pd.Timestamp("2026-11-06 11:40"), pd.Timestamp("2026-11-06 13:10")], lunch)
    assert list(out["if_caution"]) == ["", "13:10"]   # 11:40 은 오전 휴식이 더 없어 버림, 점심 뒤 주의는 그대로
    # 버린 주의는 이유와 함께 남긴다 (근무일 요약 if_caution_dropped·콘솔, PR #101 리뷰)
    _, dropped = place_cautions(ev, [pd.Timestamp("2026-11-06 11:40"), pd.Timestamp("2026-11-06 15:00")], lunch)
    assert format_dropped(dropped) == "11:40(점심 전),15:00(마지막 휴식 뒤)"
    assert list(mark_next_rest(ev, [pd.Timestamp("2026-11-06 11:40")])["if_caution"]) == ["", "11:40"]   # 경계 없으면 예전대로

    bl = _flat(slots=(AM, PM))
    r = rest("2026-11-02", PM, frac_1min=0.51)   # −15%: 주의가 넘어오면 후보, 아니면 정상
    ev = pd.DataFrame([{**rest("2026-11-02", AM), "judgeable": False, "verdict": "보류", "alerted": ALERT_NONE,
                        "notes": "", "if_caution": "11:40"}, r])
    out = judge_personal(ev, bl, RecoverySettings())
    assert list(out["verdict"]) == ["보류", NORMAL] and out["if_caution"][1] == ""
    assert "점심 뒤로 넘기지 않음" in out["notes"][1]


def test_caution_not_carried_past_last_rest_of_day():
    bl = _flat()
    ev = pd.DataFrame([rest("2026-11-02", AM), {**rest("2026-11-02", PM), "if_caution": "15:00"}])
    out = judge_personal(ev, bl, RecoverySettings())
    assert out["verdict"][0] == NORMAL and "넘김" in out["notes"][1]   # 그날 뒤 휴식이 없으면 그대로 끝


def test_keep_window_minutes_matches_learning_window():
    from anomaly.baseline import keep_window_minutes, window_days
    d = days(60)
    frames = [pd.DataFrame({"date": [x], "hr_mean": [90.0]}) for x in d]
    kept = keep_window_minutes(frames, d, BaselineSettings())
    assert [f["date"][0] for f in kept] == [x for x in d if pd.Timestamp(x) in window_days(d, BaselineSettings())]
    assert len(kept) == 48   # 첫 28일 + 마지막 20일


def test_cli_reference_skips_minute_summary(tmp_path, monkeypatch):
    import recovery_events
    calls = []
    real = recovery_events.window_features
    monkeypatch.setattr(recovery_events, "window_features", lambda *a, **k: calls.append(1) or real(*a, **k))
    (tmp_path / "in").mkdir()
    make_csv(tmp_path / "in" / "d0.csv", day="2026-11-10", starts=("09:00:00",))
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\n", encoding="utf-8")
    ref = tmp_path / "ref.yaml"
    ref.write_text("AM: {rmssd_ratio: 0.6, frac_1min: 0.3}\nPOST_LUNCH: {rmssd_ratio: 0.6, frac_1min: 0.3}\n"
                   "PM: {rmssd_ratio: 0.6, frac_1min: 0.3}\n", encoding="utf-8")
    assert recovery_events.main([str(tmp_path / "in"), "--config", str(cfg), "--out", str(tmp_path / "o"),
                                 "--reference", str(ref), "--learning-rests", "0"]) == 0
    assert calls == []


# ---------------------------------------------------------------- 대체 기준선

def test_start_baseline_fallback_median_of_recent_measured_days():
    from anomaly.baseline import start_baseline_fallback
    assert start_baseline_fallback([]) is None
    assert start_baseline_fallback([{"baseline_hr": np.nan, "baseline_rmssd": np.nan}]) is None   # 잰 날 없음 → 보류
    days_ = [{"baseline_hr": h, "baseline_rmssd": r} for h, r in
             [(100, 10), (60, 30), (62, np.nan), (np.nan, 50), (64, 40), (66, 42), (68, 44)]]
    hr, rm = start_baseline_fallback(days_, BaselineSettings(fallback_days=5))
    assert hr == pytest.approx(64)        # HR 을 잰 최근 5일 60·62·64·66·68 (100 은 밀려남)
    assert rm == pytest.approx(42)        # RMSSD 를 잰 최근 5일 30·50·40·42·44


def test_substitute_baseline_rests_excluded_from_training():
    d = days(4)
    rows = [rest(x) for x in d] + [rest(d[0], baseline_source="대체", frac_1min=0.1)]
    tr, why = training_rests(history(rows), d)
    assert len(tr) == 4 and why == {"대체 기준선으로 계산한 휴식": 1}


def test_cli_uses_fallback_baseline_from_previous_day(tmp_path):
    from recovery_events import main
    (tmp_path / "in").mkdir()
    make_csv(tmp_path / "in" / "d0.csv", day="2026-11-10", starts=("09:00:00",))
    make_csv(tmp_path / "in" / "d1.csv", day="2026-11-11", starts=("09:00:00",), no_baseline=(0,))
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\n", encoding="utf-8")
    out = tmp_path / "o"
    assert main([str(tmp_path / "in"), "--config", str(cfg), "--out", str(out), "--no-iforest"]) == 0
    d0, d1 = (pd.read_csv(f, keep_default_na=False) for f in sorted(out.glob("*_휴식요약.csv")))
    assert d0["baseline_source"][0] == "근무 시작" and d1["baseline_source"][0] == "대체"
    assert d1["baseline_hr"][0] == pytest.approx(d0["baseline_hr"][0])   # 앞 근무일 하나 → 그 값
    assert d1["verdict"][0] == "학습 중" and int(d1["learning_count"][0]) == 1   # 판정은 기록, 학습에는 안 셈
    days_csv = pd.read_csv(out / "근무일.csv")
    assert pd.isna(days_csv["baseline_hr"].iloc[1])   # 근무일 정보에는 그날 잰 값만


# ---------------------------------------------------------------- 시험 세트 (11-19 결정: 판정은 하되 학습에서 뺌)

def _cli_with(tmp_path, extra: str):
    from recovery_events import main
    (tmp_path / "in").mkdir()
    make_csv(tmp_path / "in" / "d0.csv", day="2026-11-10", starts=("09:00:00", "10:30:00"))
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\nparticipants:\n  P9: [\"abcd1234\"]\n{extra}", encoding="utf-8")
    out = tmp_path / "o"
    assert main([str(tmp_path / "in"), "--config", str(cfg), "--out", str(out), "--no-iforest"]) == 0
    return pd.read_csv(next(out.glob("*_휴식요약.csv")), keep_default_na=False)


def test_cli_test_set_by_override_id_not_learned(tmp_path, capsys):
    # 오전 세트 뒤의 가벼운 부하 세트(ID 를 P9_L2_1 로 지정, 일차 L2 는 skip_days) → 판정은 기록, 학습 셈에 안 들어감
    ev = _cli_with(tmp_path, "days:\n  \"2026-11-10\": D5\nexcel:\n  skip_days: [D0, L1, L2]\n"
                             "set_overrides:\n  - \"P9 2026-11-10 10:30 P9_L2_1\"\n")
    assert list(ev["test_set"]) == ["", "P9_L2_1"]
    assert list(ev["learning_count"]) == [1, 1] and list(ev["verdict"]) == [LEARNING, LEARNING]
    assert "시험 세트(P9_L2_1)" in ev["notes"][1] and pd.notna(ev["frac_1min"][1])   # 지표는 그대로
    assert "시험 세트 ['P9_L2_1']" in capsys.readouterr().out


def test_cli_test_set_by_pilot_day(tmp_path):
    # 그날 일차가 skip_days(시범)면 그날 세트 모두
    ev = _cli_with(tmp_path, "days:\n  \"2026-11-10\": T1\nexcel:\n  skip_days: [D0, T1]\n")
    assert list(ev["test_set"]) == ["T1", "T1"] and list(ev["learning_count"]) == [0, 0]


def test_cli_no_test_set_for_normal_day(tmp_path):
    ev = _cli_with(tmp_path, "days:\n  \"2026-11-10\": D5\n")
    assert list(ev["test_set"]) == ["", ""] and list(ev["learning_count"]) == [1, 2]


def test_cli_after_work_rests_not_learned(tmp_path, capsys):
    # 부하 블록이 after_work_load_s 이상인 세트의 휴식 = 작업 뒤 (11-20 긴 작업 세트). 합성 부하는 150초라 기준을 100초로 낮춤
    ev = _cli_with(tmp_path, "days:\n  \"2026-11-10\": D5\nwindows:\n  after_work_load_s: 100\n")
    assert list(ev["after_work"]) == [True, True] and list(ev["learning_count"]) == [0, 0]
    assert list(ev["verdict"]) == [LEARNING, LEARNING] and "작업 뒤 휴식이라 안 셈" in ev["notes"][0]
    assert pd.notna(ev["frac_1min"][0])   # 지표는 그대로 구함
    assert "작업 뒤 휴식 2개" in capsys.readouterr().out


def test_cli_standard_sets_are_not_after_work(tmp_path):
    ev = _cli_with(tmp_path, "days:\n  \"2026-11-10\": D5\n")   # 기본 600초 > 합성 부하 150초 (오르기 한 번과 같은 쪽)
    assert list(ev["after_work"]) == [False, False] and list(ev["learning_count"]) == [1, 2]


def test_after_work_rests_excluded_from_training():
    d = days(4)
    rows = [rest(x) for x in d] + [rest(d[0], after_work="True", frac_1min=0.3)]   # CSV 로 다시 읽은 문자열 값
    tr, why = training_rests(history(rows), d)
    assert len(tr) == 4 and why == {"작업 뒤 휴식 (긴 작업 세트·과부하 날)": 1}


def test_test_set_rests_excluded_from_training():
    d = days(4)
    rows = [rest(x) for x in d] + [rest(d[0], test_set="P1_L2_1", frac_1min=0.3)]
    tr, why = training_rests(history(rows), d)
    assert len(tr) == 4 and why == {"시험 세트 (시범·가벼운 부하 L1·L2)": 1}


# ---------------------------------------------------------------- PR #106 리뷰: 시험 세트와 추세·IF

def test_test_set_not_in_trend_sequence():
    bl = _flat()   # 기대 frac_1min 0.6
    vals = [(0.60, ""), (0.56, "P1_L2_1"), (0.50, "")]
    out = judge_personal(pd.DataFrame([rest("2026-11-02", AM, frac_1min=v, test_set=t) for v, t in vals]),
                         bl, RecoverySettings())
    assert list(out["verdict"]) == [NORMAL, NORMAL, NORMAL]   # 표준 판정 휴식 2번뿐 → 추세 안 봄
    assert "시험 세트라 추세 규칙에 안 넣음" in out["notes"][1]
    plain = judge_personal(pd.DataFrame([rest("2026-11-02", AM, frac_1min=v) for v, _ in vals]), bl, RecoverySettings())
    assert plain["triggers"].iloc[-1] == "추세"   # 시험 세트가 아니면 걸림


def test_caution_skips_test_set_to_next_standard_rest():
    bl = _flat()
    ev = pd.DataFrame([rest("2026-11-02", AM, frac_1min=0.51, test_set="P1_L2_1", if_caution="09:05"),
                       rest("2026-11-02", AM, frac_1min=0.51)])
    out = judge_personal(ev, bl, RecoverySettings())
    assert list(out["verdict"]) == [NORMAL, CANDIDATE]   # 시험 세트는 20% 그대로, 다음 표준 휴식이 10%
    assert "시험 세트라 다음 휴식으로 넘김" in out["notes"][0]
    assert out["if_caution"][1] == "09:05" and "회복 규칙 기준 10%" in out["notes"][1]


# ---------------------------------------------------------------- PR #123 리뷰: 작업 뒤 휴식과 추세·IF, 실제 세트 구조

def test_after_work_rest_not_in_trend_sequence():
    bl = _flat()
    vals = [(0.60, False), (0.56, True), (0.50, False)]
    out = judge_personal(pd.DataFrame([rest("2026-11-02", AM, frac_1min=v, after_work=a) for v, a in vals]),
                         bl, RecoverySettings())
    assert list(out["verdict"]) == [NORMAL, NORMAL, NORMAL]   # 표준 판정 휴식 2번뿐 → 추세 안 봄
    assert "작업 뒤 휴식이라 추세 규칙에 안 넣음" in out["notes"][1]


def test_overload_day_after_work_rests_enter_trend():
    # 11-23 팀 회의: 과부하 날(작업 뒤 휴식 2번 이상)은 작업 뒤 휴식도 추세 순서에 넣는다 (표준 부분 → 작업 뒤 × 2)
    bl = _flat()
    vals = [(0.60, False), (0.56, True), (0.50, True)]
    out = judge_personal(pd.DataFrame([rest("2026-11-21", AM, frac_1min=v, after_work=a) for v, a in vals]),
                         bl, RecoverySettings())
    assert list(out["verdict"]) == [NORMAL, NORMAL, CANDIDATE] and out["triggers"].iloc[-1] == "추세"
    assert "과부하 날(작업 뒤 휴식 2번)이라 작업 뒤 휴식도 추세 규칙에 넣음" in out["notes"][2]
    off = judge_personal(pd.DataFrame([rest("2026-11-21", AM, frac_1min=v, after_work=a) for v, a in vals]),
                         bl, RecoverySettings(), BaselineSettings(trend_overload_after_work=0))
    assert list(off["verdict"]) == [NORMAL, NORMAL, NORMAL]   # 끄면 예전처럼 작업 뒤 휴식은 추세에 안 넣음


def test_test_set_after_work_rest_does_not_make_overload_day():
    # PR #134 리뷰 2번: 평일 긴 작업 세트(작업 뒤 1번) + 부하 긴 시험 세트 휴식(작업 뒤) → 과부하 날이 아니다
    bl = _flat()
    rows = [rest("2026-11-24", AM, frac_1min=0.60), rest("2026-11-24", AM, frac_1min=0.56, after_work=True),
            rest("2026-11-24", AM, frac_1min=0.50, after_work=True, test_set="L2")]
    out = judge_personal(pd.DataFrame(rows), bl, RecoverySettings())
    assert list(out["verdict"]) == [NORMAL, NORMAL, NORMAL]
    assert "작업 뒤 휴식이라 추세 규칙에 안 넣음" in out["notes"][1]


def test_caution_skips_after_work_rest_to_next_standard_rest():
    bl = _flat()
    ev = pd.DataFrame([rest("2026-11-02", AM, frac_1min=0.51, after_work="True", if_caution="09:05"),   # CSV 문자열 값
                       rest("2026-11-02", AM, frac_1min=0.51)])
    out = judge_personal(ev, bl, RecoverySettings())
    assert list(out["verdict"]) == [NORMAL, CANDIDATE]
    assert "작업 뒤 휴식이라 다음 휴식으로 넘김" in out["notes"][0]
    assert out["if_caution"][1] == "09:05"


def _long_work_day(tmp_path, gap: float = 0.0):
    """15:30 긴 작업 세트: 표준 세트(부하 150초) → 휴식 → 1분 뒤 22분 부하(기준선 이어받음) → 휴식."""
    from recovery_events import main
    (tmp_path / "in").mkdir()
    make_csv(tmp_path / "in" / "d6.csv", day="2026-11-20", starts=("15:30:00", "15:42:00"), no_baseline=(1,),
             load_s={1: 1320}, label_gap={1: gap} if gap else None)
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\nparticipants:\n  P9: [\"abcd1234\"]\ndays:\n  \"2026-11-20\": D6\n",
                   encoding="utf-8")
    out = tmp_path / "o"
    assert main([str(tmp_path / "in"), "--config", str(cfg), "--out", str(out), "--no-iforest"]) == 0
    return pd.read_csv(next(out.glob("*_휴식요약.csv")), keep_default_na=False)


def test_cli_long_work_set_only_second_rest_is_after_work(tmp_path, capsys):
    ev = _long_work_day(tmp_path)
    assert list(ev["after_work"]) == [False, True]
    assert list(ev["slot"]) == ["POST_LUNCH", "PM"]   # 제품 칸 정의: 점심 뒤 첫 휴식만 점심 직후
    assert list(ev["learning_count"]) == [1, 1] and "작업 뒤 휴식이라 안 셈" in ev["notes"][1]
    assert "부하 600초 이상" in capsys.readouterr().out   # 설정값으로 찍음 (리뷰 6번)


def test_cli_long_work_split_by_label_gap_still_after_work(tmp_path):
    # 작업 중 라벨이 90초 끊겨 부하 블록이 둘로 나뉘어도 한 부하로 합쳐 같은 결과 (리뷰 3번)
    ev = _long_work_day(tmp_path, gap=90)
    assert len(ev) == 2 and list(ev["after_work"]) == [False, True]
    assert list(ev["learning_count"]) == [1, 1]


def test_mark_test_minutes():
    from window_features import mark_test_minutes
    w = pd.DataFrame({"minute": pd.date_range("2026-11-19 10:00", periods=6, freq="min")})
    spans = [(pd.Timestamp("2026-11-19 10:01:30"), pd.Timestamp("2026-11-19 10:03:00"), None, "P1_L2_1")]
    assert list(mark_test_minutes(w, spans, False)) == [False, True, True, False, False, False]
    assert mark_test_minutes(w, [], True).all()


def test_test_set_minutes_excluded_from_iforest():
    d = days(4)
    rng = np.random.default_rng(0)
    m = pd.DataFrame({"date": np.repeat(d, 15), "segment": WORK, "slot": AM, "usable": True, "grade": 0,
                      "hr_mean": 90 + rng.normal(0, 3, 60), "acc_log": 3.0, "day_baseline_hr": 70.0,
                      "test_set_minute": np.repeat([True, False, False, False], 15)})
    bl = learn_baseline(history([rest(x) for x in d]), d, minutes=m,
                        settings=BaselineSettings(min_rests=4, if_min_minutes=30))
    assert bl.if_minutes[0] == 45   # 시험 날 15분은 뺌


def test_override_id_day_takes_priority_over_pilot_day(tmp_path):
    # 시범 날(T1)이라도 표준 일차 ID 를 준 세트는 표준 세트 (ID 의 일차가 우선)
    ev = _cli_with(tmp_path, "days:\n  \"2026-11-10\": T1\nexcel:\n  skip_days: [D0, T1]\n"
                             "set_overrides:\n  - \"P9 2026-11-10 10:30 P9_D9_1\"\n")
    assert list(ev["test_set"]) == ["T1", ""]


# ---------------------------------------------------------------- 상시 감시 결과 파일 (PR #116 리뷰 4번)

def test_cli_removes_stale_monitor_csv_when_no_candidates(tmp_path, monkeypatch, capsys):
    import recovery_events
    from anomaly.monitor import COLUMNS
    (tmp_path / "in").mkdir()
    make_csv(tmp_path / "in" / "d0.csv", day="2026-11-10", starts=("09:00:00",))
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\nparticipants:\n  P9: [\"abcd1234\"]\n", encoding="utf-8")
    out = tmp_path / "o"
    out.mkdir()
    stale = out / "P9_2026-11-10_상시감시.csv"
    stale.write_text("지난 실행\n", encoding="utf-8")
    # 이번 실행은 후보 0건 (설정을 바꿔 다시 돌린 경우) → 지난 파일이 남아 후보가 있는 날로 읽히면 안 됨
    monkeypatch.setattr(recovery_events, "monitor_events", lambda *a, **k: pd.DataFrame(columns=COLUMNS))
    assert recovery_events.main([str(tmp_path / "in"), "--config", str(cfg), "--out", str(out), "--no-iforest"]) == 0
    assert not stale.exists()
    assert "지난 실행의 P9_2026-11-10_상시감시.csv 지움" in capsys.readouterr().out


def test_cli_monitor_without_iforest_uses_grades_only(tmp_path, monkeypatch):
    # --no-iforest 면 1분 요약 전체를 구하지 않고, 상시 감시에는 활동 등급만 넘긴다 (PR #116 리뷰 5·9번)
    import recovery_events
    (tmp_path / "in").mkdir()
    make_csv(tmp_path / "in" / "d0.csv", day="2026-11-10", starts=("09:00:00",))
    cfg = tmp_path / "config.yaml"
    cfg.write_text(f"reports_dir: {tmp_path / 'r'}\nparticipants:\n  P9: [\"abcd1234\"]\nbirth_years:\n  P9: 2000\n",
                   encoding="utf-8")
    seen = {}

    def no_window(*a, **k):
        raise AssertionError("--no-iforest 인데 1분 요약을 구함")

    real = recovery_events.monitor_events

    def spy(rows, *a, **k):
        seen["minutes"], seen["signals"] = k.get("minutes"), k.get("signals")
        return real(rows, *a, **k)
    monkeypatch.setattr(recovery_events, "window_features", no_window)
    monkeypatch.setattr(recovery_events, "monitor_events", spy)
    assert recovery_events.main([str(tmp_path / "in"), "--config", str(cfg), "--out", str(tmp_path / "o"),
                                 "--no-iforest"]) == 0
    assert list(seen["minutes"].columns) == ["minute", "grade"] and len(seen["minutes"])
    assert seen["signals"] is not None

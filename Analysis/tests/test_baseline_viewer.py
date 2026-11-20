"""개인 기준선 그림(baseline_viewer.py) 테스트. 가짜 휴식 요약으로 기준선을 만들어 YAML → 그림까지 돈다."""
from __future__ import annotations

from dataclasses import asdict

import numpy as np
import pandas as pd
import yaml

from anomaly.baseline import BaselineSettings, _plain, learn_baseline
from anomaly.recovery import RecoverySettings
from anomaly.schedule import AM, PM, POST_LUNCH
from baseline_viewer import adjusted, load_baseline, load_rests, load_settings, main, residual
from tests.test_baseline import days, rest


def _rows(d, seed=0, **kw):
    rng = np.random.default_rng(seed)
    return [rest(x, s, frac_1min=0.5 + rng.normal(0, 0.05), rmssd_ratio=0.6 + rng.normal(0, 0.05),
                 frac_3min=0.85 + rng.normal(0, 0.03), load=float(rng.uniform(40, 85)), verdict="정상", alerted="없음",
                 **kw)
            for x in d for s in (AM, POST_LUNCH, PM)]


def _write(out, key, rows, work_days, bl):
    """recovery_events 결과 폴더 흉내: 기준선 YAML, 날짜별 휴식 요약, 근무일 행(휴식 수 포함)."""
    (out / "개인기준선").mkdir(parents=True, exist_ok=True)
    (out / "개인기준선" / f"{key}.yaml").write_text(yaml.safe_dump(bl.to_dict(), allow_unicode=True), encoding="utf-8")
    h = pd.DataFrame(rows)
    for d, g in h.groupby("date"):
        g.drop(columns="date").to_csv(out / f"{key}_{d}_휴식요약.csv", index=False, encoding="utf-8-sig")
    n = h["date"].value_counts()
    return [{"participant": key, "date": d, "rests": int(n.get(d, 0))} for d in work_days]


def _days_csv(out, wd):
    pd.DataFrame(wd).to_csv(out / "근무일.csv", index=False, encoding="utf-8-sig")


def test_viewer_draws_each_worker_and_marks_training_rests(tmp_path):
    out, wd = tmp_path / "o", []
    for n, key in enumerate(["P1", "P2"]):
        d = days(8)
        rows = _rows(d, n)
        rows[-1].update(verdict="후보", alerted="알림")
        bl = learn_baseline(pd.DataFrame(rows[:-3]), d[:-1])   # 마지막 날 전까지 학습
        wd += _write(out, key, rows, d, bl)
    _days_csv(out, wd)

    assert main(["--out", str(out)]) == 0
    bdir = out / "개인기준선"
    for f in ("P1_기준선.png", "P2_기준선.png", "기준선_비교.png", "기준선_기대값.csv"):
        assert (bdir / f).stat().st_size > 0

    bl = load_baseline(bdir / "P1.yaml")
    ev = load_rests(out, "P1", bl)
    assert int(ev["used"].sum()) == bl.n_rests == 21   # 학습일 7일 × 3칸, 마지막 날 휴식은 학습 밖
    table = pd.read_csv(bdir / "기준선_기대값.csv")
    assert set(table["participant"]) == {"P1", "P2"} and {"AM", "POST_LUNCH", "PM"} <= set(table.columns)


def test_viewer_without_rest_csvs_and_missing_yaml(tmp_path):
    out = tmp_path / "o"
    d = days(4)
    bl = learn_baseline(pd.DataFrame([rest(x, AM) for x in d]), d, settings=BaselineSettings(min_rests=4))
    (out / "개인기준선").mkdir(parents=True)
    (out / "개인기준선" / "P1.yaml").write_text(yaml.safe_dump(bl.to_dict(), allow_unicode=True), encoding="utf-8")
    assert main(["--out", str(out)]) == 0                       # 휴식 요약 없이 기준선만
    assert (out / "개인기준선" / "P1_기준선.png").exists()
    assert main(["--out", str(tmp_path / "none")]) == 1          # YAML 없음


def test_no_crash_when_rmssd_missing_on_every_judged_rest(tmp_path):
    """PR #122 리뷰 1번: 판정 휴식의 RMSSD 회복률이 모두 비면 마할라노비스 축 범위가 NaN 이 되어 멈췄다."""
    out = tmp_path / "o"
    d = days(6)
    rows = _rows(d)
    bl = learn_baseline(pd.DataFrame(rows), d)
    assert bl.cov is not None
    for r in rows:   # 이번 결과 폴더의 휴식은 RMSSD 를 못 잼 (빈 값·0)
        r["rmssd_ratio"] = np.nan if r["slot"] == AM else 0.0
    _days_csv(out, _write(out, "P1", rows, d, bl))
    assert main(["--out", str(out)]) == 0
    assert (out / "개인기준선" / "P1_기준선.png").exists()


def test_rests_without_load_keep_value_like_judging():
    """리뷰 2·8번: 출발 %HRR 이 빈 휴식도 판정처럼 β 항 없이 쓴다 (점·잔차가 사라지지 않음)."""
    d = days(10)
    rows = [rest(x, s, frac_1min=0.5 + 0.004 * (ld - 60), load=ld)
            for x in d for s, ld in ((AM, 40.0), (POST_LUNCH, 60.0), (PM, 85.0))]
    bl = learn_baseline(pd.DataFrame(rows), d, settings=BaselineSettings(min_rests=12, min_beta_rests=10))
    assert bl.beta.get("frac_1min")
    ev = pd.DataFrame([rest(d[0], AM, frac_1min=0.4, load=np.nan)])
    assert adjusted(bl, ev, "frac_1min").iloc[0] == 0.4
    assert np.isfinite(residual(bl, ev, "frac_1min").iloc[0])


def test_ignores_stale_result_files_and_alert_days(tmp_path):
    """리뷰 3·4번: 지난 실행의 휴식 요약·상시감시 파일을 쓰지 않고, 학습에서 뺀 날은 YAML days 로 안다."""
    out = tmp_path / "o"
    d = days(9)
    rows = _rows(d[:8])
    alert_day = d[2]   # --alert-day 처럼 파일에 안 남는 뺀 날
    bl = learn_baseline(pd.DataFrame(rows), d[:8], alert_days=[alert_day])
    wd = _write(out, "P1", rows, d[:8], bl)
    # 지난 실행이 남긴 파일: 이번 근무일에 없는 날의 휴식 요약, 이번 실행에서 휴식 0개가 된 날, 상시감시
    pd.DataFrame(_rows([d[8]])).drop(columns="date").to_csv(out / f"P1_{d[8]}_휴식요약.csv", index=False,
                                                           encoding="utf-8-sig")
    (out / f"P1_{d[0]}_상시감시.csv").write_text("x\n", encoding="utf-8")
    wd[1]["rests"] = 0
    _days_csv(out, wd)

    ev = load_rests(out, "P1", bl)
    assert set(ev["date"]) == set(d[:8]) - {d[1]}
    assert not ev.loc[ev["date"].eq(alert_day), "used"].any()
    assert ev.loc[ev["date"].eq(d[0]), "used"].all()          # 남은 상시감시 파일 때문에 빼지 않음
    assert int(ev["used"].sum()) == bl.n_rests - 3           # d[1] 휴식 3개는 이번 실행에 없음


def test_reads_run_settings_and_worker_subset_keeps_full_outputs(tmp_path):
    """리뷰 6·7번: 판정설정.yaml 을 읽고, --worker 로 일부만 그려도 표·비교 그림은 모든 기준선으로 만든다."""
    out, wd = tmp_path / "o", []
    for n, key in enumerate(["P1", "P2"]):
        d = days(6)
        rows = _rows(d, n)
        wd += _write(out, key, rows, d, learn_baseline(pd.DataFrame(rows), d))
    _days_csv(out, wd)
    st, bst = RecoverySettings(rule_drop=0.3, rule_metrics=("frac_3min",)), BaselineSettings(caution_rule_drop=0.05)
    (out / "판정설정.yaml").write_text(yaml.safe_dump({"recovery": _plain(asdict(st)), "baseline": _plain(asdict(bst))}),
                                     encoding="utf-8")
    rule, b, found = load_settings(out)
    assert found and rule.rule_drop == 0.3 and rule.rule_metrics == ("frac_3min",) and b.caution_rule_drop == 0.05

    assert main(["--out", str(out), "--worker", "P1"]) == 0
    bdir = out / "개인기준선"
    assert not (bdir / "P2_기준선.png").exists()
    assert set(pd.read_csv(bdir / "기준선_기대값.csv")["participant"]) == {"P1", "P2"}
    assert (bdir / "기준선_비교.png").exists()

    (bdir / "P2.yaml").unlink()   # 기준선이 1명만 남으면 지난 비교 그림을 지운다
    assert main(["--out", str(out)]) == 0
    assert not (bdir / "기준선_비교.png").exists()
    assert main(["--out", str(out), "--worker", "P9"]) == 1

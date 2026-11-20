"""개인 기준선 그림(baseline_viewer.py) 테스트. 가짜 휴식 요약으로 기준선을 만들어 YAML → 그림까지 돈다."""
from __future__ import annotations

import numpy as np
import pandas as pd
import yaml

from anomaly.baseline import BaselineSettings, learn_baseline
from anomaly.schedule import AM, PM, POST_LUNCH
from baseline_viewer import load_baseline, load_rests, main
from tests.test_baseline import days, rest


def _write(out, key, rows, work_days, bl):
    (out / "개인기준선").mkdir(parents=True, exist_ok=True)
    (out / "개인기준선" / f"{key}.yaml").write_text(yaml.safe_dump(bl.to_dict(), allow_unicode=True), encoding="utf-8")
    h = pd.DataFrame(rows)
    for d, g in h.groupby("date"):
        g.drop(columns="date").to_csv(out / f"{key}_{d}_휴식요약.csv", index=False, encoding="utf-8-sig")
    return [{"participant": key, "date": d} for d in work_days]


def test_viewer_draws_each_worker_and_marks_training_rests(tmp_path):
    out, wd = tmp_path / "o", []
    for n, key in enumerate(["P1", "P2"]):
        rng = np.random.default_rng(n)
        d = days(8)
        rows = [rest(x, s, frac_1min=0.5 + rng.normal(0, 0.05), rmssd_ratio=0.6 + rng.normal(0, 0.05),
                     frac_3min=0.85 + rng.normal(0, 0.03), verdict="정상", alerted="없음")
                for x in d for s in (AM, POST_LUNCH, PM)]
        rows[-1].update(verdict="후보", alerted="알림")
        bl = learn_baseline(pd.DataFrame(rows[:-3]), d[:-1])   # 마지막 날 전까지 학습
        wd += _write(out, key, rows, d, bl)
    pd.DataFrame(wd).to_csv(out / "근무일.csv", index=False, encoding="utf-8-sig")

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

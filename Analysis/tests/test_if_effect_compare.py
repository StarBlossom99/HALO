import pandas as pd

import if_effect_compare as M


def _write(root, who, name, rows, log=""):
    d = root / who / "제품"
    d.mkdir(parents=True)
    pd.DataFrame(rows).to_csv(d / name, index=False)
    (root / who / "로그_제품.txt").write_text(log, encoding="utf-8")


def test_same_results_have_no_difference(tmp_path):
    rows = [{"rest_no": 1, "verdict": "정상", "triggers": None, "learning_count": 12, "if_caution": None},
            {"rest_no": 2, "verdict": None, "triggers": None, "learning_count": 12, "if_caution": None}]
    _write(tmp_path / "off", "P1", "P1_2026-12-01_휴식요약.csv", rows)
    _write(tmp_path / "on", "P1", "P1_2026-12-01_휴식요약.csv", rows)
    diff = M.compare(M.load_rests(tmp_path / "off"), M.load_rests(tmp_path / "on"))
    assert all(len(v) == 0 for v in diff.values())


def test_changed_verdict_and_caution_lines(tmp_path):
    off = [{"rest_no": 1, "verdict": "정상", "triggers": None, "learning_count": 12, "if_caution": None}]
    on = [{"rest_no": 1, "verdict": "후보", "triggers": "회복 규칙", "learning_count": 12, "if_caution": "10:32"}]
    log = "=== P2 · 2026-11-30 · 10줄 · 측정 ?\n  IF 주의 (작업 중 움직임에 비해 심박이 높음, 알림 없음): 10:32 → 다음 휴식 회복 규칙 기준 10%\n"
    _write(tmp_path / "off", "P2", "P2_2026-11-30_휴식요약.csv", off)
    _write(tmp_path / "on", "P2", "P2_2026-11-30_휴식요약.csv", on, log)
    diff = M.compare(M.load_rests(tmp_path / "off"), M.load_rests(tmp_path / "on"))
    assert len(diff["verdict"]) == 1 and len(diff["triggers"]) == 1 and len(diff["learning_count"]) == 0
    lines = M.caution_lines(tmp_path / "on")
    assert lines and lines[0].startswith("P2 2026-11-30") and "10:32" in lines[0]

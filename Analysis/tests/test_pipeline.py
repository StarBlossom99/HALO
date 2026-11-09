"""실행: (Analysis 폴더에서) python -m pytest -q"""
from __future__ import annotations

import shutil
import sys
from datetime import date, time
from pathlib import Path

import numpy as np
import pandas as pd
import pytest
from openpyxl import load_workbook

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

import analyze  # noqa: E402
from resilience.config import load_config  # noqa: E402
from resilience.excel import COLUMNS  # noqa: E402
from resilience.ibi import apply_filters, extract_beats, rmssd  # noqa: E402
from resilience.loader import load_csv  # noqa: E402
from resilience.metrics import segment_summary, set_metrics  # noqa: E402
from resilience.sets import find_blocks, find_sets  # noqa: E402
from tests.synth import make_csv  # noqa: E402

TEMPLATE = ROOT / "templates" / "회복탄력성_수집현황판.xlsx"
TEST_CSV = ROOT / "data" / "test" / "galaxy_watch_full_2026-11-06_GalaxyWatch8-RETT_0000-1121.csv"
PILOT_CSV = ROOT / "data" / "pilot" / "galaxy_watch_full_2026-11-06_GalaxyWatch8-RETT_0000-2038.csv"


def write_config(tmp: Path, extra: str = "", days: str = '  "2026-11-10": D1\n') -> Path:
    shutil.copy(TEMPLATE, tmp / "board.xlsx")
    cfg = tmp / "config.yaml"
    cfg.write_text(
        'workbook: board.xlsx\nreports_dir: reports\ndays:\n' + days +
        'participants:\n  P2: ["abcd1234"]\n' + extra, encoding="utf-8")
    return cfg


# ---------- IBI 필터 ----------

def _beats(vals, stats=None):
    stats = stats or [0] * len(vals)
    rows = pd.DataFrame({
        "t": [pd.Timestamp("2026-11-10 09:00:08")], "label_block": ["휴식"],
        "ibi_list": [";".join(map(str, vals))], "ibi_status_list": [";".join(map(str, stats))],
    })
    return apply_filters(extract_beats(rows), 300, 2000, 0.2, 5)


def test_filter_status_range_and_jump():
    b = _beats([800, 810, 2300, 805, 250, 1200, 820, 815], [0, 0, 0, -1, 0, 0, 0, 0])
    # 2300 범위 밖, 805 status −1, 250 범위 밖, 1200 은 직전(810) 대비 +48% → 탈락
    assert b["valid"].tolist() == [True, True, False, False, False, False, False, True]
    # 820 은 직전 status·범위 통과 박동 1200 대비 −32% → 탈락, 815 는 820 대비 −0.6% → 통과
    assert b["ok_range"].sum() == 5


def test_filter_does_not_lock_on_outlier():
    # 1262 가 직전 1089 대비 +16% 로 통과해도 이후 정상 박동이 줄줄이 탈락하지 않아야 함 (11-06 사례)
    b = _beats([1089, 1262, 894, 906, 929, 867])
    assert b["valid"].tolist() == [True, True, False, True, True, True]


def test_rmssd_uses_only_adjacent_valid_pairs():
    b = _beats([800, 840, 800, 2300, 800, 840, 800])
    val, pairs = rmssd(b, min_pairs=1)
    # 2300 양옆은 이웃이 아니므로 차이 4개(40씩)만 사용
    assert pairs == 4 and val == pytest.approx(40.0)


# ---------- 합성 세트 ----------

@pytest.fixture()
def synth(tmp_path):
    return make_csv(tmp_path / "galaxy_watch_full_2026-11-10_SYNTH_0000-2359.csv")


def test_synthetic_set_metrics(synth, tmp_path):
    cfg = load_config(write_config(tmp_path))
    rec = load_csv(synth)
    beats = apply_filters(extract_beats(rec.rows), **cfg.ibi)
    sets, _ = find_sets(find_blocks(rec.rows), cfg.labels, cfg.windows)
    assert len(sets) == 2 and all(s.complete for s in sets)

    m = set_metrics(rec.rows, beats, sets[0], cfg)
    assert m["labels_complete"] == "Y"
    assert m["wear_connected_ratio"] > 0.99
    assert m["usable_hr_ratio"] == pytest.approx(1.0)
    assert m["recovery_ibi_ratio"] == pytest.approx(0.9, abs=0.02)
    assert m["baseline_hr"] == pytest.approx(70, abs=0.5)
    assert m["load_peak_hr"] == pytest.approx(130, abs=0.5)
    assert m["recovery_1min_hr"] == pytest.approx(93.3, abs=1.5)
    assert m["baseline_rmssd"] == pytest.approx(40, abs=3)
    assert m["recovery_rmssd"] == pytest.approx(20, abs=3)
    assert m["recovery_target_hr"] == pytest.approx(100, abs=0.5)  # 130 − (130 − 70)/2
    assert m["recovery_time_s"] == pytest.approx(43.7, abs=3)
    assert m["battery_start"] == 90
    assert m["load_block_s"] == pytest.approx(150, abs=1)
    assert m["load_move_s"] == pytest.approx(150, abs=3)  # 부하 내내 움직임


def test_chained_sets_borrow_first_baseline(tmp_path):
    # 3일차 연속 세트(B): 기준선은 첫 세트 앞에서만, 2·3세트는 회복 5분 뒤 바로 부하. 2세트 메모 철자 틀림
    csv = make_csv(tmp_path / "chain.csv", starts=("09:00:00", "09:11:00", "09:19:00"),
                   no_baseline=(1, 2), memos={1: "계단중량"})
    cfg = load_config(write_config(tmp_path, "labels:\n  load_memo: 중량계단\n"))  # 메모 확인을 켜고 철자 경고 확인
    rec = load_csv(csv)
    beats = apply_filters(extract_beats(rec.rows), **cfg.ibi)
    sets, _ = find_sets(find_blocks(rec.rows), cfg.labels, cfg.windows)
    assert [s.number for s in sets] == [1, 2, 3]
    assert [s.baseline_from for s in sets] == [None, 1, 1]
    assert all(s.complete for s in sets)
    assert any("메모 없음" in w for w in sets[1].warnings)

    m2 = set_metrics(rec.rows, beats, sets[1], cfg)
    assert m2["labels_complete"] == "Y"
    assert m2["start_time"] == "09:11:00"  # 시작은 자기 부하 시작 (이어받은 기준선 시작이 아님)
    assert m2["baseline_hr"] == pytest.approx(70, abs=0.5)  # 세트 1 기준선
    assert m2["baseline_rmssd"] == pytest.approx(40, abs=3)
    assert m2["recovery_time_s"] == pytest.approx(43.7, abs=3)
    assert m2["wear_connected_ratio"] > 0.99
    assert m2["battery_start"] == 80


def test_chain_not_borrowed_after_long_gap(tmp_path):
    # 앞 휴식이 끝나고 15분 넘게 지나 기준선 없이 부하를 시작하면 이어받지 않고 라벨 불완전
    csv = make_csv(tmp_path / "gap.csv", starts=("09:00:00", "10:00:00"), no_baseline=(1,))
    cfg = load_config(write_config(tmp_path))
    sets, _ = find_sets(find_blocks(load_csv(csv).rows), cfg.labels, cfg.windows)
    assert len(sets) == 2
    assert sets[1].baseline_from is None and not sets[1].complete


def test_battery_start_ignores_value_from_before_data_gap(synth, tmp_path):
    # 세트 2 의 배터리 줄(80%)이 기준선 시작보다 0.1초 늦게 찍히면, 그 전 값은 7시간 전 세트 1 의 88%.
    # 사이에 데이터 공백이 있으므로 세트 안 첫 값(80)을 써야 함 (11-06 리허설: 오전 90% 가 들어감)
    cfg = load_config(write_config(tmp_path))
    rows = load_csv(synth).rows
    i = rows.index[(rows["t"] == pd.Timestamp("2026-11-10 16:00:00")) & rows["battery"].notna()][0]
    rows.loc[i, "t"] += pd.Timedelta(milliseconds=100)
    rows = rows.sort_values("t", kind="stable").reset_index(drop=True)
    beats = apply_filters(extract_beats(rows), **cfg.ibi)
    sets, _ = find_sets(find_blocks(rows), cfg.labels, cfg.windows)
    assert set_metrics(rows, beats, sets[1], cfg)["battery_start"] == 80


def test_load_peak_includes_first_seconds_of_rest(synth, tmp_path):
    # 멈춘 직후(휴식 +5~15초) HR 이 부하 중보다 높으면 그 값이 최고 HR
    cfg = load_config(write_config(tmp_path))
    rows = load_csv(synth).rows
    rest0 = pd.Timestamp("2026-11-10 09:05:30")  # 기준선 180 + 부하 150
    hit = rows["hr_device"].notna() & (rows["t"] >= rest0 + pd.Timedelta(seconds=5)) & (rows["t"] < rest0 + pd.Timedelta(seconds=15))
    rows.loc[hit, "hr_device"] = 145
    beats = apply_filters(extract_beats(rows), **cfg.ibi)
    sets, _ = find_sets(find_blocks(rows), cfg.labels, cfg.windows)
    m = set_metrics(rows, beats, sets[0], cfg)
    assert m["load_peak_hr"] == 145
    assert "09:05:35" <= m["load_peak_time"] < "09:05:45"


def test_blocks_split_when_label_turned_off():
    t0 = pd.Timestamp("2026-11-10 09:00:00")

    def rows_with_gap(gap_s):
        t = [t0 + pd.Timedelta(seconds=k) for k in range(10)]
        t += [t[-1] + pd.Timedelta(seconds=1 + k) for k in range(gap_s)]
        t += [t[-1] + pd.Timedelta(seconds=1 + k) for k in range(10)]
        lab = ["안정 앉음"] * 10 + [""] * gap_s + ["안정 앉음"] * 10
        return pd.DataFrame({"t": t, "label_block": lab, "memo": [""] * len(t)})

    assert len(find_blocks(rows_with_gap(120))) == 2   # 라벨을 2분 꺼 둠 → 다른 블록
    assert len(find_blocks(rows_with_gap(10))) == 1    # 10초 빈 줄 → 같은 블록


def test_end_to_end_writes_only_allowed_cells(synth, tmp_path):
    cfg_path = write_config(tmp_path)
    before = load_workbook(tmp_path / "board.xlsx")
    assert analyze.main([str(synth), "--config", str(cfg_path)]) == 0

    after = load_workbook(tmp_path / "board.xlsx")
    ws_b, ws_a = before["세트기록"], after["세트기록"]
    rows = {ws_a.cell(r, 1).value: r for r in range(5, 37)}
    allowed = {(rows[sid], col) for sid in ("P2_D1_1", "P2_D1_2") for col in COLUMNS}

    # 허용한 칸만 바뀌고, 나머지(수기·수식·다른 시트)는 그대로
    for name in before.sheetnames:
        for row in before[name].iter_rows():
            for c in row:
                if name == "세트기록" and (c.row, c.column_letter) in allowed:
                    continue
                assert after[name][c.coordinate].value == c.value, f"{name}!{c.coordinate} 바뀜"

    r = rows["P2_D1_1"]
    assert 0.99 < ws_a[f"J{r}"].value <= 1
    assert ws_a[f"L{r}"].value == pytest.approx(0.9, abs=0.02)
    assert ws_a[f"Q{r}"].value == pytest.approx(130, abs=0.5)
    assert isinstance(ws_a[f"U{r}"].value, int)
    assert ws_a[f"X{r}"].value == ws_b[f"X{r}"].value  # 수식 유지
    assert ws_a[f"E{r}"].value.date() == date(2026, 11, 10)
    assert ws_a[f"E{r}"].number_format == "yyyy-mm-dd"
    assert ws_a[f"F{r}"].value == time(9, 0, 0)
    assert ws_a[f"M{r}"].value == "Y"
    assert (ws_a[f"N{r}"].value, ws_a[f"O{r}"].value) == (90, 88)
    # 수기 칸(G~I, V, W)은 비어 있는 그대로
    assert all(ws_a[f"{c}{r}"].value is None for c in "GHIVW")

    rep = tmp_path / "reports"
    assert (rep / "2026-11-10" / "P2_D1_1.png").exists()
    assert (rep / "세트요약.csv").exists()
    assert list((rep / "backup").glob("*.xlsx"))


def test_unmapped_watch_is_not_written(tmp_path):
    csv = make_csv(tmp_path / "x.csv", device="Galaxy Watch8 (OTHER) (ffff0000)")
    cfg_path = write_config(tmp_path)
    assert analyze.main([str(csv), "--config", str(cfg_path), "--no-plots"]) == 0
    ws = load_workbook(tmp_path / "board.xlsx")["세트기록"]
    assert all(ws[f"{c}{r}"].value is None for r in range(5, 37) for c in COLUMNS)


def test_daily_set_after_main_days_gets_new_row_and_pilot_day_is_skipped(tmp_path):
    # 본 수집(D1~D3) 뒤 매일 한 세트(D4 …)는 양식에 행이 없으므로 맨 아래에 새 행을 만든다.
    # D0(11-09 시범)은 현황판에 쓰지 않는다.
    daily = make_csv(tmp_path / "d4.csv", day="2026-11-13", starts=("09:00:00",))
    pilot = make_csv(tmp_path / "d0.csv", day="2026-11-09", starts=("09:00:00",))
    cfg_path = write_config(tmp_path, days='  "2026-11-09": D0\n  "2026-11-13": D4\n')
    assert analyze.main([str(daily), str(pilot), "--config", str(cfg_path), "--no-plots"]) == 0
    ws = load_workbook(tmp_path / "board.xlsx")["세트기록"]
    assert ws.max_row == 37
    assert [ws.cell(37, c).value for c in range(1, 5)] == ["P2_D4_1", "P2", "D4", "매일"]
    assert ws["Q37"].value == pytest.approx(130, abs=0.5)
    assert ws["X37"].value == "=IF(OR(Q37=\"\",R37=\"\"),\"\",Q37-R37)"  # 수식이 37행으로 옮겨짐
    assert ws["X37"].fill.fgColor.rgb == ws["X36"].fill.fgColor.rgb
    d_rule = next(dv for dv in ws.data_validations.dataValidation if "D5" in str(dv.sqref))
    assert "D37" in str(d_rule.sqref) and "매일" in d_rule.formula1
    assert any("AF37" in str(cf.sqref) for cf in ws.conditional_formatting)
    assert all(ws[f"E{r}"].value is None for r in range(5, 37))  # D0 세트는 어디에도 안 씀


# ---------- 11-06 사전 테스트 CSV (data/ 는 git 제외라 없으면 건너뜀) ----------

@pytest.mark.skipif(not TEST_CSV.exists(), reason="data/test CSV 없음")
def test_real_test_csv_no_sets_and_reference_ratios(tmp_path):
    cfg = load_config(write_config(tmp_path))
    rec = load_csv(TEST_CSV)
    beats = apply_filters(extract_beats(rec.rows), **cfg.ibi)
    blocks = find_blocks(rec.rows)
    sets, _ = find_sets(blocks, cfg.labels, cfg.windows)
    assert sets == []

    seg = segment_summary(rec.rows, beats, blocks, cfg).set_index("start")
    # 참고값: 노트북 31%, 손 정지 91%, 키보드 65% (status=0 & 300~2000ms 기준)
    assert seg.loc["11:00:14", "ibi_ratio_status_range"] == pytest.approx(0.31, abs=0.03)
    assert seg.loc["11:14:32", "ibi_ratio_status_range"] == pytest.approx(0.91, abs=0.03)
    assert seg.loc["11:18:00", "ibi_ratio_status_range"] == pytest.approx(0.65, abs=0.03)
    # 11:02~11:14 연동 해제 공백이 안정 앉음 블록의 착용·연결 비율을 끌어내려야 함
    whole = seg[(seg["block"] == "안정 앉음") & (seg["part"] == "블록 전체")].iloc[0]
    assert whole["wear_connected_ratio"] < 0.4
    # 가속도: 정지 구간 중앙값 12~30, 키보드 구간 140 이상
    assert 12 <= seg.loc["11:14:32", "acc10s_std_median"] <= 30
    assert seg.loc["11:18:00", "acc10s_std_median"] >= 140

    assert analyze.main([str(TEST_CSV), "--config", str(tmp_path / "config.yaml"), "--no-plots"]) == 0


# ---------- 11-06 수집 리허설 CSV (연속 3세트, 2세트 메모 '계단중량') ----------

@pytest.mark.skipif(not PILOT_CSV.exists(), reason="data/pilot CSV 없음")
def test_pilot_csv_three_chained_sets(tmp_path):
    cfg = load_config(write_config(tmp_path))
    rec = load_csv(PILOT_CSV)
    sets, _ = find_sets(find_blocks(rec.rows), cfg.labels, cfg.windows)
    assert [s.load_win[0].strftime("%H:%M:%S") for s in sets] == ["20:11:59", "20:20:03", "20:27:57"]
    assert [s.baseline_from for s in sets] == [None, 1, 1]
    assert all(s.complete for s in sets)


@pytest.mark.skipif(not PILOT_CSV.exists(), reason="data/pilot CSV 없음")
def test_pilot_csv_block_battery_and_peak(tmp_path):
    cfg = load_config(write_config(tmp_path))
    rows = load_csv(PILOT_CSV).rows
    blocks = find_blocks(rows)
    beats = apply_filters(extract_beats(rows), **cfg.ibi)
    sets, _ = find_sets(blocks, cfg.labels, cfg.windows)
    # 오전 '안정 앉음'과 저녁 '안정 앉음'이 다른 블록
    assert sets[0].baseline.start.strftime("%H:%M:%S") == "20:08:59"
    m1 = set_metrics(rows, beats, sets[0], cfg)
    assert m1["battery_start"] == 47
    m3 = set_metrics(rows, beats, sets[2], cfg)
    assert m3["load_peak_hr"] >= 155  # 휴식 직후 최고점 포함
    # 1세트는 기타를 누르고 약 10초 뒤 출발 → 움직인 시간이 블록보다 짧음
    assert m1["load_block_s"] - m1["load_move_s"] >= 5


# ---------- 재수집 대비: 세트 제외·ID 지정, 참가자별 일차 ----------

def _summary(tmp_path):
    return pd.read_csv(tmp_path / "reports" / "세트요약.csv", encoding="utf-8-sig", dtype=str)


def test_excluded_set_is_skipped_and_numbering_continues(tmp_path):
    # 09:00 세트를 망쳐 09:30 에 다시 함 → 09:30 이 D1_1, 16:00 이 D1_2
    csv = make_csv(tmp_path / "redo.csv", starts=("09:00:00", "09:30:00", "16:00:00"))
    cfg_path = write_config(tmp_path, 'set_overrides:\n  - "P2 2026-11-10 09:05 제외"\n')
    assert analyze.main([str(csv), "--config", str(cfg_path), "--no-plots"]) == 0
    df = _summary(tmp_path).set_index("set_id")
    assert df.index.tolist() == ["P2_D1_1", "P2_D1_2"]
    assert df.loc["P2_D1_1", "start_time"] == "09:30:00"
    ws = load_workbook(tmp_path / "board.xlsx")["세트기록"]
    rows = {ws.cell(r, 1).value: r for r in range(5, 37)}
    assert ws[f"F{rows['P2_D1_1']}"].value == time(9, 30, 0)


def test_fixed_id_for_next_day_redo(tmp_path):
    # 11-10 오전 D1_1 을 망치고(제외) 오후 세트는 D1_2 그대로, 11-11 오전에 D1_1 을 다시 한 뒤 D2 두 세트
    d1 = make_csv(tmp_path / "d1.csv", day="2026-11-10", starts=("09:00:00", "16:00:00"))
    d2 = make_csv(tmp_path / "d2.csv", day="2026-11-11", starts=("09:00:00", "10:00:00", "16:00:00"))
    cfg_path = write_config(
        tmp_path,
        'set_overrides:\n'
        '  - "P2 2026-11-10 09:00 제외"\n'
        '  - "P2 2026-11-10 16:00 P2_D1_2"\n'
        '  - "P2 2026-11-11 09:00 P2_D1_1"\n',
        days='  "2026-11-10": D1\n  "2026-11-11": D2\n')
    assert analyze.main([str(d1), str(d2), "--config", str(cfg_path), "--no-plots"]) == 0
    df = _summary(tmp_path).set_index("set_id")
    assert df.index.tolist() == ["P2_D1_1", "P2_D1_2", "P2_D2_1", "P2_D2_2"]
    assert (df.loc["P2_D1_1", "date"], df.loc["P2_D1_1", "start_time"]) == ("2026-11-11", "09:00:00")
    assert (df.loc["P2_D1_1", "day"], df.loc["P2_D1_1", "set_no"]) == ("D1", "1")
    assert (df.loc["P2_D2_1", "start_time"], df.loc["P2_D2_2", "start_time"]) == ("10:00:00", "16:00:00")


def test_day_override_per_participant(tmp_path):
    # 공통으로 11-11 은 D2 지만 P2 는 하루 밀려 11-11 이 D1
    csv = make_csv(tmp_path / "late.csv", day="2026-11-11")
    cfg_path = write_config(tmp_path, 'day_overrides:\n  P2: {"2026-11-11": D1}\n',
                            days='  "2026-11-10": D1\n  "2026-11-11": D2\n')
    assert analyze.main([str(csv), "--config", str(cfg_path), "--no-plots"]) == 0
    assert _summary(tmp_path)["set_id"].tolist() == ["P2_D1_1", "P2_D1_2"]


def test_unmatched_override_warns(tmp_path, capsys):
    csv = make_csv(tmp_path / "x.csv")
    cfg_path = write_config(tmp_path, 'set_overrides:\n  - "P2 2026-11-10 12:00 제외"\n')
    assert analyze.main([str(csv), "--config", str(cfg_path), "--no-plots", "--no-excel"]) == 0
    assert "걸리는 세트가 없음" in capsys.readouterr().out
    assert _summary(tmp_path)["set_id"].tolist() == ["P2_D1_1", "P2_D1_2"]


@pytest.mark.parametrize("line", ["P2 2026-11-10 제외", "P2 2026-11-10 09:00 P3_D1_1", "P9 2026-11-10 09:00 제외"])
def test_bad_override_line_is_rejected(tmp_path, line):
    with pytest.raises(ValueError):
        load_config(write_config(tmp_path, f'set_overrides:\n  - "{line}"\n'))


def test_standing_arm_label_without_memo_is_load(tmp_path):
    # 11-09부터 부하 블록 = '선 채 팔 작업', 메모 없음 → 경고 없이 세트 2개
    csv = make_csv(tmp_path / "s.csv", load_label="선 채 팔 작업", memos={0: "", 1: ""})
    cfg = load_config(write_config(tmp_path))
    sets, notes = find_sets(find_blocks(load_csv(csv).rows), cfg.labels, cfg.windows)
    assert len(sets) == 2 and all(s.complete for s in sets)
    assert not any("메모" in w for s in sets for w in s.warnings)


def test_main_config_accepts_both_load_labels():
    cfg = load_config(ROOT / "config.yaml")
    assert set(cfg.labels["load"]) == {"선 채 팔 작업", "기타"} and not cfg.labels["load_memo"]


def test_stray_load_block_without_neighbors_is_not_a_set():
    # 메모 확인을 끈 상태에서 앞뒤에 기준선·휴식 없이 잠깐 누른 '선 채 팔 작업'은 세트가 아님
    t0 = pd.Timestamp("2026-11-10 09:00:00")
    t = [t0 + pd.Timedelta(seconds=k) for k in range(30)]
    lab = ["걷기"] * 10 + ["선 채 팔 작업"] * 10 + ["걷기"] * 10
    rows = pd.DataFrame({"t": t, "label_block": lab, "memo": [""] * 30})
    cfg_labels = {"baseline": "안정 앉음", "load": ["선 채 팔 작업", "기타"], "rest": "휴식", "load_memo": ""}
    sets, notes = find_sets(find_blocks(rows), cfg_labels, {"baseline_s": 180, "recovery_s": 300})
    assert sets == [] and any("세트 아님" in n for n in notes)


def test_label_fix_restores_missed_load_block(tmp_path):
    # 안정 앉음을 켜 둔 채 계단을 탐(부하 블록이 안정 앉음으로 찍힘) → label_fixes 로 부하 구간을 되돌리면 정상 세트
    csv = make_csv(tmp_path / "missed.csv", starts=("09:00:00",))
    text = csv.read_text(encoding="utf-8-sig").replace(",기타,", ",안정 앉음,")
    csv.write_text(text, encoding="utf-8-sig")
    cfg_path = write_config(tmp_path, 'label_fixes:\n  - "P2 2026-11-10 09:03:00 09:05:30 선 채 팔 작업"\n')
    assert analyze.main([str(csv), "--config", str(cfg_path), "--no-plots", "--no-excel"]) == 0
    df = _summary(tmp_path).set_index("set_id")
    assert df.index.tolist() == ["P2_D1_1"]
    assert df.loc["P2_D1_1", "labels_complete"] == "Y"
    assert float(df.loc["P2_D1_1", "baseline_hr"]) == pytest.approx(70, abs=0.5)
    assert float(df.loc["P2_D1_1", "load_peak_hr"]) == pytest.approx(130, abs=0.5)
    assert "라벨 보정" in df.loc["P2_D1_1", "notes"]


def test_label_fix_applies_to_its_own_participant_only(tmp_path):
    # 참가자가 여럿일 때 보정이 다른 참가자 데이터에 붙지 않아야 함 (11-09: 직전 묶음 참가자 보정이 적용되던 문제)
    (tmp_path / "a").mkdir()
    (tmp_path / "b").mkdir()
    ok = make_csv(tmp_path / "a" / "ok.csv", starts=("09:00:00",), device="Galaxy Watch8 (TEST) (aaaa1111)")
    missed = make_csv(tmp_path / "b" / "missed.csv", starts=("09:00:00",))
    missed.write_text(missed.read_text(encoding="utf-8-sig").replace(",기타,", ",안정 앉음,"), encoding="utf-8-sig")
    cfg_path = write_config(tmp_path, 'label_fixes:\n  - "P2 2026-11-10 09:03:00 09:05:30 선 채 팔 작업"\n')
    cfg_path.write_text(cfg_path.read_text(encoding="utf-8").replace(
        'participants:\n  P2: ["abcd1234"]\n', 'participants:\n  P1: ["aaaa1111"]\n  P2: ["abcd1234"]\n'), encoding="utf-8")
    assert analyze.main([str(ok), str(missed), "--config", str(cfg_path), "--no-plots", "--no-excel"]) == 0
    df = _summary(tmp_path).set_index("set_id")
    assert sorted(df.index) == ["P1_D1_1", "P2_D1_1"]
    assert (df["labels_complete"] == "Y").all()
    assert "라벨 보정" in df.loc["P2_D1_1", "notes"]
    assert "라벨 보정" not in str(df.loc["P1_D1_1", "notes"])


def test_recovery_time_counts_from_after_late_peak(synth, tmp_path):
    # 내려오는 동안 워치 HR 이 낮게(95) 잠겨 있다가 멈추고 8초 뒤에 실제 값으로 뛰어오르는 경우 (11-09 P2·P3).
    # 휴식 시작 순간 95 가 목표 이하라도 0초가 아니라, 최고점 뒤에 목표 이하가 된 시점이어야 한다.
    cfg = load_config(write_config(tmp_path))
    rows = load_csv(synth).rows.copy()
    hr = rows["hr_device"].notna()
    t = rows["t"]
    locked = hr & (((t >= pd.Timestamp("2026-11-10 09:04:00")) & (t < pd.Timestamp("2026-11-10 09:05:30"))) |
                   ((t >= pd.Timestamp("2026-11-10 09:05:30")) & (t < pd.Timestamp("2026-11-10 09:05:38"))))
    rows.loc[locked, "hr_device"] = 95
    beats = apply_filters(extract_beats(rows), **cfg.ibi)
    sets, _ = find_sets(find_blocks(rows), cfg.labels, cfg.windows)
    m = set_metrics(rows, beats, sets[0], cfg)
    # 최고 = 휴식 9초 무렵 121 (5개 이동 중앙값), 목표 = 121 − (121 − 70)/2 = 95.5 → 72 + 58·e^(−t/60) ≤ 95.5 → t ≈ 54초
    assert m["load_peak_hr"] == pytest.approx(121, abs=1.5)
    assert m["recovery_time_s"] == pytest.approx(54, abs=4)

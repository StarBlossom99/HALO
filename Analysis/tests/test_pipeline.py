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


def test_chunk_beats_are_placed_forward_from_row_time():
    # 삼성 SDK 는 묶음을 첫 데이터 포인트에 담는다 → 줄 시각부터 앞으로: 08 + 0.8 = 08.8, + 1.0 = 09.8 (11-19 고침)
    b = extract_beats(pd.DataFrame({"t": [pd.Timestamp("2026-11-10 09:00:08")], "label_block": ["휴식"],
                                    "ibi_list": ["800;1000"], "ibi_status_list": ["0;0"]}))
    assert b["t"].tolist() == [pd.Timestamp("2026-11-10 09:00:08.800"), pd.Timestamp("2026-11-10 09:00:09.800")]
    assert (b["chunk_t"] == pd.Timestamp("2026-11-10 09:00:08")).all()


def test_chunk_gap_uses_previous_chunk_end():
    # 묶음 1: 00초 시작 8초 → 08초 끝. 묶음 2가 08초에 시작하면 이어지고(같은 구간), 15초에 시작하면 7초 빔 → 새 구간
    def seg(second_start):
        rows = pd.DataFrame({"t": [pd.Timestamp("2026-11-10 09:00:00"), pd.Timestamp("2026-11-10 09:00:00")
                                   + pd.Timedelta(seconds=second_start)],
                             "label_block": ["휴식", "휴식"], "ibi_list": ["4000;4000", "800"],
                             "ibi_status_list": ["0;0", "0"]})
        return apply_filters(extract_beats(rows), 300, 5000, 0.9, 5)["seg"].tolist()
    assert seg(8) == [1, 1, 1]
    assert seg(15) == [1, 1, 2]


def test_missing_ibi_value_keeps_later_beat_times():
    # '800;x;800;800': 값 없는 자리를 0 으로 세면 3·4번째 박동이 0.8초 앞당겨진다 → 묶음 중앙값(800)으로 시각만 채움
    # (PR #121 추가 리뷰 1번). 값은 NaN 그대로라 무효
    b = extract_beats(pd.DataFrame({"t": [pd.Timestamp("2026-11-10 09:00:00")], "label_block": ["휴식"],
                                    "ibi_list": ["800;x;800;800"], "ibi_status_list": ["0;0;0;0"]}))
    t0 = pd.Timestamp("2026-11-10 09:00:00")
    assert b["t"].tolist() == [t0 + pd.Timedelta(milliseconds=ms) for ms in (800, 1600, 2400, 3200)]
    assert b["chunk_span_ms"].iat[0] == 3200 and np.isnan(b["ibi"].iat[1])
    assert not apply_filters(b, 300, 2000, 0.2, 5)["ok_range"].iat[1]


def test_block_beats_include_spill_from_previous_chunk_but_not_label_off_time():
    # 블록 A 마지막 줄(09:00:00)의 묶음 8초가 블록 B(09:00:04~) 시간대로 넘어감 → 넘어간 박동은 B 에 들어가고 A 에서는 빠짐.
    # B 창 안에서 시작한 라벨 빈칸 묶음(라벨을 끈 시간)은 B 에 안 들어감. A·B 를 넘는 RMSSD 쌍은 없음 (PR #121 추가 리뷰 2·3번)
    from resilience.metrics import beats_in
    t = pd.Timestamp("2026-11-10 09:00:00")
    rows = pd.DataFrame({"t": [t, t + pd.Timedelta(seconds=8), t + pd.Timedelta(seconds=16)],
                         "label_block": ["안정 앉음", "휴식", ""],
                         "ibi_list": [";".join(["1000"] * 8), ";".join(["1010", "990"] * 4), "1000;1000"],
                         "ibi_status_list": [";".join(["0"] * 8), ";".join(["0"] * 8), "0;0"]})
    beats = apply_filters(extract_beats(rows), 300, 2000, 0.2, 5)
    a_end = t + pd.Timedelta(seconds=4)   # B 버튼 시각 = A 창 끝
    in_a = beats_in(beats, t, a_end, "안정 앉음")
    in_b = beats_in(beats, a_end, t + pd.Timedelta(seconds=30), "휴식")
    assert len(in_a) == 3                      # 09:00:01~03 (04초 이후 박동은 시각으로 빠짐)
    assert len(in_b) == 5 + 8                  # A 묶음에서 넘어온 04~08초 5개 + B 묶음 8개, 라벨 빈칸 묶음 2개는 뺌
    assert (in_b["label"] == "").sum() == 0
    _, pairs = rmssd(in_b, min_pairs=1)
    assert pairs == 4 + 7                      # A 조각 안 4쌍 + B 묶음 안 7쌍, A↔B 경계 쌍은 없음 (seg 가 끊음)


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


REST0 = pd.Timestamp("2026-11-10 09:05:30")  # 합성 세트 1: 기준선 180 + 부하 150 → 휴식 버튼


def _late_button_rows(path, late_s=20):
    """걷기는 REST0 에 멈췄는데 휴식 버튼을 late_s 초 늦게 누른 것처럼 라벨만 바꾼다 (가속도는 이미 정지)."""
    rows = load_csv(path).rows
    hit = (rows["t"] >= REST0) & (rows["t"] < REST0 + pd.Timedelta(seconds=late_s)) & (rows["label_block"] == "휴식")
    rows.loc[hit, "label_block"] = "기타"
    return rows


def _metrics(rows, cfg):
    from resilience.metrics import anchor_recovery
    beats = apply_filters(extract_beats(rows), **cfg.ibi)
    sets, _ = find_sets(find_blocks(rows), cfg.labels, cfg.windows)
    s = anchor_recovery(rows, sets[0], cfg)
    return s, set_metrics(rows, beats, s, cfg)


def test_recovery_starts_when_walking_stops_not_at_late_button(synth, tmp_path):
    # C안: 버튼이 20초 늦어도 회복 1분 HR 은 걷기가 멈춘 뒤 60초 값 (버튼 기준이면 80초 값 ≈ 87.3)
    cfg = load_config(write_config(tmp_path))
    s, m = _metrics(_late_button_rows(synth), cfg)
    assert abs((s.recovery_win[0] - REST0).total_seconds()) < 1
    assert m["rest_anchor_offset_s"] == pytest.approx(-20, abs=1)
    assert m["recovery_1min_hr"] == pytest.approx(93.3, abs=1.5)
    assert m["recovery_time_s"] == pytest.approx(43.7, abs=3)


def _jolt(rows, start_s, dur_s):
    """REST0+start_s 부터 dur_s 초 동안 가속도를 크게 흔든다 (앉은 채 자세 고치기 / 다시 걷기 흉내)."""
    a, b = REST0 + pd.Timedelta(seconds=start_s), REST0 + pd.Timedelta(seconds=start_s + dur_s)
    hit = rows["acc_x"].notna() & (rows["t"] >= a) & (rows["t"] < b)
    idx = rows.index[hit]
    rows.loc[idx, "acc_x"] = np.where(np.arange(len(idx)) % 2 == 0, 3000.0, 10.0)  # 크기가 출렁여야 SD 가 큼
    return rows


def test_single_2s_jolt_after_sitting_is_not_walking(synth, tmp_path):
    # 11-11 P1_D2_1: 버튼(=멈춤) 18초 뒤 2초 한 칸만 튐 → 회복 시작은 그대로 멈춘 시각
    cfg = load_config(write_config(tmp_path))
    rows = _jolt(load_csv(synth).rows, 18, 2)
    s, _ = _metrics(rows, cfg)
    assert abs((s.recovery_win[0] - REST0).total_seconds()) < 1


def test_walking_again_after_button_moves_recovery_start(synth, tmp_path):
    # 버튼 뒤 10초 동안 계속 걸으면(2초 칸 여러 개) 그 끝이 회복 시작
    cfg = load_config(write_config(tmp_path))
    rows = _jolt(load_csv(synth).rows, 10, 10)
    s, _ = _metrics(rows, cfg)
    assert (s.recovery_win[0] - REST0).total_seconds() == pytest.approx(20, abs=2)


def test_still_hand_work_inside_load_is_not_recovery_start(synth, tmp_path):
    # 11-21 과부하 날 P2·P3: 긴 작업 중 1분 넘게 가만히 선 손 작업이 walk_still_s(60초)를 채워 회복 시작이 작업 블록
    # 안에 잡힘. 부하(150초) 중 버튼 130~50초 전 80초를 가만히 둠 → 버튼 − anchor_before_s(120초)부터 찾아 멈춘 시각 = 버튼
    rows = load_csv(synth).rows
    hit = rows["acc_x"].notna() & (rows["t"] >= REST0 - pd.Timedelta(seconds=130)) & (rows["t"] < REST0 - pd.Timedelta(seconds=50))
    rows.loc[hit, ["acc_x", "acc_y", "acc_z"]] = [10.0, 20.0, 4000.0]
    s, _ = _metrics(rows, load_config(write_config(tmp_path)))
    assert abs((s.recovery_win[0] - REST0).total_seconds()) < 1
    s, _ = _metrics(rows, load_config(write_config(tmp_path, "windows:\n  anchor_before_s: null\n")))  # 예전: 부하 시작부터
    assert (REST0 - s.recovery_win[0]).total_seconds() == pytest.approx(130, abs=2)


def test_button_pressed_more_than_window_late_still_finds_stop(synth, tmp_path):
    # PR #134 리뷰 1번: 걷기가 REST0 에 멈췄는데 버튼을 150초 늦게 누름 → 버튼 − 120초 창에는 걷기가 없음.
    # 부하 시작부터 한 번 더 찾아 멈춘 시각(REST0)을 쓴다 (버튼 기준이면 150초 늦게 잡힘)
    s, m = _metrics(_late_button_rows(synth, late_s=150), load_config(write_config(tmp_path)))
    assert abs((s.recovery_win[0] - REST0).total_seconds()) < 1
    assert m["rest_anchor_offset_s"] == pytest.approx(-150, abs=1)


def _still(rows, a_s, z_s):
    """REST0 기준 a_s ~ z_s 초 구간의 가속도를 가만히(일정한 값) 둔다."""
    hit = rows["acc_x"].notna() & (rows["t"] >= REST0 + pd.Timedelta(seconds=a_s)) & (rows["t"] < REST0 + pd.Timedelta(seconds=z_s))
    rows.loc[hit, ["acc_x", "acc_y", "acc_z"]] = [10.0, 20.0, 4000.0]
    return rows


def test_late_button_refind_skips_still_hand_work_inside_load(synth, tmp_path):
    # PR #135 리뷰 1번: 부하 중 80초 가만히 선 손 작업(REST0 −130 ~ −50초) + 버튼 150초 늦음. 다시 찾을 때 walk_still_s 규칙을
    # 쓰면 손 작업 정지(REST0 − 130초)가 회복 시작이 됐다. 부하 블록 마지막 걷기의 끝(REST0)이어야 한다
    rows = _still(_late_button_rows(synth, late_s=150), -130, -50)
    s, m = _metrics(rows, load_config(write_config(tmp_path)))
    assert abs((s.recovery_win[0] - REST0).total_seconds()) < 1
    assert m["rest_anchor_offset_s"] == pytest.approx(-150, abs=1)
    assert any("다시 찾음" in w for w in s.warnings)   # 리뷰 3번: 다시 찾았으면 경고


def test_no_acc_around_button_does_not_refind(synth, tmp_path):
    # PR #135 리뷰 3번: 버튼 앞뒤 창(버튼 − 120초 ~ + 60초)에 가속도가 없으면 걷기가 없었는지 알 수 없다 → 다시 찾지 않고 버튼 기준
    rows = _late_button_rows(synth, late_s=150)
    btn = REST0 + pd.Timedelta(seconds=150)
    gap = (rows["t"] >= btn - pd.Timedelta(seconds=125)) & (rows["t"] < btn + pd.Timedelta(seconds=65))
    rows.loc[gap, ["acc_x", "acc_y", "acc_z"]] = np.nan
    s, _ = _metrics(rows, load_config(write_config(tmp_path)))
    assert abs((s.recovery_win[0] - btn).total_seconds()) < 1
    assert any("가속도 없음" in w for w in s.warnings)


def test_set_and_rest_summary_search_windows_match():
    # PR #134 리뷰: 세트 분석(anchor_before_s·anchor_after_s)과 휴식 요약 라벨 휴식(window_before_s·label_search_after_s)의
    # 회복 시작 탐색 범위가 갈리면 같은 휴식의 회복 시작이 달라진다 (11-21 문제의 반대). 기본값과 config.yaml 둘 다 본다
    import yaml
    from anomaly.recovery import RecoverySettings
    from resilience.config import DEFAULTS
    st = RecoverySettings()
    for win in (DEFAULTS["windows"], yaml.safe_load((ROOT / "config.yaml").read_text(encoding="utf-8"))["windows"]):
        assert win["anchor_before_s"] == st.window_before_s
        assert win["anchor_after_s"] == st.label_search_after_s


def test_button_mode_keeps_old_recovery_start(synth, tmp_path):
    cfg = load_config(write_config(tmp_path, "windows:\n  rest_anchor: button\n"))
    s, m = _metrics(_late_button_rows(synth), cfg)
    assert s.recovery_win[0] >= REST0 + pd.Timedelta(seconds=19)
    assert m["recovery_1min_hr"] == pytest.approx(72 + 58 * np.exp(-80 / 60), abs=1.5)


def test_peak_at_top_of_stairs_is_not_used(synth, tmp_path):
    # 계단 꼭대기(부하 30~90초)에서 165 → 내려오며 130. 출발 심박은 멈출 때 값 130 (C안). 예전 정의는 165
    cfg = load_config(write_config(tmp_path))
    rows = load_csv(synth).rows
    top = REST0 - pd.Timedelta(seconds=150)
    hit = rows["hr_device"].notna() & (rows["t"] >= top + pd.Timedelta(seconds=30)) & (rows["t"] < top + pd.Timedelta(seconds=90))
    rows.loc[hit, "hr_device"] = 165
    _, m = _metrics(rows, cfg)
    assert m["load_peak_hr"] == pytest.approx(130, abs=0.5)
    assert m["recovery_target_hr"] == pytest.approx(100, abs=0.5)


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


def _res(sid, after=False, base_from=""):
    pid, day, _ = sid.split("_")
    return {"set_id": sid, "participant": pid, "day": day, "date": "2026-11-20", "start_time": "15:30:00",
            "load_peak_hr": 150, "recovery_1min_hr": 120, "baseline_rmssd": 40, "recovery_rmssd": 30,
            "after_work": after, "baseline_from": base_from}


def test_after_work_row_compares_with_same_day_standard_part(tmp_path):
    # 11-20 긴 작업 세트: _2 = 15:30 표준 부분, _3 = 작업 20분 + 오르기 뒤('작업 뒤', 기준선은 _2 것)
    from resilience.excel import write_sets
    board = tmp_path / "board.xlsx"
    shutil.copy(TEMPLATE, board)
    res = [_res("P1_D6_1"), _res("P1_D6_2"), _res("P1_D6_3", True, "P1_D6_2")]
    assert write_sets(board, res, "세트기록", 4, 5, tmp_path / "bk") == ["P1_D6_1", "P1_D6_2", "P1_D6_3"]
    ws = load_workbook(board)["세트기록"]
    assert [ws.cell(r, 4).value for r in (37, 38, 39)] == ["매일", "매일", "작업 뒤"]
    assert ws["Z39"].value == '=IF(X38="","",X38)' and ws["AA39"].value == '=IF(Y38="","",Y38)'
    assert ws["AF39"].value is None
    assert ws["AB39"].value == '=IF(OR(X39="",Z39="",Z39=0),"",X39/Z39-1)'  # 변화율·유효·조치 수식은 그대로
    assert ws["AE39"].value.startswith("=IF(E39") and ws["AG39"].value.startswith("=IF(E39")
    assert ws["Z38"].value.startswith("=IFERROR(INDEX($X$5:$X$36,MATCH(B38")  # 표준 행은 D1_1 대비 그대로
    d_rule = next(dv for dv in ws.data_validations.dataValidation if "D5" in str(dv.sqref))
    assert "작업 뒤" in d_rule.formula1

    # 다음 날 행은 '작업 뒤' 행이 아니라 표준 행 수식을 본뜬다
    write_sets(board, [_res("P1_D7_1")], "세트기록", 4, 5, tmp_path / "bk")
    ws = load_workbook(board)["세트기록"]
    assert ws.cell(40, 4).value == "매일"
    assert ws["Z40"].value.startswith("=IFERROR(INDEX($X$5:$X$36,MATCH(B40")
    assert ws["AF40"].value.startswith("=IF(AE40")

    # 다시 돌려 '작업 뒤'가 아니게 되면 원래 수식으로 돌아감, 표준 부분이 없으면 Z·AA 빈칸
    write_sets(board, [_res("P1_D6_3"), _res("P1_D7_2", True, "")], "세트기록", 4, 5, tmp_path / "bk")
    ws = load_workbook(board)["세트기록"]
    assert ws.cell(39, 4).value == "매일" and ws["AF39"].value.startswith("=IF(AE39")
    assert ws["Z39"].value.startswith("=IFERROR(INDEX($X$5:$X$36,MATCH(B39")
    assert ws.cell(41, 4).value == "작업 뒤" and ws["Z41"].value is None and ws["AF41"].value is None


def test_analyze_marks_long_load_set_as_after_work(tmp_path):
    # 연속 세트(기준선 이어받음)의 부하가 after_work_load_s 이상이면 현황판 '작업 뒤' + 표준 부분 대비.
    # 합성 CSV 는 두 세트 부하가 모두 150초라, 기준 100초(둘 다 '작업 뒤')와 200초(둘 다 아님)를 각각 본다
    csv = make_csv(tmp_path / "d6.csv", day="2026-11-20", starts=("15:30:00", "15:42:00"), no_baseline=(1,))
    cfg_path = write_config(tmp_path, days='  "2026-11-20": D6\n', extra="windows:\n  after_work_load_s: 100\n")
    assert analyze.main([str(csv), "--config", str(cfg_path), "--no-plots"]) == 0
    ws = load_workbook(tmp_path / "board.xlsx")["세트기록"]
    assert [ws.cell(r, 1).value for r in (37, 38)] == ["P2_D6_1", "P2_D6_2"]
    assert ws.cell(38, 4).value == "작업 뒤" and ws["Z38"].value == '=IF(X37="","",X37)'  # 이어받은 기준선의 세트
    assert ws.cell(37, 4).value == "작업 뒤" and ws["Z37"].value is None  # 자기 기준선 → 비교할 표준 부분 없음

    cfg_path = write_config(tmp_path, days='  "2026-11-20": D6\n', extra="windows:\n  after_work_load_s: 200\n")
    assert analyze.main([str(csv), "--config", str(cfg_path), "--no-plots"]) == 0
    ws = load_workbook(tmp_path / "board.xlsx")["세트기록"]
    assert [ws.cell(r, 4).value for r in (37, 38)] == ["매일", "매일"]


def test_long_work_set_split_load_is_merged_into_one_after_work_set(tmp_path, capsys):
    # 15:30 긴 작업 세트(표준 부분 → 22분 부하), 작업 중 라벨이 90초 끊김 → 세트 2개, 둘째가 '작업 뒤' (PR #123 리뷰 3번)
    csv = make_csv(tmp_path / "d6.csv", day="2026-11-20", starts=("15:30:00", "15:42:00"), no_baseline=(1,),
                   load_s={1: 1320}, label_gap={1: 90})
    cfg_path = write_config(tmp_path, days='  "2026-11-20": D6\n')
    assert analyze.main([str(csv), "--config", str(cfg_path), "--no-plots"]) == 0
    assert "이어 붙임" in capsys.readouterr().out
    ws = load_workbook(tmp_path / "board.xlsx")["세트기록"]
    assert ws.max_row == 38 and [ws.cell(r, 1).value for r in (37, 38)] == ["P2_D6_1", "P2_D6_2"]
    assert [ws.cell(r, 4).value for r in (37, 38)] == ["매일", "작업 뒤"]
    assert ws["Z38"].value == '=IF(X37="","",X37)' and ws["AF38"].value is None
    assert ws["P38"].value == ws["P37"].value   # 기준선은 표준 부분 것을 이어받음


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


def _wipe_labels_before(src: Path, dst: Path, until: str) -> Path:
    """다시 내보낸 파일 흉내: until 이전 줄의 라벨(label_block·label_posture·memo)만 비움 (11-10 '이전 데이터 지우기')."""
    import csv as _csv
    lines = src.read_text(encoding="utf-8-sig").splitlines()
    head, body = lines[:2], list(_csv.reader(lines[2:]))
    cols = next(_csv.reader([lines[1]]))
    t_i = cols.index("time[KST]")
    lab = [cols.index(c) for c in cols if c.split("[")[0] in ("label_block", "label_posture", "memo")]
    for r in body:
        if r[t_i][11:19] < until:
            for i in lab:
                r[i] = ""
    with dst.open("w", encoding="utf-8-sig", newline="") as f:
        f.write("\n".join(head) + "\n")
        _csv.writer(f, lineterminator="\n").writerows(body)
    return dst


def test_merge_reexport_with_wiped_labels_keeps_one_labeled_copy(tmp_path):
    # 오전 파일(09:00 세트) + 하루 전체를 다시 내보낸 파일(09:00·16:00, 오전 라벨만 지워짐)
    full = make_csv(tmp_path / "full_src.csv", starts=("09:00:00", "16:00:00"))
    morning = make_csv(tmp_path / "am.csv", starts=("09:00:00",))
    reexport = _wipe_labels_before(full, tmp_path / "pm.csv", "12:00:00")
    full.unlink()
    am, pm = load_csv(morning), load_csv(reexport)
    from resilience.loader import merge_recordings
    merged = merge_recordings([am, pm])
    assert len(merged.rows) == len(pm.rows)                       # 오전 줄이 두 번 들어가지 않음
    am_end = am.rows["t"].max()
    assert (merged.rows.loc[merged.rows["t"] <= am_end, "label_block"] == am.rows["label_block"].values).all()

    cfg_path = write_config(tmp_path)
    assert analyze.main([str(morning), str(reexport), "--config", str(cfg_path), "--no-plots", "--no-excel"]) == 0
    df = _summary(tmp_path).set_index("set_id")
    assert df.index.tolist() == ["P2_D1_1", "P2_D1_2"]
    single = set_metrics(am.rows, apply_filters(extract_beats(am.rows), **load_config(cfg_path).ibi),
                         find_sets(find_blocks(am.rows), load_config(cfg_path).labels, load_config(cfg_path).windows)[0][0],
                         load_config(cfg_path))
    assert float(df.loc["P2_D1_1", "recovery_rmssd"]) == pytest.approx(single["recovery_rmssd"], abs=0.01)
    assert float(df.loc["P2_D1_1", "baseline_rmssd"]) == pytest.approx(single["baseline_rmssd"], abs=0.01)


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


# ---------- 메모로 세트 고르기 (11-10: P1 아침 실내 자전거) ----------

def _memo_cfg(tmp_path, extra=""):
    return load_config(write_config(tmp_path, "labels:\n  load: [선 채 팔 작업, 기타]\n  load_memo: \"\"\n" + extra))


def test_skip_memos_drops_bike_set_and_keeps_numbering(tmp_path):
    # 아침 자전거(메모 '실내자전거')와 계단 세트가 한 CSV 에 있을 때 계단 세트가 1번이어야 함
    csv = make_csv(tmp_path / "s.csv", memos={0: "실내자전거", 1: ""})
    cfg = _memo_cfg(tmp_path, "  skip_memos: [자전거]\n")
    sets, notes = find_sets(find_blocks(load_csv(csv).rows), cfg.labels, cfg.windows)
    assert [s.number for s in sets] == [1] and sets[0].load.start.hour == 16
    assert any("이 분석에서 뺌" in n for n in notes)
    assert not any("속하지 않음" in n for n in notes)  # 뺀 세트의 기준선·휴식 블록은 남은 블록으로 안 봄


def test_only_memos_keeps_bike_set_only(tmp_path):
    csv = make_csv(tmp_path / "s.csv", memos={0: "실내 자전거", 1: ""})  # 띄어쓰기가 달라도 같은 말로 봄
    cfg = _memo_cfg(tmp_path, "  only_memos: [자전거]\n")
    sets, _ = find_sets(find_blocks(load_csv(csv).rows), cfg.labels, cfg.windows)
    assert [s.number for s in sets] == [1] and sets[0].load.start.hour == 9 and sets[0].complete


def test_skip_memo_written_in_baseline_block_also_counts():
    # '기타'를 누르기 직전에 메모를 적으면 메모가 안정 앉음 블록 첫 줄에 찍힘
    t0 = pd.Timestamp("2026-11-10 07:00:00")
    t = [t0 + pd.Timedelta(seconds=k) for k in range(30)]
    lab = ["안정 앉음"] * 10 + ["기타"] * 10 + ["휴식"] * 10
    memo = [""] * 30
    memo[9] = "실내자전거"
    rows = pd.DataFrame({"t": t, "label_block": lab, "memo": memo})
    labels = {"baseline": "안정 앉음", "load": ["선 채 팔 작업", "기타"], "rest": "휴식", "load_memo": "",
              "skip_memos": ["자전거"], "only_memos": []}
    sets, notes = find_sets(find_blocks(rows), labels, {"baseline_s": 180, "recovery_s": 300})
    assert sets == [] and any("뺌" in n for n in notes)


def test_main_and_bike_configs_split_by_memo():
    main = load_config(ROOT / "config.yaml")
    bike = load_config(ROOT / "config.bike.yaml")
    assert "자전거" in main.labels["skip_memos"] and not main.labels["only_memos"]
    assert bike.labels["only_memos"] == ["자전거"] and not bike.labels["skip_memos"]
    assert bike.workbook != main.workbook and bike.reports_dir != main.reports_dir


def test_bike_board_keeps_manual_and_orders_by_date(tmp_path):
    import bike_board
    from datetime import timedelta
    cols = ["set_id", "participant", "date", "start_time", "end_time", "hrr60", "rmssd_recovery_ratio", "notes"]
    pd.DataFrame([["P1_B10_1", "P1", "2026-11-20", "07:10:00", "07:35:00", "30", "0.7", ""],
                  ["P1_B1_1", "P1", "2026-11-10", "07:13:06", "07:36:02", "23", "0.633", ""]],
                 columns=cols).to_csv(tmp_path / "세트요약.csv", index=False, encoding="utf-8-sig")
    (tmp_path / "m.yaml").write_text('P1_B1_1:\n  time_5km: "14:24"\n  resistance: 1\n', encoding="utf-8")
    out = tmp_path / "bike.xlsx"
    assert bike_board.main(["--summary", str(tmp_path / "세트요약.csv"), "--manual", str(tmp_path / "m.yaml"), "--out", str(out)]) == 0
    ws = load_workbook(out)[bike_board.SHEET]
    c = bike_board.COL
    assert ws[f"{c['set_id']}5"].value == "P1_B1_1" and ws[f"{c['set_id']}6"].value == "P1_B10_1"  # 문자열 순서가 아니라 날짜순
    assert bike_board.parse_mmss(ws[f"{c['time_5km']}5"].value) == timedelta(minutes=14, seconds=24)
    # 엑셀에 직접 적은 수기 값은 yaml 에 없어도 다시 그릴 때 남아야 함
    wb = load_workbook(out)
    wb[bike_board.SHEET][f"{c['kss']}6"] = 3
    wb.save(out)
    assert bike_board.main(["--summary", str(tmp_path / "세트요약.csv"), "--manual", str(tmp_path / "m.yaml"), "--out", str(out)]) == 0
    ws = load_workbook(out)[bike_board.SHEET]
    assert ws[f"{c['kss']}6"].value == 3 and ws[f"{c['resistance']}5"].value == 1


# ---- PR #47 리뷰 반영 ----

def _relabel_after(rows, start_s, label):
    """REST0+start_s 부터 첫 세트 휴식 블록 줄의 라벨을 바꿔 휴식을 짧게 만든다."""
    hit = (rows["t"] >= REST0 + pd.Timedelta(seconds=start_s)) & (rows["t"] < REST0 + pd.Timedelta(seconds=600)) & (rows["label_block"] == "휴식")
    rows.loc[hit, "label_block"] = label
    return rows


def test_button_fallback_keeps_short_recovery_warning(synth, tmp_path):
    # 리뷰 1: 걷기를 못 찾아 버튼 기준으로 돌아가도 "회복 120초 (권장 300초)" 경고는 남아야 함
    cfg = load_config(write_config(tmp_path))
    rows = load_csv(synth).rows
    load = (rows["t"] >= REST0 - pd.Timedelta(seconds=150)) & (rows["t"] < REST0) & rows["acc_x"].notna()
    rows.loc[load, ["acc_x", "acc_y", "acc_z"]] = [10.0, 20.0, 1000.0]  # 부하 중 가속도 정지 = 걷기 없음
    rows = _relabel_after(rows, 120, "안정 앉음")
    s, _ = _metrics(rows, cfg)
    assert s.recovery_win[0] == REST0 or abs((s.recovery_win[0] - REST0).total_seconds()) < 1
    assert any("가속도로 걷기 멈춘 시각을 못 찾음" in w for w in s.warnings)
    assert any(w.startswith("회복 1") and "(권장 300초)" in w for w in s.warnings)


def test_walking_through_short_rest_does_not_reverse_window(synth, tmp_path):
    # 리뷰 2: 휴식이 30초뿐이고 그 뒤까지 걸으면 회복 창이 거꾸로 되지 않고 버튼 기준으로 돌아감
    cfg = load_config(write_config(tmp_path))
    rows = _jolt(load_csv(synth).rows, 0, 50)
    rows = _relabel_after(rows, 30, "안정 앉음")
    s, _ = _metrics(rows, cfg)
    a, b = s.recovery_win
    assert a < b
    assert abs((a - REST0).total_seconds()) < 1
    assert any("휴식 블록이 끝날 때까지 걷기" in w for w in s.warnings)


def test_summary_has_recovery_start_columns():
    # 리뷰 3
    assert {"recovery_start", "rest_anchor_offset_s"} <= set(analyze.SUMMARY_COLS)


def _summary_rows(rows):
    return pd.DataFrame([{**{c: "" for c in analyze.SUMMARY_COLS}, **r} for r in rows], columns=analyze.SUMMARY_COLS)


def test_merge_summary_drops_rows_of_rerun_day_even_without_new_sets():
    # 리뷰 4-2: 다시 돌린 날 세트가 0개가 돼도 그날 예전 행은 지움. 다른 날은 그대로
    old = _summary_rows([{"set_id": "P1_D2_1", "participant": "P1", "date": "2026-11-11", "source": "a.csv"},
                         {"set_id": "P1_D1_1", "participant": "P1", "date": "2026-11-10", "source": "x.csv"}])
    merged, msgs = analyze.merge_summary(old, _summary_rows([]), {("P1", "2026-11-11"): {"a.csv"}})
    assert list(merged["set_id"]) == ["P1_D1_1"] and not msgs


def test_merge_summary_keeps_rows_from_files_not_read_this_time():
    # 리뷰 4-1: 하루치 CSV 두 개 중 하나만 다시 돌리면, 안 읽은 파일이 섞인 예전 행은 지우지 않고 알림
    old = _summary_rows([{"set_id": "P2_D1_2", "participant": "P2", "date": "2026-11-11", "source": "am.csv; pm.csv"}])
    new = _summary_rows([{"set_id": "P2_D1_1", "participant": "P2", "date": "2026-11-11", "source": "am.csv"}])
    merged, msgs = analyze.merge_summary(old, new, {("P2", "2026-11-11"): {"am.csv"}})
    assert sorted(merged["set_id"]) == ["P2_D1_1", "P2_D1_2"]
    assert len(msgs) == 1 and "pm.csv" in msgs[0]


def test_merge_summary_replaces_renamed_ids_of_rerun_day():
    # 11-11 P2: 일차가 바뀌어 ID 가 달라진 예전 행(P2_D2_1)은 같은 파일을 다시 읽었으니 지움
    old = _summary_rows([{"set_id": "P2_D2_1", "participant": "P2", "date": "2026-11-11", "source": "am.csv"}])
    new = _summary_rows([{"set_id": "P2_D1_1", "participant": "P2", "date": "2026-11-11", "source": "am.csv"}])
    merged, _ = analyze.merge_summary(old, new, {("P2", "2026-11-11"): {"am.csv"}})
    assert list(merged["set_id"]) == ["P2_D1_1"]


def test_bike_yaml_unquoted_time_is_not_864_days(tmp_path):
    # 리뷰 5: time_5km: 14:24 (따옴표 없음) → PyYAML 이 864 로 읽어도 14분 24초
    import bike_board
    from datetime import timedelta
    (tmp_path / "m.yaml").write_text("P1_B1_1:\n  time_5km: 14:24\n  kss: 2\n", encoding="utf-8")
    got = bike_board.load_manual_yaml(tmp_path / "m.yaml")
    assert bike_board.parse_mmss(got["P1_B1_1"]["time_5km"]) == timedelta(minutes=14, seconds=24)


def test_bike_has_manual_ignores_all_empty_values():
    # 리뷰 7
    import bike_board
    assert not bike_board.has_manual({"time_5km": None, "kss": ""})
    assert bike_board.has_manual({"time_5km": None, "kss": 2})


def test_bike_load_hr_ratio_nan_becomes_none(tmp_path):
    # 리뷰 8: 구간요약의 HR 유효 비율이 빈칸이면 셀에 NaN 대신 None
    import bike_board
    (tmp_path / "2026-11-10").mkdir()
    pd.DataFrame([{"block": "기타", "part": "블록 전체", "start": "07:16:06", "usable_hr_ratio": ""}]).to_csv(
        tmp_path / "2026-11-10" / "구간요약_P1.csv", index=False, encoding="utf-8-sig")
    row = pd.Series({"date": "2026-11-10", "participant": "P1", "start_time": "07:13:06", "end_time": "07:36:02"})
    assert bike_board.load_hr_ratio(tmp_path, row) is None


# ---- 11-11 출발 심박: 멈춘 뒤 10초 안에 워치 HR 이 없을 때만 IBI 심박 (3안) ----

def _invalidate_hr(rows, a_s, b_s):
    """REST0+a_s ~ REST0+b_s 동안 워치 HR 을 신호 약함(-10)으로 (오르기만 하고 앉은 직후 HR 이 늦게 잡히는 상황)."""
    hit = rows["hr_device"].notna() & (rows["t"] >= REST0 + pd.Timedelta(seconds=a_s)) & (rows["t"] < REST0 + pd.Timedelta(seconds=b_s))
    rows.loc[hit, "hr_device_status"] = -10
    return rows


def test_peak_uses_ibi_when_watch_hr_is_late(synth, tmp_path):
    # 11-11 리허설 P4: 멈춘 뒤 42초 동안 워치 HR 없음 → 출발 심박은 IBI 심박(약 130)
    cfg = load_config(write_config(tmp_path))
    rows = _invalidate_hr(load_csv(synth).rows, -20, 45)
    _, m = _metrics(rows, cfg)
    assert np.isnan(m["load_peak_hr_watch"])
    assert m["load_peak_source"] == "ibi"
    assert m["load_peak_hr"] == pytest.approx(131, abs=6)  # 합성 IBI 흔들림(±10ms)만큼 오차


def test_peak_falls_back_to_watch_hr_without_ibi(synth, tmp_path):
    # 그 창에 IBI 가 없으면 워치 HR 그대로 (11-11 P3 리허설처럼 멈춘 뒤 30초 동안 유효 박동이 없는 경우)
    cfg = load_config(write_config(tmp_path))
    rows = load_csv(synth).rows
    rows.loc[(rows["t"] >= REST0 - pd.Timedelta(seconds=30)) & (rows["t"] < REST0 + pd.Timedelta(seconds=60)), "ibi_list"] = ""
    _, m = _metrics(rows, cfg)
    assert m["load_peak_source"] == "hr" and np.isnan(m["load_peak_hr_ibi"])
    assert m["load_peak_hr"] == m["load_peak_hr_watch"]


def test_peak_use_ibi_off_restores_watch_only(synth, tmp_path):
    cfg = load_config(write_config(tmp_path, "windows:\n  peak_use_ibi: false\n"))
    rows = _invalidate_hr(load_csv(synth).rows, -20, 45)
    _, m = _metrics(rows, cfg)
    assert np.isnan(m["load_peak_hr"]) and m["load_peak_source"] == ""


def test_hr_drop_1_to_3_min(synth, tmp_path):
    # 합성 회복 곡선 72 + 58·e^(−t/60): 1분 ≈ 93.3, 3분 ≈ 74.9 → 하강 ≈ 18.4
    cfg = load_config(write_config(tmp_path))
    _, m = _metrics(load_csv(synth).rows, cfg)
    assert m["recovery_3min_hr"] == pytest.approx(72 + 58 * np.exp(-3), abs=1.5)
    assert m["hr_drop_1to3min"] == pytest.approx(m["recovery_1min_hr"] - m["recovery_3min_hr"])
    assert {"load_peak_source", "load_peak_hr_watch", "load_peak_hr_ibi", "recovery_3min_hr", "hr_drop_1to3min"} <= set(analyze.SUMMARY_COLS)


def test_hrr60_fraction_and_ibi_hr(synth, tmp_path):
    # 11-12: 회복분율 = HRR60 ÷ (출발 − 기준선). IBI 심박 기준선·1분은 워치 HR 과 같은 창의 유효 박동으로 계산
    cfg = load_config(write_config(tmp_path))
    _, m = _metrics(load_csv(synth).rows, cfg)
    rise = m["load_peak_hr"] - m["baseline_hr"]
    assert m["hrr60_frac"] == pytest.approx((m["load_peak_hr"] - m["recovery_1min_hr"]) / rise)
    assert 0 < m["hrr60_frac"] < 1
    # 합성 데이터는 IBI 와 워치 HR 이 같은 곡선에서 나온다 → IBI 심박이 워치 HR 과 몇 bpm 안
    assert m["baseline_hr_ibi"] == pytest.approx(m["baseline_hr"], abs=3)
    assert m["recovery_1min_hr_ibi"] == pytest.approx(m["recovery_1min_hr"], abs=3)
    assert {"baseline_hr_ibi", "recovery_1min_hr_ibi", "hrr60_frac"} <= set(analyze.SUMMARY_COLS)


def test_hrr60_fraction_blank_when_rise_is_small(synth, tmp_path):
    # 상승폭이 frac_min_rise_bpm 보다 작으면 나눗셈이 흔들리므로 빈칸 + 안내
    cfg = load_config(write_config(tmp_path, "windows:\n  frac_min_rise_bpm: 200\n"))
    _, m = _metrics(load_csv(synth).rows, cfg)
    assert np.isnan(m["hrr60_frac"])
    assert "회복분율 빈칸" in m["notes"]


def test_ibi_hr_blank_without_beats(synth, tmp_path):
    cfg = load_config(write_config(tmp_path))
    rows = load_csv(synth).rows
    rows["ibi_list"] = ""
    _, m = _metrics(rows, cfg)
    assert np.isnan(m["baseline_hr_ibi"]) and np.isnan(m["recovery_1min_hr_ibi"])
    assert not np.isnan(m["hrr60_frac"])  # 워치 HR 만으로 계산되는 지표는 그대로


def test_peak_stays_watch_hr_when_it_arrives_in_time_even_if_ibi_is_higher(synth, tmp_path):
    # 합성 IBI 는 박동마다 흔들려 IBI 심박 최고가 워치 HR 보다 높다. 워치 HR 이 제때 있으면 그대로 워치 HR
    cfg = load_config(write_config(tmp_path))
    _, m = _metrics(load_csv(synth).rows, cfg)
    assert m["load_peak_hr_ibi"] > m["load_peak_hr_watch"]
    assert m["load_peak_source"] == "hr" and m["load_peak_hr"] == m["load_peak_hr_watch"]
    assert m["hr_first_after_stop_s"] < 2


def test_recovery_time_skips_watch_hr_lock_in_ramp(synth, tmp_path):
    # 11-11 리허설 P2: 워치 HR 이 20초 뒤에야 낮은 값(95)부터 잡히며 올라옴 → 그 첫 값을 회복으로 보면 회복 소요 20초.
    # 워치 HR 최고점 뒤부터 보면 합성 곡선이 목표(약 100.5)에 닿는 약 43초
    cfg = load_config(write_config(tmp_path))
    rows = _invalidate_hr(load_csv(synth).rows, -20, 20)
    ramp = rows["hr_device"].notna() & (rows["t"] >= REST0 + pd.Timedelta(seconds=20)) & (rows["t"] < REST0 + pd.Timedelta(seconds=30))
    rows.loc[ramp, "hr_device"] = 95
    _, m = _metrics(rows, cfg)
    assert m["load_peak_source"] == "ibi"
    assert m["recovery_time_s"] == pytest.approx(43, abs=4)


def test_missing_3min_hr_leaves_a_note(synth, tmp_path):
    # PR #47 리뷰 3: 3분 시점에 유효 HR 이 없으면 빈칸만이 아니라 안내도 남김
    cfg = load_config(write_config(tmp_path))
    rows = _invalidate_hr(load_csv(synth).rows, 170, 190)
    _, m = _metrics(rows, cfg)
    assert np.isnan(m["hr_drop_1to3min"])
    assert "회복 3분 시점 ±5초에 유효 HR 없음" in m["notes"]


def test_bike_yaml_unquoted_fractional_seconds(tmp_path):
    # PR #47 리뷰(승인 때 남은 빈틈): time_5km: 14:24.5 → PyYAML 864.5 → 14분 24.5초
    import bike_board
    from datetime import timedelta
    (tmp_path / "m.yaml").write_text("P1_B1_1:\n  time_5km: 14:24.5\n", encoding="utf-8")
    got = bike_board.load_manual_yaml(tmp_path / "m.yaml")
    assert bike_board.parse_mmss(got["P1_B1_1"]["time_5km"]) == timedelta(minutes=14, seconds=24.5)


def test_set_override_accepts_pilot_day_tags():
    # 11-11: 시범 일차 T1·T2·R1 을 세트 ID 로 지정할 수 있어야 함 (예전에는 D숫자만)
    from resilience.config import parse_set_override
    assert parse_set_override("P2 2026-11-11 16:00 P2_R1_1").action == "P2_R1_1"
    assert parse_set_override("P1 2026-11-10 15:30 P1_T1_2").action == "P1_T1_2"
    with pytest.raises(ValueError):
        parse_set_override("P2 2026-11-11 16:00 P2_r1_1")
    with pytest.raises(ValueError):
        parse_set_override("P2 2026-11-11 16:00 P3_R1_1")  # 다른 참가자 ID


# ---------- 출발 %HRR (11-16, 출생연도는 git 제외 local_config) ----------

def test_load_hrr_pct_formula():
    from resilience.metrics import load_hrr_pct
    # 2000년생(예시), 2026년 세트 → 나이 26, HRmax 208 − 18.2 = 189.8 → (164 − 74) ÷ (189.8 − 74) = 77.7%
    assert load_hrr_pct(164, 74, 2000, 2026) == pytest.approx(77.72, abs=0.01)
    assert np.isnan(load_hrr_pct(164, 74, None, 2026))
    assert np.isnan(load_hrr_pct(np.nan, 74, 2000, 2026))
    assert np.isnan(load_hrr_pct(195, 190, 2000, 2026))  # HRmax 189.8 ≤ 기준선 → 빈칸


def test_birth_years_from_local_config(tmp_path):
    (tmp_path / "config.local.yaml").write_text("birth_years:\n  P2: 1995\n", encoding="utf-8")
    cfg = load_config(write_config(tmp_path, "local_config: config.local.yaml\n"))
    assert cfg.birth_years == {"P2": 1995}
    # 파일이 없으면 출생연도 없이 진행
    (tmp_path / "config.local.yaml").unlink()
    assert load_config(write_config(tmp_path, "local_config: config.local.yaml\n")).birth_years == {}
    # 모르는 참가자·숫자가 아닌 값은 막음
    (tmp_path / "config.local.yaml").write_text("birth_years:\n  P9: 1995\n", encoding="utf-8")
    with pytest.raises(ValueError, match="P9"):
        load_config(write_config(tmp_path, "local_config: config.local.yaml\n"))
    (tmp_path / "config.local.yaml").write_text("birth_years:\n  P2: 구이년\n", encoding="utf-8")
    with pytest.raises(ValueError, match="숫자"):
        load_config(write_config(tmp_path, "local_config: config.local.yaml\n"))


def test_summary_has_load_hrr_pct(tmp_path):
    csv = make_csv(tmp_path / "s.csv")
    (tmp_path / "config.local.yaml").write_text("birth_years:\n  P2: 1995\n", encoding="utf-8")
    cfg_path = write_config(tmp_path, "local_config: config.local.yaml\n")
    assert analyze.main([str(csv), "--config", str(cfg_path), "--no-plots"]) == 0
    r = _summary(tmp_path).iloc[0]
    hrmax = 208 - 0.7 * (2026 - 1995)
    want = 100 * (float(r["load_peak_hr"]) - float(r["baseline_hr"])) / (hrmax - float(r["baseline_hr"]))
    assert float(r["load_hrr_pct"]) == pytest.approx(want, abs=0.05)


# ---------- 워치 HR 이상 때 IBI 로 대신 (11-16 P2_D3_2) ----------

def test_baseline_uses_ibi_when_watch_hr_missing(synth, tmp_path):
    # 기준선 3분 내내 워치 HR 상태 −5 (IBI 는 정상) → 기준선 HR 은 IBI 심박(≈70)
    cfg = load_config(write_config(tmp_path))
    rows = load_csv(synth).rows
    base0 = REST0 - pd.Timedelta(seconds=330)
    hit = rows["hr_device"].notna() & (rows["t"] >= base0) & (rows["t"] < base0 + pd.Timedelta(seconds=180))
    rows.loc[hit, "hr_device_status"] = -5
    _, m = _metrics(rows, cfg)
    assert m["baseline_hr_source"] == "ibi"
    assert m["baseline_hr"] == pytest.approx(70, abs=1)
    assert not np.isnan(m["recovery_time_s"])  # 기준선이 있어 절반 회복도 계산됨
    _, m2 = _metrics(load_csv(synth).rows, cfg)
    assert m2["baseline_hr_source"] == "hr"


def test_peak_uses_ibi_when_watch_value_far_below(synth, tmp_path):
    # 멈추기 전 10초 워치 HR 무효, 멈춘 직후 1~2초만 '유효'로 90, 그 뒤 38초 무효 → 워치 최고 90 vs IBI 최고 ≈130
    cfg = load_config(write_config(tmp_path))
    rows = load_csv(synth).rows
    h = rows["hr_device"].notna()
    bad = h & (rows["t"] >= REST0 - pd.Timedelta(seconds=10)) & (rows["t"] < REST0 + pd.Timedelta(seconds=38))
    rows.loc[bad, "hr_device_status"] = -10
    early = h & (rows["t"] >= REST0) & (rows["t"] < REST0 + pd.Timedelta(seconds=2))
    rows.loc[early, ["hr_device", "hr_device_status"]] = [90, 1]
    _, m = _metrics(rows, cfg)
    assert m["load_peak_hr_watch"] == pytest.approx(90, abs=0.5)
    assert m["load_peak_source"] == "ibi"
    assert m["load_peak_hr"] == pytest.approx(130, abs=6)  # IBI 흔들림(±10ms)만큼 오차
    assert "IBI 심박 최고" in m["notes"]


def _watch_far_below_rows(path):
    """멈추기 전 10초 워치 HR 무효, 멈춘 직후 1~2초만 '유효'로 90, 그 뒤 38초 무효 (11-16 상황을 합성으로)."""
    rows = load_csv(path).rows
    h = rows["hr_device"].notna()
    bad = h & (rows["t"] >= REST0 - pd.Timedelta(seconds=10)) & (rows["t"] < REST0 + pd.Timedelta(seconds=38))
    rows.loc[bad, "hr_device_status"] = -10
    early = h & (rows["t"] >= REST0) & (rows["t"] < REST0 + pd.Timedelta(seconds=2))
    rows.loc[early, ["hr_device", "hr_device_status"]] = [90, 1]
    return rows


def test_departure_peak_direct_watch_low(synth, tmp_path):
    # PR #80 리뷰 1: 규칙이 공용 함수 departure_peak 안에 있어 휴식 요약(anomaly/recovery.py)도 같은 출발 심박을 냄
    from resilience.metrics import departure_peak, hr_series
    cfg = load_config(write_config(tmp_path))
    rows = _watch_far_below_rows(synth)
    beats = apply_filters(extract_beats(rows), **cfg.ibi)
    la, lb = REST0 - pd.Timedelta(seconds=10), REST0 + pd.Timedelta(seconds=30)
    dp = departure_peak(hr_series(rows), beats, la, lb, REST0, cfg.windows)
    assert dp["watch_peak"] == pytest.approx(90, abs=0.5)
    assert (dp["source"], dp["why"]) == ("ibi", "low")
    assert dp["peak"] == pytest.approx(dp["ibi_peak"])
    # 정상 데이터는 워치 값 그대로
    ok = departure_peak(hr_series(load_csv(synth).rows), beats, la, lb, REST0, cfg.windows)
    assert (ok["source"], ok["why"]) == ("hr", "")


def test_baseline_hr_or_ibi_mean_and_median():
    # PR #80 리뷰 2: 세트요약은 평균(60000/평균 IBI), 휴식 요약은 중앙값으로 같은 규칙
    from resilience.metrics import baseline_hr_or_ibi
    t = pd.date_range("2026-11-16 09:00", periods=10, freq="s")
    hw = pd.DataFrame({"t": t, "hr_device": [80.0] * 10, "usable": [True] * 4 + [False] * 6})   # 유효 40%
    beats = pd.DataFrame({"ibi": [1000.0, 1000.0, 500.0]})                                       # 60·60·120 bpm
    assert baseline_hr_or_ibi(hw, beats, 0.5, "mean")[:2] == (pytest.approx(60000 / (2500 / 3)), "ibi")   # 72
    assert baseline_hr_or_ibi(hw, beats, 0.5, "median")[:2] == (pytest.approx(60), "ibi")
    assert baseline_hr_or_ibi(hw, beats, 0.3, "mean")[:2] == (pytest.approx(80), "hr")          # 40% ≥ 30% → 워치
    assert baseline_hr_or_ibi(hw, beats.iloc[:2], 0.5, "mean")[:2] == (pytest.approx(80), "hr")  # 박동 3개 미만 → 워치


def test_departure_ibi_window_reaches_38s_but_watch_window_stays_30s():
    # 11-19: IBI 묶음 시각을 바로잡자 첫 유효 IBI 가 묶음 하나만큼 늦어져, IBI 보완만 멈춘 뒤 38초까지 본다
    from resilience.metrics import departure_peak, departure_window
    stop = pd.Timestamp("2026-11-16 15:21:45")
    t = [stop + pd.Timedelta(seconds=s) for s in (-1, 0, 1, 34, 35, 36)]
    hr = pd.DataFrame({"t": t, "hr_device": [87.0, 86, 87, 150, 150, 150], "usable": True})   # 34~36초 워치 150 은 창 밖
    bt = [stop + pd.Timedelta(seconds=34 + 0.4 * i) for i in range(8)]                          # 첫 유효 IBI 34~37초
    beats = pd.DataFrame({"t": bt, "ibi": 430.0, "valid": True})                                 # 약 140bpm
    W = {"hr_smooth_samples": 1, "peak_after_s": 30, "peak_ibi_after_s": 38, "peak_watch_low_bpm": 25,
         "peak_hr_late_s": 10, "peak_use_ibi": True, "peak_before_s": 10}
    la, lb, ibi_lb = departure_window(stop, W)
    assert (lb - stop, ibi_lb - stop) == (pd.Timedelta(seconds=30), pd.Timedelta(seconds=38))
    dp = departure_peak(hr, beats, la, lb, stop, W, ibi_lb)
    assert dp["watch_peak"] == 87 and dp["ibi_peak"] == pytest.approx(60000 / 430)
    assert (dp["source"], dp["why"]) == ("ibi", "low")
    # 38초 설정이 없으면(= 30초) IBI 가 창 밖이라 틀린 워치 값 87 이 출발 심박이 된다 (P2 11-16 휴식 2 사례)
    dp30 = departure_peak(hr, beats, la, lb, stop, W)          # ibi_lb 없음 = lb (창을 늘리지 않음)
    assert (dp30["source"], dp30["peak"]) == ("hr", 87)


def test_departure_ibi_window_respects_caller_end():
    # PR #121 리뷰: IBI 창 끝은 멈춘 시각에서 직접 재고, 휴식 판정 끝(score_end) 같은 호출자 상한을 넘지 않는다.
    # 옛 수정안은 호출자가 자른 lb 에 8초를 더해, 판정 끝 뒤(다음 작업 블록) 박동까지 출발 심박 후보로 봤다
    from resilience.metrics import departure_peak, departure_window
    stop = pd.Timestamp("2026-11-16 15:21:45")
    W = {"hr_smooth_samples": 1, "peak_before_s": 10, "peak_after_s": 30, "peak_ibi_after_s": 38,
         "peak_watch_low_bpm": 25, "peak_hr_late_s": 10, "peak_use_ibi": True}
    end = stop + pd.Timedelta(seconds=20)                                     # 판정 끝이 멈춘 뒤 20초
    la, lb, ibi_lb = departure_window(stop, W, end=end)
    assert lb == end and ibi_lb == end
    hr = pd.DataFrame({"t": [stop + pd.Timedelta(seconds=s) for s in (-1, 0, 1)], "hr_device": [87.0, 86, 87],
                       "usable": True})
    bt = [end + pd.Timedelta(seconds=2 + 0.4 * i) for i in range(8)]       # 판정 끝 뒤 박동(약 140bpm)
    beats = pd.DataFrame({"t": bt, "ibi": 430.0, "valid": True})
    dp = departure_peak(hr, beats, la, lb, stop, W, ibi_lb)
    assert np.isnan(dp["ibi_peak"]) and (dp["source"], dp["peak"]) == ("hr", 87)

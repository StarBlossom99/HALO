"""직업군 기준값 계산과 검증 — 회복탄력성 계단 세트로.

앱 판정에는 쓰지 않는다(2026-11-16 팀 결정). 기업에 적용해 현장 데이터가 충분히 모였을 때 직업군 기준선을 만드는 방법과,
지금은 쓰지 않기로 한 근거(한 사람 빼기 오알림)를 남긴다. 자세한 내용은 anomaly/reference.py 맨 위.

계단 세트 CSV를 휴식 요약(recovery_events)으로 채점하고, 세트 ID·조건(평소 / 하루 피로 / 단기 피로)을 붙여
'평소' 세트로 기준값을 만든다. 한 사람 빼기 검증으로 오알림(평소 → 후보)·놓침(피로 → 정상)을 센다.
정의는 anomaly/reference.py. 계단 세트 분석·현황판과 별개이고 결과는 reports/occupational/ 에만 쓴다.

검증(한 사람 빼기)은 칸을 가리지 않고 '평소' 세트 전체 기준값 하나와 비교한다. 지금 평소 세트(D1_1 · D2_1 · D3_1)는
모두 오전이라 오후 칸 값이 없기 때문이다. 그래서 오후에 한 '하루 피로' 세트의 놓침에는 시간대 차이가 섞인다
(근무 시작 기준선과 비교하면 오후 회복 비율이 낮게 나와, 피로를 잡기 쉬운 쪽 = 놓침이 적게 나온다).
매일 한 세트(13:30 세션)가 쌓이면 칸별로 검증한다 (PR #81 검토)

세트 ID 는 analyze.py 와 같은 방법(find_sets · assign_ids · config set_overrides · skip_memos)으로 붙인다.
그래서 analyze.py 가 뺀 세트(재측정 전 세트, P1 아침 자전거)는 여기서도 빠진다. 일차는 config days 를 쓰고,
시범 일차(D0 · T1 · T2 · R1)는 조건이 없어 뺀다.

실행 (Analysis 폴더에서, 본 수집 날짜 CSV 를 모두 넣는다):
  .\\.venv\\Scripts\\python occupational_baseline.py data/2026-11-12 data/2026-11-13 data/2026-11-16
출력 (reports/occupational/):
  기준값.yaml     recovery_events.py --reference 로 바로 쓰는 칸별 {칸: {지표: 값}} (평소 세트가 있는 칸만)
  기준값_통계.csv  지표별 기준값·세트 수·사람 수·사람 간 / 사람 안 SD·사람별 평균
  공분산.csv      마할라노비스 특징 3개의 사람 안 잔차 공분산
  세트별.csv      세트마다 조건·회복 지표·판정(전체 기준값 / 한 사람 빼기)
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import pandas as pd
import yaml

from analyze import assign_ids, collect_csvs
from anomaly.recovery import COLUMNS as EVENT_COLUMNS
from anomaly.recovery import RecoverySettings, recovery_events, rests_from_labels
from anomaly.reference import (FATIGUE, USUAL, build_reference, condition_of, confusion, eligible, judge_all,
                               leave_one_person_out)
from anomaly.schedule import SLOTS, segments_from_labels
from resilience.config import load_config
from resilience.sets import find_blocks, find_sets
from window_features import excluded_overrides, iter_days

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

SET_COLUMNS = ["participant", "date", "day", "set_id", "set_no", "condition"]


def collect_sets(cfg, files, st: RecoverySettings) -> pd.DataFrame:
    """CSV → 세트마다 1행 (세트 정보 + 휴식 요약 열). 기준값 없이 채점하므로 판정 가능 세트의 verdict 는 빈 문자열."""
    out, used = [], set()
    main_days = list(cfg.excel.get("main_days", ["D1", "D2", "D3"]))
    for who, pid, date, rec, rows in iter_days(cfg, files):
        day = cfg.day_for(pid, date)
        if not pid or not day:
            print(f"  [건너뜀] {who} · {date}: 참가자 또는 일차 매핑 없음 (config participants · days)")
            continue
        blocks = find_blocks(rows, cfg.quality["label_break_s"])
        sets, _ = find_sets(blocks, cfg.labels, cfg.windows)
        ovr = [o for o in cfg.set_overrides if o.pid == pid and o.date == date]
        ids = assign_ids(sets, pid, day, f"{pid}_{day}", ovr, used)
        by_rest = {s.rest.start: ids[s.number] for s in sets if s.rest is not None and ids[s.number]}
        # '제외' 세트는 모드 구간에서도 뺀다. 빼지 않으면 그 세트의 불량 기준선이 그날 근무 시작 기준선이 된다 (PR #81 검토)
        excl = [o.at for o in excluded_overrides(cfg.set_overrides, pid, date)]
        intervals, _ = segments_from_labels(rows, cfg.labels, cfg.windows, cfg.quality["label_break_s"], excl)
        ev = recovery_events(rows, rests_from_labels(intervals, st), intervals, cfg.ibi, cfg.windows,
                             birth_year=cfg.birth_years.get(pid), settings=st, accel_cfg=cfg.accel)
        n = 0
        for r in ev.to_dict("records"):
            set_id = by_rest.get(r["rest_time"])
            if not set_id:
                continue          # 세트가 아닌 휴식 (자전거·제외한 세트·부하 없는 휴식)
            day_of_set, set_no = set_id.split("_")[1], int(set_id.split("_")[2])
            out.append({"participant": pid, "date": date, "day": day_of_set, "set_id": set_id, "set_no": set_no,
                        "condition": condition_of(day_of_set, set_no, main_days), **r})
            n += 1
        print(f"  {pid} · {date} ({day}): 세트 {n}개")
    df = pd.DataFrame(out, columns=SET_COLUMNS + EVENT_COLUMNS)
    skipped = df[df["condition"] == ""]
    if len(skipped):
        print(f"  [참고] 시범 일차 세트 {len(skipped)}개는 조건이 없어 뺌: {', '.join(skipped['set_id'])}")
    return df[df["condition"] != ""].sort_values(["participant", "date", "set_no"]).reset_index(drop=True)


def _pct(v) -> str:
    return "–" if pd.isna(v) else f"{v:.0%}"


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="계단 세트 CSV → 직업군 기준값과 한 사람 빼기 검증 (앱 판정에는 안 씀)")
    ap.add_argument("inputs", nargs="+", help="본 수집 CSV 파일 또는 폴더 (하위 폴더 포함)")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/occupational)")
    args = ap.parse_args(argv)

    cfg = load_config(args.config)
    files = collect_csvs(args.inputs)
    if not files:
        print("처리할 CSV 없음")
        return 1
    out = Path(args.out) if args.out else cfg.reports_dir / "occupational"
    out.mkdir(parents=True, exist_ok=True)
    st = RecoverySettings()

    print("세트 모으기:")
    sets = collect_sets(cfg, files, st)
    if sets.empty:
        print("세트 없음")
        return 1
    ok = eligible(sets)
    print(f"\n세트 {len(sets)}개 (평소 {int((sets['condition'] == USUAL).sum())} · 피로 {int(sets['condition'].isin(FATIGUE).sum())})"
          f" · 판정 가능 {int(ok.sum())}")
    for v, n in sets.loc[~ok, "verdict"].value_counts().items():
        print(f"  판정 못 함: {v} {n}개 ({', '.join(sets.loc[~ok & (sets['verdict'] == v), 'set_id'])})")

    ref, stats, cov = build_reference(sets)
    print(f"\n[기준값] 평소 판정 가능 세트, 사람별 평균의 평균 (판정 지표: {', '.join(st.rule_metrics)})")
    show = stats[["metric", "reference", "n_sets", "n_people", "between_people_sd", "within_person_sd"]]
    print(show.round(3).to_string(index=False).replace("\n", "\n  ").join(["  ", ""]))
    if cov is None:
        print("  [참고] 평소 세트가 적어 공분산을 못 구함")

    sets["verdict_all"] = judge_all(sets, ref, st)
    sets = leave_one_person_out(sets, st)
    for col, title in (("verdict_all", "전체 기준값으로 판정 (자기 세트가 기준값에 들어감)"),
                       ("verdict_lopo", "한 사람 빼기 판정 (처음 온 작업자와 같은 상황)")):
        t = confusion(sets, col)
        print(f"\n[{title}]")
        print(t.to_string().replace("\n", "\n  ").join(["  ", ""]))
    print("\n[세트별]")
    for r in sets.itertuples(index=False):
        print(f"  {r.set_id:<9} {r.condition:<5} RMSSD 회복률 {r.rmssd_ratio if pd.notna(r.rmssd_ratio) else float('nan'):.2f}"
              f" · 1분 회복분율 {r.frac_1min if pd.notna(r.frac_1min) else float('nan'):.2f}"
              f" · 출발 %HRR {r.departure_hrr_pct if pd.notna(r.departure_hrr_pct) else float('nan'):.0f}"
              f" → 전체 {r.verdict_all or '(비움)'} / 빼기 {r.verdict_lopo or '(비움)'}"
              f"{' (' + r.hold_reason + ')' if r.hold_reason else ''}")

    # 기준값 파일은 recovery_events.py --reference 와 같은 칸별 형식 (PR #79). 평소 세트가 있는 칸만 쓴다
    by_slot = {}
    for slot in SLOTS:
        part = sets[sets["slot"] == slot]
        if ((part["condition"] == USUAL) & eligible(part)).any():
            by_slot[slot] = build_reference(part)[0]
    print(f"\n[칸별 기준값] {', '.join(f'{k} {len(v)}개 지표' for k, v in by_slot.items()) or '없음'}"
          + ("" if set(by_slot) == set(SLOTS) else f" · 평소 세트가 없는 칸: {', '.join(k for k in SLOTS if k not in by_slot)}"))
    (out / "기준값.yaml").write_text(
        "# 직업군 기준값 시범 — occupational_baseline.py 가 만듦. 앱 판정에 쓰지 않음(11-16). 학생 4명 계단 세트라 실제 직업군을 대표하지 않음\n"
        f"# 평소 판정 가능 세트 {int((ok & (sets['condition'] == USUAL)).sum())}개, 칸마다 사람별 평균의 평균\n"
        + yaml.safe_dump(by_slot, allow_unicode=True, sort_keys=False), encoding="utf-8")
    stats.to_csv(out / "기준값_통계.csv", index=False, encoding="utf-8-sig")
    if cov is not None:
        cov.to_csv(out / "공분산.csv", encoding="utf-8-sig")
    sets.to_csv(out / "세트별.csv", index=False, encoding="utf-8-sig")
    print(f"\n저장: {out}/ (기준값.yaml, 기준값_통계.csv, {'공분산.csv, ' if cov is not None else ''}세트별.csv)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

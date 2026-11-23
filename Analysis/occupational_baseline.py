"""직업군 기준값 계산과 검증 — 회복탄력성 계단 세트로.

앱 판정에는 쓰지 않는다(2026-11-16 팀 결정). 기업에 적용해 현장 데이터가 충분히 모였을 때 직업군 기준선을 만드는 방법과,
지금은 쓰지 않기로 한 근거(한 사람 빼기 오알림)를 남긴다. 자세한 내용은 anomaly/reference.py 맨 위.

계단 세트 CSV를 휴식 요약(recovery_events)으로 채점하고, 세트 ID·조건(평소 / 하루 피로 / 단기 피로)을 붙여
'평소' 세트로 기준값을 만든다. 한 사람 빼기 검증으로 오알림(평소 → 후보)·놓침(피로 → 정상)을 센다.
정의는 anomaly/reference.py. 계단 세트 분석·현황판과 별개이고 결과는 reports/occupational/ 에만 쓴다.

검증(한 사람 빼기)은 칸을 가리지 않고 '평소' 세트 전체 기준값 하나와 비교한다. 처음(D1~D3)에는 평소 세트가 모두
오전이라 오후 칸 값이 없었기 때문이다 (PR #81 검토). 그래서 오후 휴식에는 시간대 차이가 섞인다(근무 시작 기준선과
비교하면 오후 회복 비율이 낮게 나온다): 오후 '하루 피로' 세트는 놓침이 적게, 11-18~ 의 오후 '평소' 휴식(15:30 세트
D4_1 · D6_2 등, 칸 POST_LUNCH)은 오알림이 많게 나온다. 그래서 '평소' 후보를 칸별로도 찍는다. 그날 첫 세트가 오후면
(P1_D7_1) 기준선도 오후라 이 치우침이 없다. 칸마다 사람이 더 모이면 칸별로 검증한다

'작업 뒤' 휴식(긴 작업 세트·과부하 날, 11-20~)은 analyze.py 와 같은 기준(window_features.after_work_rests)으로 표시하고
조건을 '작업 뒤'로 둬 기준값에서 뺀다 (11-23 고침. 그 전에는 D6~ 를 넣으면 작업 20분 뒤 휴식이 '평소' 기준값에 섞였다).
'평소' 휴식만 '작업 뒤'로 바꾸고, 피로 세트(D1~D3 오후·연속)는 부하가 길어도 피로 조건을 그대로 둔다(놓침 계산이 비지
않게, PR #141 리뷰). 겹치면 경고를 찍는다.

휴식은 두 규칙 지표를 합친 rule_metrics 로 한 번 채점하고, 규칙마다 그 규칙 지표로 판정 대상을 다시 고른다
(reference.rule_metrics_of, PR #141 리뷰: 그 전에는 11-19 규칙의 대상도 지금 규칙 지표로 골랐다).

판정은 회복 규칙 두 가지(지금 코드 / 11-19 결정 3분 회복분율 우선)로 한 사람 빼기와 개인 기준선(자기 빼기)을 모두 내고,
'평소' 휴식 후보 비율을 하루 휴식 수(--rests-per-day, 현장 시간표 4번)로 곱해 하루 알림을 어림한다
(학습 기간에도 직업군 기준값으로 울리면 몇 번 울리나, 11-23 멘토링 후속). 정의는 anomaly/reference.py 맨 위.

세트 ID 는 analyze.py 와 같은 방법(find_sets · assign_ids · config set_overrides · skip_memos)으로 붙인다.
그래서 analyze.py 가 뺀 세트(재측정 전 세트, P1 아침 자전거)는 여기서도 빠진다. 일차는 config days 를 쓰고,
시범 일차(D0 · T1 · T2 · R1)는 조건이 없어 뺀다.

실행 (Analysis 폴더에서, 계단 세트 날짜 CSV 를 모두 넣는다. 주말·자전거 폴더는 넣지 않는다):
  .\\.venv\\Scripts\\python occupational_baseline.py data/2026-11-12 data/2026-11-13 data/2026-11-16 data/2026-11-18 data/2026-11-19 data/2026-11-20 data/2026-11-21
출력 (reports/occupational/):
  기준값.yaml     recovery_events.py --reference 로 바로 쓰는 칸별 {칸: {지표: 값}} (평소 세트가 있는 칸만)
  기준값_통계.csv  지표별 기준값·세트 수·사람 수·사람 간 / 사람 안 SD·사람별 평균
  공분산.csv      마할라노비스 특징 3개의 사람 안 잔차 공분산
  세트별.csv      세트마다 조건·회복 지표·판정(전체 기준값 / 한 사람 빼기 / 개인 기준선, 규칙 두 가지)
  하루알림.csv    규칙 × 기준값 방식 × 사람마다 '평소' 판정 수·후보 수·하루 평균 알림·하루 한 번이라도 울릴 확률
                  (+ 사람 평균 · 공통 사람 평균(두 방식 모두 판정이 있는 사람만) · 모두 합침)
"""
from __future__ import annotations

import argparse
import sys
from dataclasses import replace
from pathlib import Path

import pandas as pd
import yaml

from analyze import assign_ids, collect_csvs
from anomaly.recovery import COLUMNS as EVENT_COLUMNS
from anomaly.recovery import RecoverySettings, recovery_events, rests_from_labels
from anomaly.recovery import judge
from anomaly.reference import (AFTER_WORK, COMMON_MEAN, FATIGUE, METRICS_3MIN_FIRST, USUAL, alarms_per_day,
                               build_reference, condition_of, confusion, eligible, judge_3min_first, judge_all,
                               leave_one_person_out, leave_one_rest_out, rule_metrics_of)
from anomaly.schedule import SLOTS, segments_from_labels
from resilience.config import load_config
from resilience.sets import find_blocks, find_sets
from window_features import after_work_rests, excluded_overrides, iter_days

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
        after = after_work_rests(cfg, rows, sets)          # analyze.py 와 같은 '작업 뒤' 기준 (11-23)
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
            cond = condition_of(day_of_set, set_no, main_days)
            aw = r["rest_time"] in after
            if aw and cond in FATIGUE:
                print(f"  [경고] {set_id}: '작업 뒤' 부하지만 피로 세트({cond})라 조건을 그대로 둠")
            out.append({"participant": pid, "date": date, "day": day_of_set, "set_id": set_id, "set_no": set_no,
                        "condition": AFTER_WORK if aw and cond == USUAL else cond, **r, "after_work": aw})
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
    ap.add_argument("--rests-per-day", type=int, default=4,
                    help="하루 알림 어림의 하루 휴식 수 (기본 4 = 현장 시간표 1시간 40분 / 20분)")
    args = ap.parse_args(argv)
    if args.rests_per_day < 1:
        ap.error("--rests-per-day 는 1 이상")

    cfg = load_config(args.config)
    files = collect_csvs(args.inputs)
    if not files:
        print("처리할 CSV 없음")
        return 1
    out = Path(args.out) if args.out else cfg.reports_dir / "occupational"
    out.mkdir(parents=True, exist_ok=True)
    st = RecoverySettings()

    print("세트 모으기:")
    # 두 규칙 지표를 합쳐 채점해야 judgeable 이 어느 규칙의 대상도 놓치지 않는다 (맨 위)
    union = tuple(dict.fromkeys((*st.rule_metrics, *METRICS_3MIN_FIRST)))
    sets = collect_sets(cfg, files, replace(st, rule_metrics=union))
    if sets.empty:
        print("세트 없음")
        return 1
    ok, ok3 = eligible(sets, st.rule_metrics), eligible(sets, METRICS_3MIN_FIRST)
    print(f"\n세트 {len(sets)}개 (평소 {int((sets['condition'] == USUAL).sum())} · 피로 {int(sets['condition'].isin(FATIGUE).sum())}"
          f" · 작업 뒤 {int((sets['condition'] == AFTER_WORK).sum())})"
          f" · 판정 가능 {int(ok.sum())} (지금 규칙) / {int(ok3.sum())} (11-19 규칙)")
    either = ok | ok3
    for v, n in sets.loc[~either, "verdict"].value_counts().items():
        print(f"  판정 못 함: {v or '판정 지표 없음'} {n}개 ({', '.join(sets.loc[~either & (sets['verdict'] == v), 'set_id'])})")
    for mine, other, name in ((ok, ok3, "지금 규칙"), (ok3, ok, "11-19 규칙")):
        only = sets.loc[mine & ~other, "set_id"]
        if len(only):
            print(f"  {name}에서만 판정 대상: {', '.join(only)}")

    ref, stats, cov = build_reference(sets, rule_metrics=st.rule_metrics)
    print(f"\n[기준값] 평소 판정 가능 세트, 사람별 평균의 평균 (판정 지표: {', '.join(st.rule_metrics)})")
    show = stats[["metric", "reference", "n_sets", "n_people", "between_people_sd", "within_person_sd"]]
    print(show.round(3).to_string(index=False).replace("\n", "\n  ").join(["  ", ""]))
    if cov is None:
        print("  [참고] 평소 세트가 적어 공분산을 못 구함")

    rules = (("", judge, f"지금 코드 규칙 ({' · '.join(st.rule_metrics)} 중 하나라도 {st.rule_drop:.0%} 나쁨)"),
             ("_3min", judge_3min_first, f"11-19 결정 규칙 (frac_3min, 없으면 rmssd_ratio, {st.rule_drop:.0%} 나쁨)"))
    for sfx, fn, _ in rules:
        ref_rule = build_reference(sets, rule_metrics=rule_metrics_of(fn, st))[0]
        sets[f"verdict_all{sfx}"] = judge_all(sets, ref_rule, st, fn)
        sets = leave_one_person_out(sets, st, judge_fn=fn, col=f"verdict_lopo{sfx}", ref_col=f"ref_people{sfx}",
                                    ref_metrics=("frac_3min", "rmssd_ratio") if sfx else None)
        sets = leave_one_rest_out(sets, st, judge_fn=fn, col=f"verdict_own{sfx}")
    daily = []
    for sfx, _, rule_title in rules:
        print(f"\n===== {rule_title} =====")
        for col, title in ((f"verdict_all{sfx}", "전체 기준값으로 판정 (자기 세트가 기준값에 들어감)"),
                           (f"verdict_lopo{sfx}", "한 사람 빼기 판정 (처음 온 작업자와 같은 상황)"),
                           (f"verdict_own{sfx}", "개인 기준선 비교 (본인의 다른 평소 휴식 평균, 3개 미만이면 비움)")):
            t = confusion(sets, col)
            print(f"\n[{title}]")
            print(t.to_string().replace("\n", "\n  ").join(["  ", ""]))
        methods = ((f"verdict_lopo{sfx}", "직업군 기준값(한 사람 빼기)", False),
                   (f"verdict_own{sfx}", "개인 기준선(자기 빼기)", True))
        # 방식끼리 비교하는 사람 평균은 두 방식 모두 판정이 있는 사람만 (PR #141 리뷰: 개인 기준선은 P4 가 빠짐)
        people = set(sets["participant"])
        judged_by = [set(alarms_per_day(sets, col, args.rests_per_day).query("판정 > 0")["participant"]) & people
                     for col, _, _ in methods]
        common = sorted(set.intersection(*judged_by))
        for col, how, own in methods:
            d = alarms_per_day(sets, col, args.rests_per_day, common=common)
            daily.append(d.assign(rule=rule_title, how=how))
            print(f"\n[하루 알림 어림: {how}, 하루 휴식 {args.rests_per_day}번] 평소 휴식 후보 비율 × {args.rests_per_day}")
            for r in d.to_dict("records"):
                name = r["participant"] + (f" ({'·'.join(common)})" if r["participant"] == COMMON_MEAN else "")
                why = " (다른 평소 휴식 3개 미만)" if own and r["participant"] in people else ""
                print(f"  {name:<6} 후보 {r['후보']}/{r['판정']} → 하루 평균 {r['하루 평균']:.1f}번"
                      f" · 한 번이라도 {_pct(r['하루 한 번이라도'])}" if r["판정"]
                      else f"  {name:<6} 판정 없음{why}")
            u = sets[(sets["condition"] == USUAL) & sets[col].isin(["정상", "후보"])]
            print("  칸별 평소 후보: " + " · ".join(f"{k} {int((g[col] == '후보').sum())}/{len(g)}"
                                              for k, g in u.groupby("slot", sort=False)))
    print("\n[세트별] 판정 = 한 사람 빼기 / 개인 기준선, 지금 규칙 | 11-19 규칙")
    for r in sets.itertuples(index=False):
        print(f"  {r.set_id:<9} {r.condition:<5} RMSSD 회복률 {r.rmssd_ratio if pd.notna(r.rmssd_ratio) else float('nan'):.2f}"
              f" · 1분 회복분율 {r.frac_1min if pd.notna(r.frac_1min) else float('nan'):.2f}"
              f" · 3분 회복분율 {r.frac_3min if pd.notna(r.frac_3min) else float('nan'):.2f}"
              f" · 출발 %HRR {r.departure_hrr_pct if pd.notna(r.departure_hrr_pct) else float('nan'):.0f}"
              f" → {r.verdict_lopo or '–'}/{r.verdict_own or '–'} | {r.verdict_lopo_3min or '–'}/{r.verdict_own_3min or '–'}"
              f"{' (' + r.hold_reason + ')' if r.hold_reason else ''}")

    # 기준값 파일은 recovery_events.py --reference 와 같은 칸별 형식 (PR #79). 평소 세트가 있는 칸만 쓴다
    by_slot = {}
    for slot in SLOTS:
        part = sets[sets["slot"] == slot]
        if ((part["condition"] == USUAL) & eligible(part, st.rule_metrics)).any():
            by_slot[slot] = build_reference(part, rule_metrics=st.rule_metrics)[0]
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
    cols = ["rule", "how", "participant", "판정", "후보", "비율", "하루 평균", "하루 한 번이라도"]
    pd.concat(daily)[cols].to_csv(out / "하루알림.csv", index=False, encoding="utf-8-sig")
    print(f"\n저장: {out}/ (기준값.yaml, 기준값_통계.csv, {'공분산.csv, ' if cov is not None else ''}세트별.csv, 하루알림.csv)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

"""휴식 요약(recovery_events) 실행 — step-plan 13단계 3-1번, 회복 판정과 학습 기간.

원시 CSV를 참가자·날짜마다 휴식 1회 = 1행으로 요약하고, 근무일 정보(시작 기준선·점심 시각)를 1행씩 모은다.
정의는 anomaly/recovery.py. 계단 세트 분석(analyze.py)·현황판과 별개이고 결과는 reports/recovery_events/ 에만 쓴다.

휴식을 정하는 방법은 window_features.py 와 같다.
  - 라벨 (기본): '휴식' 블록 = 휴식 1회. 휴식 버튼을 T 로 보고 T − 2분 ~ min(T + 7분, 블록 끝)에서 회복 시작을 찾는다.
    기준선은 그날 첫 '안정 앉음' 블록 마지막 90초 (근무 시작 기준선). 칸은 12:00 전 오전, 뒤 첫 휴식 점심 직후, 다음 오후
  - 시간표 (--shift-start): 하루 시간표의 휴식 창마다. 기준선은 근무 시작 기준선 2분 중 뒤 90초

학습 기간 (2026-11-16 팀 결정): 작업자마다 판정 가능한 휴식이 --learning-rests 번(기본 12, 임시값) 쌓일 때까지는
'학습 중'으로 기록만 하고 알리지 않는다. 날짜 순서로 읽으며 작업자별로 이어 센다. 0 이면 학습 기간 없이 바로 판정한다.

학습 뒤 정상/후보는 기준값이 있어야 한다. 개인 기준선(13-B)은 아직 없으므로 시험할 때는 --reference 로 YAML 을 준다.
기준값은 시간대 칸별로 둔다 (PR #79 리뷰). 휴식은 자기 칸 값과만 비교하고, 그 칸 값이 없으면 판정을 비운다:
  AM:         {rmssd_ratio: 0.60, frac_1min: 0.30}   # 지표는 anomaly/recovery.py RecoverySettings.rule_metrics
  POST_LUNCH: {rmssd_ratio: 0.55, frac_1min: 0.27}
  PM:         {rmssd_ratio: 0.55, frac_1min: 0.28}
칸 없이 'rmssd_ratio: 0.6' 처럼 쓰면 모든 칸에 같은 값을 쓰고 경고를 찍는다.
기준값이 없으면 휴식 미확인·보류·부하 미달까지만 정하고, 나머지는 verdict 를 비운다.

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python recovery_events.py data/2026-11-12
  .\\.venv\\Scripts\\python recovery_events.py data/weekend/2026-11-15 --shift-start 09:00 --shift-end 18:00
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import pandas as pd
import yaml

from analyze import collect_csvs
from anomaly.recovery import (DAY_COLUMNS, RecoverySettings, apply_learning, check_reference, day_signals,
                              recovery_events, rests_from_labels,
                              rests_from_schedule, workday_info)
from anomaly.schedule import BASELINE
from resilience.config import load_config
from window_features import add_schedule_args, check_schedule_args, day_intervals, iter_days

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")


def _fmt(v, spec: str = ".0f") -> str:
    return "–" if v is None or pd.isna(v) else format(v, spec)


def report(ev: pd.DataFrame) -> None:
    counts = ev["verdict"].replace("", "(비움)").value_counts()
    print(f"  휴식 {len(ev)} · " + " · ".join(f"{k} {v}" for k, v in counts.items()))
    for r in ev.itertuples(index=False):
        start = f"{r.recovery_start:%H:%M:%S}" if pd.notna(r.recovery_start) else "–"
        print(f"    {r.rest_no}. T {r.rest_time:%H:%M} {r.slot or ''} 시작 {start} ({_fmt(r.scored_s)}초)"
              f" · 출발 {_fmt(r.departure_hr)}{'(IBI)' if r.departure_source == 'ibi' else ''}"
              f" %HRR {_fmt(r.departure_hrr_pct)} · HRR60 {_fmt(r.hrr60)} · 1분 분율 {_fmt(r.frac_1min, '.2f')}"
              f" · RMSSD 회복률 {_fmt(r.rmssd_ratio, '.2f')} · 절반 회복 "
              f"{_fmt(r.half_recovery_s) + '초' if pd.notna(r.half_recovery_s) else (_fmt(r.half_recovery_over_s) + '초 초과' if pd.notna(r.half_recovery_over_s) else '–')}"
              f" · 유효 IBI {_fmt(r.recovery_ibi_valid_ratio, '.0%')}"
              f" → {r.verdict or '(비움)'}{' / ' + r.hold_reason if r.hold_reason else ''}{' · ' + r.notes if r.notes else ''}")


def first_baseline_note(intervals, gone) -> str:
    """첫 세트를 set_overrides '제외'로 빼서, 근무 시작 기준선으로 남은 첫 기준선(뒤 세트의 안정 앉음)을 쓰는 날이면 그 말."""
    bases = [iv.start for iv in intervals if iv.segment == BASELINE]
    if not gone or not bases:
        return ""
    first = min(bases)
    early = [sw for sw in gone if sw.start < first]
    return f"첫 세트({min(sw.start for sw in early):%H:%M})를 제외해 {first:%H:%M} 기준선을 근무 시작 기준선으로 씀" if early else ""


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="갤럭시워치 CSV → 휴식 요약 (13단계 recovery_events)")
    ap.add_argument("inputs", nargs="+", help="CSV 파일 또는 폴더 (하위 폴더 포함)")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    add_schedule_args(ap)
    ap.add_argument("--reference", help="판정 지표 기준값 YAML (시험용). 없으면 정상/후보를 비움")
    ap.add_argument("--learning-rests", type=int, default=RecoverySettings().learning_rests,
                    help="학습 기간 = 판정 가능한 휴식 수 (기본 %(default)s, 0 이면 학습 기간 없음)")
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/recovery_events)")
    args = ap.parse_args(argv)
    check_schedule_args(ap, args)
    reference = None
    if args.reference:   # CSV 를 읽기 전에 검사한다 (PR #79 리뷰)
        try:
            reference, slotted = check_reference(yaml.safe_load(Path(args.reference).read_text(encoding="utf-8")))
        except (OSError, yaml.YAMLError, ValueError) as e:
            ap.error(f"--reference: {e}")
        if not slotted:
            print("[경고] --reference 가 칸별 기준값이 아님 → 오전·점심 직후·오후에 같은 값을 씀 "
                  "(오후 휴식이 오알림이 될 수 있음, AM / POST_LUNCH / PM 으로 나눠 주세요)")

    cfg = load_config(args.config)
    files = collect_csvs(args.inputs)
    if not files:
        print("처리할 CSV 없음")
        return 1
    st = RecoverySettings(learning_rests=args.learning_rests)
    learned: dict[str, int] = {}   # 작업자별 지금까지 쌓인 판정 가능한 휴식 수 (날짜 순서로 이어 셈)
    if reference:
        for slot, ref in reference.items():
            missing = [k for k in st.rule_metrics if k not in ref]
            print(f"기준값 {slot}: {ref}" + (f" · 판정 지표 중 기준값 없음 {missing}" if missing else ""))
    out = Path(args.out) if args.out else cfg.reports_dir / "recovery_events"
    out.mkdir(parents=True, exist_ok=True)

    days = []
    for who, pid, date, rec, rows in iter_days(cfg, files):
        by = cfg.birth_years.get(pid) if pid else None   # 머리줄·라벨 보정 줄은 iter_days 가 찍는다
        intervals, rows, _, gone = day_intervals(cfg, args, date, rows, pid)
        note = first_baseline_note(intervals, gone)
        rests = rests_from_schedule(intervals) if args.shift_start else rests_from_labels(intervals, st)
        if by is None:
            print("  [경고] 생년 없음 (config local_config 의 birth_years) → 출발 %HRR 빈칸, 부하 미달 확인 안 함")
        sig = day_signals(rows, cfg.ibi)   # 하루 박동 추출·필터는 한 번만 (PR #79 리뷰)
        ev = recovery_events(rows, rests, intervals, cfg.ibi, cfg.windows, birth_year=by, reference=reference, settings=st,
                             signals=sig, accel_cfg=cfg.accel, baseline_note=note)
        key = pid or who
        ev, learned[key] = apply_learning(ev, learned.get(key, 0), st)
        if st.learning_rests:
            n = learned[key]
            print(f"  학습 {min(n, st.learning_rests)}/{st.learning_rests}" + (" → 학습 끝, 이후 판정" if n >= st.learning_rests else " (학습 중 휴식은 알림 없음)"))
        days.append({"participant": pid or who, "date": date,
                     **workday_info(intervals, rows, ev, cfg.ibi, st, signals=sig, windows=cfg.windows)})
        if ev.empty:
            print("  휴식 없음")
            continue
        report(ev)
        path = out / f"{pid or who}_{date}_휴식요약.csv"
        ev.to_csv(path, index=False, encoding="utf-8-sig")
        print(f"  저장: {path}")
    if days:
        path = out / "근무일.csv"
        pd.DataFrame(days, columns=["participant", "date", *DAY_COLUMNS]).to_csv(path, index=False, encoding="utf-8-sig")
        print(f"\n근무일 정보: {path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

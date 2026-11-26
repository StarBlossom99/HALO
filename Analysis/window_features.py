"""1분 구간 요약(window_features) 실행 — step-plan 13단계 3번.

원시 CSV를 참가자·날짜마다 1분 = 1행으로 요약한다. 정의는 anomaly/features.py, 모드·칸 규칙은 anomaly/schedule.py.
계단 세트 분석(analyze.py)·현황판과 별개이고, 결과는 reports/window_features/ 에만 쓴다.

모드(segment)를 정하는 두 방법:
  - 라벨 (기본): 수집 데이터에는 시간표가 없으므로 블록 라벨을 모드로 바꾼다.
    '안정 앉음' → BASELINE, 부하 라벨 → WORK, '휴식' → REST_WINDOW. 칸(slot)은 비우고, 1분 칸은 시계 분이다
  - 시간표 (--shift-start): 근무 시작 시각과 작업 n·휴식 m 으로 하루 시간표를 만든다 (제품과 같은 방식).
    1분 칸은 근무 시작부터 세고, 근무 시작 전 줄은 쓰지 않는다

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python window_features.py data/2026-11-12
  .\\.venv\\Scripts\\python window_features.py data/weekend/2026-11-15 --shift-start 09:00 --shift-end 18:00
  (macOS: .venv/bin/python …)

%HRR 은 config local_config(config.local.yaml, git 제외)의 birth_years 의 생년으로 계산한다 (최대 심박 = 208 − 0.7 × 나이, Tanaka).
  예) Analysis/config.local.yaml
      birth_years:
        P1: 2000   (예시 값)
"""
from __future__ import annotations

import argparse
import re
import sys
from collections import defaultdict
from pathlib import Path

import pandas as pd

from analyze import collect_csvs, split_by_day
from anomaly.features import WindowSettings, window_features
from anomaly.schedule import SEGMENTS, day_schedule, rest_times, segments_from_labels
from resilience.config import SetOverride, apply_label_fixes, find_participant, load_config
from resilience.loader import Recording, load_csv, merge_recordings
from resilience.metrics import anchor_recovery
from resilience.sets import SetWindow, find_blocks, find_sets, is_after_work

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")


def _hm(date: str, hm: str) -> pd.Timestamp:
    return pd.Timestamp(f"{date} {hm}")


def excluded_overrides(overrides: list[SetOverride], pid: str | None, date: str) -> list[SetOverride]:
    """config set_overrides 중 이 참가자·날짜의 '제외' 줄. ID 지정 줄은 모드에 영향이 없어 고르지 않는다."""
    return [o for o in overrides if pid and o.pid == pid and o.date == date and o.exclude]


def day_sets(cfg, rows: pd.DataFrame) -> list[SetWindow]:
    """라벨 방식: 그날 계단 세트 목록 (세트 분석과 같은 find_blocks + find_sets). 하루에 한 번 구해 모드 구간·시험 세트·
    작업 뒤 휴식에 같이 쓴다 (PR #123 리뷰 7번)."""
    return find_sets(find_blocks(rows, cfg.quality.get("label_break_s", 60)), cfg.labels, cfg.windows)[0]


def test_sets(cfg, rows: pd.DataFrame, pid: str | None, date: str,
              sets: list[SetWindow] | None = None) -> list[tuple[pd.Timestamp, pd.Timestamp, pd.Timestamp | None, str]]:
    """라벨 방식: 그날 시험 세트 목록 (세트 시작, 세트 끝, 휴식 블록 시작 또는 None, 세트 ID 나 일차).

    시험 세트 = 현황판에도 쓰지 않는 일차(config excel.skip_days)의 세트다.
      - set_overrides 로 ID 를 준 세트는 **ID 의 일차가 우선**이다: 그 일차가 skip_days 면(R1, 가벼운 부하 L1·L2) 시험 세트,
        아니면 그날 일차가 시범이어도 표준 세트다. 계단 세트 분석(analyze.py assign_ids)도 ID 를 준 세트는 그 ID 의 일차를 쓴다
      - ID 를 주지 않은 세트는 그날 일차(config days·day_overrides)가 skip_days 면(시범 D0·T1·T2) 시험 세트 → 값은 그 일차
    세트는 세트 분석처럼 회복 시작을 가속도로 옮긴 세트에 SetWindow.covers 로 고른다. 세트 끝은 옮긴 세트의 끝이다."""
    skip = set((cfg.excel or {}).get("skip_days") or [])
    if not skip:
        return []
    sets = day_sets(cfg, rows) if sets is None else sets
    anchored = [anchor_recovery(rows, sw, cfg) for sw in sets]
    day = cfg.day_for(pid, date)
    out = []
    for sw, an in zip(sets, anchored):
        hit = [o for o in cfg.set_overrides if pid and o.pid == pid and o.date == date and not o.exclude
               and an.covers(o.at)]
        if hit:
            code = hit[0].action.rsplit("_", 2)[-2] if hit[0].action.count("_") >= 2 else ""
            tag = hit[0].action if code in skip else ""
        else:
            tag = day if day in skip else ""
        if tag:
            out.append((sw.start, max(sw.end, an.end), sw.rest.start if sw.rest is not None else None, tag))
    return out


def test_set_rests(cfg, rows: pd.DataFrame, pid: str | None, date: str,
                   sets: list[SetWindow] | None = None) -> dict[pd.Timestamp, str]:
    """시험 세트의 휴식 → 세트 ID 나 일차. 키는 휴식 블록 시작(= rests_from_labels 의 T). 규칙은 test_sets."""
    return {rest: tag for _, _, rest, tag in test_sets(cfg, rows, pid, date, sets) if rest is not None}


def after_work_rests(cfg, rows: pd.DataFrame, sets: list[SetWindow] | None = None) -> set[pd.Timestamp]:
    """라벨 방식: '작업 뒤' 휴식의 휴식 블록 시작(= rests_from_labels 의 T) 모음 (11-20~ 긴 작업 세트·과부하 날).
    '작업 뒤' 기준은 resilience.sets.is_after_work 하나다(부하 ≥ windows.after_work_load_s, 이어진 부하 블록은 합친 길이).
    세트 분석·현황판도 같은 함수를 쓴다. 1분 요약의 작업 분은 그대로 둔다 (작업 중 감시 학습에 쓰려고 모으는 데이터)."""
    sets = day_sets(cfg, rows) if sets is None else sets
    return {sw.rest.start for sw in sets if sw.rest is not None and is_after_work(sw, cfg.windows)}


def mark_test_minutes(w: pd.DataFrame, spans, whole_day: bool) -> pd.Series:
    """1분 요약 중 시험 세트에 걸린 분 (True). 하루 전체가 시험(시범 날)이면 모두. Isolation Forest 학습에서 뺀다."""
    if whole_day:
        return pd.Series(True, index=w.index)
    flag = pd.Series(False, index=w.index)
    t = pd.to_datetime(w["minute"])
    for a, b, _, _ in spans:
        flag |= (t + pd.Timedelta(minutes=1) > a) & (t < b)
    return flag


def report(w: pd.DataFrame) -> None:
    n = len(w)
    has = w["reason"] != "no_data"
    print(f"  1분 행 {n} (센서 줄 없는 분 {int((~has).sum())}) · 사용 가능 {int(w['usable'].sum())} "
          f"({w['usable'].mean():.0%}, 센서 줄 있는 분 중 {w.loc[has, 'usable'].mean():.0%}) · "
          f"HR 있는 분 {(w['hr_n'] > 0).mean():.0%} · RMSSD 나온 분 {w['rmssd'].notna().mean():.0%} · "
          f"피부 온도 있는 분 {(w['temp_n'] > 0).mean():.0%}")
    reasons = w["reason"].str.split(";").explode()
    reasons = reasons[reasons != ""].value_counts()
    if len(reasons):
        print("  [제외 사유, 분] " + " · ".join(f"{k} {v}" for k, v in reasons.items()))
    seg = w.assign(segment=w["segment"].replace("", "(없음)")).groupby("segment", sort=False)
    t = pd.DataFrame({"분": seg.size(), "사용": seg["usable"].sum(), "HR중앙": seg["hr_mean"].median().round(1),
                      "%HRR중앙": seg["hrr_pct"].median().round(1), "RMSSD중앙": seg["rmssd"].median().round(1)})
    t = t.reindex([s for s in SEGMENTS + ["(없음)"] if s in t.index])
    print("  [모드별]\n" + t.to_string().replace("\n", "\n    ").join(["    ", ""]))
    rest = w["hr_rest"].dropna().unique()
    if len(rest):
        print(f"  안정 심박 {', '.join(f'{v:.0f}' for v in rest)} · 최대 심박 {w['hr_max'].dropna().iloc[0]:.1f}"
              if w["hr_max"].notna().any() else f"  안정 심박 {', '.join(f'{v:.0f}' for v in rest)} · 생년 없음 → %HRR 빈칸")
    else:
        print("  [참고] BASELINE 구간의 유효 HR 이 없어 %HRR 빈칸")


def add_schedule_args(ap: argparse.ArgumentParser) -> None:
    ap.add_argument("--shift-start", help="근무 시작 HH:MM[:SS]. 주면 라벨 대신 시간표로 모드를 정함")
    ap.add_argument("--shift-end", help="근무 종료 HH:MM[:SS] (시간표 방식, 없으면 근무 시작 + 12시간)")
    ap.add_argument("--work-min", type=int, default=50, help="작업 n 분 (기본 50 = 관리자 입력 전 초기값, 현장 시간표는 100)")
    ap.add_argument("--rest-min", type=int, default=10, help="휴식 m 분 (기본 10, 현장 시간표는 20)")
    ap.add_argument("--day-shift", action="append", default=[], metavar="YYYY-MM-DD=HH:MM[-HH:MM][@n/m]",
                    help="그날만 근무 시작(-종료)과 작업 n·휴식 m 분을 바꿈 (시간표 방식, 여러 번 줄 수 있음). "
                         "예: 2026-11-25=09:30-18:30, 2026-11-26=13:50-17:30@40/10. "
                         "종료를 안 쓰면 --shift-end, @n/m 을 안 쓰면 --work-min·--rest-min 을 씀")


DAY_SHIFT = re.compile(r"^(\d{4}-\d{2}-\d{2})=(\d{1,2}:\d{2}(?::\d{2})?)(?:-(\d{1,2}:\d{2}(?::\d{2})?))?"
                       r"(?:@(\d{1,3})/(\d{1,3}))?$")
# 관리자 입력 범위의 상한 (CLAUDE.md: n 30~110분, m 10~30분). 하한은 day_schedule 이 기준선·휴식 창 길이로 막는다.
# 상한을 넘게 잘못 치면 (예: @400/10) 휴식이 0개인 시간표로 경고 없이 돌아 그날 휴식이 모두 '데이터 없음'이 된다 (PR #193 리뷰)
WORK_MAX_MIN, REST_MAX_MIN = 110, 30
DAY_SHIFT_FORM = "YYYY-MM-DD=HH:MM[-HH:MM][@n/m] 꼴이어야 함 (예: 2026-11-25=09:30-18:30, 2026-11-26=13:50-17:30@40/10)"


def day_plan(args, date: str) -> tuple[str, str | None, int, int]:
    """그날 시간표 값 (근무 시작, 근무 종료 또는 None, 작업 n 분, 휴식 m 분). --day-shift 가 없는 날은 전체 옵션.
    폰도 근무 시작 때 그날 서버 시간표(n·m)를 받으므로, 작업 시간이 다른 날의 휴식도 한 실행 안에서 학습을 이어 센다."""
    s_hm, e_hm, n, m = (getattr(args, "day_shifts", None) or {}).get(date, (args.shift_start, None, None, None))
    return s_hm, e_hm or args.shift_end, args.work_min if n is None else n, args.rest_min if m is None else m


def check_schedule_args(ap: argparse.ArgumentParser, args) -> None:
    """시간표 옵션은 CSV 를 읽기 전에 한 번 검사한다 (PR #77 리뷰: 다 읽은 뒤 traceback 이 나던 문제).
    --day-shift 는 args.day_shifts = {날짜: (시작, 종료·n·m 또는 None)} 으로 바꿔 둔다."""
    if args.shift_end and not args.shift_start:
        ap.error("--shift-end 는 --shift-start 와 같이 써야 함")
    args.day_shifts = {}
    for a in getattr(args, "day_shift", None) or []:
        m = DAY_SHIFT.match(a.strip())
        if not m or pd.isna(pd.to_datetime(m.group(1), format="%Y-%m-%d", errors="coerce")):
            ap.error(f"--day-shift '{a}': {DAY_SHIFT_FORM}")
        if m.group(1) in args.day_shifts:
            ap.error(f"--day-shift {m.group(1)} 를 두 번 줌")
        n, r = (int(m.group(4)), int(m.group(5))) if m.group(4) else (None, None)
        args.day_shifts[m.group(1)] = (m.group(2), m.group(3), n, r)
    if args.day_shifts and not args.shift_start:
        ap.error("--day-shift 는 --shift-start 와 같이 써야 함 (나머지 날의 근무 시작)")
    if args.shift_start:
        checks = [(args.shift_start, args.shift_end, args.work_min, args.rest_min, "")]
        checks += [(*day_plan(args, d), f" ({d})") for d in args.day_shifts]
        for start, end, n, r, where in checks:
            if n > WORK_MAX_MIN or r > REST_MAX_MIN:
                ap.error(f"시간표 옵션{where}: 작업 {n}분 / 휴식 {r}분이 입력 범위를 넘음 "
                         f"(n ≤ {WORK_MAX_MIN}분, m ≤ {REST_MAX_MIN}분)")
            try:
                probe = "2000-01-01"
                day_schedule(_hm(probe, start), n, r, _hm(probe, end) if end else None)
            except ValueError as e:   # 근무 종료가 시작보다 이르거나 12시간을 넘는 것도 day_schedule 이 막는다
                ap.error(f"시간표 옵션{where}: {e}")


def day_intervals(cfg, args, date: str, rows: pd.DataFrame, pid: str | None = None,
                  sets: list[SetWindow] | None = None):
    """하루 모드 구간. --shift-start 가 있으면 시간표, 없으면 라벨. (구간, 근무 끝까지 자른 줄, 1분 칸 기준 시각, 뺀 세트)
    라벨 방식은 이 참가자·날짜의 set_overrides '제외' 세트를 뺀다 (PR #77 2·3차 리뷰). 시간표 방식의 뺀 세트는 빈 목록.
    sets: 라벨 방식에서 미리 구한 day_sets (주면 세트를 다시 찾지 않음)."""
    if not args.shift_start:
        excl = excluded_overrides(cfg.set_overrides, pid, date)
        intervals, gone = segments_from_labels(rows, cfg.labels, cfg.windows, cfg.quality.get("label_break_s", 60),
                                               [o.at for o in excl], sets=sets)
        print(f"  라벨로 모드 정함: 구간 {len(intervals)}개" + (f" (set_overrides 제외 세트 {len(gone)}개 뺌)" if gone else ""))
        for sw in gone:
            print(f"  [제외] {sw.start:%H:%M:%S}–{sw.end:%H:%M:%S} 세트 (config set_overrides) → 모드를 붙이지 않음")
        for o in excl:   # analyze.py 와 같은 경고 (PR #77 3차 리뷰)
            if not any(sw.covers(o.at) for sw in gone):
                print(f"  [경고] set_overrides '{o.text}': 그 시각에 걸리는 세트가 없음 (시각·날짜 확인)")
        return intervals, rows, None, gone
    s_hm, e_hm, n, r = day_plan(args, date)
    start = _hm(date, s_hm)
    end = _hm(date, e_hm) if e_hm else None
    intervals = day_schedule(start, n, r, end)
    if end is not None:
        rows = rows[rows["t"] < end]
    hm = "%H:%M:%S" if start.second else "%H:%M"   # 초까지 준 근무 시작(예: 13:50:20)은 초까지 찍어 T 와 맞춰 보게 (PR #193 리뷰)
    print(f"  시간표: 근무 {start.strftime(hm)}–{intervals[-1].end:%H:%M} · "
          f"n {n}분 / m {r}분 · 휴식 {', '.join(t.strftime(hm) for t in rest_times(intervals))}")
    return intervals, rows, start, []


def iter_days(cfg, files: list[Path]):
    """CSV → (참가자 또는 워치, 참가자, 날짜, 합친 기록, 라벨 보정한 줄). 같은 참가자·날짜 파일은 합친다 (analyze.py 와 같음).
    묶음마다 '===' 머리줄과 그 아래 [라벨 보정] 줄을 여기서 찍는다 (window_features·recovery_events 공통)."""
    groups: dict[tuple[str, str], list[Recording]] = defaultdict(list)
    who_pid: dict[str, str | None] = {}
    for f in files:
        rec = load_csv(f)
        pid = find_participant(cfg, rec.meta, f.name)
        who = pid or rec.meta.get("device_id") or f.stem
        who_pid[who] = pid
        if pid is None:
            print(f"[경고] {f.name}: 참가자 매핑 없음 (device_id='{rec.meta.get('device_id', '')}') → config participants 확인")
        for day, part in split_by_day(rec).items():
            groups[(who, day)].append(part)
    for (who, date), recs in sorted(groups.items()):
        rec = merge_recordings(recs)
        pid = who_pid[who]
        rows, applied = apply_label_fixes(rec.rows, cfg.label_fixes, pid, date)
        print(f"\n=== {who} · {date} · {len(rows):,}줄 · 측정 {rec.meta.get('measure_times', '?')}")
        for f, n in applied:   # 머리줄 아래에 (analyze.py 와 같은 순서, PR #77 3차 리뷰)
            print(f"  [라벨 보정] {f.start:%H:%M:%S}–{f.end:%H:%M:%S} → '{f.label}' ({n:,}줄, config label_fixes)")
        yield who, pid, date, rec, rows


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="갤럭시워치 CSV → 1분 구간 요약 (13단계 window_features)")
    ap.add_argument("inputs", nargs="+", help="CSV 파일 또는 폴더 (하위 폴더 포함)")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    add_schedule_args(ap)
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/window_features)")
    args = ap.parse_args(argv)
    check_schedule_args(ap, args)

    cfg = load_config(args.config)
    files = collect_csvs(args.inputs)
    if not files:
        print("처리할 CSV 없음")
        return 1
    out = Path(args.out) if args.out else cfg.reports_dir / "window_features"
    out.mkdir(parents=True, exist_ok=True)

    ws = WindowSettings.from_config(cfg.accel)
    for who, pid, date, rec, rows in iter_days(cfg, files):
        by = cfg.birth_years.get(pid) if pid else None
        intervals, rows, origin, _ = day_intervals(cfg, args, date, rows, pid)
        if by is None:
            print("  [경고] 생년 없음 (config local_config 의 birth_years) → %HRR 빈칸")
        w = window_features(rows, cfg.ibi, cfg.accel, ws, intervals=intervals, birth_year=by, origin=origin)
        if w.empty:
            print("  [경고] 1분 행 없음")
            continue
        report(w)
        path = out / f"{pid or who}_{date}_1분요약.csv"
        w.to_csv(path, index=False, encoding="utf-8-sig")
        print(f"  저장: {path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

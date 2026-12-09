"""휴식 요약(recovery_events) 실행 — step-plan 13단계 3-1번, 회복 판정과 학습 기간.

원시 CSV를 참가자·날짜마다 휴식 1회 = 1행으로 요약하고, 근무일 정보(시작 기준선·점심 시각)를 1행씩 모은다.
정의는 anomaly/recovery.py. 계단 세트 분석(analyze.py)·현황판과 별개이고 결과는 reports/recovery_events/ 에만 쓴다.

휴식을 정하는 방법은 window_features.py 와 같다.
  - 라벨 (기본): '휴식' 블록 = 휴식 1회. 휴식 버튼을 T 로 보고 T − 2분 ~ min(T + 7분, 블록 끝)에서 회복 시작을 찾는다.
    기준선은 그날 첫 '안정 앉음' 블록 마지막 90초 (근무 시작 기준선). 칸은 12:00 전 오전, 뒤 첫 휴식 점심 직후, 다음 오후.
    부하가 windows.after_work_load_s(기본 600초) 이상인 세트(긴 작업 세트)의 휴식은 after_work = True 로 표시하고
    학습·추세 규칙·IF 주의에서 뺀다 (판정은 기록)
  - 시간표 (--shift-start): 하루 시간표의 휴식 창마다. 기준선은 근무 시작 기준선 2분 중 뒤 90초.
    --search-before-min 3 (수집 안전망, 2026-11-25): 휴식 창에 걷기가 없으면 창 앞 3분까지 마지막 걷기 끝을 회복 시작으로
    찾는다 (계단을 일찍 끝낸 휴식). 제품 규칙이 아니라 기본은 끔이고, 그 휴식은 notes 에 "창 앞에서 찾음"을 남긴다

학습 기간 (2026-11-16 팀 결정): 작업자마다 판정 가능한 휴식이 --learning-rests 번(기본 12, 임시값) 쌓일 때까지는
'학습 중'으로 기록만 하고 알리지 않는다. 날짜 순서로 읽으며 작업자별로 이어 센다. 0 이면 학습 기간 없이 바로 판정한다.

개인 기준선 (13-B, anomaly/baseline.py): 학습 기간이 끝난 작업자는 날마다(근무 종료 뒤) 그때까지의 휴식 요약으로
개인 기준선을 다시 학습하고, 다음 근무일부터 휴식을 그 칸·출발 부하의 기대 값과 회복 규칙으로 판정한다.
학습이 끝난 날 남은 휴식은 기준선이 아직 없어 판정을 비운다. 마지막 기준선은 <out>/개인기준선/<작업자>.yaml 에 쓴다.
상시 감시(anomaly/monitor.py: 최소 안전선·맥박 신호 소실)를 날마다 돌려, 후보가 난 날은 학습 기간 셈과 기준선 학습에서
뺀다. 후보는 <out>/<작업자>_<날짜>_상시감시.csv 에 쓴다. 최소 안전선은 생년(birth_years)이 있어야 돈다.
연속 품질 보류는 anomaly/measurement_poor.py 로 착용 안내(2번째)·측정 불량 MEASUREMENT_POOR(3번째)를 내고
<out>/<작업자>_<날짜>_측정불량.csv 에 쓴다 (학습 셈에는 영향 없음).
작업자가 워치·폰에서 '괜찮아요'로 취소한 상시 감시 알림은 --cancelled-alert P2:2026-11-25T12:13 으로 준다. 그중 맥박 신호
소실만 오알람으로 보고 그날을 학습 제외로 세지 않는다(2026-12-01 팀 결정, 폰 AnalysisRules.cancelKeepsLearning 과 같음).
최소 안전선은 취소해도 그날을 뺀다. 그날 후보가 모두 취소한 맥박 신호 소실일 때만 그날을 학습에 넣는다.
SOS 처럼 CSV 에 없는 상시 감시 알림이 난 날은 --alert-day P1:2026-11-12 로 더 준다. --no-monitor 면 상시 감시를 돌리지 않고
--alert-day 만 쓴다.

--reference 로 YAML 을 주면 개인 기준선 대신 그 값으로 판정한다 (직업군 기준값 시험용).
기준값은 시간대 칸별로 둔다 (PR #79 리뷰). 휴식은 자기 칸 값과만 비교하고, 그 칸 값이 없으면 판정을 비운다:
  AM:         {rmssd_ratio: 0.60, frac_1min: 0.30}   # 지표는 anomaly/recovery.py RecoverySettings.rule_metrics
  POST_LUNCH: {rmssd_ratio: 0.55, frac_1min: 0.27}
  PM:         {rmssd_ratio: 0.55, frac_1min: 0.28}
칸 없이 'rmssd_ratio: 0.6' 처럼 쓰면 모든 칸에 같은 값을 쓰고 경고를 찍는다.

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python recovery_events.py data/2026-11-12
  .\\.venv\\Scripts\\python recovery_events.py data/weekend/2026-11-15 --shift-start 09:00 --shift-end 18:00
"""
from __future__ import annotations

import argparse
import re
import sys
from dataclasses import asdict
from pathlib import Path

import pandas as pd
import yaml

from analyze import collect_csvs
from anomaly.baseline import (BaselineSettings, _plain, if_cautions, judge_personal, keep_window_minutes,
                               learn_baseline, format_dropped, mark_next_rest, place_cautions, start_baseline_fallback,
                               training_rests)
from anomaly.features import activity_grades, window_features
from anomaly.measurement_poor import GUIDE, OPEN, measurement_poor
from anomaly.monitor import PULSE_LOSS, monitor_events
from anomaly.recovery import (DAY_COLUMNS, VERDICTS, RecoverySettings, apply_learning, check_reference, day_signals,
                              recovery_events, rests_from_labels,
                              rests_from_schedule, workday_info)
from anomaly.schedule import BASELINE
from resilience.config import load_config
from window_features import (add_schedule_args, after_work_rests, check_schedule_args, day_intervals, day_sets, iter_days,
                             mark_test_minutes, test_sets)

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


KIND_KO = {"MIN_SAFETY": "최소 안전선", "PULSE_LOSS": "맥박 신호 소실"}
RULE_KO = {"LONG": "5분 이어서 넘음", "STILL": "정지·가벼움에서 1분 넘음", "MEASURED": "잰 시간", "WALL": "벽시계",
           "RECHECK": "움직임 멈춘 뒤 다시 봄"}


def report_monitor(mon: pd.DataFrame) -> None:
    if mon.empty:
        print("  상시 감시: 후보 없음")
        return
    print(f"  상시 감시 후보 {len(mon)}건 (VITAL_ANOMALY, 10초 취소)")
    for r in mon.itertuples(index=False):
        if r.kind == "MIN_SAFETY":
            detail = f"기준 {r.threshold:.0f}bpm · 최고 {r.hr_peak:.0f} · {r.start:%H:%M:%S}부터 {r.wall_s:.0f}초"
        else:
            detail = f"{r.start:%H:%M:%S}부터 잰 {r.measured_s}초 · 벽시계 {r.wall_s}초"
        print(f"    {r.fired_at:%H:%M:%S} {KIND_KO.get(r.kind, r.kind)} ({RULE_KO.get(r.rule, r.rule)}) · {detail}"
              f" · 가속도 {_fmt(r.acc_sd)}{' · ' + r.segment if r.segment else ''}")


def report_poor(poor: pd.DataFrame) -> None:
    names = {GUIDE: "착용 안내", OPEN: "측정 불량 열림 (MEASUREMENT_POOR, 관리자 알림)"}
    for r in poor.itertuples(index=False):
        rest = f"휴식 {int(r.rest_no)} · " if pd.notna(r.rest_no) else ""
        print(f"  {r.at:%H:%M:%S} {names.get(r.action, '측정 불량 닫힘')} · {rest}연속 품질 보류 {r.streak}번 · {r.why}")


ALERT_DAY = re.compile(r"^([^:\s]+):(\d{4}-\d{2}-\d{2})$")


def parse_alert_days(ap: argparse.ArgumentParser, values: list[str]) -> dict[str, set[str]]:
    """--alert-day 작업자:YYYY-MM-DD 목록 → {작업자: {날짜}}. 꼴이 틀리면 멈춘다 (PR #87 리뷰: 작업자를 빠뜨리거나
    날짜 꼴이 다르면 그날 휴식이 조용히 학습에 들어감)."""
    out: dict[str, set[str]] = {}
    for a in values:
        m = ALERT_DAY.match(a.strip())
        d = pd.to_datetime(m.group(2), format="%Y-%m-%d", errors="coerce") if m else pd.NaT
        if pd.isna(d):
            ap.error(f"--alert-day '{a}': 작업자:YYYY-MM-DD 꼴이어야 함 (예: P1:2026-11-12)")
        out.setdefault(m.group(1), set()).add(str(d.date()))
    return out


CANCEL_MATCH_MIN = 3   # --cancelled-alert 시각과 후보 시각(fired_at)이 이 분 안이면 같은 알림으로 본다
CANCELLED = re.compile(r"^([^:\s]+):(\d{4}-\d{2}-\d{2})[T ](\d{1,2}:\d{2}(?::\d{2})?)$")


def parse_cancelled(ap: argparse.ArgumentParser, values: list[str]) -> dict[str, list[pd.Timestamp]]:
    """--cancelled-alert 작업자:YYYY-MM-DDTHH:MM 목록 → {작업자: [시각]}."""
    out: dict[str, list[pd.Timestamp]] = {}
    for a in values:
        m = CANCELLED.match(a.strip())
        t = pd.to_datetime(f"{m.group(2)} {m.group(3)}", errors="coerce") if m else pd.NaT
        if pd.isna(t):
            ap.error(f"--cancelled-alert '{a}': 작업자:YYYY-MM-DDTHH:MM 꼴이어야 함 (예: P2:2026-11-25T12:13)")
        out.setdefault(m.group(1), []).append(t)
    return out


def mark_cancelled(mon: pd.DataFrame, times: list[pd.Timestamp]) -> pd.Series:
    """상시 감시 후보마다 작업자가 취소한 알림인지 (fired_at 이 취소 시각 ± CANCEL_MATCH_MIN 분 안)."""
    tol = pd.Timedelta(minutes=CANCEL_MATCH_MIN)
    return mon["fired_at"].map(lambda f: any(abs(pd.Timestamp(f) - t) <= tol for t in times))


def forgiven_incidents(mon: pd.DataFrame) -> pd.Series:
    """상시 감시 후보마다 그날을 학습 제외로 세지 않을 것인지 (2026-12-01 팀 결정, PR #237과 같은 규칙).

    작업자가 취소한(cancelled) 맥박 신호 소실만 해당한다. 맥박 신호 소실은 심정지를 잡는 안전선이라 60초 그대로 울리되,
    작업자가 취소했다면 맥박이 있었던 것(신호만 끊김)이므로 그날 휴식을 버리지 않는다. 최소 안전선은 심박이 실제로 높았던
    것이라 취소해도 그날을 뺀다. cancelled 열이 없으면 아무것도 봐주지 않는다.
    """
    if "cancelled" not in mon:
        return pd.Series(False, index=mon.index)
    return mon["cancelled"].astype(bool) & (mon["kind"] == PULSE_LOSS)


def warn_unused_alert_days(alert_days: dict[str, set[str]], work_days: dict[str, list[str]]) -> None:
    """--alert-day 의 작업자·날짜가 읽은 데이터에 없으면 알린다 (그 날은 학습에서 빠지지 않은 것이 아니라 원래 없음)."""
    for who, ds in sorted(alert_days.items()):
        if who not in work_days:
            print(f"[경고] --alert-day 작업자 '{who}' 가 데이터에 없음 (있는 작업자: {', '.join(sorted(work_days)) or '없음'})")
            continue
        missing = sorted(ds - set(work_days[who]))
        if missing:
            print(f"[경고] --alert-day {who}: 근무일이 아닌 날짜 {', '.join(missing)}")


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="갤럭시워치 CSV → 휴식 요약 (13단계 recovery_events)")
    ap.add_argument("inputs", nargs="+", help="CSV 파일 또는 폴더 (하위 폴더 포함)")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    add_schedule_args(ap)
    ap.add_argument("--reference", help="판정 지표 기준값 YAML (직업군 기준값 시험용). 없으면 학습 기간이 끝난 뒤 개인 기준선으로 판정")
    ap.add_argument("--learning-rests", type=int, default=RecoverySettings().learning_rests,
                    help="학습 기간 = 판정 가능한 휴식 수 (기본 %(default)s, 0 이면 학습 기간 없음)")
    ap.add_argument("--alert-day", action="append", default=[], metavar="작업자:YYYY-MM-DD",
                    help="상시 감시 알림이 난 날 (학습 셈·기준선 학습에서 뺌, 여러 번 줄 수 있음)")
    ap.add_argument("--cancelled-alert", action="append", default=[], metavar="작업자:YYYY-MM-DDTHH:MM",
                    help="작업자가 '괜찮아요'로 취소한 상시 감시 알림 시각 (여러 번 줄 수 있음). 후보 시각이 이 시각 ±"
                         f"{CANCEL_MATCH_MIN}분 안이면 같은 알림으로 본다. 그중 맥박 신호 소실만 오알람으로 보고 그날을 "
                         "학습 제외(상시 감시 알림이 난 날)로 세지 않음. 최소 안전선은 취소해도 그날 제외 (2026-12-01 팀 결정, 폰과 같음)")
    ap.add_argument("--no-monitor", action="store_true",
                    help="상시 감시(최소 안전선·맥박 신호 소실)를 돌리지 않음 (알림 난 날은 --alert-day 로만)")
    ap.add_argument("--no-iforest", action="store_true", help="Isolation Forest 학습과 IF 주의 판정을 하지 않음 (1분 요약을 안 구해 빠름)")
    ap.add_argument("--search-before-min", type=float, default=0, metavar="분",
                    help="수집 안전망 (시간표 방식만): 휴식 창(T − 2분 ~)에 걷기가 없으면 창 앞 이 분까지 마지막 걷기 끝을 "
                         "회복 시작으로 찾음. 계단을 일찍 끝낸 휴식을 살림. 제품 규칙 아님 (기본 0 = 끔, 0~10)")
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/recovery_events)")
    args = ap.parse_args(argv)
    check_schedule_args(ap, args)
    if not 0 <= args.search_before_min <= 10:
        ap.error("--search-before-min 은 0~10 분")
    if args.search_before_min and not args.shift_start:
        ap.error("--search-before-min 은 시간표 방식(--shift-start)에서만 씀 (라벨 방식은 부하 블록에서 이미 다시 찾음)")
    early_s = round(args.search_before_min * 60)
    if early_s:
        print(f"[수집 안전망] 휴식 창에 걷기가 없으면 창 앞 {args.search_before_min:g}분까지 찾음 "
              "(제품 규칙 아님, 그 휴식 notes '창 앞에서 찾음')")
    alert_days = parse_alert_days(ap, args.alert_day)
    cancelled = parse_cancelled(ap, args.cancelled_alert)
    used_cancel: set[tuple[str, pd.Timestamp]] = set()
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
    bst = BaselineSettings(min_rests=max(st.learning_rests, 1))
    history: dict[str, list[pd.DataFrame]] = {}   # 작업자별 휴식 요약 (date 열 붙임)
    minutes: dict[str, list[pd.DataFrame]] = {}   # 작업자별 1분 요약 (Isolation Forest 용)
    work_days: dict[str, list[str]] = {}
    day_infos: dict[str, list[dict]] = {}         # 작업자별 근무일 정보 (대체 기준선용)
    baselines: dict = {}                          # 작업자별 지금 쓰는 개인 기준선 (전날까지로 학습)
    if reference:
        for slot, ref in reference.items():
            missing = [k for k in st.rule_metrics if k not in ref]
            print(f"기준값 {slot}: {ref}" + (f" · 판정 지표 중 기준값 없음 {missing}" if missing else ""))
    out = Path(args.out) if args.out else cfg.reports_dir / "recovery_events"
    out.mkdir(parents=True, exist_ok=True)

    days = []
    for who, pid, date, rec, rows in iter_days(cfg, files):
        by = cfg.birth_years.get(pid) if pid else None   # 머리줄·라벨 보정 줄은 iter_days 가 찍는다
        sets = None if args.shift_start else day_sets(cfg, rows)   # 하루 세트 찾기는 한 번 (PR #123 리뷰 7번)
        intervals, rows, origin, gone = day_intervals(cfg, args, date, rows, pid, sets)
        note = first_baseline_note(intervals, gone)
        rests = rests_from_schedule(intervals, early_s) if args.shift_start else rests_from_labels(intervals, st)
        if by is None:
            print("  [경고] 생년 없음 (config local_config 의 birth_years) → 출발 %HRR 빈칸, 부하 미달 확인 안 함")
        sig = day_signals(rows, cfg.ibi)   # 하루 박동 추출·필터는 한 번만 (PR #79 리뷰)
        key = pid or who
        fallback = start_baseline_fallback(day_infos.get(key, []), bst)   # 앞 근무일들의 근무 시작 기준선 (대체 기준선)
        ev = recovery_events(rows, rests, intervals, cfg.ibi, cfg.windows, birth_year=by, reference=reference, settings=st,
                             signals=sig, accel_cfg=cfg.accel, baseline_note=note, fallback_baseline=fallback)
        spans = test_sets(cfg, rows, pid, date, sets) if not args.shift_start else []
        test_day = cfg.day_for(pid, date) in set((cfg.excel or {}).get("skip_days") or [])
        if len(ev) and not args.shift_start:   # 시험 세트(시범·L1·L2): 판정은 하되 학습에서 뺀다 (11-19 결정)
            tests = {rest: tag for _, _, rest, tag in spans if rest is not None}
            ev["test_set"] = ev["rest_time"].map(lambda t: tests.get(t, ""))
            if tests:
                print(f"  시험 세트 {sorted(set(tests.values()))} → 판정은 하되 학습 기간 셈·기준선 학습에 안 넣음")
            # 긴 작업 세트의 작업 뒤 휴식(11-20~): 판정은 기록하되 학습·추세 규칙·IF 주의에는 넣지 않는다(시험 세트와 같음,
            # PR #123 리뷰 1번). 학습에 넣을지는 팀 결정 대기. 과부하 날(작업 뒤 휴식 2번 이상)은 추세 규칙에는 넣는다(11-23)
            ev["after_work"] = ev["rest_time"].isin(after_work_rests(cfg, rows, sets))
            if ev["after_work"].any():
                lim = float(cfg.windows["after_work_load_s"])
                n_aw = int(ev["after_work"].sum())
                n_plain = int((ev["after_work"] & ev["test_set"].eq("")).sum())   # 과부하 날은 시험 세트를 빼고 셈 (judge_personal 과 같음)
                # 추세 규칙은 개인 기준선으로 판정하는 날에만 쓰므로, 그때만 "추세 규칙에 넣음"을 찍는다 (PR #134 리뷰 nit)
                over = 0 < bst.trend_overload_after_work <= n_plain and reference is None and baselines.get(key) is not None
                print(f"  작업 뒤 휴식 {n_aw}개 (부하 {lim:.0f}초 이상, windows.after_work_load_s)"
                      + (" → 과부하 날: 판정·추세 규칙에는 넣고 학습 기간 셈·기준선 학습·IF 주의에는 안 넣음" if over else
                         " → 판정은 기록하되 학습 기간 셈·기준선 학습·추세 규칙·IF 주의에 안 넣음"))
        if len(ev) and ev["baseline_source"].isin(["대체", "RMSSD 대체"]).any():
            print("  근무 시작 기준선을 못 재 대체 기준선(앞 근무일 중앙값)으로 계산 → 그 휴식은 학습에 안 셈")
        # 1분 요약(w): 오늘 IF 주의(전날까지의 기준선)와 오늘 밤 IF 학습에만 쓴다. --reference 면 개인 기준선을 안 쓰므로
        # IF 는 안 씀. 최소 안전선은 1분 활동 등급만 쓰므로(생년이 있을 때만 돎), IF 를 안 쓰면 등급만 구한다 (PR #116 리뷰 5·9번)
        use_if = not args.no_iforest and reference is None
        w = window_features(rows, cfg.ibi, cfg.accel, intervals=intervals, birth_year=by, origin=origin) if use_if else None
        if not args.no_monitor:
            grades = w if w is not None else (activity_grades(rows, cfg.accel, origin=origin) if by else None)
            mon = monitor_events(rows, cfg.ibi, cfg.accel, birth_year=by, minutes=grades, intervals=intervals, signals=sig)
            report_monitor(mon)
            mpath = out / f"{key}_{date}_상시감시.csv"
            if len(mon):
                times = cancelled.get(key, [])
                mon["cancelled"] = mark_cancelled(mon, times) if times else False
                mon["forgiven"] = forgiven_incidents(mon)   # 학습 제외로 세지 않을 후보 (취소한 맥박 신호 소실만)
                used_cancel |= {(key, t) for t in times
                                if any(abs(pd.Timestamp(f) - t) <= pd.Timedelta(minutes=CANCEL_MATCH_MIN) for f in mon["fired_at"])}
                mon.to_csv(mpath, index=False, encoding="utf-8-sig")
                print(f"  저장: {mpath}")
                if mon["forgiven"].all():
                    print(f"  상시 감시 후보 {len(mon)}건 모두 작업자가 취소한 맥박 신호 소실(오알람, --cancelled-alert) "
                          "→ 이 날을 학습에서 빼지 않음")
                else:   # iter_days 가 날짜별로 나누므로 후보는 모두 이 날 것
                    if mon["cancelled"].any():
                        kept = mon[~mon["forgiven"]]
                        n_safety = int(kept["cancelled"].astype(bool).sum())   # 취소했지만 최소 안전선이라 봐주지 않음
                        print(f"  상시 감시 후보 중 취소 안 한 것 {int((~kept['cancelled'].astype(bool)).sum())}건, "
                              f"취소했지만 최소 안전선 {n_safety}건 → 이 날은 학습에서 뺌")
                    alert_days.setdefault(key, set()).add(date)
            elif mpath.exists():   # 설정을 바꿔 다시 돌려 0건이 된 날의 지난 결과를 남기지 않는다 (PR #116 리뷰 4번)
                mpath.unlink()
                print(f"  지난 실행의 {mpath.name} 지움 (이번 실행은 후보 없음)")
        alert_day = date in alert_days.get(key, set())
        if alert_day:
            print("  상시 감시 알림이 난 날 → 이 날 휴식은 학습 셈·기준선 학습에 넣지 않음")
        ev, learned[key] = apply_learning(ev, learned.get(key, 0), st, skip_day=alert_day)
        if st.learning_rests:
            n = learned[key]
            print(f"  학습 {min(n, st.learning_rests)}/{st.learning_rests}" + (" → 학습 끝, 이후 판정" if n >= st.learning_rests else " (학습 중 휴식은 알림 없음)"))
        info = workday_info(intervals, rows, ev, cfg.ibi, st, signals=sig, windows=cfg.windows)   # 하루 한 번 (판정별 수만 뒤에 다시 셈)
        if w is not None:
            day_hr, substituted = info["baseline_hr"], False
            if pd.isna(day_hr) and fallback is not None:   # 근무 시작 기준선이 없으면 IF 특징도 대체 기준선으로
                day_hr, substituted = fallback[0], pd.notna(fallback[0])
            # 대체 기준선 날의 분은 오늘 IF 주의에는 쓰고, IF 학습(_fit_iforests)에서는 뺀다 (PR #100 리뷰)
            w = w.assign(date=date, day_baseline_hr=day_hr, day_baseline_fallback=substituted)
            # 시험 날(시범)의 분과 표준 날 시험 세트(L1·L2) 구간의 분은 IF 학습에서 뺀다 (PR #106 리뷰). 주의 감시에는 쓴다
            w["test_set_minute"] = mark_test_minutes(w, spans, test_day and not args.shift_start)
        if reference is None:
            bl_today = baselines.get(key)
            cautions = if_cautions(w, bl_today, bst) if (w is not None and bl_today is not None) else []
            # 점심 경계: 시간표면 점심 시작, 라벨이면 칸을 나누는 label_lunch_at (점심 전 주의는 오전 휴식에만)
            lunch_at = (info["lunch_start"] if args.shift_start and pd.notna(info["lunch_start"])
                        else pd.Timestamp(f"{date} {st.label_lunch_at}"))
            placed, dropped = place_cautions(ev, cautions, lunch_at)
            info["if_caution_dropped"] = format_dropped(dropped)
            if cautions:
                kept = sorted(c for cs in placed.values() for c in cs)
                print("  IF 주의 (작업 중 움직임에 비해 심박이 높음, 알림 없음): "
                      + (", ".join(f"{c:%H:%M}" for c in kept) + f" → 다음 휴식 회복 규칙 기준 {bst.caution_rule_drop:.0%}"
                         if kept else "")
                      + (" · " if kept and dropped else "")
                      + (", ".join(f"{c:%H:%M}" for c, _ in dropped) + " → 휴식에 넘기지 않음 ("
                         + ", ".join(sorted({why for _, why in dropped})) + ")" if dropped else ""))
            ev = judge_personal(mark_next_rest(ev, cautions, lunch_at), bl_today, st, bst)
        # 연속 품질 보류 → 착용 안내·측정 불량(MEASUREMENT_POOR). 학습 기간에도 돈다
        poor = measurement_poor(ev, sig.beats, rows["t"].max() if len(rows) else None)
        ppath = out / f"{key}_{date}_측정불량.csv"
        if len(poor):
            report_poor(poor)
            poor.to_csv(ppath, index=False, encoding="utf-8-sig")
            print(f"  저장: {ppath}")
        elif ppath.exists():   # 다시 돌려 0건이 된 날의 지난 결과를 남기지 않는다 (상시감시.csv 와 같음)
            ppath.unlink()
            print(f"  지난 실행의 {ppath.name} 지움 (이번 실행은 착용 안내·측정 불량 없음)")
        info.update({f"n_{v}": int((ev["verdict"] == v).sum()) if len(ev) else 0 for v in VERDICTS})
        days.append({"participant": key, "date": date, **info})
        day_infos.setdefault(key, []).append(info)   # 근무일 정보의 기준선은 그날 잰 값만 (대체 값은 안 넣음)

        # 근무 종료 뒤 학습: 오늘까지의 기록으로 개인 기준선을 다시 만든다 (내일부터 씀)
        if not ev.empty:   # 휴식이 없는 날은 근무일로만 센다 (빈 표를 이어 붙이면 열이 object 가 됨)
            history.setdefault(key, []).append(ev.assign(date=date))
        work_days.setdefault(key, []).append(date)
        if w is not None:   # 학습 기간 밖 날짜는 버린다 (날마다 다시 학습해도 쌓이는 양이 늘지 않게, 결과는 같음)
            minutes[key] = keep_window_minutes(minutes.get(key, []) + [w], work_days[key], bst)
        if reference is None and learned[key] >= st.learning_rests and history.get(key):
            bl = learn_baseline(pd.concat(history[key], ignore_index=True), work_days[key],
                                minutes=pd.concat(minutes[key], ignore_index=True) if minutes.get(key) else None,
                                alert_days=sorted(alert_days.get(key, ())), settings=bst)
            if bl is not None:
                baselines[key] = bl
                print(f"  개인 기준선 학습 (근무 종료 뒤): 휴식 {bl.n_rests}개 · 칸 {bl.slot_n}"
                      + (f" · 뺀 휴식 {bl.excluded}" if bl.excluded else "")
                      + f" · β {'있음' if bl.beta else '없음'} · Σ {bl.mahal_n}개 · IF 분 수 {bl.if_minutes or '–'}")
            else:   # 학습 셈은 찼지만 학습에 쓸 휴식이 모자람 (기간 밖·알림 난 날·후보 등으로 빠짐, PR #87 리뷰)
                tr, why = training_rests(pd.concat(history[key], ignore_index=True), work_days[key],
                                         sorted(alert_days.get(key, ())), bst)
                print(f"  개인 기준선 못 만듦: 학습에 쓸 휴식 {len(tr)}개 < {bst.min_rests}개"
                      + (f" · 뺀 휴식 {why}" if why else "") + " (지금 쓰는 기준선은 그대로)")
        if ev.empty:
            print("  휴식 없음")
            continue
        report(ev)
        path = out / f"{pid or who}_{date}_휴식요약.csv"
        ev.to_csv(path, index=False, encoding="utf-8-sig")
        print(f"  저장: {path}")
    warn_unused_alert_days(alert_days, work_days)
    for who, times in sorted(cancelled.items()):
        for t in times:
            if (who, t) not in used_cancel:
                print(f"[경고] --cancelled-alert {who}:{t:%Y-%m-%dT%H:%M}: ±{CANCEL_MATCH_MIN}분 안에 상시 감시 후보가 없음 (시각·작업자 확인)")
    if days:
        path = out / "근무일.csv"
        pd.DataFrame(days, columns=["participant", "date", *DAY_COLUMNS]).to_csv(path, index=False, encoding="utf-8-sig")
        print(f"\n근무일 정보: {path}")
    if baselines:
        bdir = out / "개인기준선"
        bdir.mkdir(exist_ok=True)
        # 그림(baseline_viewer.py)이 판정과 같은 기준으로 그리도록 이번 실행의 설정을 남긴다 (PR #122 리뷰 6번)
        path = out / "판정설정.yaml"
        path.write_text(yaml.safe_dump({"recovery": _plain(asdict(st)), "baseline": _plain(asdict(bst))},
                                       allow_unicode=True, sort_keys=False), encoding="utf-8")
        for key, bl in baselines.items():
            path = bdir / f"{key}.yaml"
            path.write_text(yaml.safe_dump(bl.to_dict(), allow_unicode=True, sort_keys=False), encoding="utf-8")
            print(f"개인 기준선: {path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

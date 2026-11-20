"""회복탄력성 분석 실행.

사용 예 (Analysis 폴더에서, venv 활성화 후):
    python analyze.py data/2026-11-10
    python analyze.py data/test --config config.test.yaml --no-excel
"""
from __future__ import annotations

import argparse
import sys
from collections import defaultdict
from pathlib import Path

import numpy as np
import pandas as pd

from resilience.config import SetOverride, apply_label_fixes, find_participant, load_config
from resilience.excel import write_sets
from resilience.ibi import apply_filters, extract_beats
from resilience.loader import Recording, load_csv, merge_recordings
from resilience.metrics import acc_std_bins, anchor_recovery, hr_series, load_hrr_pct, segment_summary, set_metrics
from resilience.plots import plot_overview, plot_set
from resilience.sets import find_blocks, find_sets

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

SUMMARY_COLS = [
    "set_id", "participant", "day", "set_no", "date", "start_time", "end_time", "labels_complete",
    "battery_start", "battery_end",
    "wear_connected_ratio", "usable_hr_ratio", "recovery_ibi_ratio", "recovery_ibi_ratio_valid",
    "baseline_hr", "baseline_hr_source", "baseline_hr_ibi", "load_block_s", "load_move_s", "load_peak_hr", "load_peak_time",
    "load_peak_source", "load_peak_hr_watch", "load_peak_hr_ibi", "hr_first_after_stop_s", "recovery_1min_hr",
    "recovery_1min_hr_ibi", "hrr60", "hrr60_frac", "load_hrr_pct", "recovery_3min_hr", "hr_drop_1to3min",
    "baseline_rmssd", "recovery_rmssd", "rmssd_recovery_ratio", "recovery_target_hr", "recovery_time_s",
    "recovery_start", "rest_anchor_offset_s", "baseline_from",
    "baseline_rmssd_pairs", "recovery_rmssd_pairs", "baseline_ibi_ratio_valid",
    "baseline_acc10s_std_median", "recovery_acc10s_std_median", "recovery_acc10s_moving_bins",
    "notes", "source",
]


def merge_summary(old: pd.DataFrame, new: pd.DataFrame,
                  ran_files: dict[tuple[str, str], set[str]]) -> tuple[pd.DataFrame, list[str]]:
    """예전 세트요약(old)에 이번 결과(new)를 합친다.

    빼는 예전 행: 같은 세트 ID, 또는 이번에 읽은 (참가자, 날짜)에서 나왔고 그 행의 원본 CSV 를 이번에
    모두 다시 읽은 행. 일차·ID 가 바뀌거나(11-11 P2 D1 재시작) 세트가 0개가 된 날의 예전 행이 남지 않게 한다.
    원본 CSV 중 이번에 안 읽은 파일이 있으면 지우지 않고 알린다 (하루치 CSV 중 하나만 다시 돌린 경우).
    """
    msgs = []
    drop = old["set_id"].isin(new["set_id"])
    for i, r in old.iterrows():
        files = ran_files.get((str(r["participant"]), str(r["date"])))
        if files is None or drop[i]:
            continue
        src = {s.strip() for s in str(r.get("source", "")).split(";") if s.strip()}
        if src <= files:
            drop[i] = True
        else:
            msgs.append(f"[경고] 세트요약 {r['set_id']}: 원본 중 이번에 읽지 않은 파일({', '.join(sorted(src - files))})이 있어 "
                        f"그대로 둠. 그날 CSV 를 모두 넣고 다시 돌리세요")
    merged = pd.concat([old[~drop], new.astype(object)], ignore_index=True) if len(new) else old[~drop].copy()
    return merged, msgs


def collect_csvs(inputs: list[str]) -> list[Path]:
    files = []
    for p in map(Path, inputs):
        if p.is_dir():
            files += sorted(p.rglob("*.csv"))
        elif p.suffix.lower() == ".csv" and p.exists():
            files.append(p)
        else:
            print(f"[경고] 입력 없음: {p}")
    return files


def split_by_day(rec: Recording) -> dict[str, Recording]:
    out = {}
    for d, g in rec.rows.groupby(rec.rows["t"].dt.date):
        out[d.isoformat()] = Recording(rec.paths, rec.meta, g.reset_index(drop=True))
    return out


def assign_ids(sets, pid, day, tag, overrides: list[SetOverride], used: set[str]):
    """세트 → 세트 ID. set_overrides 로 '제외'한 세트는 None, ID 를 지정한 세트는 그 ID.
    나머지는 제외·지정 세트를 빼고 순서대로 1, 2, 3 … (중단·재수집이 있어도 뒤 세트 번호가 맞게)."""
    ids: dict[int, str | None] = {}
    n = 0
    for s in sets:
        hits = [o for o in overrides if s.covers(o.at)]
        if len(hits) > 1:
            raise ValueError(f"set_overrides 여러 줄이 같은 세트({s.start:%H:%M})에 걸림: {[o.text for o in hits]}")
        if hits:
            used.add(hits[0].text)
            ids[s.number] = None if hits[0].exclude else hits[0].action
            continue
        n += 1
        ids[s.number] = f"{pid}_{day}_{n}" if pid and day else f"{tag}_{n}"
    return ids


def fmt_pct(v):
    return "–" if v is None or (isinstance(v, float) and np.isnan(v)) else f"{v:.0%}"


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="갤럭시워치 CSV → 세트 분할 → 회복 지표 → 현황판")
    ap.add_argument("inputs", nargs="+", help="CSV 파일 또는 폴더 (하위 폴더 포함)")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    ap.add_argument("--no-excel", action="store_true", help="현황판에 쓰지 않고 결과만 출력")
    ap.add_argument("--no-plots", action="store_true", help="그래프 저장 안 함")
    args = ap.parse_args(argv)

    cfg = load_config(args.config)
    files = collect_csvs(args.inputs)
    if not files:
        print("처리할 CSV 없음")
        return 1

    # (참가자 또는 워치, 날짜) 단위로 묶기
    groups: dict[tuple[str, str], list[Recording]] = defaultdict(list)
    who_mapped: dict[str, str | None] = {}
    for f in files:
        print(f"읽는 중: {f}")
        rec = load_csv(f)
        pid = find_participant(cfg, rec.meta, f.name)
        who = pid or (rec.meta.get("device_id") or f.stem)
        who_mapped[who] = pid
        if pid is None:
            print(f"  [경고] 참가자 매핑 없음 (device_id='{rec.meta.get('device_id', '')}') → config participants 확인")
        for day, part in split_by_day(rec).items():
            groups[(who, day)].append(part)

    cfg.reports_dir.mkdir(parents=True, exist_ok=True)
    all_results = []
    used_overrides: set[str] = set()
    seen_groups: set[tuple[str, str]] = set()
    ran_files: dict[tuple[str, str], set[str]] = {}

    for (who, date), recs in sorted(groups.items()):
        rec = merge_recordings(recs)
        rows = rec.rows
        pid = who_mapped[who]  # 보정 고르기 전에 이 묶음의 참가자로 (전에는 직전 묶음 참가자 보정이 적용됐음)
        # 세트가 0개여도 기록 (세트요약 정리용). 같은 사람이 같은 날 워치 두 대로 찍어 묶음이 둘이면 합친다
        ran_files.setdefault((pid or who, date), set()).update(p.name for p in rec.paths)
        day = cfg.day_for(pid, date)
        seen_groups.add((pid or "", date))
        tag = f"{pid or 'P?'}_{day or date}"
        print(f"\n=== {who} · {date} ({tag}) · {len(rows):,}줄 ===")
        if day is None:
            print(f"  [경고] 날짜 {date} 의 일차 매핑 없음 → config days 확인")
        rows, applied = apply_label_fixes(rows, cfg.label_fixes, pid, date)
        fixes = [f for f, _ in applied]
        for f, n in applied:
            print(f"  [라벨 보정] {f.start:%H:%M:%S}–{f.end:%H:%M:%S} → '{f.label}' ({n:,}줄, config label_fixes)")

        beats = apply_filters(extract_beats(rows), **cfg.ibi)
        hr = hr_series(rows)
        acc = acc_std_bins(rows, cfg.accel["bin_s"], cfg.accel["min_samples"])
        blocks = find_blocks(rows, cfg.quality["label_break_s"])
        out_dir = cfg.reports_dir / date

        print("  블록:")
        for blk in blocks:
            memo = f"  메모: {', '.join(blk.memos)}" if blk.memos else ""
            # 끝은 마지막 라벨 줄 시각. 라벨을 끈 뒤 다음 블록까지 1분 넘게 비면 그 길이를 따로 적는다 (11-18: 오전 기준선 뒤
            # 라벨을 껐는데 끝을 다음 블록 시작으로 찍어 15:15까지 이어진 것처럼 보였음)
            on_s = (blk.last_row - blk.start).total_seconds()
            off_s = (blk.end - blk.last_row).total_seconds()
            off = f" · 뒤로 라벨 없음 {off_s / 60:.0f}분" if off_s > 60 else ""
            print(f"    {blk.start:%H:%M:%S}–{blk.last_row:%H:%M:%S} {blk.label} ({int(on_s)}초{off}){memo}")

        seg = segment_summary(rows, beats, blocks, cfg)
        safe_who = "".join(ch if ch.isalnum() or ch in "-_" else "_" for ch in who)
        seg_path = out_dir / f"구간요약_{pid or safe_who}.csv"
        seg_path.parent.mkdir(parents=True, exist_ok=True)
        seg.to_csv(seg_path, index=False, encoding="utf-8-sig")
        print("  구간별 품질 (IBI 비율: status·범위 / ±20%까지):")
        for _, r in seg.iterrows():
            print(f"    {r['start']}–{r['end']} {r['block']:<8} {r['part']:<8} 착용·연결 {fmt_pct(r['wear_connected_ratio'])}"
                  f"  HR {fmt_pct(r['usable_hr_ratio'])}  IBI {fmt_pct(r['ibi_ratio_status_range'])}"
                  f" / {fmt_pct(r['ibi_ratio_valid'])} ({r['ibi_beats']}박)  가속도SD 중앙 {r['acc10s_std_median']}")

        sets, notes = find_sets(blocks, cfg.labels, cfg.windows)
        sets = [anchor_recovery(rows, s, cfg) for s in sets]  # 회복 시작 = 걷기 멈춘 시각 (C안)
        for n in notes:
            print(f"  [참고] {n}")

        if not args.no_plots:
            plot_overview(out_dir / f"overview_{pid or safe_who}.png", f"{who} · {date}",
                          f"세트 {len(sets)}개 · 파일: {', '.join(p.name for p in rec.paths)}",
                          rows, beats, hr, acc, blocks, cfg.accel["movement_std"])

        if not sets:
            print(f"  세트 없음 (부하 블록 {cfg.labels['load']} 이 없음)")
            continue

        ovr = [o for o in cfg.set_overrides if pid and o.pid == pid and o.date == date]
        ids = assign_ids(sets, pid, day, tag, ovr, used_overrides)
        by_no = {s.number: s for s in sets}
        for s in sets:
            set_id = ids[s.number]
            if set_id is None:
                print(f"  [제외] {s.start:%H:%M:%S}–{s.end:%H:%M:%S} 세트 (config set_overrides) → 요약·현황판에 쓰지 않음")
                continue
            m = set_metrics(rows, beats, s, cfg)
            touched = [f for f in fixes if f.start < s.end and f.end > s.start]
            if touched:
                fx = ", ".join(f"{f.start:%H:%M:%S}–{f.end:%H:%M:%S} {f.label}" for f in touched)
                m["notes"] = " / ".join(x for x in [m["notes"], f"라벨 보정: {fx}"] if x)
            if s.baseline_from:
                src = ids.get(s.baseline_from)
                m["baseline_from"] = src or f"제외한 세트({by_no[s.baseline_from].start:%H:%M})"
            else:
                m["baseline_from"] = ""
            _, set_day, set_no = set_id.rsplit("_", 2)
            hrr60 = m["load_peak_hr"] - m["recovery_1min_hr"]
            ratio = m["recovery_rmssd"] / m["baseline_rmssd"] if m["baseline_rmssd"] else np.nan
            hrr_pct = load_hrr_pct(m["load_peak_hr"], m["baseline_hr"],
                                   cfg.birth_years.get(pid) if pid else None, s.start.year)
            res = {"set_id": set_id, "participant": pid or who, "day": set_day if pid else (day or ""),
                   "set_no": int(set_no), "hrr60": hrr60, "rmssd_recovery_ratio": ratio, "load_hrr_pct": hrr_pct,
                   # '작업 뒤' 세트(부하 블록 ≥ after_work_load_s, 긴 작업 세트·과부하 날): 현황판 D열 '작업 뒤', 같은 날 표준 부분 대비
                   "after_work": bool(m["load_block_s"] >= float(cfg.windows.get("after_work_load_s", 600))),
                   "source": "; ".join(p.name for p in rec.paths),
                   # 현황판에 쓰는 세트: 참가자·일차가 정해졌거나, set_overrides 로 ID 를 직접 지정한 세트
                   "_mapped": bool(pid) and (day is not None or not set_id.startswith(f"{tag}_")), **m}
            all_results.append(res)
            print(f"  세트 {set_id}: {m['start_time']}–{m['end_time']} 라벨완전 {m['labels_complete']}"
                  f" | 착용·연결 {fmt_pct(m['wear_connected_ratio'])} HR {fmt_pct(m['usable_hr_ratio'])}"
                  f" 회복IBI {fmt_pct(m['recovery_ibi_ratio'])}"
                  f" | 부하 {m['load_move_s']:.0f}초 (블록 {m['load_block_s']:.0f}초)"
                  f" | HR 기준선 {m['baseline_hr']:.1f} 최고 {m['load_peak_hr']:.1f}{'(IBI)' if m['load_peak_source'] == 'ibi' else ''}"
                  f"{'' if np.isnan(hrr_pct) else f' (%HRR {hrr_pct:.0f}%)'}"
                  f" 1분 {m['recovery_1min_hr']:.1f} 3분 {m['recovery_3min_hr']:.1f}"
                  f" | RMSSD {m['baseline_rmssd']:.1f}→{m['recovery_rmssd']:.1f} | 회복 소요 {'–' if np.isnan(m['recovery_time_s']) else f"{m['recovery_time_s']:.0f}"}초")
            if m["notes"]:
                print(f"    참고: {m['notes']}")
            if not args.no_plots:
                plot_set(out_dir / f"{set_id}.png", f"{set_id} · {date} {m['start_time']}",
                         rows, beats, hr, acc, blocks, s, m, cfg.accel["movement_std"])

    for o in cfg.set_overrides:
        if (o.pid, o.date) in seen_groups and o.text not in used_overrides:
            print(f"[경고] set_overrides '{o.text}': 그 시각에 걸리는 세트가 없음 (시각·날짜 확인)")

    summary_path = cfg.reports_dir / "세트요약.csv"
    if all_results or (summary_path.exists() and ran_files):
        new = (pd.DataFrame(all_results)[SUMMARY_COLS] if all_results else pd.DataFrame(columns=SUMMARY_COLS)).round(3)
        if summary_path.exists():
            old = pd.read_csv(summary_path, encoding="utf-8-sig", dtype=str, keep_default_na=False)
            new, msgs = merge_summary(old, new, ran_files)
            for msg in msgs:
                print(msg)
        new = new.sort_values("set_id", kind="stable")
        new.to_csv(summary_path, index=False, encoding="utf-8-sig", float_format="%.3f")
        print(f"\n세트 요약: {summary_path}")

    if all_results:
        to_write = [r for r in all_results if r["_mapped"]]
        skipped = [r["set_id"] for r in all_results if not r["_mapped"]]
        if skipped:
            print(f"매핑이 없어 현황판에 쓰지 않은 세트: {', '.join(skipped)}")
        dup = pd.Series([r["set_id"] for r in to_write]).duplicated()
        if dup.any():
            print("[오류] 같은 세트 ID 가 두 번 나옴 — 현황판에 쓰지 않음")
            return 2
        if args.no_excel:
            print("--no-excel: 현황판에 쓰지 않음")
        elif to_write:
            written = write_sets(cfg.workbook, to_write, cfg.excel["sheet"], cfg.excel["header_row"],
                                 cfg.excel["first_row"], cfg.reports_dir / "backup",
                                 main_days=tuple(cfg.excel["main_days"]), skip_days=tuple(cfg.excel["skip_days"]))
            print(f"현황판 기입 ({cfg.workbook.name}): {', '.join(written) or '없음'}")
    else:
        print("\n세트 없음 — 현황판은 바꾸지 않음")
    print(f"그래프·요약: {cfg.reports_dir}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

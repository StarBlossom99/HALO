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

from resilience.config import find_participant, load_config
from resilience.excel import write_sets
from resilience.ibi import apply_filters, extract_beats
from resilience.loader import Recording, load_csv, merge_recordings
from resilience.metrics import acc_std_bins, hr_series, segment_summary, set_metrics
from resilience.plots import plot_overview, plot_set
from resilience.sets import find_blocks, find_sets

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

SUMMARY_COLS = [
    "set_id", "participant", "day", "set_no", "date", "start_time", "end_time", "labels_complete",
    "battery_start", "battery_end",
    "wear_connected_ratio", "usable_hr_ratio", "recovery_ibi_ratio", "recovery_ibi_ratio_valid",
    "baseline_hr", "load_peak_hr", "load_peak_time", "recovery_1min_hr", "hrr60",
    "baseline_rmssd", "recovery_rmssd", "rmssd_recovery_ratio", "recovery_time_s",
    "baseline_rmssd_pairs", "recovery_rmssd_pairs", "baseline_ibi_ratio_valid",
    "baseline_acc10s_std_median", "recovery_acc10s_std_median", "recovery_acc10s_moving_bins",
    "notes", "source",
]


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

    for (who, date), recs in sorted(groups.items()):
        rec = merge_recordings(recs)
        rows = rec.rows
        pid = who_mapped[who]
        day = cfg.days.get(date)
        tag = f"{pid or 'P?'}_{day or date}"
        print(f"\n=== {who} · {date} ({tag}) · {len(rows):,}줄 ===")
        if day is None:
            print(f"  [경고] 날짜 {date} 의 일차 매핑 없음 → config days 확인")

        beats = apply_filters(extract_beats(rows), **cfg.ibi)
        hr = hr_series(rows)
        acc = acc_std_bins(rows, cfg.accel["bin_s"], cfg.accel["min_samples"])
        blocks = find_blocks(rows)
        out_dir = cfg.reports_dir / date

        print("  블록:")
        for blk in blocks:
            memo = f"  메모: {', '.join(blk.memos)}" if blk.memos else ""
            print(f"    {blk.start:%H:%M:%S}–{blk.end:%H:%M:%S} {blk.label} ({int(blk.duration_s)}초){memo}")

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
        for n in notes:
            print(f"  [참고] {n}")

        if not args.no_plots:
            plot_overview(out_dir / f"overview_{pid or safe_who}.png", f"{who} · {date}",
                          f"세트 {len(sets)}개 · 파일: {', '.join(p.name for p in rec.paths)}",
                          rows, beats, hr, acc, blocks, cfg.accel["movement_std"])

        if not sets:
            print("  세트 없음 (안정 앉음 → 기타[중량계단] → 휴식 순서의 블록이 없음)")
            continue

        for s in sets:
            m = set_metrics(rows, beats, s, cfg)
            set_id = f"{pid}_{day}_{s.number}" if pid and day else f"{tag}_{s.number}"
            hrr60 = m["load_peak_hr"] - m["recovery_1min_hr"]
            ratio = m["recovery_rmssd"] / m["baseline_rmssd"] if m["baseline_rmssd"] else np.nan
            res = {"set_id": set_id, "participant": pid or who, "day": day or "", "set_no": s.number,
                   "hrr60": hrr60, "rmssd_recovery_ratio": ratio,
                   "source": "; ".join(p.name for p in rec.paths), "_mapped": bool(pid and day), **m}
            all_results.append(res)
            print(f"  세트 {set_id}: {m['start_time']}–{m['end_time']} 라벨완전 {m['labels_complete']}"
                  f" | 착용·연결 {fmt_pct(m['wear_connected_ratio'])} HR {fmt_pct(m['usable_hr_ratio'])}"
                  f" 회복IBI {fmt_pct(m['recovery_ibi_ratio'])}"
                  f" | HR 기준선 {m['baseline_hr']:.1f} 최고 {m['load_peak_hr']:.1f} 1분 {m['recovery_1min_hr']:.1f}"
                  f" | RMSSD {m['baseline_rmssd']:.1f}→{m['recovery_rmssd']:.1f} | 회복 {m['recovery_time_s']}초")
            if m["notes"]:
                print(f"    참고: {m['notes']}")
            if not args.no_plots:
                plot_set(out_dir / f"{set_id}.png", f"{set_id} · {date} {m['start_time']}",
                         rows, beats, hr, acc, blocks, s, m, cfg.accel["movement_std"])

    if all_results:
        summary_path = cfg.reports_dir / "세트요약.csv"
        new = pd.DataFrame(all_results)[SUMMARY_COLS].round(3)
        if summary_path.exists():
            old = pd.read_csv(summary_path, encoding="utf-8-sig", dtype=str, keep_default_na=False)
            old = old[~old["set_id"].isin(new["set_id"])]
            new = pd.concat([old, new.astype(object)], ignore_index=True)
        new = new.sort_values("set_id", kind="stable")
        new.to_csv(summary_path, index=False, encoding="utf-8-sig", float_format="%.3f")
        print(f"\n세트 요약: {summary_path}")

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
                                 cfg.excel["first_row"], cfg.reports_dir / "backup")
            print(f"현황판 기입 ({cfg.workbook.name}): {', '.join(written) or '없음'}")
    else:
        print("\n세트 없음 — 현황판은 바꾸지 않음")
    print(f"그래프·요약: {cfg.reports_dir}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

"""신호 품질 지도 실행 — step-plan 13단계 '신호 품질'(SQI 는 ①·③ 구간에서 계산·기록만).

원시 PPG 를 보내는 구간(시작 기준선·휴식 창)을 짧은 창으로 밀며 창마다 신호 품질을 매기고, 구간마다 요약한다.
정의는 anomaly/quality.py, 박동 검출은 resilience/ppg.py. 판정·현황판에는 쓰지 않고 결과는 reports/signal_quality/ 에만 쓴다.

구간을 정하는 방법은 recovery_events.py 와 같다 (라벨 기본, --shift-start 면 시간표).
  - 기준선: BASELINE 구간 전체
  - 휴식: 휴식 창(T − 2분 ~ T + 7분, 라벨이면 블록 끝까지)과, 그 안의 채점 구간(회복 시작 ~ +5분 10초, recovery_events 와 같음)

출력
  <P>_<날짜>_창품질.csv   창 하나 = 1행 (kind, no 로 구간 구분)
  구간품질.csv            구간 하나 = 1행. 휴식은 recovery_events 의 판정·보류 이유·유효 IBI 와 채점 구간 덮임 비율을 같이 둔다
                          (score_cover_ibi_fixed60 = 지금처럼 1분 칸 통째로 볼 때, score_cover_ibi = 슬라이딩, score_cover_ppg = PPG 창)
    유효 박동 비율 열 (문서에 숫자를 옮길 때는 열 이름과 '참가자별 평균' 같은 집계 방식을 같이 적는다, 11-19)
      ibi_valid_ratio        구간 전체 삼성 IBI 박동 중 유효(status 0·300~2000ms·직전 대비 ±20%) 비율
      ppg_valid_ratio        구간 전체 PPG 박동(간격이 있는 박동, 조각 첫 박동 제외) 중 유효(300~2000ms·±20%) 비율
      recovery_ibi_valid_ratio  휴식만: 채점 구간(회복 시작 ~ +5분 10초) 삼성 유효 IBI 비율 = 휴식 요약 값, 70% 미만이면 보류
      score_ppg_valid_ratio  휴식만: 같은 채점 구간의 PPG 유효 박동 비율

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python signal_quality.py data/2026-11-12 data/2026-11-13 data/2026-11-16
  .\\.venv\\Scripts\\python signal_quality.py data/2026-11-16 --win 60 --step 10
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import pandas as pd

from analyze import collect_csvs
from anomaly.quality import SUMMARY_COLUMNS, QualitySettings, quality_map, summarize
from anomaly.recovery import RecoverySettings, day_signals, recovery_events, rests_from_labels, rests_from_schedule
from anomaly.schedule import BASELINE
from resilience.config import load_config
from resilience.ppg import detect_beats, ppg_samples
from window_features import add_schedule_args, check_schedule_args, day_intervals, iter_days

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

INTERVAL_COLUMNS = ["participant", "date", "kind", "no", "start", "end", "seconds", *SUMMARY_COLUMNS,
                    "ibi_valid_ratio", "ppg_valid_ratio",
                    "verdict", "hold_reason", "recovery_ibi_valid_ratio", "score_ppg_valid_ratio", "score_start", "score_s",
                    "score_cover_ppg", "score_cover_ibi", "score_cover_ibi_fixed60"]


def ibi_valid_ratio(beats, a, b) -> float:
    """[a, b) 삼성 IBI 박동 중 유효 비율 (박동이 없으면 NaN)."""
    w = beats[(beats["t"] >= a) & (beats["t"] < b)]
    return float(w["valid"].mean()) if len(w) else float("nan")


def ppg_valid_ratio(ppg, a, b) -> float:
    """[a, b) PPG 박동 중 간격이 있는 박동(조각 첫 박동 제외)의 유효 비율 (없으면 NaN)."""
    w = ppg[(ppg["t"] >= a) & (ppg["t"] < b) & ppg["ppi"].notna()]
    return float(w["valid"].astype(bool).mean()) if len(w) else float("nan")


def _pct(v) -> str:
    return "–" if v is None or pd.isna(v) else f"{v:.0%}"


def day_quality(rows, intervals, rests, ev, sig, qs: QualitySettings):
    """하루의 (창 표, 구간 행 목록). ev = recovery_events 결과(휴식 순서가 rests 와 같음).
    PPG 박동은 구간마다 따로 검출한다 (폰도 휴식 창·기준선마다 처리하고, 값 뜀 기준이 구간 중앙값이다).
    채점 구간은 그 휴식 창에서 검출한 박동을 잘라 쓴다."""
    targets = [("BASELINE", i + 1, iv.start, iv.end) for i, iv in
               enumerate(sorted((iv for iv in intervals if iv.segment == BASELINE), key=lambda iv: iv.start))]
    targets += [("REST", i + 1, r.lo, r.hi) for i, r in enumerate(rests)]
    maps, items = [], []
    for kind, no, a, b in targets:
        ppg = detect_beats(ppg_samples(rows, a, b))
        qm = quality_map(rows, a, b, sig.beats, sig.hr, qs, ppg_beats=ppg)
        item = {"kind": kind, "no": no, "start": a, "end": b, "seconds": (b - a) / pd.Timedelta(seconds=1),
                **summarize(qm, a, b, sig.beats, qs),
                "ibi_valid_ratio": ibi_valid_ratio(sig.beats, a, b), "ppg_valid_ratio": ppg_valid_ratio(ppg, a, b)}
        if kind == "REST" and len(ev) >= no:
            e = ev.iloc[no - 1]
            item.update(verdict=e["verdict"], hold_reason=e["hold_reason"],
                        recovery_ibi_valid_ratio=e["recovery_ibi_valid_ratio"])
            if pd.notna(e["recovery_start"]) and pd.notna(e["scored_s"]) and e["scored_s"] >= qs.win_s:
                sa = e["recovery_start"]
                sb = sa + pd.Timedelta(seconds=float(e["scored_s"]))
                sq = quality_map(rows, sa, sb, sig.beats, sig.hr, qs, ppg_beats=ppg)
                s = summarize(sq, sa, sb, sig.beats, qs)
                item.update(score_start=sa, score_s=float(e["scored_s"]), score_cover_ppg=s["cover_ppg"],
                            score_ppg_valid_ratio=ppg_valid_ratio(ppg, sa, sb),
                            score_cover_ibi=s["cover_ibi"], score_cover_ibi_fixed60=s["cover_ibi_fixed60"])
        items.append(item)
        if not qm.empty:
            maps.append(qm.assign(kind=kind, no=no))
    qmap = pd.concat(maps, ignore_index=True) if maps else pd.DataFrame()
    return qmap, items


def report(items: list[dict]) -> None:
    for it in items:
        name = "기준선" if it["kind"] == "BASELINE" else f"휴식 {it['no']}"
        line = (f"    {name:<6} {it['start']:%H:%M:%S}–{it['end']:%H:%M:%S} 창 {it['win_n']} · 좋은 창 PPG {_pct(it['good_ppg_ratio'])}"
                f" / IBI {_pct(it['good_ibi_ratio'])} · 덮임 IBI 1분 칸 {_pct(it['cover_ibi_fixed60'])} → 슬라이딩"
                f" {_pct(it['cover_ibi'])} · PPG {_pct(it['cover_ppg'])}")
        if it["kind"] == "REST":
            line += (f" | 채점 구간 IBI 1분 칸 {_pct(it.get('score_cover_ibi_fixed60'))} → 슬라이딩"
                     f" {_pct(it.get('score_cover_ibi'))} · PPG {_pct(it.get('score_cover_ppg'))}"
                     f" · 판정 {it.get('verdict') or '(비움)'}{' / ' + it['hold_reason'] if it.get('hold_reason') else ''}")
        if it["top_reasons"]:
            line += f" · [PPG 나쁨] {it['top_reasons']}"
        print(line)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="갤럭시워치 CSV → 신호 품질 지도 (기준선·휴식 창)")
    ap.add_argument("inputs", nargs="+", help="CSV 파일 또는 폴더 (하위 폴더 포함)")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    add_schedule_args(ap)
    ap.add_argument("--win", type=int, default=QualitySettings().win_s, help="창 길이 초 (기본 %(default)s)")
    ap.add_argument("--step", type=int, default=QualitySettings().step_s, help="창 이동 초 (기본 %(default)s)")
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/signal_quality)")
    args = ap.parse_args(argv)
    check_schedule_args(ap, args)
    if args.win <= 0 or args.step <= 0:
        ap.error("--win, --step 은 1 이상")

    cfg = load_config(args.config)
    files = collect_csvs(args.inputs)
    if not files:
        print("처리할 CSV 없음")
        return 1
    qs = QualitySettings(win_s=args.win, step_s=args.step, walk_std=float(cfg.windows.get("walk_std", 300)))
    st = RecoverySettings()
    out = Path(args.out) if args.out else cfg.reports_dir / "signal_quality"
    out.mkdir(parents=True, exist_ok=True)
    print(f"창 {qs.win_s}초 · 이동 {qs.step_s}초")

    all_items = []
    for who, pid, date, rec, rows in iter_days(cfg, files):
        intervals, rows, _, _ = day_intervals(cfg, args, date, rows, pid)
        rests = rests_from_schedule(intervals) if args.shift_start else rests_from_labels(intervals, st)
        sig = day_signals(rows, cfg.ibi)
        by = cfg.birth_years.get(pid) if pid else None
        ev = recovery_events(rows, rests, intervals, cfg.ibi, cfg.windows, birth_year=by, settings=st, signals=sig,
                             accel_cfg=cfg.accel)
        qmap, items = day_quality(rows, intervals, rests, ev, sig, qs)
        if not items:
            print("  기준선·휴식 구간 없음")
            continue
        report(items)
        for it in items:
            it.update(participant=pid or who, date=date)
        all_items.extend(items)
        if not qmap.empty:
            path = out / f"{pid or who}_{date}_창품질.csv"
            qmap.to_csv(path, index=False, encoding="utf-8-sig")
            print(f"  저장: {path}")
    if not all_items:
        return 0
    df = pd.DataFrame(all_items).reindex(columns=INTERVAL_COLUMNS)
    path = out / "구간품질.csv"
    df.to_csv(path, index=False, encoding="utf-8-sig")
    rest = df[df["kind"] == "REST"]
    if len(rest):
        med = rest[["score_cover_ibi_fixed60", "score_cover_ibi", "score_cover_ppg"]].median()
        print(f"\n휴식 {len(rest)}개 채점 구간 덮임 중앙값: IBI 1분 칸 {_pct(med.iloc[0])} → 슬라이딩 {_pct(med.iloc[1])}"
              f" · PPG {_pct(med.iloc[2])}")
        hold = rest[rest["verdict"] == "보류"]
        if len(hold):
            print(f"보류 {len(hold)}개 중 PPG 창 덮임 70% 이상: {int((hold['score_cover_ppg'] >= 0.7).sum())}개")
    print(f"구간 품질: {path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

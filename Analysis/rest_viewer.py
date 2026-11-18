"""휴식 보기 그림 — 휴식 하나를 그림 한 장으로 (신호·박동·심박·가속도·창 품질·판정 시점).

판정에 쓰는 값이 어디서 나왔는지 눈으로 확인하는 디버깅 도구다. 멘토 SQA 도구(2026-11-18 받음, 저장소 밖)의
'창을 밀며 파형·지표 보기'를 참고했고, tkinter 화면 대신 PNG 로 reports/rest_viewer/ 에 저장한다.

그림 5단 (위에서부터)
  1. 필터한 PPG(0.5–4Hz)와 검출한 박동 피크 (유효 = 진한 점, ±20%·범위에서 떨어짐 = 흐린 점)
  2. 심박: 워치 HR(status 1), PPG 박동 심박(5박 중앙값), 삼성 IBI 심박(유효 박동)
  3. 박동 간격: 삼성 유효 IBI, PPG 유효 PPI (버린 값은 흐리게)
  4. 2초 가속도 SD 와 걷기 기준(config windows.walk_std)
  5. 창 품질 띠: 그 초를 덮은 좋은 창이 있으면 진하게 (PPG 줄 / 삼성 IBI 줄)
세로선: 휴식 시각 T, 회복 시작, +1분, +3분. 채점 구간(회복 시작 ~ +5분 10초)은 옅게 칠한다.
--zoom 을 주면 회복 시작 −10초 ~ +30초를 확대한 그림을 하나 더 그린다 (멈춘 직후 박동이 잡히는지).

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python rest_viewer.py data/2026-11-16
  .\\.venv\\Scripts\\python rest_viewer.py data/2026-11-16 --participant P4 --rest 3 --zoom
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import matplotlib.dates as mdates
import matplotlib.pyplot as plt
import numpy as np
import pandas as pd

from analyze import collect_csvs
from anomaly.quality import QualitySettings, quality_map, summarize
from anomaly.recovery import RecoverySettings, day_signals, recovery_events, rests_from_labels, rests_from_schedule
from resilience.config import load_config
from resilience.metrics import acc_std_bins
from resilience.plots import ACCENT, GRID, INK, INK2, MUTED, SERIES, SURFACE, WIN_REC, _break_gaps
from resilience.ppg import detect_beats, filtered_signal, ppg_hr, ppg_samples
from window_features import add_schedule_args, check_schedule_args, day_intervals, iter_days

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")


def _f(v, spec: str = ".0f") -> str:
    return "–" if v is None or pd.isna(v) else format(v, spec)


def _cover_strip(qm: pd.DataFrame, a, b, col: str) -> tuple[pd.DatetimeIndex, np.ndarray]:
    n = int((b - a) / pd.Timedelta(seconds=1))
    cov = np.zeros(n, dtype=bool)
    for s0, s1 in qm.loc[qm[col].astype(bool), ["start", "end"]].itertuples(index=False):
        cov[max(0, int((s0 - a).total_seconds())):min(n, int((s1 - a).total_seconds()))] = True
    return pd.date_range(a, periods=n, freq="1s"), cov


def draw_rest(path: Path, title: str, rows, a, b, ev: pd.Series, sig, ppg, qm, walk_std: float,
              subtitle: str = "") -> None:
    s = ppg_samples(rows, a, b)
    y = filtered_signal(s)
    pb = ppg[(ppg["t"] >= a) & (ppg["t"] < b)]
    hr = sig.hr[(sig.hr["t"] >= a) & (sig.hr["t"] < b)]
    ib = sig.beats[(sig.beats["t"] >= a) & (sig.beats["t"] < b)]
    acc = acc_std_bins(rows[(rows["t"] >= a) & (rows["t"] < b)], 2, 5)

    fig, ax = plt.subplots(5, 1, figsize=(13, 10), sharex=True,
                           gridspec_kw={"height_ratios": [2.2, 2.4, 2.4, 1.3, 0.7], "hspace": 0.12})
    ax_p, ax_h, ax_i, ax_a, ax_q = ax

    # 1. PPG
    yt, yv = _break_gaps(pd.Series(y.index), pd.Series(y.to_numpy()), 0.5)
    ax_p.plot(yt, yv, color=INK2, lw=0.5)
    if len(pb) and len(y.dropna()):
        yy = np.interp(pb["t"].astype("int64"), y.dropna().index.astype("int64"), y.dropna().to_numpy())
        v = pb["valid"].to_numpy(dtype=bool)
        ax_p.scatter(pb["t"][v], yy[v], s=7, color=ACCENT, lw=0, label=f"유효 박동 {int(v.sum())}", zorder=3)
        ax_p.scatter(pb["t"][~v], yy[~v], s=7, color=MUTED, lw=0, label=f"버린 박동 {int((~v).sum())}", zorder=3)
    lim = np.nanpercentile(np.abs(y.to_numpy()), 98) if y.notna().any() else 1   # 남은 큰 흔들림이 척도를 먹지 않게
    ax_p.set_ylim(-1.3 * lim, 1.3 * lim)
    ax_p.set_yticks([])
    ax_p.set_ylabel("필터한 PPG")

    # 2. 심박
    hu = hr[hr["usable"]]
    ht, hv = _break_gaps(hu["t"], hu["hr_device"], 5)
    ax_h.plot(ht, hv, color=SERIES, lw=1.4, marker="o", ms=2, label="워치 HR")
    ph = ppg_hr(pb)
    if len(ph):
        pt_, pv_ = _break_gaps(pd.Series(ph.index), pd.Series(ph.to_numpy()), 5)
        ax_h.plot(pt_, pv_, color=ACCENT, lw=1.1, label="PPG 박동 심박 (5박 중앙)")
    iv = ib[ib["valid"]]
    if len(iv):
        ax_h.scatter(iv["t"], 60000.0 / iv["ibi"], s=6, color=INK, lw=0, alpha=0.5, label="삼성 IBI 심박")
    ax_h.set_ylabel("심박 (bpm)")

    # 3. 박동 간격
    ax_i.scatter(ib.loc[~ib["valid"], "t"], ib.loc[~ib["valid"], "ibi"].clip(200, 2400), s=6, color=MUTED, lw=0,
                 label=f"버린 삼성 IBI {int((~ib['valid']).sum())}")
    ax_i.scatter(iv["t"], iv["ibi"], s=8, color=SERIES, lw=0, label=f"유효 삼성 IBI {len(iv)}")
    pv = pb[pb["valid"]]
    ax_i.scatter(pv["t"], pv["ppi"], s=10, color=ACCENT, linewidths=0.8, marker="x", label=f"유효 PPG PPI {len(pv)}")
    ax_i.set_ylim(250, 2100)
    ax_i.set_ylabel("박동 간격 (ms)")

    # 4. 가속도
    if len(acc):
        ax_a.bar(acc.index + pd.Timedelta(seconds=1), acc.to_numpy(), width=2 / 86400 * 0.85,
                 color=[ACCENT if v > walk_std else SERIES for v in acc.to_numpy()])
        ax_a.set_ylim(0, max(walk_std * 1.5, float(acc.quantile(0.98)) * 1.1))
    ax_a.axhline(walk_std, color=INK2, lw=0.8, ls="--")
    ax_a.set_ylabel("가속도 2초 SD")

    # 5. 창 품질 띠
    for row, col, name in ((1, "good_ppg", "PPG"), (0, "good_ibi", "삼성 IBI")):
        if qm.empty:
            continue
        t, cov = _cover_strip(qm, a, b, col)
        ax_q.bar(t[cov] + pd.Timedelta(milliseconds=500), np.full(cov.sum(), 0.8), bottom=row + 0.1,
                 width=1 / 86400, color=SERIES, lw=0)
        ax_q.bar(t[~cov] + pd.Timedelta(milliseconds=500), np.full((~cov).sum(), 0.8), bottom=row + 0.1,
                 width=1 / 86400, color=GRID, lw=0)
    ax_q.set_yticks([0.5, 1.5], ["삼성 IBI", "PPG"])
    ax_q.set_ylim(0, 2)
    ax_q.grid(False)
    ax_q.set_ylabel("좋은 창")

    # 판정 시점
    stop = ev.get("recovery_start")
    marks = [(ev.get("rest_time"), "T")]
    if pd.notna(stop):
        marks += [(stop, "회복 시작"), (stop + pd.Timedelta(seconds=60), "+1분"), (stop + pd.Timedelta(seconds=180), "+3분")]
        se = stop + pd.Timedelta(seconds=float(ev["scored_s"]))
        for x in ax[:4]:
            x.axvspan(stop, se, color=WIN_REC, zorder=0, lw=0)
    prev_t, lift = None, 0
    for t, name in marks:
        if t is None or pd.isna(t) or not (a <= t <= b):
            continue
        for x in ax:
            x.axvline(t, color=INK2, lw=0.8, ls=":" if name.startswith("+") else "-")
        # 앞 표시와 창 폭의 4% 안으로 붙으면 글자를 한 줄 위로 (T 와 회복 시작이 몇 초 차이일 때)
        close = prev_t is not None and (t - prev_t) < (b - a) * 0.04
        lift = (lift + 1) % 2 if close else 0
        ax_p.annotate(name, (t, 1.0), xycoords=("data", "axes fraction"), xytext=(3, 3 + 11 * lift),
                      textcoords="offset points", fontsize=8.5, color=INK, va="bottom")
        prev_t = t

    for x in ax:
        x.set_xlim(a, b)
    span = (b - a).total_seconds()
    ax_q.xaxis.set_major_formatter(mdates.DateFormatter("%H:%M:%S" if span <= 120 else "%H:%M"))
    ax_q.xaxis.set_major_locator(mdates.AutoDateLocator(minticks=6, maxticks=14))
    kw = {"loc": "upper left", "bbox_to_anchor": (1.0, 1.0), "frameon": False, "fontsize": 8}
    for x in (ax_p, ax_h, ax_i):
        x.legend(markerscale=1.6, **kw)
    fig.suptitle(title, x=0.07, y=0.99, ha="left", va="top", fontsize=13, fontweight="bold", color=INK)
    if subtitle:
        fig.text(0.07, 0.962, subtitle, ha="left", va="top", fontsize=9, color=INK2, linespacing=1.5)
    fig.subplots_adjust(left=0.08, right=0.86, top=0.875, bottom=0.05)
    fig.patch.set_facecolor(SURFACE)
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        fig.savefig(path, dpi=120)
    except OSError as e:   # 같은 그림을 그림 보기 앱으로 열어 두면 Windows 가 덮어쓰기를 막는다
        print(f"  [경고] 저장 못 함 (열려 있으면 닫고 다시 실행): {path} ({e.strerror})")
    finally:
        plt.close(fig)


def subtitle_for(ev: pd.Series, summ: dict, score: dict | None) -> str:
    verdict = ev.get("verdict") or "(비움)"
    if ev.get("hold_reason"):
        verdict += f" / {ev['hold_reason']}"
    s = (f"판정 {verdict} · 출발 {_f(ev.get('departure_hr'))}{'(IBI)' if ev.get('departure_source') == 'ibi' else ''}"
         f" · 1분 {_f(ev.get('hr_1min'))} · HRR60 {_f(ev.get('hrr60'))} · 1분 분율 {_f(ev.get('frac_1min'), '.2f')}"
         f" · RMSSD 회복률 {_f(ev.get('rmssd_ratio'), '.2f')} · 채점 구간 유효 IBI {_f(ev.get('recovery_ibi_valid_ratio'), '.0%')}")
    if score:
        s += (f"\n채점 구간 덮임: 삼성 IBI 1분 칸 {_f(score['cover_ibi_fixed60'], '.0%')} → 30초 창 "
              f"{_f(score['cover_ibi'], '.0%')} · PPG 창 {_f(score['cover_ppg'], '.0%')}")
    if summ.get("top_reasons"):
        s += f" · 휴식 창 PPG 나쁜 창 이유: {summ['top_reasons']}"
    return s


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="갤럭시워치 CSV → 휴식마다 확인 그림")
    ap.add_argument("inputs", nargs="+", help="CSV 파일 또는 폴더 (하위 폴더 포함)")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    add_schedule_args(ap)
    ap.add_argument("--participant", help="이 참가자만 (예: P4)")
    ap.add_argument("--rest", type=int, help="그날 이 번째 휴식만 (1부터)")
    ap.add_argument("--zoom", action="store_true", help="회복 시작 −10초 ~ +30초 확대 그림도 그림")
    ap.add_argument("--win", type=int, default=QualitySettings().win_s, help="품질 창 길이 초 (기본 %(default)s)")
    ap.add_argument("--step", type=int, default=QualitySettings().step_s, help="품질 창 이동 초 (기본 %(default)s)")
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/rest_viewer)")
    args = ap.parse_args(argv)
    check_schedule_args(ap, args)

    cfg = load_config(args.config)
    files = collect_csvs(args.inputs)
    if not files:
        print("처리할 CSV 없음")
        return 1
    walk_std = float(cfg.windows.get("walk_std", 300))
    qs = QualitySettings(win_s=args.win, step_s=args.step, walk_std=walk_std)
    st = RecoverySettings()
    out = Path(args.out) if args.out else cfg.reports_dir / "rest_viewer"
    n_fig = 0
    for who, pid, date, rec, rows in iter_days(cfg, files):
        key = pid or who
        if args.participant and key != args.participant:
            continue
        intervals, rows, _, _ = day_intervals(cfg, args, date, rows, pid)
        rests = rests_from_schedule(intervals) if args.shift_start else rests_from_labels(intervals, st)
        sig = day_signals(rows, cfg.ibi)
        by = cfg.birth_years.get(pid) if pid else None
        ev = recovery_events(rows, rests, intervals, cfg.ibi, cfg.windows, birth_year=by, settings=st, signals=sig,
                             accel_cfg=cfg.accel)
        for no, r in enumerate(rests, 1):
            if args.rest and no != args.rest:
                continue
            e = ev.iloc[no - 1]
            ppg = detect_beats(ppg_samples(rows, r.lo, r.hi))   # 휴식 창마다 (signal_quality.py 와 같음)
            qm = quality_map(rows, r.lo, r.hi, sig.beats, sig.hr, qs, ppg_beats=ppg)
            summ = summarize(qm, r.lo, r.hi, sig.beats, qs)
            score = None
            if pd.notna(e["recovery_start"]) and pd.notna(e["scored_s"]) and e["scored_s"] >= qs.win_s:
                sa = e["recovery_start"]
                sb = sa + pd.Timedelta(seconds=float(e["scored_s"]))
                score = summarize(quality_map(rows, sa, sb, sig.beats, sig.hr, qs, ppg_beats=ppg), sa, sb, sig.beats, qs)
            title = f"{key} · {date} · 휴식 {no} (T {r.t:%H:%M:%S})"
            sub = subtitle_for(e, summ, score)
            path = out / date / f"{key}_휴식{no}.png"
            draw_rest(path, title, rows, r.lo, r.hi, e, sig, ppg, qm, walk_std, sub)
            n_fig += 1
            print(f"  저장: {path}")
            if args.zoom and pd.notna(e["recovery_start"]):
                za, zb = e["recovery_start"] - pd.Timedelta(seconds=10), e["recovery_start"] + pd.Timedelta(seconds=30)
                zq = quality_map(rows, za, zb, sig.beats, sig.hr, QualitySettings(win_s=10, step_s=5, walk_std=walk_std),
                                 ppg_beats=ppg)
                zpath = out / date / f"{key}_휴식{no}_멈춘직후.png"
                draw_rest(zpath, f"{title} · 멈춘 직후 확대", rows, za, zb, e, sig, ppg, zq, walk_std,
                          "회복 시작 -10초 ~ +30초 · 품질 띠는 10초 창 / 5초 이동")
                n_fig += 1
                print(f"  저장: {zpath}")
    print(f"\n그림 {n_fig}장")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

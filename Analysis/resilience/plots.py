"""확인용 그래프: HR · IBI · 가속도 10초 표준편차 3단, 블록 경계 표시."""
from __future__ import annotations

from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.dates as mdates  # noqa: E402
import matplotlib.pyplot as plt  # noqa: E402
import numpy as np  # noqa: E402
import pandas as pd  # noqa: E402
from matplotlib import font_manager  # noqa: E402

SURFACE = "#fcfcfb"
INK = "#0b0b0b"
INK2 = "#52514e"
MUTED = "#b5b4ad"
GRID = "#e6e5e0"
SERIES = "#2a78d6"  # 유효 값
ACCENT = "#eb6834"  # 움직임 판정 구간
WIN_BASE = "#eef0f3"
WIN_REC = "#e7f0fb"
WIN_RMSSD = "#d3e4f8"


def _setup_font():
    have = {f.name for f in font_manager.fontManager.ttflist}
    for name in ["Malgun Gothic", "AppleGothic", "Apple SD Gothic Neo", "NanumGothic", "Noto Sans CJK KR", "Noto Sans KR"]:
        if name in have:
            plt.rcParams["font.family"] = name
            break
    plt.rcParams.update({
        "axes.unicode_minus": False,
        "figure.facecolor": SURFACE, "axes.facecolor": SURFACE,
        "axes.edgecolor": GRID, "axes.labelcolor": INK2, "xtick.color": INK2, "ytick.color": INK2,
        "axes.grid": True, "grid.color": GRID, "grid.linewidth": 0.6,
        "axes.spines.top": False, "axes.spines.right": False,
        "font.size": 9,
    })


_setup_font()


GAP_S = 30  # 이보다 길게 데이터가 없으면 선을 끊고 '데이터 없음'으로 칠함


def _break_gaps(t: pd.Series, y: pd.Series, gap_s: float = GAP_S):
    """간격이 gap_s 를 넘는 곳에 NaN 을 끼워 선이 공백을 건너 이어지지 않게 한다."""
    t, y = t.reset_index(drop=True), y.reset_index(drop=True).astype(float)
    if len(t) < 2:
        return t, y
    cut = np.where(t.diff().dt.total_seconds().to_numpy() > gap_s)[0]
    if not len(cut):
        return t, y
    ins_t = t.iloc[cut - 1].to_numpy() + np.timedelta64(1, "ms")
    t2 = pd.concat([t, pd.Series(ins_t)], ignore_index=True)
    y2 = pd.concat([y, pd.Series([np.nan] * len(cut))], ignore_index=True)
    order = np.argsort(t2.to_numpy(), kind="stable")
    return t2.iloc[order], y2.iloc[order]


def _data_gaps(rows, a, b, gap_s: float = GAP_S):
    w = rows[(rows["t"] >= a) & (rows["t"] < b)]
    t = w.loc[w[["acc_x", "ppg_green", "hr_device"]].notna().any(axis=1), "t"]
    edges = [a] + list(t) + [b]
    return [(x, y) for x, y in zip(edges, edges[1:]) if (y - x).total_seconds() > gap_s]


def _panels(rows, beats, hr, acc, a, b, movement_std):
    fig, axes = plt.subplots(3, 1, figsize=(13, 8.5), sharex=True,
                             gridspec_kw={"height_ratios": [3, 3, 2], "hspace": 0.12})
    ax_hr, ax_ibi, ax_acc = axes

    for ga, gb in _data_gaps(rows, a, b):
        for ax in axes:
            ax.axvspan(ga, gb, facecolor="none", edgecolor=MUTED, hatch="///", lw=0, zorder=0)
        ax_ibi.text(ga + (gb - ga) / 2, 0.5, f"데이터 없음\n{int((gb - ga).total_seconds())}초",
                    transform=ax_ibi.get_xaxis_transform(), ha="center", va="center", fontsize=9,
                    color=INK2, bbox={"facecolor": SURFACE, "edgecolor": "none", "pad": 2})

    h = hr[(hr["t"] >= a) & (hr["t"] < b)]
    hu = h[h["usable"]]
    tx, ty = _break_gaps(hu["t"], hu["hr_device"])
    ax_hr.plot(tx, ty, color=SERIES, lw=1.4, marker="o", ms=2.2, label="HR (status 1)")
    hx = h[~h["usable"]]
    if len(hx):
        lo = hu["hr_device"].min() if len(hu) else 50
        ax_hr.scatter(hx["t"], np.full(len(hx), lo - 3), marker="|", s=40, color=MUTED, label="HR 무효 (시점)")
    ax_hr.set_ylabel("심박 (bpm)")

    bt = beats[(beats["t"] >= a) & (beats["t"] < b)]
    rej = bt[~bt["valid"]]
    ok = bt[bt["valid"]]
    ax_ibi.scatter(rej["t"], rej["ibi"].clip(upper=2400), s=9, color=MUTED, lw=0, label=f"버린 IBI {len(rej)}")
    ax_ibi.scatter(ok["t"], ok["ibi"], s=11, color=SERIES, lw=0, label=f"유효 IBI {len(ok)}")
    ax_ibi.set_ylabel("IBI (ms)")
    ax_ibi.set_ylim(200, 2450)

    ac = acc[(acc.index >= a) & (acc.index < b)]
    width = 10 / 86400 * 0.85
    colors = [ACCENT if v > movement_std else SERIES for v in ac.to_numpy()]
    ax_acc.bar(ac.index + pd.Timedelta(seconds=5), ac.to_numpy(), width=width, color=colors)
    ax_acc.axhline(movement_std, color=INK2, lw=0.8, ls="--")
    ax_acc.text(1.0, movement_std, f" 움직임 기준 {movement_std}", transform=ax_acc.get_yaxis_transform(),
                va="center", ha="left", color=INK2, fontsize=8)
    ax_acc.set_ylabel("가속도 10초 SD")
    top = max(400, float(ac.quantile(0.98)) * 1.1) if len(ac) else 400
    ax_acc.set_ylim(0, top)

    for ax in axes:
        ax.set_xlim(a, b)
    ax_acc.xaxis.set_major_formatter(mdates.DateFormatter("%H:%M"))
    ax_acc.xaxis.set_major_locator(mdates.AutoDateLocator(minticks=6, maxticks=14))
    legend_kw = {"loc": "upper left", "bbox_to_anchor": (1.0, 1.0), "frameon": False, "fontsize": 8}
    ax_hr.legend(**legend_kw)
    ax_ibi.legend(markerscale=1.6, **legend_kw)
    return fig, axes


def _blocks(axes, blocks, a, b):
    for blk in blocks:
        if blk.end < a or blk.start > b:
            continue
        for ax in axes:
            ax.axvline(blk.start, color=INK2, lw=0.9)
        x = max(blk.start, a)
        axes[0].annotate(blk.label, (x, 1.0), xycoords=("data", "axes fraction"), xytext=(3, 3),
                         textcoords="offset points", fontsize=8.5, color=INK, va="bottom")


def plot_set(path: Path, title: str, rows, beats, hr, acc, blocks, s, m: dict, movement_std: float):
    pad = pd.Timedelta(seconds=30)
    a, b = s.start - pad, s.end + pad
    fig, axes = _panels(rows, beats, hr, acc, a, b, movement_std)
    ax_hr = axes[0]

    if s.baseline_win and s.baseline_from is None:  # 이어받은 기준선은 앞 세트 그래프에 있음
        for ax in axes:
            ax.axvspan(*s.baseline_win, color=WIN_BASE, zorder=0, lw=0)
    if s.recovery_win:
        ra, rb = s.recovery_win
        for ax in axes:
            ax.axvspan(ra, rb, color=WIN_REC, zorder=0, lw=0)
        ax_hr_rm = ra + pd.Timedelta(seconds=120)
        axes[1].axvspan(ax_hr_rm, rb, color=WIN_RMSSD, zorder=0, lw=0)
        axes[1].annotate("회복 RMSSD 구간", (ax_hr_rm, 0.02), xycoords=("data", "axes fraction"),
                         xytext=(3, 2), textcoords="offset points", fontsize=8, color=INK2)
    _blocks(axes, blocks, a, b)

    bh = m.get("baseline_hr")
    if bh is not None and not np.isnan(bh):
        src = f" ({m['baseline_from']})" if m.get("baseline_from") else ""
        ax_hr.axhline(bh, color=INK2, lw=0.8, ls="--")
        ax_hr.text(1.0, bh, f" 기준선 {bh:.0f}{src}", transform=ax_hr.get_yaxis_transform(), va="center", fontsize=8, color=INK2)
    th = m.get("recovery_target_hr", np.nan)
    if not np.isnan(th):
        ax_hr.axhline(th, color=INK2, lw=0.8, ls=":")
        ax_hr.text(1.0, th, f" 절반 회복 {th:.0f}", transform=ax_hr.get_yaxis_transform(), va="center", fontsize=8, color=INK2)
        if s.recovery_win and not np.isnan(m.get("recovery_time_s", np.nan)):
            tu = s.recovery_win[0] + pd.Timedelta(seconds=m["recovery_time_s"])
            ax_hr.plot([tu], [th], "D", ms=6, mfc=SURFACE, mec=INK, mew=1.5)
    if m.get("load_peak_time"):
        pt = pd.Timestamp(f"{m['date']} {m['load_peak_time']}")
        ax_hr.plot([pt], [m["load_peak_hr"]], "o", ms=8, mfc=SURFACE, mec=INK, mew=1.5)
        ax_hr.annotate(f"최고 {m['load_peak_hr']:.0f}", (pt, m["load_peak_hr"]), xytext=(6, 4),
                       textcoords="offset points", fontsize=8.5, color=INK)
    if s.recovery_win and not np.isnan(m.get("recovery_1min_hr", np.nan)):
        t1 = s.recovery_win[0] + pd.Timedelta(seconds=60)
        ax_hr.plot([t1], [m["recovery_1min_hr"]], "s", ms=7, mfc=SURFACE, mec=INK, mew=1.5)
        ax_hr.annotate(f"1분 {m['recovery_1min_hr']:.0f}", (t1, m["recovery_1min_hr"]), xytext=(6, -12),
                       textcoords="offset points", fontsize=8.5, color=INK)

    def f(v, fmt):
        return "–" if v is None or (isinstance(v, float) and np.isnan(v)) else format(v, fmt)

    sub = (f"착용·연결 {f(m['wear_connected_ratio'], '.0%')} · 쓸 수 있는 HR {f(m['usable_hr_ratio'], '.0%')} · "
           f"회복 IBI {f(m['recovery_ibi_ratio'], '.0%')} (±20% 후 {f(m['recovery_ibi_ratio_valid'], '.0%')}) · "
           f"RMSSD 기준선 {f(m['baseline_rmssd'], '.1f')} → 회복 {f(m['recovery_rmssd'], '.1f')} ms · "
           f"회복 소요 {f(m['recovery_time_s'], '.0f')}초")
    fig.suptitle(title, x=0.06, y=0.985, ha="left", fontsize=13, fontweight="bold", color=INK)
    fig.text(0.06, 0.945, sub, ha="left", fontsize=9, color=INK2)
    fig.subplots_adjust(left=0.06, right=0.9, top=0.9, bottom=0.06)
    path.parent.mkdir(parents=True, exist_ok=True)
    fig.savefig(path, dpi=120)
    plt.close(fig)


def plot_overview(path: Path, title: str, subtitle: str, rows, beats, hr, acc, blocks, movement_std: float):
    if rows.empty:
        return
    a, b = rows["t"].iat[0] - pd.Timedelta(seconds=20), rows["t"].iat[-1] + pd.Timedelta(seconds=20)
    fig, axes = _panels(rows, beats, hr, acc, a, b, movement_std)
    _blocks(axes, blocks, a, b)
    fig.suptitle(title, x=0.06, y=0.985, ha="left", fontsize=13, fontweight="bold", color=INK)
    fig.text(0.06, 0.945, subtitle, ha="left", fontsize=9, color=INK2)
    fig.subplots_adjust(left=0.06, right=0.9, top=0.9, bottom=0.06)
    path.parent.mkdir(parents=True, exist_ok=True)
    fig.savefig(path, dpi=120)
    plt.close(fig)

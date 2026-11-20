"""개인 기준선 시각화 — recovery_events.py 가 학습한 작업자별 기준선(13-B)을 그림으로 확인한다.

읽는 것 (recovery_events.py 결과 폴더, 기본 <reports_dir>/recovery_events)
  개인기준선/<작업자>.yaml     PersonalBaseline.to_dict() (필수)
  <작업자>_<날짜>_휴식요약.csv  실제 휴식 값을 기준선 위에 점으로 겹친다 (없으면 기준선만 그림)
  근무일.csv                   근무일 목록. 있으면 training_rests 로 '학습에 쓴 휴식'을 다시 골라 색을 나눈다
  <작업자>_<날짜>_상시감시.csv   이 날짜는 학습에서 뺀 날(alert_days)로 본다 (--alert-day 로 준 날은 알 수 없음)

그리는 것 (작업자마다 PNG 1장, <out>/개인기준선/<작업자>_기준선.png)
  윗줄  판정 지표(rmssd_ratio · frac_1min · frac_3min)의 칸별 기대 값(usual + δ[칸], 평균 출발 부하 기준).
        회복 규칙 지표는 '기대 값 대비 rule_drop(20%) 나쁨' 선 아래를 후보 영역으로 칠한다.
        점은 실제 휴식. β 가 있는 지표는 β × (출발 %HRR − load_mean) 을 빼 평균 부하로 맞춘 값이다
  아랫줄 ① 칸별 기대 안정 심박 δ_hr (상한 +10bpm)
        ② 마할라노비스 잔차(frac_1min · ln RMSSD 회복률)와 문턱값 타원 (3차원 문턱 타원체를 이 두 축에 비춘 그림자)
        ③ 학습 요약 (학습 휴식 수·근무일·β·Σ·IF·뺀 휴식)
그리고 작업자끼리 비교하는 <out>/개인기준선/기준선_비교.png, 숫자 표 기준선_기대값.csv 를 쓴다.

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python baseline_viewer.py
  .\\.venv\\Scripts\\python baseline_viewer.py --out reports/recovery_events --worker P1
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402
import numpy as np  # noqa: E402
import pandas as pd  # noqa: E402
import yaml  # noqa: E402
from matplotlib.lines import Line2D  # noqa: E402
from matplotlib.patches import Ellipse, Patch  # noqa: E402

from anomaly.baseline import MAHAL_FEATURES, PersonalBaseline, expected, training_rests  # noqa: E402
from anomaly.recovery import CANDIDATE, DIRECTIONS, RecoverySettings  # noqa: E402
from anomaly.schedule import SLOTS  # noqa: E402
from resilience import plots  # noqa: E402,F401  (한글 글꼴·색 rcParams 설정)
from resilience.config import load_config  # noqa: E402
from resilience.plots import ACCENT, GRID, INK, INK2, MUTED, SERIES  # noqa: E402

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

METRICS = ["rmssd_ratio", "frac_1min", "frac_3min"]
LABEL = {"rmssd_ratio": "RMSSD 회복률", "frac_1min": "1분 회복분율", "frac_3min": "3분 회복분율",
         "hrr60": "HRR60 (bpm)", "drop_1_3": "1→3분 하락 (bpm)", "half_recovery_s": "반 회복 시간 (s)",
         "ln_rmssd_ratio": "ln RMSSD 회복률"}
SLOT_LABEL = {"AM": "오전", "POST_LUNCH": "점심 직후", "PM": "오후"}
USED, AFTER = SERIES, "#8a8984"   # 학습에 쓴 휴식 / 그 밖의 판정 휴식


# ---------------------------------------------------------------- 읽기

def load_baseline(path: Path) -> PersonalBaseline:
    d = yaml.safe_load(path.read_text(encoding="utf-8"))
    for k in ("load_mean", "mahal_threshold"):   # to_dict 가 NaN 을 None 으로 씀
        if d.get(k) is None:
            d[k] = np.nan
    d["delta"] = {s: v for s, v in (d.get("delta") or {}).items()}
    return PersonalBaseline(**d)


def load_rests(out: Path, key: str, bl: PersonalBaseline) -> pd.DataFrame:
    """그 작업자의 휴식 요약을 모두 읽고 used(학습에 쓴 휴식) 열을 붙인다. 기준선 학습일 뒤 휴식은 used=False."""
    frames = [pd.read_csv(f, encoding="utf-8-sig").assign(date=f.name[len(key) + 1:len(key) + 11])
              for f in sorted(out.glob(f"{key}_????-??-??_휴식요약.csv"))]
    if not frames:
        return pd.DataFrame()
    ev = pd.concat(frames, ignore_index=True).infer_objects()
    ev["slot"] = ev["slot"].fillna("")
    ev["used"] = False
    days_csv = out / "근무일.csv"
    if days_csv.exists():
        wd = pd.read_csv(days_csv, encoding="utf-8-sig")
        work_days = sorted(d for d in wd.loc[wd["participant"].astype(str) == key, "date"].astype(str)
                           if d <= bl.learned_through)
        alert_days = sorted(f.name[len(key) + 1:len(key) + 11] for f in out.glob(f"{key}_????-??-??_상시감시.csv"))
        hist = ev[ev["date"] <= bl.learned_through]
        if work_days and len(hist):
            tr, _ = training_rests(hist, work_days, alert_days)
            ev.loc[tr.index, "used"] = True
    return ev


def adjusted(bl: PersonalBaseline, ev: pd.DataFrame, k: str) -> pd.Series:
    """지표 값을 평균 출발 부하로 맞춘 값 (β 가 없으면 그대로). ln_rmssd_ratio 는 rmssd_ratio 에서 만든다."""
    v = np.log(ev["rmssd_ratio"].where(ev["rmssd_ratio"] > 0)) if k == "ln_rmssd_ratio" else ev[k].astype(float)
    b = bl.beta.get(k)
    if b and not np.isnan(bl.load_mean):
        v = v - b * (ev["departure_hrr_pct"] - bl.load_mean)
    return v


def expected_at_mean(bl: PersonalBaseline, slot: str, k: str) -> float:
    e = expected(bl, slot, None)   # load=None → β 항 없음 = 평균 출발 부하에서의 값
    return e.get(k, np.nan) if e else np.nan


# ---------------------------------------------------------------- 그리기

def _jitter(n: int, i: int, width: float = 0.22) -> np.ndarray:
    return i + np.random.default_rng(i).uniform(-width, width, n)


def draw_metric(ax, bl: PersonalBaseline, ev: pd.DataFrame, k: str, rule: RecoverySettings):
    ax.set_title(LABEL.get(k, k) + (" · 회복 규칙 지표" if k in rule.rule_metrics else ""), loc="left", fontsize=10,
                 color=INK)
    if k not in bl.usual:
        ax.text(0.5, 0.5, "학습 값 없음", transform=ax.transAxes, ha="center", color=INK2)
        return
    u, d = bl.usual[k], DIRECTIONS.get(k, 1)
    ax.axhline(u, color=INK2, lw=1, ls="--", zorder=1)
    ax.text(1.0, u, f" 평소 {u:.3g}", transform=ax.get_yaxis_transform(), va="center", fontsize=8, color=INK2)
    for i, s in enumerate(SLOTS):
        if len(ev):
            m = ev["slot"].eq(s) & ev["judgeable"].fillna(False).astype(bool)
            for used, color in ((False, AFTER), (True, USED)):
                sub = ev[m & ev["used"].eq(used)]
                v = adjusted(bl, sub, k)
                cand = sub["verdict"].eq(CANDIDATE)
                x = _jitter(len(sub), i)
                ax.scatter(x[~cand.to_numpy()], v[~cand], s=14, color=color, alpha=0.55 if used else 0.4,
                           lw=0, zorder=2)
                ax.scatter(x[cand.to_numpy()], v[cand], s=26, color=ACCENT, marker="x", lw=1.3, zorder=3)
        e = expected_at_mean(bl, s, k)
        if np.isnan(e):
            ax.text(i, 0.04, f"기준값 없음\n(휴식 {bl.slot_n.get(s, 0)}개)", ha="center", va="bottom", fontsize=8,
                    color=INK2, transform=ax.get_xaxis_transform(), zorder=4)
            continue
        ax.hlines(e, i - 0.32, i + 0.32, color=INK, lw=2.2, zorder=4)
        ax.annotate(f"{e:.3g}", (i + 0.34, e), va="center", fontsize=8.5, color=INK, zorder=4)
        if k in rule.rule_metrics:   # judge: (v − e) / |e| × 방향 ≤ −rule_drop 이면 후보
            cut = e - d * rule.rule_drop * abs(e)
            lo, hi = (cut, cut - 10 * abs(e)) if d > 0 else (cut, cut + 10 * abs(e))
            ax.fill_between([i - 0.36, i + 0.36], lo, hi, color=ACCENT, alpha=0.08, lw=0, zorder=0)
            ax.hlines(cut, i - 0.36, i + 0.36, color=ACCENT, lw=1, ls=":", zorder=1)
    ax.set_xticks(range(len(SLOTS)), [f"{SLOT_LABEL.get(s, s)}\n(학습 {bl.slot_n.get(s, 0)})" for s in SLOTS])
    ax.set_xlim(-0.6, len(SLOTS) - 0.4)
    ys = [u]
    for s in SLOTS:   # 후보 선까지 보이게
        e = expected_at_mean(bl, s, k)
        ys += [e, e - d * rule.rule_drop * abs(e)] if k in rule.rule_metrics else [e]
    if len(ev):
        ys += list(adjusted(bl, ev[ev["judgeable"].fillna(False).astype(bool)], k).dropna())
    ys = [y for y in ys if not np.isnan(y)]
    pad = max((max(ys) - min(ys)) * 0.15, abs(u) * 0.05, 0.02)
    ax.set_ylim(min(ys) - pad, max(ys) + pad)
    ax.ticklabel_format(axis="y", useOffset=False)
    if bl.beta.get(k):
        ax.text(0.0, -0.22, f"β {bl.beta[k]:+.4f} / %HRR → 점은 평균 부하 {bl.load_mean:.0f}%로 맞춘 값",
                transform=ax.transAxes, fontsize=7.5, color=INK2)


def draw_delta_hr(ax, bl: PersonalBaseline, cap: float = 10.0):
    ax.set_title("기대 안정 심박 δ_hr (휴식 끝 - 근무 시작 기준선)", loc="left", fontsize=10, color=INK)
    vals = [bl.delta_hr.get(s, np.nan) for s in SLOTS]
    x = np.arange(len(SLOTS))
    ax.bar(x, np.nan_to_num(vals), width=0.55, color=SERIES, alpha=0.85)
    for i, v in enumerate(vals):
        ax.text(i, (0 if np.isnan(v) else v), " 없음" if np.isnan(v) else f"{v:+.1f}", ha="center",
                va="bottom" if np.isnan(v) or v >= 0 else "top", fontsize=8.5, color=INK2 if np.isnan(v) else INK)
    ax.axhline(cap, color=ACCENT, lw=1, ls=":")
    ax.text(1.0, cap, f" 상한 +{cap:.0f}", transform=ax.get_yaxis_transform(), va="center", fontsize=8, color=ACCENT)
    ax.axhline(0, color=INK2, lw=0.8)
    ax.set_xticks(x, [SLOT_LABEL.get(s, s) for s in SLOTS])
    ax.set_ylabel("bpm")
    ax.set_ylim(min(0, np.nanmin(vals + [0])) - 2, cap + 3)


def draw_mahal(ax, bl: PersonalBaseline, ev: pd.DataFrame):
    fx, fy = "frac_1min", "ln_rmssd_ratio"
    ax.set_title("마할라노비스 잔차와 문턱값", loc="left", fontsize=10, color=INK)
    if bl.cov is None or np.isnan(bl.mahal_threshold):
        ax.text(0.5, 0.5, "Σ 없음 (학습 잔차 부족·잔차가 한 방향에 몰림)", transform=ax.transAxes, ha="center",
                color=INK2)
        ax.set_xticks([])
        ax.set_yticks([])
        return
    cov = np.array(bl.cov)
    ix, iy = MAHAL_FEATURES.index(fx), MAHAL_FEATURES.index(fy)
    sub = cov[np.ix_([ix, iy], [ix, iy])]
    # 타원체 {r: rᵀΣ⁻¹r ≤ c} 를 두 축에 비춘 그림자 = {y: yᵀΣ_yy⁻¹y ≤ c}
    w, v = np.linalg.eigh(sub)
    ang = np.degrees(np.arctan2(v[1, 1], v[0, 1]))
    c = bl.mahal_threshold
    ax.add_patch(Ellipse((0, 0), 2 * np.sqrt(c * w[1]), 2 * np.sqrt(c * w[0]), angle=ang, fill=True,
                         fc=SERIES, alpha=0.07, ec=SERIES, lw=1.2, zorder=1))
    ax.axhline(0, color=GRID, lw=0.8)
    ax.axvline(0, color=GRID, lw=0.8)
    lim = np.sqrt(c * np.diag(sub)) * 1.4
    if len(ev):
        m = ev["judgeable"].fillna(False).astype(bool)
        e = ev[m]
        rx = adjusted(bl, e, fx) - pd.Series([expected_at_mean(bl, s, fx) for s in e["slot"]], index=e.index)
        ry = adjusted(bl, e, fy) - pd.Series([expected_at_mean(bl, s, fy) for s in e["slot"]], index=e.index)
        for used, color in ((False, AFTER), (True, USED)):
            k = e["used"].eq(used) & ~e["verdict"].eq(CANDIDATE)
            ax.scatter(rx[k], ry[k], s=14, color=color, alpha=0.55 if used else 0.4, lw=0, zorder=2)
        k = e["verdict"].eq(CANDIDATE)
        ax.scatter(rx[k], ry[k], s=26, color=ACCENT, marker="x", lw=1.3, zorder=3)
        if rx.notna().any():
            lim = np.maximum(lim, [np.nanmax(np.abs(rx)) * 1.1, np.nanmax(np.abs(ry)) * 1.1])
    ax.set_xlim(-lim[0], lim[0])
    ax.set_ylim(-lim[1], lim[1])
    ax.set_xlabel(f"{LABEL[fx]} 잔차 (값 - 기대 값)")
    ax.set_ylabel(f"{LABEL[fy]} 잔차")
    ax.text(0.98, 0.98, f"d² 문턱 {c:.2f} (F 분포 99%, 잔차 {bl.mahal_n}개)\n3분 회복분율 축은 접어 그림",
            transform=ax.transAxes, fontsize=7.5, color=INK2, va="top", ha="right")


def draw_summary(ax, bl: PersonalBaseline, ev: pd.DataFrame):
    ax.axis("off")
    ax.set_title("학습 요약", loc="left", fontsize=10, color=INK)
    lines = [f"학습 마지막 근무일  {bl.learned_through}",
             f"학습 휴식  {bl.n_rests}개 · 근무일 {len(bl.days)}일"
             + (f" ({bl.days[0]} ~ {bl.days[-1]})" if bl.days else ""),
             "칸별 휴식  " + " · ".join(f"{SLOT_LABEL.get(s, s)} {bl.slot_n.get(s, 0)}" for s in SLOTS),
             "부하 보정 β  " + (f"기준 출발 {bl.load_mean:.0f}%HRR\n   · "
                              + "\n   · ".join(f"{LABEL.get(k, k)} {bl.beta[k]:+.4f} / %HRR"
                                              for k in METRICS if bl.beta.get(k))
                              if bl.beta else "없음 (부하 변화 부족)"),
             "마할라노비스  " + (f"잔차 {bl.mahal_n}개 · 문턱 d² {bl.mahal_threshold:.2f}" if bl.cov else "없음"),
             "Isolation Forest  " + (" · ".join(f"등급{g} {n}분 (hr_excess 중앙 {bl.if_hr_median.get(g, np.nan):+.1f})"
                                               for g, n in sorted(bl.if_minutes.items())) or "없음")]
    if bl.excluded:
        lines.append("뺀 휴식")
        lines += [f"   · {why} {n}개" for why, n in bl.excluded.items()]
    other = [k for k in bl.usual if k not in METRICS and k != "ln_rmssd_ratio"]
    if other:
        lines.append("그 밖의 지표 평소 값")
        lines += [f"   · {LABEL.get(k, k)} {bl.usual[k]:.3g}" for k in other]
    if len(ev):
        lines.append(f"겹친 휴식  {int(ev['judgeable'].fillna(False).astype(bool).sum())}개 "
                     f"(학습 사용 {int(ev['used'].sum())} · 후보 {int(ev['verdict'].eq(CANDIDATE).sum())})")
    ax.text(0.0, 1.0, "\n".join(lines), transform=ax.transAxes, va="top", fontsize=8.5, color=INK, linespacing=1.6)


def plot_worker(key: str, bl: PersonalBaseline, ev: pd.DataFrame, path: Path, rule: RecoverySettings):
    fig = plt.figure(figsize=(14, 9))
    gs = fig.add_gridspec(2, 3, hspace=0.45, wspace=0.42, top=0.88)
    for j, k in enumerate(METRICS):
        draw_metric(fig.add_subplot(gs[0, j]), bl, ev, k, rule)
    draw_delta_hr(fig.add_subplot(gs[1, 0]), bl)
    draw_mahal(fig.add_subplot(gs[1, 1]), bl, ev)
    draw_summary(fig.add_subplot(gs[1, 2]), bl, ev)
    handles = [Line2D([], [], color=INK, lw=2.2, label="칸별 기대 값 (평균 부하)"),
               Line2D([], [], color=INK2, lw=1, ls="--", label="평소 값 (usual)"),
               Patch(fc=ACCENT, alpha=0.15, ec=ACCENT, ls=":", label=f"회복 규칙 후보 영역 ({rule.rule_drop:.0%} 나쁨)")]
    if len(ev):
        handles += [Line2D([], [], ls="", marker="o", color=USED, label="학습에 쓴 휴식"),
                    Line2D([], [], ls="", marker="o", color=AFTER, alpha=0.6, label="그 밖의 판정 휴식"),
                    Line2D([], [], ls="", marker="x", color=ACCENT, label="후보")]
    fig.suptitle(f"{key} 개인 기준선 · {bl.learned_through} 학습", x=0.01, y=0.995, ha="left", fontsize=13,
                 color=INK)
    fig.legend(handles=handles, loc="upper left", ncol=len(handles), frameon=False, fontsize=8.5,
               bbox_to_anchor=(0.005, 0.955))
    fig.savefig(path, dpi=130, bbox_inches="tight")
    plt.close(fig)


def table(baselines: dict[str, PersonalBaseline]) -> pd.DataFrame:
    rows = []
    for key, bl in baselines.items():
        for k in bl.usual:
            rows.append({"participant": key, "metric": k, "usual": bl.usual[k], "beta": bl.beta.get(k, np.nan),
                         **{s: expected_at_mean(bl, s, k) for s in SLOTS}})
    return pd.DataFrame(rows)


def plot_compare(baselines: dict[str, PersonalBaseline], path: Path):
    keys = sorted(baselines)
    fig, axes = plt.subplots(1, len(METRICS), figsize=(4.6 * len(METRICS), 1.4 + 0.42 * len(keys)), sharey=True)
    colors = {s: c for s, c in zip(SLOTS, [SERIES, ACCENT, "#3f9c6b"])}
    y = np.arange(len(keys))
    for ax, k in zip(np.atleast_1d(axes), METRICS):
        ax.set_title(LABEL[k], loc="left", fontsize=10, color=INK)
        for i, key in enumerate(keys):
            bl = baselines[key]
            vals = [expected_at_mean(bl, s, k) for s in SLOTS]
            ok = [v for v in vals if not np.isnan(v)]
            if ok:
                ax.hlines(i, min(ok), max(ok), color=GRID, lw=3, zorder=1)
            if k in bl.usual:
                ax.scatter(bl.usual[k], i, marker="|", s=160, color=INK2, zorder=2)
            for s, v in zip(SLOTS, vals):
                if not np.isnan(v):
                    ax.scatter(v, i, s=34, color=colors[s], zorder=3)
        ax.set_yticks(y, keys)
        ax.invert_yaxis()
    handles = [Line2D([], [], ls="", marker="o", color=c, label=SLOT_LABEL[s]) for s, c in colors.items()]
    handles.append(Line2D([], [], ls="", marker="|", markersize=12, color=INK2, label="평소 값"))
    fig.legend(handles=handles, loc="upper right", ncol=len(handles), frameon=False, fontsize=8.5)
    fig.suptitle("작업자별 개인 기준선 비교 (칸별 기대 값, 평균 부하)", x=0.01, ha="left", fontsize=12, color=INK)
    fig.tight_layout(rect=(0, 0, 1, 0.93))
    fig.savefig(path, dpi=130)
    plt.close(fig)


# ---------------------------------------------------------------- 실행

def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--config", default="config.yaml")
    ap.add_argument("--out", help="recovery_events.py 결과 폴더 (기본 <reports_dir>/recovery_events)")
    ap.add_argument("--worker", action="append", help="이 작업자만 (여러 번 줄 수 있음)")
    args = ap.parse_args(argv)
    out = Path(args.out) if args.out else load_config(args.config).reports_dir / "recovery_events"
    bdir = out / "개인기준선"
    files = sorted(bdir.glob("*.yaml"))
    if args.worker:
        files = [f for f in files if f.stem in args.worker]
    if not files:
        print(f"개인 기준선 YAML 이 없음: {bdir} (먼저 recovery_events.py 를 돌릴 것)")
        return 1
    rule = RecoverySettings()
    baselines = {}
    for f in files:
        bl = load_baseline(f)
        baselines[f.stem] = bl
        ev = load_rests(out, f.stem, bl)
        path = bdir / f"{f.stem}_기준선.png"
        plot_worker(f.stem, bl, ev, path, rule)
        print(f"{f.stem}: 학습 휴식 {bl.n_rests}개 · 겹친 휴식 {len(ev)}개 → {path}")
    table(baselines).to_csv(bdir / "기준선_기대값.csv", index=False, encoding="utf-8-sig")
    print(f"기대 값 표: {bdir / '기준선_기대값.csv'}")
    if len(baselines) > 1:
        plot_compare(baselines, bdir / "기준선_비교.png")
        print(f"작업자 비교: {bdir / '기준선_비교.png'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

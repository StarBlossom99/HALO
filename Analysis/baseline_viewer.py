"""개인 기준선 시각화 — recovery_events.py 가 학습한 작업자별 기준선(13-B)을 그림으로 확인한다.

읽는 것 (recovery_events.py 결과 폴더, 기본 <reports_dir>/recovery_events)
  개인기준선/<작업자>.yaml     PersonalBaseline.to_dict() (필수)
  판정설정.yaml                recovery_events 가 그 실행의 RecoverySettings·BaselineSettings 를 남긴 것. 없으면 기본값
  근무일.csv                   이번 실행의 근무일. 휴식 요약은 여기 있고 휴식이 1개 이상인 날만 읽는다 (지난 실행의
                               결과 파일이 남아 있어도 섞지 않음, PR #122 리뷰 4번). 없으면 휴식을 겹치지 않는다
  <작업자>_<날짜>_휴식요약.csv  실제 휴식 값을 기준선 위에 점으로 겹친다

'학습에 쓴 휴식' 고르기
  training_rests 를 다시 돌린다. 상시 감시·--alert-day 로 뺀 날은 파일만으로 다 알 수 없으므로, 기준선 YAML 의
  days(학습 휴식이 나온 날)에 없는 근무일을 뺀 날로 넘긴다. 그 날은 학습 휴식이 0개였으므로 결과가 같다.
  고른 개수가 n_rests 와 다르면 경고를 찍는다 (결과 폴더와 YAML 이 다른 실행에서 왔을 때)

그리는 것 (작업자마다 PNG 1장, <out>/개인기준선/<작업자>_기준선.png)
  윗줄  판정 지표(rmssd_ratio · frac_1min · frac_3min)의 칸별 기대 값(usual + δ[칸], 평균 출발 부하 기준).
        회복 규칙 지표는 '기대 값 대비 rule_drop(20%) 나쁨' 선 아래를 후보 영역으로 칠하고, 그 칸에 IF 주의 뒤
        휴식이 있으면 caution_rule_drop(10%) 선을 더 긋는다 (그 휴식은 ◇).
        점은 실제 휴식. β 가 있는 지표는 β × (출발 %HRR − load_mean) 을 빼 평균 부하로 맞춘 값이다
        (출발 %HRR 이 없는 휴식은 판정처럼 β 항 없이 그대로)
  아랫줄 ① 칸별 기대 안정 심박 δ_hr (상한 +10bpm)
        ② 마할라노비스 잔차(값 − expected_series, 판정과 같은 계산)와 문턱값 타원
           (3차원 문턱 타원체를 1분 회복분율 · ln RMSSD 회복률 두 축에 비춘 그림자)
        ③ 학습 요약 (학습 휴식 수·근무일·β·Σ·IF·뺀 휴식)
그리고 작업자끼리 비교하는 기준선_비교.png, 숫자 표 기준선_기대값.csv 를 쓴다. 이 둘은 --worker 와 상관없이
폴더의 모든 기준선으로 만든다 (기준선이 1명뿐이면 비교 그림을 지움).

실행 (Analysis 폴더에서):
  .\\.venv\\Scripts\\python baseline_viewer.py
  .\\.venv\\Scripts\\python baseline_viewer.py --out reports/recovery_events --worker P1
"""
from __future__ import annotations

import argparse
import sys
from dataclasses import fields
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402
import numpy as np  # noqa: E402
import pandas as pd  # noqa: E402
import yaml  # noqa: E402
from matplotlib.lines import Line2D  # noqa: E402
from matplotlib.patches import Ellipse, Patch  # noqa: E402

from anomaly.baseline import (MAHAL_FEATURES, BaselineSettings, PersonalBaseline, expected,  # noqa: E402
                              expected_series, training_rests)
from anomaly.recovery import CANDIDATE, DIRECTIONS, RecoverySettings  # noqa: E402
from anomaly.schedule import SLOTS  # noqa: E402
from resilience import plots  # noqa: E402,F401  (한글 글꼴·색 rcParams 설정)
from resilience.config import load_config  # noqa: E402
from resilience.plots import ACCENT, GRID, INK, INK2, SERIES  # noqa: E402

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

METRICS = ["rmssd_ratio", "frac_1min", "frac_3min"]
LABEL = {"rmssd_ratio": "RMSSD 회복률", "frac_1min": "1분 회복분율", "frac_3min": "3분 회복분율",
         "hrr60": "HRR60 (bpm)", "drop_1_3": "1→3분 하락 (bpm)", "half_recovery_s": "반 회복 시간 (s)",
         "ln_rmssd_ratio": "ln RMSSD 회복률"}
SLOT_LABEL = {"AM": "오전", "POST_LUNCH": "점심 직후", "PM": "오후"}
USED, AFTER = SERIES, "#8a8984"   # 학습에 쓴 휴식 / 그 밖의 판정 휴식
SETTINGS_FILE = "판정설정.yaml"


# ---------------------------------------------------------------- 읽기

def _settings(cls, raw: dict | None):
    """판정설정.yaml 의 한 묶음 → 설정 객체. 모르는 키는 버리고, 기본값이 튜플인 필드는 튜플로 되돌린다."""
    if not raw:
        return cls()
    base = cls()
    kw = {}
    for f in fields(cls):
        if f.name in raw:
            v = raw[f.name]
            kw[f.name] = tuple(v) if isinstance(getattr(base, f.name), tuple) and v is not None else v
    return cls(**kw)


def load_settings(out: Path) -> tuple[RecoverySettings, BaselineSettings, bool]:
    path = out / SETTINGS_FILE
    if not path.exists():
        return RecoverySettings(), BaselineSettings(), False
    raw = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    return _settings(RecoverySettings, raw.get("recovery")), _settings(BaselineSettings, raw.get("baseline")), True


def load_baseline(path: Path) -> PersonalBaseline:
    d = yaml.safe_load(path.read_text(encoding="utf-8"))
    for k in ("load_mean", "mahal_threshold"):   # to_dict 가 NaN 을 None 으로 씀
        if d.get(k) is None:
            d[k] = np.nan
    d.setdefault("delta", {})
    return PersonalBaseline(**d)


def load_rests(out: Path, key: str, bl: PersonalBaseline, bst: BaselineSettings | None = None) -> pd.DataFrame:
    """이번 실행(근무일.csv)의 휴식 요약을 읽고 used(학습에 쓴 휴식) 열을 붙인다. 기준선 학습일 뒤 휴식은 used=False."""
    days_csv = out / "근무일.csv"
    if not days_csv.exists():
        return pd.DataFrame()
    wd = pd.read_csv(days_csv, encoding="utf-8-sig")
    wd = wd[wd["participant"].astype(str) == key]
    work_days = sorted(wd["date"].astype(str))
    with_rests = set(wd.loc[pd.to_numeric(wd["rests"], errors="coerce").fillna(0) > 0, "date"].astype(str))
    frames = []
    for d in sorted(with_rests):
        f = out / f"{key}_{d}_휴식요약.csv"
        if f.exists():
            frames.append(pd.read_csv(f, encoding="utf-8-sig").assign(date=d))
    if not frames:
        return pd.DataFrame()
    ev = pd.concat(frames, ignore_index=True).infer_objects()
    ev["slot"] = ev["slot"].fillna("")
    ev["used"] = False
    learn_days = [d for d in work_days if d <= bl.learned_through]
    hist = ev[ev["date"] <= bl.learned_through]
    if learn_days and len(hist):
        # 학습 휴식이 하나도 안 나온 날 = 뺀 날로 넘겨도 결과가 같다 (상시 감시·--alert-day 를 파일로 다 알 수 없음)
        skip = sorted(set(learn_days) - set(bl.days))
        tr, _ = training_rests(hist, learn_days, skip, bst or BaselineSettings())
        ev.loc[tr.index, "used"] = True
        if len(tr) != bl.n_rests:
            print(f"  경고: {key} 학습 휴식을 {len(tr)}개로 다시 골랐는데 기준선은 {bl.n_rests}개 "
                  "(결과 폴더와 기준선 YAML 이 다른 실행에서 왔을 수 있음)")
    ev["ln_rmssd_ratio"] = np.log(ev["rmssd_ratio"].where(ev["rmssd_ratio"] > 0))
    return ev


def adjusted(bl: PersonalBaseline, ev: pd.DataFrame, k: str) -> pd.Series:
    """지표 값을 평균 출발 부하로 맞춘 값. β 가 없거나 출발 %HRR 이 없는 휴식은 그대로 (expected 와 같은 처리)."""
    v = ev[k].astype(float)
    b = bl.beta.get(k)
    if b and not np.isnan(bl.load_mean):
        v = v - b * (ev["departure_hrr_pct"].astype(float) - bl.load_mean).fillna(0.0)
    return v


def residual(bl: PersonalBaseline, ev: pd.DataFrame, k: str) -> pd.Series:
    """판정·학습과 같은 잔차: 값 − expected_series."""
    return ev[k].astype(float) - expected_series(bl, ev, k)


def expected_at_mean(bl: PersonalBaseline, slot: str, k: str) -> float:
    e = expected(bl, slot, None)   # load=None → β 항 없음 = 평균 출발 부하에서의 값
    return e.get(k, np.nan) if e else np.nan


def _judged(ev: pd.DataFrame) -> pd.Series:
    return ev["judgeable"].fillna(False).astype(bool)


def _caution(ev: pd.DataFrame) -> pd.Series:
    if "if_caution" not in ev:
        return pd.Series(False, index=ev.index)
    return ev["if_caution"].astype("string").fillna("").ne("")   # 모두 빈칸이면 float 열로 읽힘


def _limit(values: pd.Series, floor: float) -> float:
    """대칭 축 반폭: 유효 값이 없으면 floor (PR #122 리뷰 1번)."""
    a = np.abs(values.to_numpy(float))
    a = a[np.isfinite(a)]
    return max(floor, float(a.max()) * 1.1) if len(a) else floor


# ---------------------------------------------------------------- 그리기

def _jitter(n: int, i: int, width: float = 0.22) -> np.ndarray:
    return i + np.random.default_rng(i).uniform(-width, width, n)


def _cut(e: float, d: int, drop: float) -> float:
    """judge: (v − e) / |e| × 방향 ≤ −drop 이면 후보 → 경계 값."""
    return e - d * drop * abs(e)


def draw_metric(ax, bl: PersonalBaseline, ev: pd.DataFrame, k: str, rule: RecoverySettings, bst: BaselineSettings):
    ax.set_title(LABEL.get(k, k) + (" · 회복 규칙 지표" if k in rule.rule_metrics else ""), loc="left", fontsize=10,
                 color=INK)
    if k not in bl.usual:
        ax.text(0.5, 0.5, "학습 값 없음", transform=ax.transAxes, ha="center", color=INK2)
        return
    u, d = bl.usual[k], DIRECTIONS.get(k, 1)
    caution_drop = min(rule.rule_drop, bst.caution_rule_drop)
    ax.axhline(u, color=INK2, lw=1, ls="--", zorder=1)
    ax.text(1.0, u, f" 평소 {u:.3g}", transform=ax.get_yaxis_transform(), va="center", fontsize=8, color=INK2)
    ys = [u]
    for i, s in enumerate(SLOTS):
        slot_caution = False
        if len(ev):
            m = ev["slot"].eq(s) & _judged(ev)
            slot_caution = bool((m & _caution(ev)).any())
            sub = ev[m]
            v = adjusted(bl, sub, k)
            ys += list(v.dropna())
            x = pd.Series(_jitter(len(sub), i), index=sub.index)
            cand, caut = sub["verdict"].eq(CANDIDATE), _caution(sub)
            for used, color in ((False, AFTER), (True, USED)):
                p = sub["used"].eq(used) & ~cand
                ax.scatter(x[p & ~caut], v[p & ~caut], s=14, color=color, alpha=0.55 if used else 0.4, lw=0,
                           zorder=2)
                ax.scatter(x[p & caut], v[p & caut], s=24, marker="D", fc="none", ec=color, lw=1, zorder=2)
            ax.scatter(x[cand], v[cand], s=26, color=ACCENT, marker="x", lw=1.3, zorder=3)
        e = expected_at_mean(bl, s, k)
        if np.isnan(e):
            ax.text(i, 0.04, f"기준값 없음\n(휴식 {bl.slot_n.get(s, 0)}개)", ha="center", va="bottom", fontsize=8,
                    color=INK2, transform=ax.get_xaxis_transform(), zorder=4)
            continue
        ys.append(e)
        ax.hlines(e, i - 0.32, i + 0.32, color=INK, lw=2.2, zorder=4)
        ax.annotate(f"{e:.3g}", (i + 0.34, e), va="center", fontsize=8.5, color=INK, zorder=4)
        if k in rule.rule_metrics:
            cut = _cut(e, d, rule.rule_drop)
            hi = cut - d * 10 * abs(e)
            ax.fill_between([i - 0.36, i + 0.36], cut, hi, color=ACCENT, alpha=0.08, lw=0, zorder=0)
            ax.hlines(cut, i - 0.36, i + 0.36, color=ACCENT, lw=1, ls=":", zorder=1)
            ys.append(cut)
            if slot_caution and caution_drop < rule.rule_drop:   # IF 주의 뒤 첫 휴식은 이 기준으로 판정
                c2 = _cut(e, d, caution_drop)
                ax.hlines(c2, i - 0.36, i + 0.36, color=ACCENT, lw=1, ls="--", alpha=0.7, zorder=1)
                ys.append(c2)
    ax.set_xticks(range(len(SLOTS)), [f"{SLOT_LABEL.get(s, s)}\n(학습 {bl.slot_n.get(s, 0)})" for s in SLOTS])
    ax.set_xlim(-0.6, len(SLOTS) - 0.4)
    ys = [y for y in ys if np.isfinite(y)]
    pad = max((max(ys) - min(ys)) * 0.15, abs(u) * 0.05, 0.02)
    ax.set_ylim(min(ys) - pad, max(ys) + pad)
    ax.ticklabel_format(axis="y", useOffset=False)
    if bl.beta.get(k):
        ax.text(0.0, -0.22, f"β {bl.beta[k]:+.4f} / %HRR → 점은 평균 부하 {bl.load_mean:.0f}%로 맞춘 값",
                transform=ax.transAxes, fontsize=7.5, color=INK2)


def draw_delta_hr(ax, bl: PersonalBaseline, cap: float):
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
    lx, ly = np.sqrt(c * np.diag(sub)) * 1.4
    if len(ev):
        e = ev[_judged(ev)]
        rx, ry = residual(bl, e, fx), residual(bl, e, fy)
        for used, color in ((False, AFTER), (True, USED)):
            k = e["used"].eq(used) & ~e["verdict"].eq(CANDIDATE)
            ax.scatter(rx[k], ry[k], s=14, color=color, alpha=0.55 if used else 0.4, lw=0, zorder=2)
        k = e["verdict"].eq(CANDIDATE)
        ax.scatter(rx[k], ry[k], s=26, color=ACCENT, marker="x", lw=1.3, zorder=3)
        both = rx.notna() & ry.notna()   # 한 축 값이 없는 휴식은 점이 안 찍히므로 범위에도 넣지 않는다
        lx, ly = _limit(rx[both], lx), _limit(ry[both], ly)
    ax.set_xlim(-lx, lx)
    ax.set_ylim(-ly, ly)
    ax.set_xlabel(f"{LABEL[fx]} 잔차 (값 - 기대 값)")
    ax.set_ylabel(f"{LABEL[fy]} 잔차")
    ax.text(0.98, 0.98, f"d² 문턱 {c:.2f} (F 분포 99%, 잔차 {bl.mahal_n}개)\n3분 회복분율 축은 접어 그림",
            transform=ax.transAxes, fontsize=7.5, color=INK2, va="top", ha="right")


def draw_summary(ax, bl: PersonalBaseline, ev: pd.DataFrame):
    ax.axis("off")
    ax.set_title("학습 요약", loc="left", fontsize=10, color=INK)
    betas = [f"   · {LABEL.get(k, k)} {b:+.4f} / %HRR" for k, b in bl.beta.items() if b and k != "ln_rmssd_ratio"]
    off = ", ".join(f"{LABEL.get(k, k)} {b:+.4f}" for k, b in bl.beta_off.items() if k != "ln_rmssd_ratio")
    lines = [f"학습 마지막 근무일  {bl.learned_through}",
             f"학습 휴식  {bl.n_rests}개 · 근무일 {len(bl.days)}일"
             + (f" ({bl.days[0]} ~ {bl.days[-1]})" if bl.days else ""),
             "칸별 휴식  " + " · ".join(f"{SLOT_LABEL.get(s, s)} {bl.slot_n.get(s, 0)}" for s in SLOTS),
             "부하 보정 β  " + (f"기준 출발 {bl.load_mean:.0f}%HRR\n" + "\n".join(betas)
                              if betas else ("없음" if off else "없음 (부하 변화 부족)"))
             + (f"\n방향이 반대라 끈 β  {off}" if off else ""),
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
        lines.append(f"겹친 휴식  {int(_judged(ev).sum())}개 "
                     f"(학습 사용 {int(ev['used'].sum())} · 후보 {int(ev['verdict'].eq(CANDIDATE).sum())})")
    ax.text(0.0, 1.0, "\n".join(lines), transform=ax.transAxes, va="top", fontsize=8.5, color=INK, linespacing=1.6)


def plot_worker(key: str, bl: PersonalBaseline, ev: pd.DataFrame, path: Path, rule: RecoverySettings,
                bst: BaselineSettings):
    fig = plt.figure(figsize=(14, 9))
    gs = fig.add_gridspec(2, 3, hspace=0.45, wspace=0.42, top=0.88)
    for j, k in enumerate(METRICS):
        draw_metric(fig.add_subplot(gs[0, j]), bl, ev, k, rule, bst)
    draw_delta_hr(fig.add_subplot(gs[1, 0]), bl, bst.delta_hr_cap)
    draw_mahal(fig.add_subplot(gs[1, 1]), bl, ev)
    draw_summary(fig.add_subplot(gs[1, 2]), bl, ev)
    handles = [Line2D([], [], color=INK, lw=2.2, label="칸별 기대 값 (평균 부하)"),
               Line2D([], [], color=INK2, lw=1, ls="--", label="평소 값 (usual)"),
               Patch(fc=ACCENT, alpha=0.15, ec=ACCENT, ls=":", label=f"회복 규칙 후보 영역 ({rule.rule_drop:.0%} 나쁨)")]
    if len(ev):
        handles += [Line2D([], [], ls="", marker="o", color=USED, label="학습에 쓴 휴식"),
                    Line2D([], [], ls="", marker="o", color=AFTER, alpha=0.6, label="그 밖의 판정 휴식"),
                    Line2D([], [], ls="", marker="x", color=ACCENT, label="후보")]
        if _caution(ev[_judged(ev)]).any():
            handles += [Line2D([], [], ls="", marker="D", mfc="none", color=INK2,
                               label=f"IF 주의 뒤 휴식 (기준 {min(rule.rule_drop, bst.caution_rule_drop):.0%}, 주황 파선)")]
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
    ap.add_argument("--worker", action="append", help="이 작업자만 그림을 다시 그림 (여러 번 줄 수 있음)")
    args = ap.parse_args(argv)
    out = Path(args.out) if args.out else load_config(args.config).reports_dir / "recovery_events"
    bdir = out / "개인기준선"
    files = sorted(bdir.glob("*.yaml"))
    if not files:
        print(f"개인 기준선 YAML 이 없음: {bdir} (먼저 recovery_events.py 를 돌릴 것)")
        return 1
    baselines = {f.stem: load_baseline(f) for f in files}
    todo = [k for k in baselines if not args.worker or k in args.worker]
    if args.worker and not todo:
        print(f"고른 작업자의 기준선이 없음: {', '.join(args.worker)} (있는 것: {', '.join(baselines)})")
        return 1
    rule, bst, found = load_settings(out)
    if not found:
        print(f"{SETTINGS_FILE} 없음 → 판정 설정 기본값으로 그림 (예전 recovery_events 결과)")
    for key in todo:
        bl = baselines[key]
        ev = load_rests(out, key, bl, bst)
        path = bdir / f"{key}_기준선.png"
        plot_worker(key, bl, ev, path, rule, bst)
        print(f"{key}: 학습 휴식 {bl.n_rests}개 · 겹친 휴식 {len(ev)}개 → {path}")
    # 표·비교 그림은 --worker 와 상관없이 폴더의 모든 기준선으로 (PR #122 리뷰 7번)
    table(baselines).to_csv(bdir / "기준선_기대값.csv", index=False, encoding="utf-8-sig")
    print(f"기대 값 표: {bdir / '기준선_기대값.csv'}")
    compare = bdir / "기준선_비교.png"
    if len(baselines) > 1:
        plot_compare(baselines, compare)
        print(f"작업자 비교: {compare}")
    elif compare.exists():
        compare.unlink()
        print(f"기준선이 1명뿐이라 지난 {compare.name} 지움")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

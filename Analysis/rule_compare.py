"""회복 규칙 비교 — 지금 앱 규칙(옛)과 11-19에 정했던 규칙(새)을 같은 휴식에 나란히 돌린다. 판정 코드는 바꾸지 않는다.
2026-12-01 팀 결정: 지금 앱 규칙을 유지한다(분석설계_결정사항 8-8). 이 파일은 그 근거를 다시 내는 용도다.

  옛 = RMSSD 회복률·1분 회복분율 중 하나라도 20% 이상 나쁨 (RecoverySettings.rule_metrics, 폰 앱과 같음)
  새 = 3분 회복분율, 그 값이나 기준값이 없을 때만 RMSSD 회복률 (reference.judge_3min_first, 팀 결정 B-1 = 분석설계_결정사항 8-6)

이미 만든 휴식 요약만 읽는다(원시 CSV를 다시 채점하지 않음).

  [1] 계단 세트 (occupational_baseline.py 의 세트별.csv): 기준값 = 본인의 다른 평소 휴식 평균(자기 빼기, 3개 이상).
      '평소' 후보(오알림)·피로 잡음·기준을 바꿨을 때·구분력(AUC = 피로 휴식이 평소 휴식보다 나쁘게 나올 확률, 0.5 = 못 가름)
  [2] HALO 하루 수집 (week_board.py 제품 폴더의 휴식요약): 모두 평상시 휴식으로 본다(가정). 기준값 = 그 근무를 뺀
      본인의 같은 시간대 칸 휴식 평균(3개 이상). 옛 규칙으로 판정 가능하고(judgeable) 두 규칙 모두 기준값이 있는 같은
      휴식끼리 비교한다. '판정 지표 있음: 옛 · 새'(품질 통과 휴식 수)는 이 비교의 분모와 다르다
  [3] 같은 HALO 휴식에 회복 규칙 + 마할라노비스 + 추세를 모두 켠 판정(judge_personal). 개인 기준선은 그 근무를 뺀 나머지로
      배운다. 근무를 빼면 12번이 안 되므로 min_rests 6 으로 낮춘다. Isolation Forest 주의는 끈다(1분 요약을 안 읽음)
  [4] --replay 작업자:날짜  그 근무 앞까지 배운 기준선으로 그 근무를 판정 (실제로 알림이 난 날 다시 보기).
      휴식 요약의 판정·알림 상태를 그대로 써서 후보·취소된 휴식은 앱처럼 학습에서 빠진다.
      --alert-day 로 상시 감시 알림이 난 날을 학습에서 빼고 --learning-rests 로 학습 횟수를 앱과 맞춘다
  [5] --cancel-sim  가상 실험: 모든 휴식이 건강하고 알림은 모두 취소된다고 볼 때, 지금처럼 후보를 학습에서 빼면 알림 비율이
      날마다 어떻게 되나. 흔들림은 [2] 오전 칸의 사람 안 CV 중앙값. 지표끼리 독립으로 두고, 새 규칙은 3분이 늘 있다고 본다

짝 비교의 p 는 정확 McNemar 검정이다. 같은 사람의 휴식이 여러 번이라 서로 독립이 아니므로 참고만 한다.

실행 (Analysis 폴더에서, occupational_baseline.py 와 week_board.py 를 먼저 돌린다):
  .\\.venv\\Scripts\\python rule_compare.py --sets reports/occupational/세트별.csv
      --halo reports/week_board_1125-1130/제품 --skip P2:2026-11-30:3,4,6 --replay P1:2026-11-29 --replay P2:2026-11-30
      --alert-day P1:2026-11-25 --alert-day P2:2026-11-25 --learning-rests 11 --cancel-sim   (한 줄로, README 와 같음)
출력: 화면에만 찍는다 (참가자별 생체 값이 든 파일을 만들지 않음)
"""
from __future__ import annotations

import argparse
import re
from contextlib import contextmanager
from dataclasses import replace
from math import comb
from pathlib import Path

import numpy as np
import pandas as pd

import anomaly.baseline as B
from anomaly.recovery import CANDIDATE, NORMAL, RecoverySettings, judge
from anomaly.reference import AFTER_WORK, FATIGUE, METRICS_3MIN_FIRST, USUAL, judge_3min_first

OLD, NEW = "옛", "새"
METRICS = ("rmssd_ratio", "frac_1min", "frac_3min")
MIN_REF = 3
DROPS = (0.10, 0.15, 0.20, 0.25, 0.30, 0.35, 0.40)


def reference_of(rests: pd.DataFrame) -> dict[str, float]:
    """지표마다 평균. 값이 MIN_REF 개보다 적은 지표는 뺀다."""
    return {k: float(rests[k].mean()) for k in METRICS if rests[k].notna().sum() >= MIN_REF}


def change(row, ref: dict[str, float], rule: str) -> float:
    """규칙이 보는 기준 대비 변화(음수 = 나쁨). 옛은 두 지표 중 더 나쁜 쪽. 판정할 지표가 없으면 NaN."""
    def rel(k):
        ok = k in ref and ref[k] != 0 and pd.notna(row[k])
        return (row[k] - ref[k]) / abs(ref[k]) if ok else np.nan
    if rule == OLD:
        v = [x for x in (rel("rmssd_ratio"), rel("frac_1min")) if not np.isnan(x)]
        return min(v) if v else np.nan
    f3 = rel("frac_3min")
    return rel("rmssd_ratio") if np.isnan(f3) else f3


def hits(x: pd.Series, drop: float = 0.20) -> tuple[int, int]:
    """(후보 수, 판정 수). 경계는 제품 judge 와 같게 소수 오차를 없앤다."""
    x = x.dropna()
    return int((x.astype(float).round(9) <= -drop).sum()), len(x)


def mcnemar(a: pd.Series, b: pd.Series) -> tuple[int, int, float]:
    """(a만, b만, 정확 양측 p)"""
    only_a, only_b = int((a & ~b).sum()), int((~a & b).sum())
    n = only_a + only_b
    p = min(1.0, 2 * sum(comb(n, i) for i in range(min(only_a, only_b) + 1)) / 2 ** n) if n else 1.0
    return only_a, only_b, p


def auc(usual: pd.Series, fatigue: pd.Series) -> float:
    u, f = usual.dropna().to_numpy(float), fatigue.dropna().to_numpy(float)
    return float(np.mean([(x < y) + 0.5 * (x == y) for x in f for y in u])) if len(u) and len(f) else np.nan


def score_sets(sets: pd.DataFrame) -> pd.DataFrame:
    """[1] 판정 가능 세트에 규칙별 변화 열(옛·새)을 붙인다. 다른 평소 휴식이 3개 미만인 사람은 NaN."""
    s = sets[sets["judgeable"].eq(True)].copy()
    usual = s[s["condition"].eq(USUAL)]
    for i, r in s.iterrows():
        o = usual[usual["participant"].eq(r["participant"]) & (usual.index != i)]
        ref = reference_of(o) if len(o) >= MIN_REF else {}
        for rule in (OLD, NEW):
            s.loc[i, rule] = change(r, ref, rule)
    return s


def score_halo(h: pd.DataFrame) -> pd.DataFrame:
    """[2] 판정 가능 휴식에 규칙별 변화 열을 붙인다 (그 근무를 뺀 본인 같은 칸)."""
    j = h[h["judgeable"].eq(True)].copy()
    for i, r in j.iterrows():
        ref = reference_of(j[j["who"].eq(r["who"]) & j["slot"].eq(r["slot"]) & j["date"].ne(r["date"])])
        for rule in (OLD, NEW):
            j.loc[i, rule] = change(r, ref, rule)
    return j


def load_halo(folder: Path, skip: dict[tuple[str, str], set[int]] | None = None) -> pd.DataFrame:
    frames = []
    for p in sorted(folder.glob("P*_휴식요약.csv")):
        m = re.match(r"(P\d+)_(\d{4}-\d{2}-\d{2})_", p.name)
        d = pd.read_csv(p).assign(who=m[1], date=m[2])
        frames.append(d[~d["rest_no"].isin((skip or {}).get((m[1], m[2]), set()))])
    if not frames:
        raise SystemExit(f"휴식요약 CSV 가 없음: {folder}")
    return pd.concat(frames, ignore_index=True)


@contextmanager
def use_rule(rule: str):
    """judge_personal 이 쓰는 회복 규칙과 추세 지표를 잠깐 바꾼다. 추세도 지금 휴식에 3분이 있으면 3분, 없으면 RMSSD."""
    if rule == OLD:
        yield RecoverySettings()
        return
    orig_judge, orig_trend, has3 = B.judge, B._trend_hit, [False]

    def trend(points, k, bst):   # judge_personal 이 rule_metrics 순서(3분 → RMSSD)로 부른다
        if k == "frac_3min":
            v, e = points[-1]
            has3[0] = pd.notna(v) and pd.notna(e) and e != 0
            return orig_trend(points, k, bst) if has3[0] else ""
        return "" if has3[0] else orig_trend(points, k, bst)

    B.judge, B._trend_hit = judge_3min_first, trend
    try:
        yield replace(RecoverySettings(), rule_metrics=METRICS_3MIN_FIRST)
    finally:
        B.judge, B._trend_hit = orig_judge, orig_trend


def judge_shift(rule: str, day: pd.DataFrame, history: pd.DataFrame, min_rests: int, alert_days=(),
                keep_status: bool = False) -> pd.DataFrame | None:
    """history 로 기준선을 배워 day 의 판정 가능 휴식을 판정한다. 학습 휴식이 모자라면 None.
    keep_status 가 참이면 history 의 verdict·alerted 를 그대로 써서 후보·알림·취소된 휴식을 앱처럼 학습에서 뺀다.
    거짓이면 모두 '학습 중'으로 보고 넣는다(그 근무 빼기에서는 뒤 근무의 판정도 섞이므로)."""
    if not keep_status:
        history = history.assign(verdict="학습 중", alerted="없음")
    bst = B.BaselineSettings(min_rests=min_rests)
    bl = B.learn_baseline(history, sorted(history["date"].unique()), alert_days=alert_days, settings=bst)
    if bl is None:
        return None
    ok = day["judgeable"].eq(True)
    ev = day.assign(verdict=np.where(ok, "", "-"), alerted="", triggers="", if_caution="", mahal_d2=np.nan)
    with use_rule(rule) as st:
        out = B.judge_personal(ev, bl, st, bst)
    return out[out["verdict"].isin([NORMAL, CANDIDATE])]


def pipeline(h: pd.DataFrame, rule: str) -> pd.DataFrame:
    """[3] 근무마다 그 근무를 뺀 나머지로 배워 판정."""
    out = []
    for (who, date), day in h.groupby(["who", "date"]):
        o = h[h["who"].eq(who) & h["date"].ne(date)]
        res = judge_shift(rule, day, o, 6) if len(o) else None
        if res is not None:
            out.append(res)
    return pd.concat(out) if out else h.iloc[:0].assign(triggers="")


def cancel_sim(cv: dict[str, float], rule: str, days=20, per=6, n=1000, seed=1201) -> np.ndarray:
    """[5] 날마다 후보 비율. 모두 건강(진짜 평균 1)하고 후보는 학습에서 빠진다."""
    rng = np.random.default_rng(seed)
    c = np.array([cv[k] for k in METRICS])
    cols = [0, 1] if rule == OLD else [2]
    rate = np.zeros(days)
    for _ in range(n):
        hist = 1 + c * rng.standard_normal((12, 3))
        for d in range(days):
            v = 1 + c * rng.standard_normal((per, 3))
            cand = ((v / hist.mean(0) - 1)[:, cols] <= -0.20).any(1)
            rate[d] += cand.sum()
            hist = np.vstack([hist, v[~cand]])
    return rate / (n * per)


def within_cv(j: pd.DataFrame) -> dict[str, float]:
    """오전 칸 사람 안 CV(SD ÷ 평균)의 중앙값. 휴식 5개 미만인 사람은 뺀다."""
    out = {}
    for k in METRICS:
        g = j[j["slot"].eq("AM")].groupby("who")[k].agg(["mean", "std", "count"])
        g = g[g["count"] >= 5]
        out[k] = float((g["std"] / g["mean"]).median())
    return out


def _frac(t: tuple[int, int]) -> str:
    return f"{t[0]}/{t[1]}"


def both_judged(d: pd.DataFrame) -> pd.DataFrame:
    """두 규칙 모두 판정한 휴식만. 규칙마다 NaN 을 따로 빼면 분모가 달라진다 (PR #223 리뷰)."""
    return d[d[OLD].notna() & d[NEW].notna()]


def _paired(d: pd.DataFrame) -> str:
    d = both_judged(d)
    a, b, p = mcnemar(d[OLD].round(9) <= -0.20, d[NEW].round(9) <= -0.20)
    return f"같은 휴식 {len(d)}개: 옛만 {a} · 새만 {b} (p {p:.3f})"


def _pairs(values: list[str], sep: str, n: int) -> list[list[str]]:
    out = [v.split(sep, n - 1) for v in values]
    bad = [v for v, o in zip(values, out) if len(o) != n]
    if bad:
        raise SystemExit(f"형식이 맞지 않음: {bad}")
    return out


def main(argv=None) -> None:
    ap = argparse.ArgumentParser(description="회복 규칙 비교 (옛 / 새)")
    ap.add_argument("--sets", help="occupational_baseline.py 의 세트별.csv")
    ap.add_argument("--halo", help="휴식요약 CSV 폴더 (week_board.py 의 제품 폴더)")
    ap.add_argument("--skip", action="append", default=[], metavar="작업자:날짜:번호,번호", help="뺄 HALO 휴식 (실험한 휴식)")
    ap.add_argument("--replay", action="append", default=[], metavar="작업자:날짜")
    ap.add_argument("--alert-day", action="append", default=[], metavar="작업자:날짜", help="--replay 학습에서 뺄 날")
    ap.add_argument("--learning-rests", type=int, default=RecoverySettings().learning_rests, help="--replay 의 학습 휴식 수")
    ap.add_argument("--cancel-sim", action="store_true")
    a = ap.parse_args(argv)
    if not a.sets and not a.halo:
        ap.error("--sets 나 --halo 가 있어야 함")
    if (a.replay or a.cancel_sim) and not a.halo:
        ap.error("--replay · --cancel-sim 은 --halo 가 있어야 함")

    if a.sets:
        s = score_sets(pd.read_csv(a.sets))
        groups = {"평소(오알림)": s["condition"].eq(USUAL), "피로(잡음)": s["condition"].isin(FATIGUE),
                  "작업 뒤": s["condition"].eq(AFTER_WORK)}
        print("[1] 계단 세트 (자기 빼기)")
        for rule in (OLD, NEW):
            print(f"  {rule}: " + " · ".join(f"{g} {_frac(hits(s.loc[m, rule]))}" for g, m in groups.items()))
        u, f = s[groups["평소(오알림)"]], s[groups["피로(잡음)"]]
        print("  평소", _paired(u), "| 피로", _paired(f))
        for rule in (OLD, NEW):
            print(f"  {rule} 기준별(오알림, 피로 잡음): "
                  + " · ".join(f"{d:.0%} {_frac(hits(u[rule], d))}, {_frac(hits(f[rule], d))}" for d in DROPS))
        pu, pf = u[u["slot"].ne("AM")], f[f["slot"].ne("AM")]
        n_pm = int(pu[OLD].notna().sum())
        print("  구분력(AUC): " + " · ".join(f"{r} {auc(u[r], f[r]):.2f}" for r in (OLD, NEW))
              + f" | 오후 휴식끼리만(평소 {n_pm}개): " + " · ".join(f"{r} {auc(pu[r], pf[r]):.2f}" for r in (OLD, NEW)))
        none = [int(hits(g[NEW])[0] == 0 and hits(g[NEW])[1] >= 3) for _, g in f.groupby("participant")]
        print(f"  새 규칙으로 피로 휴식(3번 이상)을 하나도 못 잡은 사람: {sum(none)}명")

    if a.halo:
        skip = {(w, d): {int(x) for x in n.split(",")} for w, d, n in _pairs(a.skip, ":", 3)}
        h = load_halo(Path(a.halo), skip)
        j = score_halo(h)
        same = both_judged(j)
        print("[2] HALO 하루 수집 (그 근무 빼기, 모두 평상시로 봄)")
        good = h[h["hold_reason"].isna() & ~h["verdict"].fillna("").isin(["보류", "부하 미달", "휴식 미확인"])]
        n_old = int((good["frac_1min"].notna() | good["rmssd_ratio"].notna()).sum())
        n_new = int((good["frac_3min"].notna() | good["rmssd_ratio"].notna()).sum())
        print(f"  품질 통과 휴식 {len(good)}개 중 판정 지표 있음: 옛 {n_old} · 새 {n_new}")
        for rule in (OLD, NEW):
            print(f"  {rule}: 오알림 {_frac(hits(same[rule]))} | 기준별 " + " · ".join(f"{d:.0%} {_frac(hits(same[rule], d))}" for d in DROPS))
        only = int(j[OLD].notna().sum() + j[NEW].notna().sum() - 2 * len(same))
        print(" ", _paired(j) + f" | 한 규칙만 판정해 뺀 휴식 {only}개")
        cv = within_cv(j)
        print("  사람 안 흔들림(오전 칸 CV 중앙값): " + " · ".join(f"{k} {v:.2f}" for k, v in cv.items()))
        print("[3] 회복 규칙 + 마할라노비스 + 추세 (그 근무 빼기, min_rests 6, IF 끔)")
        for rule in (OLD, NEW):
            o = pipeline(h, rule)
            why = o["triggers"].str.split(";").explode()
            print(f"  {rule}: 후보 {int(o['verdict'].eq(CANDIDATE).sum())}/{len(o)} 이유 {why[why.ne('')].value_counts().to_dict()}")
        if a.replay:
            print(f"[4] 실제 알림 날 다시 보기 (그 앞까지 학습 {a.learning_rests}번)")
        alert = _pairs(a.alert_day, ":", 2)
        for who, date in _pairs(a.replay, ":", 2):
            g = h[h["who"].eq(who)]
            res = {r: judge_shift(r, g[g["date"].eq(date)], g[g["date"].lt(date)], a.learning_rests,
                                  [d for w, d in alert if w == who], keep_status=True) for r in (OLD, NEW)}
            print(f"  {who} {date}: " + " · ".join(
                f"{r} {'학습 모자람' if x is None else _frac((int(x['verdict'].eq(CANDIDATE).sum()), len(x)))}" for r, x in res.items()))
        if a.cancel_sim:
            print("[5] 취소가 쌓일 때 (가상, 모두 건강): 하루 후보 비율 1일째 → 5일째 → 20일째")
            for rule in (OLD, NEW):
                r = cancel_sim(cv, rule)
                print(f"  {rule}: {r[0]:.0%} → {r[4]:.0%} → {r[19]:.0%}")


if __name__ == "__main__":
    main()

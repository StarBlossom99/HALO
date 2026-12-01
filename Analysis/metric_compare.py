"""회복 판정 지표 고르기 — 팀 결정 B-1 (판정 지표와 위험 기준, 분석설계_결정사항 8-6. 2026-12-01 8-8로 지금 앱 규칙 유지).
판정 코드는 바꾸지 않는다.

계단 세트(본 수집 D1~D3 + 매일 한 세트 D4~)를 occupational_baseline.collect_sets 로 모아(13단계 휴식 요약 정의:
근무 시작 기준선, 회복 시작 = 걷기 뒤 60초 정지, 출발 심박 −10~+30초) 지표마다 아래를 낸다.

  [1] 안정성 (평소 판정 가능 세트)
      사람 간 SD  = 사람별 평소 평균들의 SD (ddof 1). 크면 여러 사람을 묶은 기준값(직업군 기준선)이 안 맞는다
      사람 안 SD  = 사람별 평소 분산(ddof 1)의 평균의 제곱근. 날마다 흔들리는 정도
      ICC        = 사람 간 SD² ÷ (사람 간 SD² + 사람 안 SD²). 전체 흔들림 중 '사람이 달라서' 생기는 몫
      사람 안 CV  = 사람별 (SD ÷ 평균)의 평균. 단위가 다른 지표를 같은 잣대로 비교. 개인 기준선에서는 작을수록 좋다
  [2] 피로 세트 z = (피로 세트 값 − 본인 평소 평균) ÷ 본인 평소 SD. 피로 세트마다 구해 중앙값. 음수 = 나빠짐.
      본인 평소 세트가 3개 미만인 사람은 뺀다
  [3] 기준별 오알림·피로 잡음. 기준값 = 본인의 다른 평소 세트(평소 세트를 판정할 때는 자기 세트를 뺌), 3개 이상일 때만
      pct x : (값 − 평균) ÷ |평균| ≤ −x     (지금 판정: 20%. 제품 anomaly/recovery.judge 와 같은 식이라 정확히 x 나쁜
                                            값도 후보, 평균이 0 이면 판정 못 함. 지표는 모두 클수록 좋음)
      z k   : 값 < 평균 − k × SD
      min   : 값 < 본인 평소 최솟값        (평소 세트가 적을 때 '하위 몇 %'는 사실상 이것)
  [4] 두 지표 조합 (20%): OR(하나라도) / AND(둘 다) / 앞 지표 우선·없으면 뒤 지표(fallback)

조건(평소 / 하루 피로 / 단기 피로)은 anomaly/reference.condition_of 의 일정 라벨이다. 설문 피로로 확인한 값이 아니고,
피로 세트는 모두 오후라 시간대 차이가 섞인다. 결과는 reports/metric_compare/ 에만 쓴다 (현황판·판정과 별개).

실행 (Analysis 폴더에서, 계단 세트 날짜 폴더를 모두 넣는다. 주말·자전거·달리기 폴더는 넣지 않는다):
  .\\.venv\\Scripts\\python metric_compare.py data/2026-11-12 data/2026-11-13 data/2026-11-16 data/2026-11-18 data/2026-11-19
출력 (reports/metric_compare/):
  세트별.csv  세트마다 조건·시간대 칸·판정 가능 여부·지표 (휴식 요약 열 그대로)
  안정성.csv  [1]   피로z.csv  [2]   기준비교.csv  [3]   조합비교.csv  [4]
"""
from __future__ import annotations

import argparse
import itertools
import sys
from pathlib import Path

import numpy as np
import pandas as pd

from analyze import collect_csvs
from anomaly.recovery import RecoverySettings
from anomaly.reference import FATIGUE, USUAL, eligible
from occupational_baseline import collect_sets
from resilience.config import load_config

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

# 휴식 요약 열 → 이름. 모두 클수록 회복이 좋다 (anomaly/recovery.py DIRECTIONS 와 같음)
METRICS = {
    "hrr60": "HRR60",
    "frac_1min": "1분 회복분율",
    "frac_3min": "3분 회복분율",
    "drop_1_3": "1→3분 하강",
    "rmssd_ratio": "RMSSD 회복률",
}
RULES = [("pct", 0.1), ("pct", 0.2), ("pct", 0.3), ("z", 1.0), ("z", 1.5), ("z", 2.0), ("min", None)]
MIN_REF = 3          # 기준값을 만들 최소 평소 세트 수
COMBO_PCT = 0.2


def rule_label(rule: tuple[str, float | None]) -> str:
    kind, x = rule
    if kind == "pct":
        return f"평소 대비 {int(round(x * 100))}% 저하"
    if kind == "z":
        return f"평균 − {x:g} SD"
    return "본인 평소 최솟값 미만"


def judge(value: float, ref: pd.Series, rule: tuple[str, float | None]) -> float:
    """후보면 True, 아니면 False, 판정 못 하면 NaN (값이 없거나 기준 세트가 MIN_REF 미만)."""
    ref = ref.dropna()
    if len(ref) < MIN_REF or pd.isna(value):
        return np.nan
    kind, x = rule
    m = ref.mean()
    if kind == "pct":
        # 제품 recovery.judge 와 같은 경계·소수 오차 처리 (PR #116 리뷰: 예전 식은 정확히 x 나쁜 값을 정상으로 봤음)
        if m == 0:
            return np.nan
        return bool(round((value - m) / abs(m), 9) <= -x)
    if kind == "z":
        return bool(value < m - x * ref.std(ddof=1))
    if kind == "min":
        return bool(value < ref.min())
    raise ValueError(f"모르는 기준: {kind}")


def _ref(usual: pd.DataFrame, row, self_out: bool) -> pd.DataFrame:
    base = usual[usual["participant"] == row.participant]
    return base[base["set_id"] != row.set_id] if self_out else base


def stability(usual: pd.DataFrame, judged: pd.DataFrame, metrics: dict[str, str] = METRICS) -> pd.DataFrame:
    """[1] 지표별 안정성. usual = 평소 판정 가능 세트, judged = 판정 가능 세트 전체 (구한 비율 분모)."""
    rows = []
    people = sorted(usual["participant"].unique())
    for col, name in metrics.items():
        u = usual.dropna(subset=[col])
        g = u.groupby("participant")[col]
        within = float(np.sqrt(g.var(ddof=1).mean())) if len(u) else np.nan
        between = float(g.mean().std(ddof=1)) if g.ngroups > 1 else np.nan
        icc = between ** 2 / (between ** 2 + within ** 2) if within and not np.isnan(within) else np.nan
        cv = float((g.std(ddof=1) / g.mean().abs()).mean()) if len(u) else np.nan
        rows.append({"metric": col, "name": name, "computed": int(judged[col].notna().sum()), "judgeable": len(judged),
                     "usual_n": len(u), "usual_n_by_person": "/".join(str(int(g.size().get(p, 0))) for p in people),
                     "between_sd": between, "within_sd": within, "between_over_within": between / within if within else np.nan,
                     "icc": icc, "within_cv": cv})
    return pd.DataFrame(rows)


def fatigue_z(usual: pd.DataFrame, fatigue: pd.DataFrame, metrics: dict[str, str] = METRICS) -> pd.DataFrame:
    """[2] 피로 세트의 본인 평소 대비 z 와 변화율."""
    rows = []
    for col, name in metrics.items():
        zs, rel = [], []
        for p, f in fatigue.groupby("participant"):
            u = usual.loc[usual["participant"] == p, col].dropna()
            if len(u) < MIN_REF:
                continue
            for v in f[col].dropna():
                zs.append((v - u.mean()) / u.std(ddof=1))
                rel.append(v / u.mean() - 1)
        zs = np.array(zs)
        rows.append({"metric": col, "name": name, "fatigue_n": len(zs),
                     "z_median": float(np.median(zs)) if len(zs) else np.nan,
                     "z_below_minus1": float((zs < -1).mean()) if len(zs) else np.nan,
                     "change_median": float(np.median(rel)) if rel else np.nan})
    return pd.DataFrame(rows)


def _count(usual: pd.DataFrame, fatigue: pd.DataFrame, decide) -> dict:
    """decide(row, self_out) → True/False/NaN. 평소 세트 오알림과 피로 세트 잡음 (판정 못 한 세트는 분모에서 뺌)."""
    out = {}
    for key, df, self_out in (("false_alarm", usual, True), ("fatigue_hit", fatigue, False)):
        hits = [h for h in (decide(r, self_out) for r in df.itertuples(index=False)) if not pd.isna(h)]
        out[key], out[key + "_n"] = int(sum(hits)), len(hits)
    return out


def rule_table(usual: pd.DataFrame, fatigue: pd.DataFrame, metrics: dict[str, str] = METRICS,
               rules=RULES) -> pd.DataFrame:
    """[3] 지표 × 기준별 오알림·피로 잡음."""
    rows = []
    for col, name in metrics.items():
        for rule in rules:
            c = _count(usual, fatigue, lambda r, so: judge(getattr(r, col), _ref(usual, r, so)[col], rule))
            rows.append({"metric": col, "name": name, "rule": rule_label(rule), **c})
    return pd.DataFrame(rows)


def combo_table(usual: pd.DataFrame, fatigue: pd.DataFrame, metrics: dict[str, str] = METRICS,
                pct: float = COMBO_PCT) -> pd.DataFrame:
    """[4] 두 지표 조합. fallback = 앞 지표로 판정하고, 앞 지표를 판정 못 할 때만 뒤 지표 (순서 두 가지 모두)."""
    rule = ("pct", pct)
    rows = []

    def decide(r, so, cols, mode):
        ref = _ref(usual, r, so)
        js = [judge(getattr(r, c), ref[c], rule) for c in cols]
        if mode == "fallback":
            return js[0] if not pd.isna(js[0]) else js[1]
        js = [j for j in js if not pd.isna(j)]
        if not js:
            return np.nan
        return any(js) if mode == "OR" else all(js)

    for a, b in itertools.combinations(metrics, 2):
        for mode, cols in (("OR", (a, b)), ("AND", (a, b)), ("fallback", (a, b)), ("fallback", (b, a))):
            c = _count(usual, fatigue, lambda r, so: decide(r, so, cols, mode))
            label = {"OR": "하나라도", "AND": "둘 다", "fallback": "앞 지표 우선, 없으면 뒤 지표"}[mode]
            rows.append({"metrics": f"{metrics[cols[0]]} + {metrics[cols[1]]}", "mode": label, **c})
    return pd.DataFrame(rows)


def _frac(n, d) -> str:
    return f"{n}/{d}"


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="계단 세트 → 회복 판정 지표 안정성·기준별 오알림 비교 (팀 결정 B-1)")
    ap.add_argument("inputs", nargs="+", help="계단 세트 CSV 파일 또는 날짜 폴더")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    ap.add_argument("--out", help="출력 폴더 (기본 <reports_dir>/metric_compare)")
    args = ap.parse_args(argv)

    cfg = load_config(args.config)
    files = collect_csvs(args.inputs)
    if not files:
        print("처리할 CSV 없음")
        return 1
    out = Path(args.out) if args.out else cfg.reports_dir / "metric_compare"
    out.mkdir(parents=True, exist_ok=True)

    print("세트 모으기:")
    sets = collect_sets(cfg, files, RecoverySettings())
    if sets.empty:
        print("세트 없음")
        return 1
    sets["judgeable_set"] = eligible(sets)
    sets.to_csv(out / "세트별.csv", index=False, encoding="utf-8-sig")
    ok = sets[sets["judgeable_set"]]
    usual = ok[ok["condition"] == USUAL]
    fatigue = ok[ok["condition"].isin(FATIGUE)]
    by_cond = sets["condition"].value_counts().to_dict()
    print(f"\n세트 {len(sets)}개 {by_cond} · 판정 가능 {len(ok)} (평소 {len(usual)} · 피로 {len(fatigue)})")
    held = sets[~sets["judgeable_set"]]
    if len(held):
        print("  판정 못 함:", ", ".join(f"{r.set_id}({r.verdict})" for r in held.itertuples()))

    st = stability(usual, ok)
    st.to_csv(out / "안정성.csv", index=False, encoding="utf-8-sig")
    print("\n[1] 지표별 안정성 (평소 판정 가능 세트)")
    print(st.drop(columns="metric").round(3).to_string(index=False))

    fz = fatigue_z(usual, fatigue)
    fz.to_csv(out / "피로z.csv", index=False, encoding="utf-8-sig")
    print("\n[2] 피로 세트 z (본인 평소 SD 단위, 음수 = 나빠짐)")
    print(fz.drop(columns="metric").round(2).to_string(index=False))

    rt = rule_table(usual, fatigue)
    rt.to_csv(out / "기준비교.csv", index=False, encoding="utf-8-sig")
    print("\n[3] 기준별 오알림(평소 세트, 자기 빼기) · 피로 잡음")
    show = rt.assign(오알림=[_frac(a, b) for a, b in zip(rt.false_alarm, rt.false_alarm_n)],
                     피로잡음=[_frac(a, b) for a, b in zip(rt.fatigue_hit, rt.fatigue_hit_n)])
    print(show[["name", "rule", "오알림", "피로잡음"]].to_string(index=False))

    ct = combo_table(usual, fatigue)
    ct.to_csv(out / "조합비교.csv", index=False, encoding="utf-8-sig")
    print(f"\n[4] 두 지표 조합 (평소 대비 {int(COMBO_PCT * 100)}%)")
    show = ct.assign(오알림=[_frac(a, b) for a, b in zip(ct.false_alarm, ct.false_alarm_n)],
                     피로잡음=[_frac(a, b) for a, b in zip(ct.fatigue_hit, ct.fatigue_hit_n)])
    print(show[["metrics", "mode", "오알림", "피로잡음"]].to_string(index=False))
    print(f"\n[참고] 피로 세트는 모두 오후라 시간대 차이가 섞인다. 결과: {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

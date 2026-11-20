"""합성 오알림 실험 — 정상 휴식이 얼마나 흔들리면 개인 기준선 판정이 몇 % 오알림을 내는지 (11-20 회의 자료 근거).

kotlin_fixture.random_specs 의 무작위 8시간 근무일(시드마다 10일)을 그대로 쓰되, 휴식 IBI 흔들림을 회복 속도와 함께 움직이게 바꾼다.
random_specs 는 휴식마다 흔들림을 회복과 상관없이 뽑아 RMSSD 회복률이 마구 출렁였다(오알림 51%, 생성기 탓). 여기서는
  휴식 IBI 흔들림 = 그날 기준선 흔들림 × (55초 / 회복 속도 tau)^0.5 × exp(N(0, σ))
  σ          같은 사람 정상 휴식의 RMSSD 출렁임 (실제 값을 모름 → --sigma 로 여러 단계)
  --tau-sd   정상 휴식 회복 속도의 로그 흔들림 (random_specs 는 0.2. 0.1 이면 ln(tau/55) 를 절반으로 줄임)
tau ≥ 110초인 '아주 느린 회복'(random_specs 의 10%)은 그대로 두고, 학습 기간 뒤 이것을 후보로 잡는지(재현) 센다.
학습·판정 흐름은 kotlin_fixture.chain_days (recovery_events.py 와 같은 작업자별 흐름: 날마다 분석 → 근무 종료 뒤 기준선 학습).

센 것
  오알림률    품질 정상·휴식 앞 걷기 있음·보통 회복(tau < 110) 휴식 중, 판정('정상'·'후보')된 것 가운데 '후보' 비율
  하루당      위 후보 수 ÷ 판정이 난 근무일 수
  근거        후보의 판정 근거(회복 규칙·마할라노비스·추세) 수
  느린 회복   아주 느린 회복 휴식 중 판정된 것 가운데 '후보' 수
  넣은 사건   최소 안전선(정지 심박 160)·맥박 신호 소실(길이별)이 상시 감시 후보로 잡힌 수, 후보 중 넣은 사건과 맞는 수
흔들림 크기는 잰 값이 아니라 고른 값이라 결과는 참고값이다. 현장 데이터로 정상 흔들림을 재면 그 값으로 다시 돌린다.

결과: reports/false_alarm_sim/요약.csv (조건별 한 줄), 휴식.csv (휴식별 판정). 시드 5개 × 10일 한 조건에 약 5분, --jobs 로 나란히.

실행 (Analysis 폴더에서, 11-20 회의 자료 표):
  .\\.venv\\Scripts\\python false_alarm_sim.py --sigma 0.05 0.10 0.20 0.30 --tau-sd 0.2 --jobs 4
  .\\.venv\\Scripts\\python false_alarm_sim.py --sigma 0.10 0.20 --tau-sd 0.1 --jobs 2
"""
from __future__ import annotations

import argparse
import contextlib
import io
import sys
import tempfile
from collections import Counter
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np
import pandas as pd

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))

import kotlin_fixture as kf  # noqa: E402
from resilience.config import load_config  # noqa: E402
from tests.synth_shift import DaySpec  # noqa: E402

TAU_TYPICAL = 55.0     # random_specs 의 보통 회복 속도 중앙 (초)
TAU_SD_BASE = 0.2      # random_specs 의 보통 회복 속도 로그 흔들림
SLOW_TAU = 110.0       # 이 이상은 '아주 느린 회복' (random_specs 가 10% 넣음)
OUT = ROOT / "reports" / "false_alarm_sim"


def couple_rmssd(specs: list[DaySpec], sigma: float, tau_sd: float, rng: np.random.RandomState) -> None:
    """휴식 IBI 흔들림을 회복 속도와 함께 움직이게 바꾼다 (specs 를 고침). 휴식 순서대로 난수를 쓴다."""
    for spec in specs:
        for r in spec.rests:
            if r.tau < SLOW_TAU and tau_sd != TAU_SD_BASE:
                r.tau = float(TAU_TYPICAL * (r.tau / TAU_TYPICAL) ** (tau_sd / TAU_SD_BASE))
            r.jitter = float(spec.base_jitter * (TAU_TYPICAL / r.tau) ** 0.5 * np.exp(rng.normal(0, sigma)))


def run_case(sigma: float, tau_sd: float, seeds: list[int], days: int) -> tuple[list[dict], dict]:
    """한 조건: 시드마다 근무일을 만들어 이어 돌리고 휴식별 판정·넣은 사건 검출을 돌려준다."""
    cfg = load_config(ROOT / "config.yaml")
    rows: list[dict] = []
    events = Counter()
    for seed in seeds:
        specs, by = kf.random_specs(seed, days)
        couple_rmssd(specs, sigma, tau_sd, np.random.RandomState(1000 + seed))
        with tempfile.TemporaryDirectory() as tmp, contextlib.redirect_stdout(io.StringIO()):
            chain = kf.chain_days(cfg, Path(tmp), specs, Path(tmp), by, name="d{k}")
        for spec, d in zip(specs, chain):
            _count_events(spec, d, events)
            for no, (e, r) in enumerate(zip(d["events"], spec.rests), 1):
                rows.append({"sigma": sigma, "tau_sd": tau_sd, "seed": seed, "date": spec.day, "rest_no": no,
                             "tau": round(r.tau, 1), "quality": r.quality, "walk": r.walk, "slow": r.tau >= SLOW_TAU,
                             "verdict": e["verdict"], "triggers": e["triggers"], "if_caution": e["if_caution"],
                             "rmssd_ratio": e.get("rmssd_ratio"), "frac_1min": e.get("frac_1min")})
    return rows, dict(events)


def _count_events(spec: DaySpec, d: dict, c: Counter) -> None:
    """넣은 최소 안전선·맥박 소실이 상시 감시 후보(넣은 구간 앞뒤 60초 안에 난 것)로 잡혔는지."""
    t = lambda ms: kf.EPOCH + pd.Timedelta(milliseconds=ms)  # noqa: E731
    mons = [(m["kind"], t(m["fired_at"])) for m in d["monitor"]]
    matched = set()
    for kind, items, want in (("최소 안전선", spec.high_hr, "MIN_SAFETY"), ("맥박 소실", spec.pulse_loss, "PULSE_LOSS")):
        for at, dur in items:
            a = pd.Timestamp(f"{spec.day} {at}")
            hit = [i for i, (k, f) in enumerate(mons)
                   if k == want and a - pd.Timedelta(seconds=60) <= f <= a + pd.Timedelta(seconds=dur + 60)]
            label = kind if kind == "최소 안전선" else f"{kind} {'60초 미만' if dur < 60 else '60초 이상'}"
            c[f"{label} 넣음"] += 1
            c[f"{label} 잡힘"] += bool(hit)
            matched.update(hit)
    c["상시 감시 후보"] += len(mons)
    c["상시 감시 후보 중 넣은 사건"] += len(matched)


def summarize(rows: list[dict], events: dict) -> dict:
    df = pd.DataFrame(rows)
    ok = df[(df["quality"] == "ok") & df["walk"] & df["verdict"].isin(["정상", "후보"])]
    norm, slow = ok[~ok["slow"]], ok[ok["slow"]]
    fa = int((norm["verdict"] == "후보").sum())
    n_days = ok[["seed", "date"]].drop_duplicates().shape[0]
    trig = Counter(t for s in norm.loc[norm["verdict"] == "후보", "triggers"] for t in s.split(";") if t)
    return {"sigma": df["sigma"].iat[0], "tau_sd": df["tau_sd"].iat[0], "정상_휴식": len(norm), "오알림": fa,
            "오알림률": round(fa / len(norm), 3) if len(norm) else np.nan, "판정_근무일": n_days,
            "하루당": round(fa / n_days, 2) if n_days else np.nan,
            "근거": ", ".join(f"{k} {v}" for k, v in trig.most_common()),
            "느린_회복": len(slow), "느린_회복_후보": int((slow["verdict"] == "후보").sum()), **events}


def main() -> int:
    ap = argparse.ArgumentParser(description="합성 오알림 실험 (정상 휴식 흔들림별 오알림률)")
    ap.add_argument("--sigma", type=float, nargs="+", default=[0.05, 0.10, 0.20, 0.30], help="정상 휴식 RMSSD 흔들림 σ")
    ap.add_argument("--tau-sd", type=float, nargs="+", default=[TAU_SD_BASE], help="정상 회복 속도 로그 흔들림 (기본 0.2)")
    ap.add_argument("--seeds", type=int, nargs="+", default=[1, 2, 3, 4, 5])
    ap.add_argument("--days", type=int, default=10)
    ap.add_argument("--jobs", type=int, default=1, help="조건을 나란히 돌릴 프로세스 수")
    args = ap.parse_args()
    cases = [(s, t) for t in args.tau_sd for s in args.sigma]
    with ProcessPoolExecutor(max_workers=max(1, args.jobs)) as ex:
        results = list(ex.map(run_case, [c[0] for c in cases], [c[1] for c in cases],
                              [args.seeds] * len(cases), [args.days] * len(cases)))
    OUT.mkdir(parents=True, exist_ok=True)
    summary = pd.DataFrame([summarize(rows, ev) for rows, ev in results])
    rests = pd.DataFrame([r for rows, _ in results for r in rows])
    summary.to_csv(OUT / "요약.csv", index=False, encoding="utf-8-sig")
    rests.to_csv(OUT / "휴식.csv", index=False, encoding="utf-8-sig")
    for r in summary.to_dict("records"):
        print(f"σ {r['sigma']:.2f} · 회복 속도 흔들림 {r['tau_sd']:.1f}: 정상 휴식 {r['정상_휴식']} 중 후보 {r['오알림']} "
              f"({r['오알림률']:.0%}) · 하루 {r['하루당']:.1f}건 · {r['근거']} · 느린 회복 {r['느린_회복_후보']}/{r['느린_회복']}")
    ev = summary.iloc[0]
    print("넣은 사건 (첫 조건): " + " · ".join(f"{k} {int(ev[k])}" for k in summary.columns
                                         if k.endswith(("넣음", "잡힘")) or k.startswith("상시 감시")))
    print(f"결과: {OUT / '요약.csv'}, {OUT / '휴식.csv'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

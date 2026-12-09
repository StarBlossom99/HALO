"""맥박 신호 소실 '다시 보기' 안 비교 (2026-12-08, 팀 안건 전. 판정 코드 `anomaly/monitor.py`는 바꾸지 않는다).

지금 규칙(`monitor._pulse_loss_piece`): 마지막 유효 심박·IBI부터 잰 시간 60초(또는 벽시계 90초)가 차는 순간,
[마지막 유효 값, 그 순간)의 10초 가속도 SD 중앙값을 **한 번만** 본다. 정지 경계(`still_sd`) 이상이면 버리고,
유효 값이 다시 들어올 때까지 그 간격을 다시 보지 않는다. 그래서 계단을 1분 넘게 오르는 동안 워치가 심박을 놓치다
그대로 쓰러지면 맥박 신호 소실이 울리지 않는다.

다시 보기 안: 첫 검사는 지금과 똑같다(지금 울리는 후보는 그대로). 첫 검사가 움직임으로 걸러진 간격만 그 뒤 매초 다시 본다.
  hold60  마지막으로 움직인 10초 칸(SD ≥ still_sd)이 끝난 시각부터 60초(벽시계) 이어 가만히 있으면 울림 (추천안)
  med60   바로 앞 60초의 10초 가속도 SD 중앙값이 정지면 울림 (가만히 30초 남짓이면 울림. 비교용)
첫 검사 때 가속도가 없어 걸러진 간격은 다시 보지 않는다. 다시 봐서 낸 후보는 rule 칸이 RECHECK 이다.

실행 (Analysis 폴더): recovery_events.py 인자를 그대로 주고 --out 만 이 스크립트 것으로 준다.
  .\\.venv\\Scripts\\python pulse_loss_recheck.py <CSV·폴더> --shift-start .. [--day-shift ..] --no-iforest --out reports/pulse_recheck
  → <out>/지금/·<out>/<변형>/ 에 recovery_events 결과·로그, 화면에 두 쪽 맥박 신호 소실 수와 새 후보.
"""
from __future__ import annotations

import argparse
import contextlib
import sys
from pathlib import Path

import numpy as np
import pandas as pd

import anomaly.monitor as M
import recovery_events

VARIANTS = ("hold60", "med60")
RECHECK = "RECHECK"
WINDOW = pd.Timedelta(seconds=60)
BIN = pd.Timedelta(seconds=10)


def recheck_piece(a, b, closed, acc_sec, spo2, sd10, intervals, st, *, variant: str = "hold60", first=None):
    """`monitor._pulse_loss_piece` 와 같은 인자. 지금 규칙이 후보를 내면 그대로 돌려주고, 움직임으로 걸렀으면 다시 본다."""
    first = first or M._pulse_loss_piece
    row = first(a, b, closed, acc_sec, spo2, sd10, intervals, st)
    if row is not None:
        return row
    if (b - a).total_seconds() < min(st.pulse_measured_s, st.pulse_wall_s):
        return None
    secs = pd.date_range(a.floor("s") + pd.Timedelta(seconds=1), b.floor("s"), freq="1s")
    if len(secs) == 0:
        return None
    in_spo2 = np.zeros(len(secs), dtype=bool)
    for s0, s1 in spo2:
        in_spo2 |= (secs > s0) & (secs <= s1)
    measured = np.cumsum(secs.isin(acc_sec) & ~in_spo2)
    wall = np.cumsum(~in_spo2)
    hit = np.flatnonzero((measured >= st.pulse_measured_s) | (wall >= st.pulse_wall_s))
    if len(hit) == 0:
        return None
    k0 = hit[0]
    if secs[k0] >= b and closed:
        return None
    if np.isnan(M._acc_median(sd10, a, secs[k0])):
        return None   # 가속도가 없어 거른 간격은 손대지 않음
    v = sd10[(sd10.index >= a) & (sd10.index < b)] if not sd10.empty else sd10
    for k in range(k0 + 1, len(secs)):
        t = secs[k]
        if in_spo2[k] or (closed and t >= b):
            continue
        if variant == "hold60":
            moving = v[(v.index < t) & (v >= st.still_sd)]
            still_from = moving.index[-1] + BIN if len(moving) else a
            ok = t - still_from >= WINDOW and ((v.index >= still_from) & (v.index < t)).any()
        else:
            ok = M._acc_median(sd10, max(a, t - WINDOW), t) < st.still_sd
        if ok:
            return {"kind": M.PULSE_LOSS, "rule": RECHECK, "start": a, "fired_at": t, "end": b if closed else pd.NaT,
                    "segment": M._segment_at(t, intervals or []), "threshold": np.nan, "hr_peak": np.nan,
                    "measured_s": int(measured[k]), "wall_s": int(wall[k]),
                    "acc_sd": M._acc_median(sd10, max(a, t - WINDOW), t)}
    return None


@contextlib.contextmanager
def recheck(variant: str):
    """그동안 상시 감시가 다시 보기 안으로 돈다."""
    orig = M._pulse_loss_piece

    def piece(*args):
        return recheck_piece(*args, variant=variant, first=orig)

    M._pulse_loss_piece = piece
    try:
        yield
    finally:
        M._pulse_loss_piece = orig


def load_pulse_loss(root: Path) -> pd.DataFrame:
    """root/*_상시감시.csv 의 맥박 신호 소실 줄 (file 열 = 파일 이름)."""
    frames = [pd.read_csv(f).assign(file=f.name) for f in sorted(root.glob("*_상시감시.csv"))]
    if not frames:
        return pd.DataFrame(columns=["file", "kind", "rule", "start", "fired_at", "end", "segment"])
    d = pd.concat(frames, ignore_index=True)
    return d[d["kind"] == M.PULSE_LOSS].reset_index(drop=True)


def run(argv: list[str], out: Path) -> None:
    out.mkdir(parents=True, exist_ok=True)
    for old in out.glob("*_상시감시.csv"):   # 지난 실행에서 남은 날이 섞이지 않게
        old.unlink()
    with open(out / "로그.txt", "w", encoding="utf-8") as fh, contextlib.redirect_stdout(fh):
        rc = recovery_events.main(argv + ["--out", str(out)])
    if rc:
        raise SystemExit(f"recovery_events 실패 (코드 {rc}), 기록: {out / '로그.txt'}")


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--out", type=Path, required=True, help="결과 폴더 (지금/·<변형>/ 을 만듦)")
    ap.add_argument("--variant", choices=VARIANTS, default="hold60")
    a, rest = ap.parse_known_args(argv)
    if "--no-monitor" in rest:
        ap.error("--no-monitor 면 상시 감시를 돌리지 않아 비교할 것이 없다")
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    run(rest, a.out / "지금")
    with recheck(a.variant):
        run(rest, a.out / a.variant)
    now, new = load_pulse_loss(a.out / "지금"), load_pulse_loss(a.out / a.variant)
    added = new[new["rule"] == RECHECK]
    print(f"맥박 신호 소실: 지금 규칙 {len(now)} · 다시 보기({a.variant}) {len(new)} (새 후보 {len(added)})")
    for _, r in added.iterrows():
        gap = (pd.Timestamp(r["end"]) - pd.Timestamp(r["start"])).total_seconds() if pd.notna(r["end"]) else float("nan")
        print(f"  {r['file']}: {str(r['fired_at'])[11:19]} {r['segment']} · 간격 {str(r['start'])[11:19]}~"
              f"{str(r['end'])[11:19] if pd.notna(r['end']) else '기록 끝'} ({gap:.0f}초) · 앞 60초 가속도 SD 중앙값 {r['acc_sd']:.0f}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

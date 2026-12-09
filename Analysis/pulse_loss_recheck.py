r"""맥박 신호 소실 '다시 보기'(RECHECK) 켬·끔 비교 (2026-12-08 넣기로 정함, troubleshooting 2026-12-08 계단 뒤 워치 공백).

다시 보기 전 규칙: 마지막 유효 심박·IBI부터 잰 시간 60초(또는 벽시계 90초)가 차는 순간 10초 가속도 SD 중앙값을
한 번만 보고, 정지가 아니면 유효 값이 다시 들어올 때까지 그 간격을 다시 보지 않았다.
다시 보기(`anomaly/monitor.py` `_pulse_recheck`): 거른 간격도 마지막으로 움직인 10초 칸이 끝난 뒤 60초(SpO2 뺌)를
가만히 있고 그 사이 가속도 칸이 5개 이상 실제로 있으면 울린다. 첫 검사는 그대로라 그전 후보는 바뀌지 않는다.

이 스크립트는 recovery_events.py 를 다시 보기를 끈 채(`_pulse_recheck` 를 잠시 바꿔 끼움)·켠 채로 두 번 돌려
맥박 신호 소실 수와 다시 봐서 낸 후보(rule 칸 RECHECK)를 보인다. 결정 근거 숫자(27근무 11 → 13)를 다시 낼 때 쓴다.

실행 (Analysis 폴더): recovery_events.py 인자를 그대로 주고 --out 만 이 스크립트 것으로 준다.
  .\.venv\Scripts\python pulse_loss_recheck.py <CSV·폴더> --shift-start .. [--day-shift ..] --no-iforest --out reports/pulse_recheck
  → <out>/끔/·<out>/켬/ 에 recovery_events 결과·로그, 화면에 두 쪽 맥박 신호 소실 수와 새 후보.
"""
from __future__ import annotations

import argparse
import contextlib
import sys
from pathlib import Path

import pandas as pd

import anomaly.monitor as M
import recovery_events


@contextlib.contextmanager
def recheck_off():
    """그동안 맥박 신호 소실 다시 보기를 끈다 (첫 검사만, 2026-12-08 전 규칙)."""
    orig = M._pulse_recheck
    M._pulse_recheck = lambda *args, **kw: None
    try:
        yield
    finally:
        M._pulse_recheck = orig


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
    ap.add_argument("--out", type=Path, required=True, help="결과 폴더 (끔/·켬/ 을 만듦)")
    a, rest = ap.parse_known_args(argv)
    if "--no-monitor" in rest:
        ap.error("--no-monitor 면 상시 감시를 돌리지 않아 비교할 것이 없다")
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    with recheck_off():
        run(rest, a.out / "끔")
    run(rest, a.out / "켬")
    off, on = load_pulse_loss(a.out / "끔"), load_pulse_loss(a.out / "켬")
    added = on[on["rule"] == M.RECHECK]
    print(f"맥박 신호 소실: 다시 보기 끔 {len(off)} · 켬 {len(on)} (새 후보 {len(added)})")
    for _, r in added.iterrows():
        gap = (pd.Timestamp(r["end"]) - pd.Timestamp(r["start"])).total_seconds() if pd.notna(r["end"]) else float("nan")
        print(f"  {r['file']}: {str(r['fired_at'])[11:19]} {r['segment']} · 간격 {str(r['start'])[11:19]}~"
              f"{str(r['end'])[11:19] if pd.notna(r['end']) else '기록 끝'} ({gap:.0f}초) · 움직임 멈춘 뒤 가속도 SD 중앙값 {r['acc_sd']:.0f}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

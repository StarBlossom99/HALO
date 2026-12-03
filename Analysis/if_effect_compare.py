"""IF '주의'가 판정을 바꾸는지: 주간 현황판(week_board.py)을 IF를 끄고(--no-iforest) 켜고 두 번 돌린 결과를 비교한다.

2026-12-03 11-19 결정(B-7 IF 운동 직후 제외·B-8 점심 직후 IF 칸)을 넣을지 볼 때 쓴 셈이다(분석설계_결정사항 8-9).
같은 데이터·같은 옵션으로 두 번 돌린 week_board 출력 폴더 두 개를 받는다. 참가자 폴더(P1 …)마다 '제품/*휴식요약.csv'를
(파일 이름, rest_no)로 맞춰 verdict·triggers·learning_count가 다른 휴식을 세고, 켠 쪽 '로그_제품.txt'의 'IF 주의' 줄을 보인다.

실행 (Analysis 폴더):
  .\\.venv\\Scripts\\python if_effect_compare.py <IF 끈 출력 폴더> <IF 켠 출력 폴더>
"""
from __future__ import annotations

import argparse
import sys
from pathlib import Path

import pandas as pd

COLUMNS = ("verdict", "triggers", "learning_count")


def load_rests(root: Path) -> pd.DataFrame:
    """root/P*/제품/*휴식요약.csv 를 모아 file 열(파일 이름)을 붙인다."""
    frames = [pd.read_csv(f).assign(file=f.name) for f in sorted(root.glob("*/제품/*휴식요약.csv"))]
    return pd.concat(frames, ignore_index=True) if frames else pd.DataFrame(columns=["file", "rest_no", *COLUMNS])


def compare(off: pd.DataFrame, on: pd.DataFrame) -> dict[str, pd.DataFrame]:
    """열마다 두 결과가 다른 휴식. 두 쪽 모두 빈 값이면 같다고 본다."""
    m = off.merge(on, on=["file", "rest_no"], how="outer", suffixes=("_off", "_on"), indicator=True)
    out = {"only_one_side": m[m["_merge"] != "both"]}
    for c in COLUMNS:
        a = m.get(f"{c}_off", pd.Series(index=m.index, dtype=object)).astype(object).where(lambda s: s.notna(), "")
        b = m.get(f"{c}_on", pd.Series(index=m.index, dtype=object)).astype(object).where(lambda s: s.notna(), "")
        out[c] = m[(m["_merge"] == "both") & (a.astype(str) != b.astype(str))]
    return out


def caution_lines(root: Path) -> list[str]:
    """켠 쪽 로그에서 'IF 주의' 줄 (참가자 · 날짜 · 줄)."""
    lines = []
    for log in sorted(root.glob("*/로그_제품.txt")):
        day = ""
        for ln in log.read_text(encoding="utf-8").splitlines():
            if ln.startswith("=== "):
                day = ln.strip("= ").split(" · ")[1] if " · " in ln else ""
            elif "IF 주의 (" in ln:
                lines.append(f"{log.parent.name} {day} {ln.strip()}")
    return lines


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("off", type=Path, help="--no-iforest 로 돌린 week_board 출력 폴더")
    ap.add_argument("on", type=Path, help="IF를 켜고 돌린 week_board 출력 폴더")
    a = ap.parse_args(argv)
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    off, on = load_rests(a.off), load_rests(a.on)
    diff = compare(off, on)
    print(f"휴식 {len(off)} (IF 끔) · {len(on)} (IF 켬) · 한쪽에만 있는 휴식 {len(diff['only_one_side'])}")
    for c in COLUMNS:
        print(f"{c} 다른 휴식 {len(diff[c])}")
        if len(diff[c]):
            print(diff[c][["file", "rest_no", f"{c}_off", f"{c}_on"]].to_string(index=False))
    got = on["if_caution"].astype(str).str.len().gt(0) & on["if_caution"].notna() if "if_caution" in on else pd.Series(dtype=bool)
    print(f"IF 주의를 받은 휴식 {int(got.sum())}")
    for ln in caution_lines(a.on):
        print(" ", ln)
    return 0


if __name__ == "__main__":
    sys.exit(main())

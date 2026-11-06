"""라벨 블록 찾기와 세트 분할.

블록 = label_block 값이 같은 연속 줄 묶음 (라벨이 빈 줄은 건너뜀).
세트 = [안정 앉음] → [기타 + 메모 '중량계단'] → [휴식]. 부하 블록(기타)을 세트의 기준으로 삼는다.
  - 기타 블록에 '중량계단' 메모가 있거나, 앞이 안정 앉음·뒤가 휴식이면 세트로 센다.
  - 앞뒤 블록이 빠지면 '라벨 불완전' 세트로 남긴다 (번호가 밀리지 않게).
세트 번호는 하루 안에서 부하 블록 순서대로 1, 2, 3, 4.
"""
from __future__ import annotations

from dataclasses import dataclass, field

import pandas as pd


@dataclass
class Block:
    label: str
    start: pd.Timestamp  # 첫 줄 시각
    end: pd.Timestamp  # 다음 블록 시작 (마지막 블록이면 마지막 줄 시각)
    last_row: pd.Timestamp
    memos: list[str]

    @property
    def duration_s(self) -> float:
        return (self.end - self.start).total_seconds()


@dataclass
class SetWindow:
    number: int
    baseline: Block | None
    load: Block
    rest: Block | None
    baseline_win: tuple[pd.Timestamp, pd.Timestamp] | None
    load_win: tuple[pd.Timestamp, pd.Timestamp]
    recovery_win: tuple[pd.Timestamp, pd.Timestamp] | None
    warnings: list[str] = field(default_factory=list)

    @property
    def complete(self) -> bool:
        return self.baseline is not None and self.rest is not None

    @property
    def start(self) -> pd.Timestamp:
        return self.baseline_win[0] if self.baseline_win else self.load_win[0]

    @property
    def end(self) -> pd.Timestamp:
        return self.recovery_win[1] if self.recovery_win else self.load_win[1]


def find_blocks(rows: pd.DataFrame) -> list[Block]:
    lab = rows[rows["label_block"] != ""]
    if lab.empty:
        return []
    run_id = (lab["label_block"] != lab["label_block"].shift()).cumsum()
    blocks = []
    for _, g in lab.groupby(run_id, sort=True):
        memos = [m for m in g["memo"] if m]
        blocks.append(Block(g["label_block"].iat[0], g["t"].iat[0], g["t"].iat[-1], g["t"].iat[-1], memos))
    for a, b in zip(blocks, blocks[1:]):
        a.end = b.start
    blocks[-1].end = blocks[-1].last_row + pd.Timedelta(milliseconds=1)  # 구간은 [start, end) 라 마지막 줄 포함
    return blocks


def find_sets(blocks: list[Block], labels: dict, windows: dict) -> tuple[list[SetWindow], list[str]]:
    base_l, load_l, rest_l, memo_kw = labels["baseline"], labels["load"], labels["rest"], labels["load_memo"]
    sets: list[SetWindow] = []
    notes: list[str] = []
    used: set[int] = set()

    for i, blk in enumerate(blocks):
        if blk.label != load_l:
            continue
        prev = blocks[i - 1] if i > 0 and blocks[i - 1].label == base_l else None
        nxt = blocks[i + 1] if i + 1 < len(blocks) and blocks[i + 1].label == rest_l else None
        has_memo = any(memo_kw in m for m in blk.memos)
        if not has_memo and not (prev and nxt):
            notes.append(f"{blk.start:%H:%M:%S} '{load_l}' 블록: '{memo_kw}' 메모도 없고 앞뒤가 기준선·휴식도 아님 → 세트 아님")
            continue

        w: list[str] = []
        if not has_memo:
            w.append(f"부하 블록에 '{memo_kw}' 메모 없음 (앞뒤 블록으로 세트 판단)")

        bw = None
        if prev:
            used.add(i - 1)
            b_end = blk.start
            b_start = max(prev.start, b_end - pd.Timedelta(seconds=windows["baseline_s"]))
            bw = (b_start, b_end)
            if (b_end - b_start).total_seconds() < windows["baseline_s"] - 30:
                w.append(f"기준선 {int((b_end - b_start).total_seconds())}초 (권장 {windows['baseline_s']}초)")
        else:
            w.append(f"부하 앞에 '{base_l}' 블록 없음")

        rw = None
        if nxt:
            used.add(i + 1)
            r_end = min(nxt.start + pd.Timedelta(seconds=windows["recovery_s"]), nxt.end)
            rw = (nxt.start, r_end)
            if (r_end - nxt.start).total_seconds() < windows["recovery_s"] - 10:
                w.append(f"회복 {int((r_end - nxt.start).total_seconds())}초 (권장 {windows['recovery_s']}초)")
        else:
            w.append(f"부하 뒤에 '{rest_l}' 블록 없음")

        used.add(i)
        sets.append(SetWindow(len(sets) + 1, prev, blk, nxt, bw, (blk.start, blk.end), rw, w))

    for i, blk in enumerate(blocks):
        if i not in used and blk.label in (base_l, rest_l) and blk.duration_s >= 60:
            notes.append(f"{blk.start:%H:%M:%S} '{blk.label}' 블록({int(blk.duration_s)}초)이 어느 세트에도 속하지 않음")
    return sets, notes

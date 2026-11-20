"""라벨 블록 찾기와 세트 분할.

블록 = label_block 값이 같은 연속 줄 묶음 (라벨이 빈 줄은 건너뜀).
세트 = [안정 앉음] → [기타 + 메모 '중량계단'] → [휴식]. 부하 블록(기타)을 세트의 기준으로 삼는다.
  - 기타 블록에 '중량계단' 메모가 있거나, 앞이 안정 앉음이거나, 뒤가 휴식이면 세트로 센다.
    (메모 철자가 틀려도 세트 번호가 밀리지 않게. 메모가 없으면 경고만 남긴다)
  - 연속 세트(3일차): [안정 앉음] → [기타] → [휴식] → [기타] → [휴식] → [기타] → [휴식].
    앞이 바로 앞 세트의 휴식 블록이면 그 세트의 기준선을 이어받는다 (연속 세트 모두 첫 세트 기준선).
    앞 휴식이 끝난 뒤 chain_max_gap_s 안에 부하가 시작해야 연속으로 본다.
  - 앞뒤 블록이 빠지면 '라벨 불완전' 세트로 남긴다 (번호가 밀리지 않게).
  - labels.skip_memos: 부하 블록 메모에 이 말이 있으면 세트로 세지 않는다 (P1 아침 실내 자전거 → 계단 분석에서 뺌).
    labels.only_memos: 이 말이 있는 부하 블록만 센다 (config.bike.yaml 로 자전거만 따로 분석).
  - 부하 블록이 사이에 다른 라벨 없이 이어지면(라벨이 label_break_s 넘게 끊겨 블록이 나뉜 경우) chain_max_gap_s 안이면
    한 부하 블록으로 합친다 (PR #123 리뷰 3번: 긴 작업 세트의 작업 20분 → 오르기 사이에 라벨이 끊기면 앞 조각은 휴식 없는 세트,
    뒤 조각은 기준선 없는 세트가 되던 문제). 끊긴 시간도 부하로 본다.
  - '작업 뒤' 세트(after_work): 합친 부하 블록이 windows.after_work_load_s(기본 600초) 이상인 세트 (11-20~ 긴 작업 세트·과부하 날).
    세트 분석·현황판(analyze.py)과 휴식 요약(recovery_events.py)이 이 함수 하나로 정한다.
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
    baseline_from: int | None = None  # 연속 세트가 기준선을 이어받은 세트 번호 (자기 기준선이면 None)
    recovery_button: pd.Timestamp | None = None  # 휴식 버튼 시각 (회복 시작을 가속도로 옮겼을 때만, metrics.anchor_recovery)

    @property
    def load_s(self) -> float:
        """부하 블록 길이 (첫 줄 ~ 마지막 줄, 초). 이어진 부하 블록을 합쳤으면 합친 길이."""
        return (self.load.last_row - self.load.start).total_seconds()

    @property
    def complete(self) -> bool:
        return self.baseline is not None and self.rest is not None

    @property
    def start(self) -> pd.Timestamp:
        """세트 시작 = 자기 기준선 시작. 기준선을 이어받은 연속 세트·기준선 없는 세트는 부하 시작."""
        if self.baseline_win and self.baseline_from is None:
            return self.baseline_win[0]
        return self.load_win[0]

    @property
    def end(self) -> pd.Timestamp:
        return self.recovery_win[1] if self.recovery_win else self.load_win[1]

    def covers(self, at: pd.Timestamp) -> bool:
        """config set_overrides 의 시각(분까지)이 이 세트 시작 ~ 끝 안인가. 세트 분석(analyze.assign_ids)과
        1분 요약(anomaly.schedule.segments_from_labels)이 같은 규칙으로 세트를 고른다."""
        return self.start.floor("min") <= at <= self.end


def find_blocks(rows: pd.DataFrame, break_s: float = 60, data_gap_s: float = 1800) -> list[Block]:
    """라벨이 빈 줄은 건너뛰되, 빈 줄이 break_s 초 이상 이어지면(라벨을 끈 것) 같은 라벨이라도 블록을 나눈다.
    (11-06 리허설: 오전 '안정 앉음'과 9시간 뒤 저녁 '안정 앉음'이 한 블록으로 합쳐지던 문제)
    라벨이 있는 줄 사이에 줄 자체가 data_gap_s(30분) 넘게 없어도(라벨을 켠 채 측정을 끔) 나눈다. 수·금 오전 기준선 3분을
    잰 뒤 라벨을 끄지 않으면 오후 세트의 '안정 앉음'과 합쳐져 오전 기준선을 못 쓰기 때문이다 (11-18).
    30분보다 짧은 끊김(11-06 사전 테스트의 연동 해제 12.5분)은 같은 블록으로 둔다"""
    if rows.empty:
        return []
    empty = rows["label_block"] == ""
    # 각 줄 앞에 있던 빈 줄 구간 길이: 빈 구간 첫 줄 시각 ~ 이 줄 시각
    run = (empty != empty.shift()).cumsum()
    empty_start = rows["t"].where(empty).groupby(run).transform("first")
    gap_before = (rows["t"] - empty_start.shift()).dt.total_seconds().where(empty.shift(fill_value=False), 0)
    lab = rows[~empty]
    if lab.empty:
        return []
    brk = (gap_before[~empty] >= break_s) | (lab["t"].diff().dt.total_seconds() > data_gap_s)
    run_id = ((lab["label_block"] != lab["label_block"].shift()) | brk).cumsum()
    blocks = []
    for _, g in lab.groupby(run_id, sort=True):
        memos = [m for m in g["memo"] if m]
        blocks.append(Block(g["label_block"].iat[0], g["t"].iat[0], g["t"].iat[-1], g["t"].iat[-1], memos))
    for a, b in zip(blocks, blocks[1:]):
        a.end = b.start
    blocks[-1].end = blocks[-1].last_row + pd.Timedelta(milliseconds=1)  # 구간은 [start, end) 라 마지막 줄 포함
    return blocks


def _as_list(v) -> list[str]:
    if not v:
        return []
    return [str(v)] if isinstance(v, str) else [str(x) for x in v if x]


def _memo_hit(blks: list[Block | None], kws: list[str]) -> bool:
    """부하 블록(과 바로 앞 기준선 블록) 메모에 키워드가 들어 있는가. 띄어쓰기는 무시 ('실내 자전거' = '실내자전거').
    메모는 적은 시각 뒤 첫 줄에만 찍히므로, '기타'를 누르기 직전에 적으면 기준선 블록에 들어갈 수 있다."""
    memos = [m.replace(" ", "") for b in blks if b is not None for m in b.memos]
    return any(k.replace(" ", "") in m for k in kws for m in memos)


def is_after_work(sw: SetWindow, windows: dict) -> bool:
    """'작업 뒤' 세트인가: 부하가 windows['after_work_load_s'] 초 이상 (긴 작업 세트의 작업 20분 + 오르기, 11-20~).
    오르기 한 번(1분 40초~3분 20초)인 표준·연속 세트는 걸리지 않는다. windows 는 load_config 가 기본값과 합친 것."""
    return sw.load_s >= float(windows["after_work_load_s"])


def merge_load_runs(blocks: list[Block], load_ls: list[str], max_gap_s: float) -> tuple[list[Block], list[str]]:
    """사이에 다른 라벨 없이 이어진 부하 블록을 하나로 합친다 (간격 max_gap_s 이하). 반환: (블록 목록, 참고 문구)."""
    out: list[Block] = []
    notes: list[str] = []
    for b in blocks:
        a = out[-1] if out else None
        if (a is not None and a.label in load_ls and b.label in load_ls
                and (b.start - a.last_row).total_seconds() <= max_gap_s):
            gap = (b.start - a.last_row).total_seconds()
            out[-1] = Block(a.label, a.start, b.end, b.last_row, a.memos + b.memos)
            notes.append(f"{a.start:%H:%M:%S} 부하 블록: {b.start:%H:%M:%S} '{b.label}' 블록과 이어 붙임 "
                         f"(라벨 {gap:.0f}초 끊김, 끊긴 시간도 부하로 봄)")
        else:
            out.append(b)
    return out, notes


def find_sets(blocks: list[Block], labels: dict, windows: dict) -> tuple[list[SetWindow], list[str]]:
    base_l, rest_l = labels["baseline"], labels["rest"]
    # 부하 라벨은 여러 개 허용 (11-09: '선 채 팔 작업' 블록으로 바꿈, 예전 '기타'도 받음). 메모는 비우면 확인 안 함
    load_ls = [labels["load"]] if isinstance(labels["load"], str) else list(labels["load"])
    load_l = "·".join(load_ls)
    memo_kw = labels.get("load_memo") or ""
    skip_kws = _as_list(labels.get("skip_memos"))
    only_kws = _as_list(labels.get("only_memos"))
    sets: list[SetWindow] = []
    used: set[int] = set()

    rest_owner: dict[int, SetWindow] = {}  # 휴식 블록 번호 → 그 휴식을 회복으로 쓴 세트
    chain_gap = pd.Timedelta(seconds=windows.get("chain_max_gap_s", 900))
    blocks, notes = merge_load_runs(blocks, load_ls, chain_gap.total_seconds())

    for i, blk in enumerate(blocks):
        if blk.label not in load_ls:
            continue
        prev = blocks[i - 1] if i > 0 and blocks[i - 1].label == base_l else None
        nxt = blocks[i + 1] if i + 1 < len(blocks) and blocks[i + 1].label == rest_l else None
        # 연속 세트: 바로 앞 블록이 앞 세트의 휴식이고, 그 세트에 기준선이 있으면 이어받는다
        chain_src = rest_owner.get(i - 1) if prev is None else None
        if chain_src is not None and (chain_src.baseline is None or blk.start - blocks[i - 1].last_row > chain_gap):
            chain_src = None
        # 메모로 고르기 (11-10): skip_memos 가 들어 있으면 빼고(P1 아침 실내 자전거), only_memos 가 있으면 그것만 셈.
        # 뺀 세트의 기준선·휴식 블록도 '쓴 블록'으로 두어 "어느 세트에도 속하지 않음" 참고가 안 뜨게 한다. 번호도 안 씀
        near = [prev, blk]
        skip_hit = _memo_hit(near, skip_kws)
        if skip_hit or (only_kws and not _memo_hit(near, only_kws)):
            got = [m for b in near if b is not None for m in b.memos]
            why = f"메모 '{', '.join(got)}'" if got else "메모 없음"
            rule = "skip_memos" if skip_hit else "only_memos"
            notes.append(f"{blk.start:%H:%M:%S} '{blk.label}' 블록: {why} → 이 분석에서 뺌 (labels {rule})")
            used.update(j for j, b in ((i - 1, prev), (i, blk), (i + 1, nxt)) if b is not None)
            continue
        # 메모 확인을 끄면(load_memo 빈칸) 앞이 기준선이거나 뒤가 휴식인 부하 블록만 세트 (잠깐 잘못 누른 블록 제외)
        has_memo = bool(memo_kw) and any(memo_kw in m for m in blk.memos)
        if not (has_memo or prev or nxt):
            notes.append(f"{blk.start:%H:%M:%S} '{load_l}' 블록: '{memo_kw}' 메모도 없고 앞뒤가 기준선·휴식도 아님 → 세트 아님")
            continue

        w: list[str] = []
        if memo_kw and not has_memo:
            got = f" (메모: {', '.join(blk.memos)})" if blk.memos else ""
            w.append(f"부하 블록에 '{memo_kw}' 메모 없음{got} → 앞뒤 블록으로 세트 판단")

        bw = None
        base_blk = None
        baseline_from = None
        if prev:
            used.add(i - 1)
            base_blk = prev
            b_end = blk.start
            b_start = max(prev.start, b_end - pd.Timedelta(seconds=windows["baseline_s"]))
            bw = (b_start, b_end)
            if (b_end - b_start).total_seconds() < windows["baseline_s"] - 30:
                w.append(f"기준선 {int((b_end - b_start).total_seconds())}초 (권장 {windows['baseline_s']}초)")
        elif chain_src is not None:
            base_blk = chain_src.baseline
            bw = chain_src.baseline_win
            baseline_from = chain_src.baseline_from or chain_src.number
            w.append(f"연속 세트: 세트 {baseline_from}의 기준선 사용")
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
        s = SetWindow(len(sets) + 1, base_blk, blk, nxt, bw, (blk.start, blk.end), rw, w, baseline_from)
        sets.append(s)
        if nxt:
            rest_owner[i + 1] = s

    for i, blk in enumerate(blocks):
        if i not in used and blk.label in (base_l, rest_l) and blk.duration_s >= 60:
            notes.append(f"{blk.start:%H:%M:%S}–{blk.last_row:%H:%M:%S} '{blk.label}' 블록"
                         f"({int((blk.last_row - blk.start).total_seconds())}초)이 어느 세트에도 속하지 않음")
    return sets, notes

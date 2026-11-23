"""config.yaml 읽기. 경로는 config 파일이 있는 폴더 기준으로 푼다."""
from __future__ import annotations

import re
from dataclasses import dataclass, field
from pathlib import Path

import pandas as pd
import yaml

from .metrics import ACC_GRADE_EDGES

EXCLUDE = "제외"


@dataclass
class SetOverride:
    """config set_overrides 한 줄: '참가자 날짜 시각 동작'. 동작 = '제외' 또는 세트 ID(예: P2_D1_1)."""
    text: str
    pid: str
    date: str  # "2026-11-09"
    at: pd.Timestamp  # 이 시각(분)이 세트 시작 ~ 끝 안에 있으면 그 세트
    action: str  # EXCLUDE 또는 세트 ID

    @property
    def exclude(self) -> bool:
        return self.action == EXCLUDE


_OVR = re.compile(r"^(\S+)\s+(\d{4}-\d{2}-\d{2})\s+(\d{1,2}:\d{2})\s+(\S+)$")
_SET_ID = re.compile(r"^(\S+)_([A-Z]\d+)_(\d+)$")  # 일차: D1~ 본 수집·매일, D0·T1·T2·R1 시범 (11-11)


def parse_set_override(text: str) -> SetOverride:
    m = _OVR.match(str(text).strip())
    if not m:
        raise ValueError(f"set_overrides '{text}': '참가자 날짜 시각 동작' 형식이어야 함 (예: 'P2 2026-11-09 10:05 제외')")
    pid, date, hm, action = m.groups()
    at = pd.Timestamp(f"{date} {hm}")
    if action != EXCLUDE:
        idm = _SET_ID.match(action)
        if not idm or idm.group(1) != pid:
            raise ValueError(f"set_overrides '{text}': 동작은 '{EXCLUDE}' 또는 '{pid}_D1_1'·'{pid}_R1_1' 같은 세트 ID (일차 = 대문자 1개 + 숫자)")
    return SetOverride(str(text).strip(), pid, date, at, action)


@dataclass
class LabelFix:
    """config label_fixes 한 줄: '참가자 날짜 시작 끝 라벨'. [시작, 끝) 줄의 label_block 을 라벨로 바꾼다.
    현장에서 블록 버튼을 못 누른 경우 (예: 안정 앉음을 켜 둔 채 계단을 탐) 가속도로 찾은 시각으로 보정."""
    text: str
    pid: str
    date: str
    start: pd.Timestamp
    end: pd.Timestamp
    label: str


_FIX = re.compile(r"^(\S+)\s+(\d{4}-\d{2}-\d{2})\s+(\d{1,2}:\d{2}(?::\d{2})?)\s+(\d{1,2}:\d{2}(?::\d{2})?)\s+(.+)$")


def parse_label_fix(text: str) -> LabelFix:
    m = _FIX.match(str(text).strip())
    if not m:
        raise ValueError(f"label_fixes '{text}': '참가자 날짜 시작 끝 라벨' 형식이어야 함 (예: 'P3 2026-11-09 10:12:05 10:16:10 선 채 팔 작업')")
    pid, date, a, b, label = m.groups()
    start, end = pd.Timestamp(f"{date} {a}"), pd.Timestamp(f"{date} {b}")
    if end <= start:
        raise ValueError(f"label_fixes '{text}': 끝이 시작보다 늦어야 함")
    return LabelFix(str(text).strip(), pid, date, start, end, label.strip())


@dataclass
class Config:
    base_dir: Path
    workbook: Path
    reports_dir: Path
    days: dict[str, str] = field(default_factory=dict)  # "2026-11-10" -> "D1"
    participants: dict[str, list[str]] = field(default_factory=dict)  # "P1" -> ["4ad4965f"]
    day_overrides: dict[str, dict[str, str]] = field(default_factory=dict)  # "P2" -> {"2026-11-10": "D1"}
    set_overrides: list[SetOverride] = field(default_factory=list)
    label_fixes: list[LabelFix] = field(default_factory=list)
    labels: dict = field(default_factory=dict)
    windows: dict = field(default_factory=dict)
    ibi: dict = field(default_factory=dict)
    quality: dict = field(default_factory=dict)
    accel: dict = field(default_factory=dict)
    excel: dict = field(default_factory=dict)
    # 참가자 → 출생연도. 출발 %HRR(HRmax = 208 − 0.7 × 나이) 계산용. 개인정보라 git 에서 빠지는 local_config 에 둔다
    birth_years: dict[str, int] = field(default_factory=dict)

    def day_for(self, pid: str | None, date: str) -> str | None:
        """참가자별 예외(day_overrides)가 있으면 그것, 없으면 공통 days."""
        if pid and date in self.day_overrides.get(pid, {}):
            return self.day_overrides[pid][date]
        return self.days.get(date)


DEFAULTS = {
    # 부하 = '선 채 팔 작업'(11-09부터) 또는 '기타'(리허설). 메모는 필수 아님 (빈 문자열 = 확인 안 함)
    # skip_memos: 부하 블록 메모에 이 말이 있으면 세트에서 뺌 / only_memos: 이 말이 있는 부하 블록만 셈 (빈 목록 = 안 씀)
    "labels": {"baseline": "안정 앉음", "load": ["선 채 팔 작업", "기타"], "rest": "휴식", "load_memo": "",
               "skip_memos": [], "only_memos": []},
    "windows": {
        "baseline_s": 180,
        "recovery_s": 300,
        "recovery_rmssd_start_s": 120,
        "hr_1min_s": 60,
        "hr_1min_halfwidth_s": 5,
        "recovered_fraction": 0.5,  # 회복 소요 = 최고 HR 에서 (최고 − 기준선)의 이 비율만큼 내려온 시점
        "frac_min_rise_bpm": 10,  # 1분 회복분율 = HRR60 ÷ (출발 − 기준선). 상승폭이 이보다 작으면 빈칸 (11-12)
        "hr_smooth_samples": 5,
        # 회복 시작(C안, 11-10): 휴식 버튼 대신 가속도로 찾은 '걷기가 멈춘 시각'. 버튼은 위치만 알려 줌
        "rest_anchor": "accel",  # accel = 걷기 멈춘 시각, button = 휴식 버튼 시각 (예전 방식)
        "walk_std": 300,  # 2초 가속도 SD 가 이보다 크면 걷기 (정지 12~30, 걷기 500~1800, 11-09·11-10)
        "anchor_after_s": 60,  # 버튼 뒤 이 초까지의 걷기도 봄 (버튼을 먼저 누르고 마저 걸어온 경우)
        "anchor_before_s": 120,  # 버튼 앞 이 초부터 찾음 (휴식 요약 window_before_s 와 같음, 11-21 긴 작업 중 가만히 선 손 작업)
        "walk_min_bins": 2,  # 2초 칸이 이만큼 연달아 walk_std 를 넘어야 걷기 (한 칸만 튀는 자세 고치기는 뺌, 11-11)
        "walk_still_s": 60,  # 회복 시작 = 걷기가 끝나고 이 초 동안 다시 걷지 않은 첫 지점 (PR #79 리뷰, 휴식 중 잠깐 걷기)
        # 출발 심박(현황판 Q '부하 최고 HR'): 멈춘 시각 앞 peak_before_s ~ 뒤 peak_after_s 안 최고 (C안)
        "peak_before_s": 10,
        "peak_after_s": 30,
        "peak_ibi_after_s": 38,  # IBI 보완만 멈춘 뒤 38초까지 봄 (11-19: IBI 묶음 시각을 바로잡자 첫 유효 IBI 가 묶음 하나만큼 늦어짐)
        "peak_use_ibi": True,  # 워치 HR 이 늦게 잡힌 세트는 출발 심박을 IBI 심박(5박 중앙값 최고)으로 (11-11)
        "peak_hr_late_s": 10,  # 멈춘 뒤 이 초 안에 유효 워치 HR 이 없으면 '늦게 잡힘'
        "peak_watch_low_bpm": 25,  # 워치 최고가 같은 창 IBI 심박 최고보다 이만큼 넘게 낮으면 IBI (11-16 P2_D3_2)
        "baseline_hr_min_ratio": 0.5,  # 기준선 유효 워치 HR 비율이 이보다 낮으면 IBI 심박 기준선 (11-16 P2 오후)
        "hr_3min_s": 180,  # 회복 3분 HR (1분 → 3분 심박 하강 = 최고점이 필요 없는 보조 지표, 11-11)
        "chain_max_gap_s": 900,  # 연속 세트: 앞 휴식 끝 ~ 다음 부하 시작이 이 안이면 앞 세트 기준선을 이어받음
        # 부하 블록이 이 초 이상이면 그 세트의 휴식은 '작업 뒤'(휴식 요약 after_work, 11-20~ 긴 작업 세트 = 작업 20분 + 오르기).
        # 학습 기간 셈·개인 기준선 학습에서 뺀다. 오르기 한 번(1분 40초~3분 20초)과 작업 20분 사이 값
        "after_work_load_s": 600,
    },
    "ibi": {"min_ms": 300, "max_ms": 2000, "max_change": 0.20, "max_chunk_gap_s": 5, "min_pairs": 10},
    "quality": {
        "segment_gap_s": 30,
        "label_break_s": 60,  # 라벨 빈 줄이 이만큼 이어지면 같은 라벨이라도 블록을 나눔
        "battery_gap_s": 60,  # 마지막 배터리 값 ~ 세트 시작 사이에 이보다 긴 데이터 공백이 있으면 그 값은 버림
    },
    # grade_edges: 1분 구간 요약의 활동 등급 경계 (10초 SD 중앙값, resilience.metrics.ACC_GRADE_EDGES)
    "accel": {"bin_s": 10, "min_samples": 25, "movement_std": 60, "grade_edges": list(ACC_GRADE_EDGES)},
    # main_days: 양식에 행이 미리 있는 본 수집 일차. 그 밖 일차(매일 한 세트)는 맨 아래에 행을 만듦
    # skip_days: 현황판에 쓰지 않는 일차 (D0 = 11-09 시범)
    "excel": {"sheet": "세트기록", "header_row": 4, "first_row": 5,
              "main_days": ["D1", "D2", "D3"], "skip_days": ["D0"]},
}


def _merge(defaults: dict, given: dict | None) -> dict:
    out = dict(defaults)
    out.update(given or {})
    return out


def _birth_years(raw: dict, base: Path, participants: dict[str, list[str]]) -> dict[str, int]:
    """config 의 birth_years 에 local_config 파일(있으면)의 birth_years 를 덮어 합친다.
    local_config 는 config 폴더 기준 경로이고, 파일이 없으면 출생연도 없이 진행한다 (%HRR 빈칸)."""
    given = dict(raw.get("birth_years") or {})
    local = raw.get("local_config")
    if local:
        lp = base / str(local)
        if lp.exists():
            given.update((yaml.safe_load(lp.read_text(encoding="utf-8")) or {}).get("birth_years") or {})
    out: dict[str, int] = {}
    for pid, y in given.items():
        pid = str(pid)
        if y is None:  # 'P2:' 처럼 비워 둔 참가자는 건너뜀 (그 참가자의 %HRR 만 빈칸, PR #77 3차 리뷰)
            continue
        try:
            year = int(y)
        except (TypeError, ValueError):
            raise ValueError(f"birth_years {pid}: '{y}' — 출생연도는 2000 처럼 숫자로") from None
        if not 1900 <= year <= 2100:
            raise ValueError(f"birth_years {pid}: {year} — 출생연도 범위 밖")
        if participants and pid not in participants:
            raise ValueError(f"birth_years: 참가자 {pid} 가 participants 에 없음")
        out[pid] = year
    return out


def load_config(path: str | Path) -> Config:
    path = Path(path).resolve()
    raw = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    base = path.parent

    participants: dict[str, list[str]] = {}
    for pid, keys in (raw.get("participants") or {}).items():
        if keys is None:
            continue
        participants[str(pid)] = [str(k) for k in (keys if isinstance(keys, list) else [keys])]

    day_overrides = {str(pid): {str(k): str(v) for k, v in (d or {}).items()}
                     for pid, d in (raw.get("day_overrides") or {}).items()}
    set_overrides = [parse_set_override(t) for t in (raw.get("set_overrides") or [])]
    label_fixes = [parse_label_fix(t) for t in (raw.get("label_fixes") or [])]
    for o in label_fixes:
        if participants and o.pid not in participants:
            raise ValueError(f"label_fixes '{o.text}': 참가자 {o.pid} 가 participants 에 없음")
    for o in set_overrides:
        if participants and o.pid not in participants:
            raise ValueError(f"set_overrides '{o.text}': 참가자 {o.pid} 가 participants 에 없음")

    return Config(
        base_dir=base,
        workbook=base / raw.get("workbook", "회복탄력성_수집현황판.xlsx"),
        reports_dir=base / raw.get("reports_dir", "reports"),
        days={str(k): str(v) for k, v in (raw.get("days") or {}).items()},
        participants=participants,
        day_overrides=day_overrides,
        set_overrides=set_overrides,
        label_fixes=label_fixes,
        labels=_merge(DEFAULTS["labels"], raw.get("labels")),
        windows=_merge(DEFAULTS["windows"], raw.get("windows")),
        ibi=_merge(DEFAULTS["ibi"], raw.get("ibi")),
        quality=_merge(DEFAULTS["quality"], raw.get("quality")),
        accel=_merge(DEFAULTS["accel"], raw.get("accel")),
        excel=_merge(DEFAULTS["excel"], raw.get("excel")),
        birth_years=_birth_years(raw, base, participants),
    )


def apply_label_fixes(rows: pd.DataFrame, fixes: list[LabelFix], pid: str | None,
                      date: str) -> tuple[pd.DataFrame, list[tuple[LabelFix, int]]]:
    """config label_fixes 중 이 참가자·날짜 것만 [시작, 끝) 줄의 label_block 에 적용한다. 세트 분석(analyze.py)과
    1분 구간 요약(window_features.py)이 같이 쓴다 (PR #77 리뷰). 고르는 규칙은 여기 한 곳에만 둔다.
    돌려주는 값: (보정한 줄, [(적용한 보정, 바뀐 줄 수)]). 출력은 부르는 쪽이 한다."""
    mine = [f for f in fixes if pid and f.pid == pid and f.date == date]
    if not mine:
        return rows, []
    rows = rows.copy()
    applied = []
    for f in mine:
        sel = (rows["t"] >= f.start) & (rows["t"] < f.end)
        rows.loc[sel, "label_block"] = f.label
        applied.append((f, int(sel.sum())))
    return rows, applied


def find_participant(cfg: Config, meta: dict, filename: str) -> str | None:
    """device_id·participant_id·파일 이름 중 하나에 config 의 식별 문자열이 들어 있으면 그 참가자."""
    haystack = " | ".join([meta.get("device_id", ""), meta.get("participant_id", ""), filename])
    hits = {pid for pid, keys in cfg.participants.items() if any(k and k in haystack for k in keys)}
    if len(hits) > 1:
        raise ValueError(f"{filename}: 참가자가 여러 명 매칭됨 {sorted(hits)} — config 의 식별 문자열을 더 구체적으로")
    return hits.pop() if hits else None

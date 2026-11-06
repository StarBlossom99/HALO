"""config.yaml 읽기. 경로는 config 파일이 있는 폴더 기준으로 푼다."""
from __future__ import annotations

from dataclasses import dataclass, field
from pathlib import Path

import yaml


@dataclass
class Config:
    base_dir: Path
    workbook: Path
    reports_dir: Path
    days: dict[str, str] = field(default_factory=dict)  # "2026-11-10" -> "D1"
    participants: dict[str, list[str]] = field(default_factory=dict)  # "P1" -> ["4ad4965f"]
    labels: dict = field(default_factory=dict)
    windows: dict = field(default_factory=dict)
    ibi: dict = field(default_factory=dict)
    quality: dict = field(default_factory=dict)
    accel: dict = field(default_factory=dict)
    excel: dict = field(default_factory=dict)


DEFAULTS = {
    "labels": {"baseline": "안정 앉음", "load": "기타", "rest": "휴식", "load_memo": "중량계단"},
    "windows": {
        "baseline_s": 180,
        "recovery_s": 300,
        "recovery_rmssd_start_s": 120,
        "hr_1min_s": 60,
        "hr_1min_halfwidth_s": 5,
        "recovered_margin_bpm": 10,
        "hr_smooth_samples": 5,
    },
    "ibi": {"min_ms": 300, "max_ms": 2000, "max_change": 0.20, "max_chunk_gap_s": 5, "min_pairs": 10},
    "quality": {"segment_gap_s": 30},
    "accel": {"bin_s": 10, "min_samples": 25, "movement_std": 60},
    "excel": {"sheet": "세트기록", "header_row": 4, "first_row": 5},
}


def _merge(defaults: dict, given: dict | None) -> dict:
    out = dict(defaults)
    out.update(given or {})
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

    return Config(
        base_dir=base,
        workbook=base / raw.get("workbook", "회복탄력성_수집현황판.xlsx"),
        reports_dir=base / raw.get("reports_dir", "reports"),
        days={str(k): str(v) for k, v in (raw.get("days") or {}).items()},
        participants=participants,
        labels=_merge(DEFAULTS["labels"], raw.get("labels")),
        windows=_merge(DEFAULTS["windows"], raw.get("windows")),
        ibi=_merge(DEFAULTS["ibi"], raw.get("ibi")),
        quality=_merge(DEFAULTS["quality"], raw.get("quality")),
        accel=_merge(DEFAULTS["accel"], raw.get("accel")),
        excel=_merge(DEFAULTS["excel"], raw.get("excel")),
    )


def find_participant(cfg: Config, meta: dict, filename: str) -> str | None:
    """device_id·participant_id·파일 이름 중 하나에 config 의 식별 문자열이 들어 있으면 그 참가자."""
    haystack = " | ".join([meta.get("device_id", ""), meta.get("participant_id", ""), filename])
    hits = {pid for pid, keys in cfg.participants.items() if any(k and k in haystack for k in keys)}
    if len(hits) > 1:
        raise ValueError(f"{filename}: 참가자가 여러 명 매칭됨 {sorted(hits)} — config 의 식별 문자열을 더 구체적으로")
    return hits.pop() if hits else None

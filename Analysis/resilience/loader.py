"""갤럭시워치 내보내기 CSV 읽기.

- utf-8-sig(BOM), 1번째 줄은 '#' 메타, 2번째 줄이 헤더
- 열 이름의 단위·시간대 꼬리표는 떼어 기본 이름으로 쓴다 (hr_device[bpm] → hr_device)
- time[KST](워치 측정 시각)만 시각 기준으로 쓴다. phone_received_time 은 버린다
- 빈칸 = 그 시각에 측정 없음 (forward fill 하지 않음)
- hrv_rmssd 는 앱의 블록 무시 롤링 값이라 읽자마자 버린다
"""
from __future__ import annotations

import re
from dataclasses import dataclass
from pathlib import Path

import pandas as pd

NUMERIC = ["acc_x", "acc_y", "acc_z", "ppg_green", "ppg_green_status", "hr_device", "hr_device_status", "battery"]
TEXT = ["ibi_list", "ibi_status_list", "label_block", "label_posture", "memo"]
DROP = ["phone_received_time", "hrv_rmssd"]


@dataclass
class Recording:
    paths: list[Path]
    meta: dict
    rows: pd.DataFrame  # 't'(datetime) 기준 정렬, 기본 이름 열


def parse_meta(line: str) -> dict:
    line = line.lstrip("﻿").strip()
    if not line.startswith("#"):
        return {}
    meta = {}
    for part in line[1:].split("|"):
        if "=" in part:
            k, v = part.split("=", 1)
            meta[k.strip()] = v.strip()
    return meta


def base_name(col: str) -> str:
    return re.split(r"[\[(]", col, maxsplit=1)[0].strip()


def load_csv(path: str | Path) -> Recording:
    path = Path(path)
    with open(path, encoding="utf-8-sig") as fh:
        first = fh.readline()
    meta = parse_meta(first)
    skip = 1 if meta or first.lstrip("﻿").startswith("#") else 0

    # comment='#' 를 쓰면 메모 안의 '#' 뒤가 잘리므로 쓰지 않는다
    df = pd.read_csv(path, skiprows=skip, encoding="utf-8-sig", dtype=str, keep_default_na=False)
    df.columns = [base_name(c) for c in df.columns]
    if "time" not in df.columns:
        raise ValueError(f"{path.name}: time[...] 열이 없음")
    df = df.drop(columns=[c for c in DROP if c in df.columns])

    for c in NUMERIC:
        df[c] = pd.to_numeric(df[c], errors="coerce") if c in df.columns else float("nan")
    for c in TEXT:
        df[c] = df[c].fillna("").astype(str).str.strip() if c in df.columns else ""

    df["t"] = pd.to_datetime(df["time"], format="ISO8601", errors="coerce")
    bad = df["t"].isna().sum()
    if bad:
        print(f"  [경고] {path.name}: 시각을 읽을 수 없는 줄 {bad}개 제외")
        df = df[df["t"].notna()]
    df = df.sort_values("t", kind="stable").reset_index(drop=True)
    return Recording(paths=[path], meta=meta, rows=df)


LABEL_COLS = ("label_block", "label_posture", "memo", "wrist")


def merge_recordings(recs: list[Recording]) -> Recording:
    """같은 참가자·같은 날의 파일 여러 개를 합친다. 내보내기 구간이 겹치면 같은 줄을 한 번만 남긴다.

    같은 줄 = 시각·측정값이 같은 줄 (라벨 열은 보지 않음). 그중 라벨이 있는 줄을 남긴다.
    11-10: 앱의 '이전 데이터 지우기'가 라벨만 지워, 다시 내보낸 파일의 오전 구간이 측정값은 같고 라벨만 비었다.
    라벨까지 같아야 같은 줄로 보면 오전 줄이 두 번 들어가 IBI 가 겹친다.
    """
    if len(recs) == 1:
        return recs[0]
    rows = pd.concat([r.rows for r in recs], ignore_index=True)
    label_cols = [c for c in LABEL_COLS if c in rows.columns]
    has_label = rows[label_cols].fillna("").astype(str).ne("").any(axis=1) if label_cols else False
    rows = rows.assign(_has_label=has_label).sort_values("_has_label", ascending=False, kind="stable")
    key_cols = [c for c in rows.columns if c not in ("t", "_has_label", *label_cols)]
    rows = (rows.drop_duplicates(subset=key_cols, keep="first").drop(columns="_has_label")
            .sort_values("t", kind="stable").reset_index(drop=True))
    paths = [p for r in recs for p in r.paths]
    return Recording(paths=paths, meta=recs[0].meta, rows=rows)

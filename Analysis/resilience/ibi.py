"""IBI 펼치기·필터·RMSSD.

CSV 한 줄의 ibi_list 는 약 8초 묶음(';' 구분)이고 ibi_status_list 와 순서가 같다.
묶음 안 박동 시각은 '줄 시각 = 묶음 시작'으로 보고 앞에서부터 IBI 를 더해 추정한다(박동 i = 줄 시각 + IBI 0~i 합).
삼성 SDK 는 HR 배치의 IBI 를 첫 데이터 포인트에 담기 때문이다(CLAUDE.md "SDK 데이터 특이사항", GalaxyPPG README).
2026-11-19 까지는 줄 시각을 묶음 끝으로 보고 거꾸로 채워 박동이 묶음 길이(약 3~9초)만큼 앞당겨졌다
(Analysis/troubleshooting/2026-11-19_IBI_묶음_시각_고침_출발심박_창.md).

필터 (분석설계 7절):
  1) status == 0
  2) min_ms ~ max_ms
  3) 직전 유효 박동 대비 ±max_change 이내
     '직전 유효 박동' = 1)·2)를 통과한 바로 앞 박동. 3)에서 탈락한 박동도 다음 비교의 기준이 된다.
     (3)을 통과한 값만 기준으로 삼으면 한 번 튄 값이 통과했을 때 기준이 거기 고정돼
      이후 정상 박동이 줄줄이 탈락한다 — 11-06 테스트 11:20:36 의 1262ms 사례)
  블록이 바뀌거나 묶음 사이가 비면(연결 끊김) 기준을 초기화한다.

RMSSD 는 같은 블록·같은 연속 구간 안에서, 원래 순서상 바로 이웃한 두 유효 박동의 차이만 쓴다.
"""
from __future__ import annotations

import numpy as np
import pandas as pd


def extract_beats(rows: pd.DataFrame) -> pd.DataFrame:
    chunks = rows[rows["ibi_list"] != ""]
    recs = []
    for chunk_no, (t, ibis, stats, label) in enumerate(
        zip(chunks["t"], chunks["ibi_list"], chunks["ibi_status_list"], chunks["label_block"])
    ):
        vals = pd.to_numeric(pd.Series(ibis.split(";")), errors="coerce").to_numpy(dtype=float)
        sts = pd.to_numeric(pd.Series(stats.split(";")), errors="coerce").to_numpy(dtype=float)
        n = min(len(vals), len(sts))
        if len(vals) != len(sts):
            print(f"  [경고] {t}: ibi_list({len(vals)})와 ibi_status_list({len(sts)}) 개수 다름 → 앞 {n}개만 사용")
        vals, sts = vals[:n], sts[:n]
        # 줄 시각 = 묶음 시작. 박동 i 는 그때부터 IBI 0~i 를 더한 시각.
        # 값이 없는 IBI(숫자가 아님)는 시각을 셀 때만 그 묶음 나머지 IBI 의 중앙값으로 채운다. 0 으로 세면 뒤 박동이
        # 그 박동 길이만큼 앞당겨지고 묶음 길이도 짧아져 다음 묶음과의 공백이 커진다 (PR #121 추가 리뷰 1번).
        # 값(ibi)은 NaN 그대로라 필터에서 무효다. 11-12~11-20 계단 데이터 124,183박에는 값 없는 IBI 가 0개였다
        pos = vals.copy()
        if n and np.isnan(pos).any():
            pos[np.isnan(pos)] = np.nanmedian(pos) if (~np.isnan(pos)).any() else 0.0
        span = float(np.sum(pos)) if n else 0.0
        upto = np.cumsum(pos) if n else np.array([])
        for i in range(n):
            recs.append(
                {
                    "t": t + pd.to_timedelta(upto[i], unit="ms"),
                    "chunk_t": t,
                    "chunk": chunk_no,
                    "chunk_span_ms": span,
                    "ibi": vals[i],
                    "status": sts[i],
                    "label": label,
                }
            )
    cols = ["t", "chunk_t", "chunk", "chunk_span_ms", "ibi", "status", "label"]
    return pd.DataFrame(recs, columns=cols)


def apply_filters(beats: pd.DataFrame, min_ms: float, max_ms: float, max_change: float,
                  max_chunk_gap_s: float, **_) -> pd.DataFrame:
    b = beats.copy()
    if b.empty:
        for c in ["ok_status", "ok_range", "valid"]:
            b[c] = pd.Series(dtype=bool)
        b["seg"] = pd.Series(dtype=int)
        b["seq"] = pd.Series(dtype=int)
        return b

    b["seq"] = np.arange(len(b))
    b["ok_status"] = b["status"] == 0
    b["ok_range"] = b["ok_status"] & b["ibi"].between(min_ms, max_ms)

    # 연속 구간 번호: 라벨이 바뀌거나, 묶음 시작(줄 시각)이 앞 묶음 끝(앞 줄 시각 + 앞 묶음 길이)보다
    # max_chunk_gap_s 이상 늦으면 끊김
    first = b.groupby("chunk", sort=True).first()
    end = first["chunk_t"] + pd.to_timedelta(first["chunk_span_ms"], unit="ms")
    gap = (first["chunk_t"] - end.shift()).dt.total_seconds()
    new_seg = (gap > max_chunk_gap_s) | (first["label"] != first["label"].shift())
    seg_of_chunk = new_seg.cumsum()
    b["seg"] = b["chunk"].map(seg_of_chunk).astype(int)

    valid = np.zeros(len(b), dtype=bool)
    prev, prev_seg = None, None
    for i, (ok, v, s) in enumerate(zip(b["ok_range"].to_numpy(), b["ibi"].to_numpy(), b["seg"].to_numpy())):
        if s != prev_seg:
            prev, prev_seg = None, s
        if not ok:
            continue
        valid[i] = prev is None or abs(v - prev) <= max_change * prev
        prev = v
    b["valid"] = valid
    return b


def rmssd(beats: pd.DataFrame, min_pairs: int = 10) -> tuple[float, int]:
    """(RMSSD ms, 사용한 차이 개수). 이웃한 유효 박동 쌍이 min_pairs 미만이면 NaN."""
    v = beats[beats["valid"]].sort_values("seq")
    if len(v) < 2:
        return float("nan"), 0
    d = np.diff(v["ibi"].to_numpy())
    adjacent = (np.diff(v["seq"].to_numpy()) == 1) & (np.diff(v["seg"].to_numpy()) == 0)
    d = d[adjacent]
    if len(d) < min_pairs:
        return float("nan"), int(len(d))
    return float(np.sqrt(np.mean(d ** 2))), int(len(d))


def minute_rmssd(beats: pd.DataFrame, min_pairs: int, origin: pd.Timestamp | None = None) -> pd.Series:
    """1분 칸마다 RMSSD (index = 칸 시작). 같은 연속 구간 안에서 원래 순서상 이웃한 유효 박동 쌍을 쓰고,
    쌍은 뒤 박동 시각의 칸에 넣는다 (분 경계에 걸친 쌍도 버리지 않음). 쌍이 min_pairs 미만인 칸은 뺀다.
    origin 을 주면 그 시각부터 1분씩, 없으면 시계 분. 1분 구간 요약·주말 시범이 같이 쓴다 (PR #77 리뷰)."""
    empty = pd.Series(dtype=float, index=pd.DatetimeIndex([]))   # 빈 결과도 시각 인덱스 (분 격자 join 용, PR #77 2차 리뷰)
    v = beats[beats["valid"]].sort_values("seq")
    if v.empty:
        return empty
    d = v["ibi"].diff()
    adjacent = (v["seq"].diff() == 1) & (v["seg"].diff() == 0)
    pairs = pd.Series(d[adjacent].to_numpy() ** 2, index=pd.DatetimeIndex(v.loc[adjacent, "t"].to_numpy()))
    if pairs.empty:
        return empty
    g = pairs.sort_index().resample("1min", origin=origin if origin is not None else "start_day")
    out = np.sqrt(g.mean())
    return out[g.count() >= min_pairs]


def ratios(beats: pd.DataFrame) -> dict:
    n = len(beats)
    if n == 0:
        return {"n_beats": 0, "ratio_status_range": float("nan"), "ratio_valid": float("nan")}
    return {
        "n_beats": n,
        "ratio_status_range": float(beats["ok_range"].mean()),
        "ratio_valid": float(beats["valid"].mean()),
    }

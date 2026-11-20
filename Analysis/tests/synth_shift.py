"""근무 시간표가 있는 합성 근무일 CSV (실제 CSV 와 같은 형식, 필요한 열만). Kotlin 이식 비교(kotlin_fixture.py)용.

anomaly/schedule.day_schedule 의 구간을 따라 1초마다 상태(활동·목표 심박·센서 켜짐)를 정하고 줄을 만든다.
  - 측정: 기준선·휴식 창은 연속, 작업·휴식 후반·점심은 105초 측정 / 15초 쉼, SpO2 구간은 PPG(HR·IBI)만 꺼짐
  - 가속도 5Hz: 정지 진폭 15 · 가벼움 150 · 활동 500 · 걷기 800 (10초 SD ≈ 진폭 × 0.7)
  - 작업 분은 분마다 정지·가벼움·활동을 돌고, 휴식마다 회복 시작(T + off) 전 150초를 걸어 심박이 peak 까지 오른다.
    회복은 76 + (peak − 76)·e^(−t/tau)
  - HR 1Hz: 활동·걷기는 3초에 한 번 −10(신호 약함), 미착용은 −3
  - IBI: 심박에서 박동을 이어 붙이고 8초마다 한 줄. 활동이 클수록 status −1 이 많다. 휴식 품질 'poor' 는 휴식 창에서
    −1 이 40%(접촉 보류), 'irregular' 는 세 번째 박동마다 ×1.35(±20% 급변, 박동 불규칙 보류)
  - 사건: high_hr(정지 상태에서 심박 160, 최소 안전선), pulse_loss(HR −10·IBI −1, 맥박 신호 소실), off_wrist(미착용)
실측 생체 데이터가 아니다. 같은 인자면 같은 파일이 나온다.
"""
from __future__ import annotations

import math
from dataclasses import dataclass, field
from pathlib import Path

import pandas as pd

from anomaly.schedule import BASELINE, LUNCH, REST_LATE, REST_WINDOW, SPO2, WORK, day_schedule, rest_times

HEADER = ("time[KST],acc_x[raw],acc_y[raw],acc_z[raw],hr_device[bpm],hr_device_status[code],ibi_list[ms],"
          "ibi_status_list[code],temp_object[degC],temp_status[code],spo2[%],spo2_status[code],label_block")
COLS = HEADER.split(",")
AMP = {0: 15, 1: 150, 2: 500, 3: 800}
WORK_HR = {0: 84, 1: 94, 2: 112}
WORK_PATTERN = [0, 1, 2, 2, 1, 0, 1, 2]


@dataclass
class RestSpec:
    off: int = -20            # 회복 시작 = T + off 초
    peak: float = 132.0
    tau: float = 55.0
    quality: str = "ok"       # ok / poor / irregular
    walk: bool = True         # False 면 휴식 앞에 걷지 않음 (휴식 미확인)
    toilet: bool = False      # 회복 200초 뒤 20초 걷기 (walk_still 확인)
    jitter: float = 15.0      # 회복 중 IBI 흔들림 (RMSSD ≈ 2 × jitter)


@dataclass
class DaySpec:
    day: str
    start: str = "09:00"
    end: str = "14:50"
    work: int = 30
    rest: int = 10
    rests: list[RestSpec] = field(default_factory=list)
    high_hr: list[tuple[str, int]] = field(default_factory=list)      # (시각, 초)
    pulse_loss: list[tuple[str, int]] = field(default_factory=list)
    off_wrist: list[tuple[str, int]] = field(default_factory=list)
    boost: list[tuple[str, int, float]] = field(default_factory=list)  # (시각, 초, 더할 bpm): 움직임은 그대로 심박만 올림
    base_jitter: float = 15.0                                          # 기준선 IBI 흔들림
    work_pattern: list[int] | None = None   # 작업 분 활동 순서 (없으면 WORK_PATTERN)
    work_hr: dict[int, float] | None = None  # 작업 활동별 심박 (없으면 WORK_HR)
    hr_shift: float = 0.0                    # 하루 전체 심박에 더함 (날마다 컨디션 차이)


def make_shift_csv(path: Path, spec: DaySpec) -> tuple[Path, list]:
    s0 = pd.Timestamp(f"{spec.day} {spec.start}")
    e0 = pd.Timestamp(f"{spec.day} {spec.end}")
    ivs = day_schedule(s0, spec.work, spec.rest, e0)
    n = int((e0 - s0).total_seconds())
    sec = lambda ts: int((ts - s0).total_seconds())   # noqa: E731

    seg = [""] * n
    cyc = [0] * n           # 구간 시작부터 초
    for iv in ivs:
        for s in range(max(0, sec(iv.start)), min(n, sec(iv.end))):
            seg[s] = iv.segment
            cyc[s] = s - sec(iv.start)

    def on_hr(s):
        g = seg[s]
        if g in (BASELINE, REST_WINDOW):
            return True
        if g == SPO2:
            return False
        return cyc[s] % 120 < 105

    def on_acc(s):
        return True if seg[s] == SPO2 else on_hr(s)

    act = [0] * n
    hr = [70.0] * n
    for s in range(n):
        g = seg[s]
        if g == WORK:
            pat = spec.work_pattern or WORK_PATTERN
            a = pat[(cyc[s] // 60) % len(pat)]
            act[s], hr[s] = a, (spec.work_hr or WORK_HR)[a]
        elif g == LUNCH:
            act[s], hr[s] = (cyc[s] // 120) % 2, 80.0
        elif g in (REST_LATE, SPO2):
            act[s], hr[s] = 0, 76.0
        else:
            act[s], hr[s] = 0, 70.0
    quality = [""] * n
    jit: list[float | None] = [spec.base_jitter if seg[s] == BASELINE else None for s in range(n)]
    for k, t in enumerate(rest_times(ivs)):
        rs = spec.rests[k] if k < len(spec.rests) else RestSpec()
        T = sec(t)
        end = min(n, T + spec.rest * 60)
        for s in range(max(0, T - 120), min(n, T + 420)):
            quality[s] = rs.quality
        if not rs.walk:
            for s in range(max(0, T - 180), end):
                act[s], hr[s] = (1 if s < T + 60 else 0), 90.0 - 10 * max(0, s - T) / 600
            continue
        stop = T + rs.off
        h0 = hr[max(0, stop - 151)]
        for s in range(max(0, stop - 150), min(n, stop)):
            act[s] = 3
            hr[s] = h0 + (rs.peak - h0) * (s - (stop - 150)) / 150
        for s in range(max(0, stop), end):
            act[s] = 0
            hr[s] = 76 + (rs.peak - 76) * math.exp(-(s - stop) / rs.tau)
            jit[s] = rs.jitter
        if rs.toilet:
            for s in range(stop + 200, min(end, stop + 220)):
                act[s], hr[s] = 3, hr[s] + 8

    state = ["ok"] * n
    for kind, items in (("high_hr", spec.high_hr), ("pulse_loss", spec.pulse_loss), ("off_wrist", spec.off_wrist)):
        for at, dur in items:
            a = sec(pd.Timestamp(f"{spec.day} {at}"))
            for s in range(max(0, a), min(n, a + dur)):
                state[s] = kind
                act[s] = 0
                if kind == "high_hr":
                    hr[s] = 160.0
    if spec.hr_shift:
        hr = [h + spec.hr_shift if state[s] != "high_hr" else h for s, h in enumerate(hr)]
    for at, dur, add_bpm in spec.boost:
        a = sec(pd.Timestamp(f"{spec.day} {at}"))
        for s in range(max(0, a), min(n, a + dur)):
            hr[s] += add_bpm

    rows: list[dict] = []

    def add(ts: pd.Timestamp, **vals):
        r = {c: "" for c in COLS}
        r["time[KST]"] = ts.strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3]
        r.update(vals)
        rows.append(r)

    for s in range(n):
        t = s0 + pd.Timedelta(seconds=s)
        if on_acc(s):
            amp = 0 if state[s] == "off_wrist" else AMP[act[s]]
            for i in range(5):
                z = 4000 + amp * math.sin((s * 5 + i) * 1.3)
                add(t + pd.Timedelta(milliseconds=200 * i), **{"acc_x[raw]": str(10 + (s + i) % 3), "acc_y[raw]": "20",
                                                                "acc_z[raw]": f"{z:.0f}"})
            if s % 60 == 30:
                add(t + pd.Timedelta(milliseconds=210), **{"temp_object[degC]": "33.5", "temp_status[code]": "0"})
        if on_hr(s):
            if state[s] == "off_wrist":
                v, st = "0", "-3"
            elif state[s] == "pulse_loss" or (act[s] >= 2 and s % 3 == 0):
                v, st = "0", "-10"
            else:
                v, st = f"{hr[s]:.0f}", "1"
            add(t + pd.Timedelta(milliseconds=500), **{"hr_device[bpm]": v, "hr_device_status[code]": st})
        if seg[s] == SPO2 and cyc[s] == 20:
            add(t + pd.Timedelta(milliseconds=300), **{"spo2[%]": "97", "spo2_status[code]": "2"})

    # IBI: 박동을 이어 붙여 8초마다(또는 측정이 끊기기 전) 한 줄
    bt, sign, nb, chunk = 0.0, 1, 0, []

    def flush(at_s: float):
        nonlocal chunk
        if chunk:
            add(s0 + pd.Timedelta(milliseconds=round(at_s * 1000)), **{
                "ibi_list[ms]": ";".join(f"{x:.0f}" for x, _ in chunk),
                "ibi_status_list[code]": ";".join(str(c) for _, c in chunk)})
        chunk = []

    while bt < n - 1:
        s = int(bt)
        if not on_hr(s) or state[s] == "off_wrist":
            flush(bt - 0.001)
            bt = s + 1.0
            continue
        jitter = jit[s] if jit[s] is not None else {0: 15, 1: 10, 2: 6, 3: 6}[act[s]]
        ibi = round(60000.0 / hr[s] + sign * jitter)
        sign = -sign
        nb += 1
        code = 0
        if state[s] == "pulse_loss":
            code = -1
        elif quality[s] == "poor" and nb % 5 in (0, 1):
            code = -1
        elif quality[s] == "irregular" and nb % 3 == 0:
            ibi = round(ibi * 1.35)
        elif act[s] == 3 and nb % 5 != 0:
            code = -1
        elif act[s] == 2 and nb % 2 == 0:
            code = -1
        elif act[s] == 1 and nb % 6 == 0:
            code = -1
        elif act[s] == 0 and nb % 12 == 0:
            code = -1
        bt += ibi / 1000
        chunk.append((ibi, code))
        if sum(x for x, _ in chunk) >= 8000:
            flush(bt)
    flush(bt)

    rows.sort(key=lambda r: r["time[KST]"])
    meta = (f"# participant_id=SYNTH | device_id=Galaxy Watch (SYNTH) (shift0001) | app_version=test"
            f" | session_start={spec.day}T00:00:00.000 | timezone=Asia/Seoul (UTC+09:00)")
    with open(path, "w", encoding="utf-8-sig", newline="") as fh:
        fh.write(meta + "\n" + HEADER + "\n")
        for r in rows:
            fh.write(",".join(r[c] for c in COLS) + "\n")
    return path, ivs

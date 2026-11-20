"""정답을 아는 합성 세트 CSV 만들기 (실제 CSV 와 같은 형식).

세트 1개 = 기준선 3분(HR 70) → 부하 150초(HR 70→130) → 휴식 330초 (HR = 72 + 58·e^(−t/60))
  - 회복 1분 HR ≈ 72 + 58·e^(−1) ≈ 93.3
  - 절반 회복: 최고 130·기준선 70 → 목표 100, 도달 ≈ 60·ln(58/28) ≈ 43.7초
  - IBI 는 ±jitter 를 번갈아 더해 RMSSD ≈ 2·jitter (기준선 20 → 40ms, 회복 10 → 20ms)
  - 휴식 블록은 10번째 박동마다 status −1 → 회복 구간 유효 IBI ≈ 90%

연속 세트(no_baseline 에 넣은 세트 번호, 0부터)는 기준선 없이 t0 에 바로 부하를 시작한다.
ppg=True 면 25Hz 원시 PPG(status 0)를 같은 심박으로 넣는다 (박동마다 한 번 내려가는 파형, 신호 품질 지도 시험용).
memos 로 세트별 메모 문구를 바꿀 수 있다 (철자 오류 확인용).
load_s 로 세트별 부하 길이(초)를 바꾼다 (긴 작업 세트의 작업 20분 + 오르기 시험용). label_gap 은 세트별로 부하 한가운데
라벨을 그 초만큼 비운다 (버튼을 껐다 다시 켜 부하 블록이 둘로 나뉘는 경우, PR #123 리뷰 3번).
"""
from __future__ import annotations

import math
from datetime import datetime, timedelta
from pathlib import Path

HEADER = ("time[KST],phone_received_time[KST],ppg_green[raw],ppg_green_status[code],ppg_red[raw],ppg_red_status[code],"
          "ppg_ir[raw],ppg_ir_status[code],acc_x[raw],acc_y[raw],acc_z[raw],hr_device[bpm],hr_device_status[code],"
          "ibi_list[ms],ibi_status_list[code],ibi_ppg[ms],hr_raw[bpm],hrv_rmssd[ms],temp_object[degC],temp_ambient[degC],"
          "temp_status[code],spo2[%],spo2_hr[bpm],spo2_status[code],eda[uS],eda_status[code],battery[%],"
          "ppg_send_interval[s](phone_time),set_temp[s](phone_time),set_rest[s](phone_time),set_ppg[s](phone_time),"
          "label_block,label_posture,memo,wrist(phone_time)")
COLS = [c for c in HEADER.split(",")]

BASE_S, LOAD_S, REST_S = 180, 150, 330


def hr_at(phase: str, t: float) -> float:
    if phase == "base":
        return 70.0
    if phase == "load":
        return 70.0 + 60.0 * min(t / 120.0, 1.0)
    return 72.0 + 58.0 * math.exp(-t / 60.0)


def make_csv(path: Path, day: str = "2026-11-10", starts: tuple[str, ...] = ("09:00:00", "16:00:00"),
             device: str = "Galaxy Watch8 (TEST) (abcd1234)", no_baseline: tuple[int, ...] = (),
             memos: dict[int, str] | None = None, load_label: str = "기타", ppg: bool = False,
             load_s: dict[int, int] | None = None, label_gap: dict[int, float] | None = None) -> Path:
    rows: list[dict] = []

    def add(t: datetime, **vals):
        r = {c: "" for c in COLS}
        r["time[KST]"] = t.strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3]
        r["phone_received_time[KST]"] = (t + timedelta(seconds=3)).strftime("%Y-%m-%dT%H:%M:%S.%f")[:-3]
        r.update(vals)
        rows.append(r)

    for k, st in enumerate(starts):
        t0 = datetime.fromisoformat(f"{day}T{st}")
        ld = (load_s or {}).get(k, LOAD_S)
        phases = [("base", "안정 앉음", BASE_S, 20.0), ("load", load_label, ld, 15.0), ("rest", "휴식", REST_S, 10.0)]
        gap = (label_gap or {}).get(k, 0.0)

        def lab(phase: str, label: str, sec: float) -> str:   # 부하 한가운데 label_gap 초는 라벨을 비움
            return "" if phase == "load" and gap and ld / 2 <= sec < ld / 2 + gap else label
        if k in no_baseline:
            phases = phases[1:]
        add(t0, **{"battery[%]": str(90 - 10 * k), "label_block": phases[0][1], "label_posture": "sitting"})
        off = 0.0
        for phase, label, dur, jitter in phases:
            p0 = t0 + timedelta(seconds=off)
            # 가속도 5Hz (정지: 작은 흔들림, 부하: 큰 흔들림 = 2초 SD 약 565, 걷기 기준 walk_std 300 넘음)
            amp = 800 if phase == "load" else 15
            for i in range(int(dur * 5)):
                tt = p0 + timedelta(seconds=i / 5)
                z = 4000 + amp * math.sin(i * 1.3)
                vals = {"acc_x[raw]": "10", "acc_y[raw]": "20", "acc_z[raw]": f"{z:.0f}", "label_block": lab(phase, label, i / 5),
                        "label_posture": "sitting"}
                if phase == "load" and i == 0 and (memos or {}).get(k, "중량계단"):
                    vals["memo"] = (memos or {}).get(k, "중량계단")
                add(tt, **vals)
            if ppg:   # 25Hz, 위상 = 심박 적분 (사인파 두 개, 피크·골 모양이 달라 검출 위치를 시험)
                phi = 0.0
                for i in range(int(dur * 25)):
                    s = i / 25
                    phi += 2 * math.pi * hr_at(phase, s) / 60 / 25
                    x = 50000 - 3000 * math.sin(phi) - 1000 * math.sin(2 * phi + 0.8)
                    add(p0 + timedelta(seconds=s, milliseconds=7),
                        **{"ppg_green[raw]": f"{x:.0f}", "ppg_green_status[code]": "0", "label_block": lab(phase, label, s)})
            # HR 1Hz
            for s in range(dur):
                add(p0 + timedelta(seconds=s, milliseconds=500),
                    **{"hr_device[bpm]": f"{hr_at(phase, s):.0f}", "hr_device_status[code]": "1", "label_block": lab(phase, label, s)})
            # IBI: 박동을 이어 붙이고 8초마다 한 줄. 줄 시각 = 묶음 시작(삼성 SDK 는 묶음을 첫 데이터 포인트에 담음,
            # resilience/ibi.extract_beats 가 줄 시각부터 앞으로 놓는다. 11-19 까지는 묶음 끝 시각에 썼음)
            bt, sign, chunk, n, chunk_start = 0.0, 1, [], 0, 0.0
            while bt < dur:
                if not chunk:
                    chunk_start = bt
                ibi = 60000.0 / hr_at(phase, bt) + sign * jitter
                sign = -sign
                n += 1
                bad = phase == "rest" and n % 10 == 0
                chunk.append((ibi, -1 if bad else 0))
                bt += ibi / 1000
                if sum(x for x, _ in chunk) >= 8000 or bt >= dur:
                    tt = p0 + timedelta(seconds=chunk_start)
                    add(tt, **{"ibi_list[ms]": ";".join(f"{x:.0f}" for x, _ in chunk),
                               "ibi_status_list[code]": ";".join(str(s) for _, s in chunk),
                               "label_block": lab(phase, label, chunk_start)})
                    chunk = []
            off += dur
        # 회복 5분 안(휴식 시작 +270초)에 배터리 값이 한 번 바뀜 → 배터리 종료 값
        add(t0 + timedelta(seconds=off - REST_S + 270), **{"battery[%]": str(88 - 10 * k), "label_block": "휴식"})

    rows.sort(key=lambda r: r["time[KST]"])
    meta = (f"# participant_id=SYNTH | device_id={device} | app_version=0.1.71+71 | session_start={day}T00:00:00.000"
            f" | session_end={day}T23:59:59.000 | timezone=Asia/Seoul (UTC+09:00) | ppg_send_interval_at_start=8s"
            f" | measure_times=measure 600s rest 1s | wrist=왼쪽")
    with open(path, "w", encoding="utf-8-sig", newline="") as fh:
        fh.write(meta + "\n" + HEADER + "\n")
        for r in rows:
            fh.write(",".join(r[c] for c in COLS) + "\n")
    return path

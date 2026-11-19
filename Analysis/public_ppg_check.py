"""GalaxyPPG로 회복 지표·품질 기준·HRV 입력의 정확도 재기 — 공개데이터셋_PPG박동_검증계획 1~3번. 판정 코드는 바꾸지 않는다.

기준 = Polar H10 이 낸 RR 간격(PolarH10/IBI.csv, phoneTimestamp − 9시간). 비교 출처 두 가지를 우리 코드 그대로 만든다.
  삼성   GalaxyWatch/HR.csv 의 ibi·ibiStatus → resilience.ibi.extract_beats + apply_filters(config ibi: 상태 0 →
         300~2000ms → 직전 대비 ±20%). HR 은 hrStatus 1 만
  PPG    GalaxyWatch/PPG.csv(25Hz, 상태 0) → resilience.ppg.detect_beats (설정 바꾸지 않음)
  Polar  RR 에 같은 범위·±20% 규칙을 적용(기준 쪽 튀는 값 제거). 앞 박동과의 시각 차가 그 RR 보다 2초 넘게 크면 구간을 끊음
RMSSD 는 resilience.ibi.rmssd(같은 구간 안 이웃한 유효 박동 쌍, 10쌍 미만이면 NaN).

[1] 회복 지표 오차 — 운동 뒤 휴식: rest-4(걷기 뒤), rest-5(조깅 뒤), 달리기 뒤(running 끝 ~ 기록 끝, 라벨 없음).
    멈춘 시각 = 그 휴식 ENTER(달리기 뒤는 running EXIT). 기준선 = baseline 세션 마지막 90초(제품 근무 시작 기준선과 같은 길이).
    RMSSD 회복률 = 휴식 0~120초 RMSSD ÷ 기준선 RMSSD (우리 회복 구간 2분~5분 10초보다 짧다: 데이터 휴식이 2분)
    1분 회복분율 = (출발 − 1분 심박) ÷ (출발 − 기준선 심박). 출발 = resilience.metrics.departure_peak(멈춤 −10~+30초,
    워치 HR 5개 이동 중앙값 최고, 늦게 잡히면 IBI 심박), 1분 심박 = hr_at(+60초 ±5초 중앙값). Polar 는 RR 로 만든
    박동별 심박을 '워치 HR' 자리에 넣어 같은 함수로 구한다. HRR60 = 출발 − 1분 심박
    오차 = 출처 값 ÷ Polar 값 − 1 (비율 지표), HRR60 은 bpm 차이
[2] 품질 기준 — 앉은 세션(baseline 180초, meditation-1·2 300초, rest-1~5 120초)을 120초 칸으로 나눠(끝 자투리 버림)
    칸마다 삼성 유효 IBI 비율(칸 안 박동 중 ±20% 통과 비율 = 휴식 요약 recovery_ibi_valid_ratio 와 같은 정의)과
    RMSSD 오차(삼성 ÷ Polar − 1). 비율 구간별로 오차 20% 안 비율을 낸다
[3] HRV 입력 — 같은 칸에서 PPG RMSSD ÷ Polar, 삼성 ÷ Polar. 박동 단위로는 출처 박동을 Polar 박동에 시각으로 짝지어
    (사람마다 RR 그래프 상관이 가장 큰 지연을 빼고 ±0.25초 안 가장 가까운 Polar 박동) 간격 차이를 상태별로 낸다.
    상관이 0.8 미만인 사람은 시각이 안 맞아 박동 짝짓기에서 뺀다(120초 칸·회복 지표는 몇 초 어긋나도 영향이 작아 그대로 씀)

실행 (Analysis 폴더에서, 0단계처럼 data/public/galaxyppg/ 에 푼 뒤):
  .\\.venv\\Scripts\\python public_ppg_check.py data/public/galaxyppg/Dataset
출력 (reports/public_ppg/): 회복지표.csv [1] · 창별.csv [2][3] · 박동짝.csv [3] · 지연.csv
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import numpy as np
import pandas as pd

from galaxyppg_inspect import POLAR_OFFSET_MS, sessions
from resilience.config import load_config
from resilience.ibi import apply_filters, extract_beats, rmssd
from resilience.metrics import departure_peak, hr_at, recovery_fraction
from resilience.ppg import detect_beats

if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8")

SEATED = ["baseline", "meditation-1", "meditation-2", "rest-1", "rest-2", "rest-3", "rest-4", "rest-5"]
RECOVERY = [("rest-4", "걷기 뒤"), ("rest-5", "조깅 뒤"), ("after-running", "달리기 뒤")]
TILE_S, BASE_S, REST_S, MIN_RISE = 120, 90, 120, 10.0
MATCH_TOL_S = 0.25
MIN_LAG_CORR = 0.8     # 박동 짝짓기는 RR 그래프 상관이 이 값 이상인 사람만 (시각이 안 맞으면 짝이 엉뚱해짐)
VALID_BINS = [0, 0.5, 0.7, 0.85, 1.01]


def ts(ms) -> pd.Series:
    return pd.to_datetime(pd.Series(ms, dtype="int64"), unit="ms")


def samsung(hr_csv: Path, ibi_cfg: dict, placement: str = "start") -> tuple[pd.DataFrame, pd.DataFrame]:
    """(HR 표 t·hr_device·usable·status, 박동 표 extract_beats + apply_filters).

    placement: IBI 묶음을 줄 시각에 어떻게 놓나. 'start' = 줄 시각부터 앞으로(묶음이 첫 데이터 포인트에 담김, README),
    'end' = 줄 시각에서 거꾸로(지금 extract_beats). P02·03·05·09 에서 Polar RR 과의 상관이 start 0.69~0.92,
    end 0.21~0.50 이라 start 를 쓴다 (troubleshooting/2026-11-19_IBI_묶음_시각_앞당겨짐.md)."""
    h = pd.read_csv(hr_csv)
    hr = pd.DataFrame({"t": ts(h["timestamp"]), "hr_device": h["hr"].astype(float), "hr_device_status": h["hrStatus"]})
    hr["usable"] = (hr["hr_device_status"] == 1) & (hr["hr_device"] > 0)
    lists = h["ibi"].fillna("[]").map(json.loads)
    stats = h["ibiStatus"].fillna("[]").map(json.loads)
    keep = lists.map(len) > 0
    t = ts(h.loc[keep, "timestamp"])
    if placement == "start":       # extract_beats 는 줄 시각을 묶음 끝으로 보므로 묶음 길이만큼 뒤로 옮겨 넘긴다
        t = t + pd.to_timedelta(lists[keep].map(sum).to_numpy(), unit="ms")
    rows = pd.DataFrame({"t": t.to_numpy(),
                         "ibi_list": lists[keep].map(lambda v: ";".join(str(x) for x in v)).to_numpy(),
                         "ibi_status_list": stats[keep].map(lambda v: ";".join(str(x) for x in v)).to_numpy(),
                         "label_block": ""})
    return hr, apply_filters(extract_beats(rows), **ibi_cfg)


def ppg_beats(ppg_csv: Path) -> pd.DataFrame:
    p = pd.read_csv(ppg_csv)
    s = pd.DataFrame({"t": ts(p["timestamp"]), "x": p["ppg"].astype(float)})
    s["good"] = (p["status"].to_numpy() == 0) & (s["x"].to_numpy() != 0)
    b = detect_beats(s)
    return pd.DataFrame({"t": b["t"], "ibi": b["ppi"], "status": 0, "valid": b["valid"].astype(bool),
                         "ok_range": b["ok_range"].astype(bool), "seq": np.arange(len(b)), "seg": b["run"]})


def rr_beats(t: pd.Series, ibi: np.ndarray, ibi_cfg: dict, gap_ms: float = 2000) -> pd.DataFrame:
    """RR 간격 열(기준 장비) → 우리 박동 표 형식. 범위·±20% 는 apply_filters 와 같은 규칙."""
    t = pd.Series(t).reset_index(drop=True)
    dt = t.diff().dt.total_seconds().to_numpy() * 1000
    seg = np.cumsum(np.r_[True, (dt[1:] - ibi[1:]) > gap_ms])
    ok = (ibi >= ibi_cfg["min_ms"]) & (ibi <= ibi_cfg["max_ms"])
    valid = np.zeros(len(ibi), bool)
    prev, prev_seg = None, None
    for i in range(len(ibi)):
        if seg[i] != prev_seg:
            prev, prev_seg = None, seg[i]
        if not ok[i]:
            continue
        valid[i] = prev is None or abs(ibi[i] - prev) <= ibi_cfg["max_change"] * prev
        prev = ibi[i]
    return pd.DataFrame({"t": t, "ibi": ibi.astype(float), "status": 0, "ok_range": ok, "valid": valid,
                         "seq": np.arange(len(ibi)), "seg": seg})


def polar(ibi_csv: Path, ibi_cfg: dict) -> tuple[pd.DataFrame, pd.DataFrame]:
    """(박동 표, '워치 HR' 자리에 넣을 박동별 심박 표)."""
    p = pd.read_csv(ibi_csv)
    b = rr_beats(ts(p["phoneTimestamp"] - POLAR_OFFSET_MS), p["duration"].to_numpy(float), ibi_cfg)
    hr = pd.DataFrame({"t": b["t"], "hr_device": 60000.0 / b["ibi"], "usable": b["valid"]})
    return b, hr


def window(b: pd.DataFrame, a, z) -> pd.DataFrame:
    return b[(b["t"] >= a) & (b["t"] < z)]


def win_rmssd(b: pd.DataFrame, a, z) -> float:
    return rmssd(window(b, a, z))[0]


def valid_ratio(b: pd.DataFrame, a, z) -> float:
    w = window(b, a, z)
    return float(w["valid"].mean()) if len(w) else np.nan


def best_lag(src: pd.DataFrame, ref: pd.DataFrame, spans, max_lag=15.0, step=0.05) -> tuple[float, float]:
    """앉은 구간에서 RR 그래프(유효 박동 IBI 를 4Hz 로 선형 보간) 상관이 가장 큰 지연(초, 출처 시각 − 기준 시각)."""
    s, r = src[src["valid"]], ref[ref["valid"]]
    if len(s) < 50 or len(r) < 50:
        return np.nan, np.nan
    t0 = r["t"].iloc[0]
    sx, sy = (s["t"] - t0).dt.total_seconds().to_numpy(), s["ibi"].to_numpy()
    rx, ry = (r["t"] - t0).dt.total_seconds().to_numpy(), r["ibi"].to_numpy()
    grid = np.concatenate([np.arange((a - t0).total_seconds(), (z - t0).total_seconds(), 0.25) for a, z in spans])
    if len(grid) < 200:
        return np.nan, np.nan
    ref_i = np.interp(grid, rx, ry)
    best = (np.nan, -np.inf)
    for lag in np.arange(-max_lag, max_lag + 1e-9, step):
        src_i = np.interp(grid + lag, sx, sy)
        c = np.corrcoef(src_i, ref_i)[0, 1]
        if c > best[1]:
            best = (round(float(lag), 2), float(c))
    return best


def match_beats(src: pd.DataFrame, ref: pd.DataFrame, lag: float, spans) -> pd.DataFrame:
    """앉은 구간의 출처 박동마다 지연을 뺀 시각에서 ±MATCH_TOL_S 안 가장 가까운 기준 박동. 간격 차이 = 출처 − 기준."""
    if np.isnan(lag):
        return pd.DataFrame()
    w = pd.concat([window(src, a, z) for a, z in spans])
    if w.empty:
        return pd.DataFrame()
    rt = ref["t"].to_numpy()
    st = (w["t"] - pd.Timedelta(seconds=lag)).to_numpy()
    j = np.clip(np.searchsorted(rt, st), 1, len(rt) - 1)
    near = np.where(np.abs(rt[j - 1] - st) <= np.abs(rt[j] - st), j - 1, j)
    dt = np.abs(rt[near] - st) / np.timedelta64(1, "s")
    out = w[["status", "ok_range", "valid", "ibi"]].copy()
    out["matched"] = dt <= MATCH_TOL_S
    out["ref_ibi"] = np.where(out["matched"], ref["ibi"].to_numpy()[near], np.nan)
    out["err_ms"] = out["ibi"] - out["ref_ibi"]
    return out


def recovery_rows(uid, ses, end_ms, sources: dict, W: dict) -> list[dict]:
    """[1] 운동 뒤 휴식마다 출처별 회복 지표."""
    if "baseline" not in ses:
        return []
    b_end = pd.to_datetime(ses["baseline"][1], unit="ms")
    b_start = b_end - pd.Timedelta(seconds=BASE_S)
    out = []
    for key, name in RECOVERY:
        if key == "after-running":
            if "running" not in ses:
                continue
            stop = pd.to_datetime(ses["running"][1], unit="ms")
            avail = (end_ms - ses["running"][1]) / 1000
        else:
            if key not in ses:
                continue
            stop = pd.to_datetime(ses[key][0], unit="ms")
            avail = (ses[key][1] - ses[key][0]) / 1000
        r = {"uid": uid, "rest": name, "available_s": avail}
        for src, (beats, hr) in sources.items():
            if beats is None:
                continue
            base_hr = hr_at(hr, b_start + (b_end - b_start) / 2, BASE_S / 2)
            dep = departure_peak(hr, beats, stop - pd.Timedelta(seconds=W["peak_before_s"]),
                                 stop + pd.Timedelta(seconds=W["peak_after_s"]), stop, W)
            hr1 = hr_at(hr, stop + pd.Timedelta(seconds=W["hr_1min_s"]), W["hr_1min_halfwidth_s"])
            rest_end = stop + pd.Timedelta(seconds=min(REST_S, avail))
            base_rm, rest_rm = win_rmssd(beats, b_start, b_end), win_rmssd(beats, stop, rest_end)
            r[f"{src}_rmssd_ratio"] = rest_rm / base_rm if base_rm and not np.isnan(base_rm) else np.nan
            r[f"{src}_frac_1min"] = recovery_fraction(dep["peak"], hr1, base_hr, MIN_RISE)
            r[f"{src}_hrr60"] = dep["peak"] - hr1
            r[f"{src}_departure_source"] = dep["source"]
        out.append(r)
    return out


def tile_rows(uid, ses, sources: dict) -> list[dict]:
    """[2][3] 앉은 세션 120초 칸마다 출처별 RMSSD·유효 비율."""
    out = []
    for s in SEATED:
        if s not in ses:
            continue
        a0, z0 = ses[s]
        for k in range(int((z0 - a0) / 1000 // TILE_S)):
            a = pd.to_datetime(a0 + k * TILE_S * 1000, unit="ms")
            z = a + pd.Timedelta(seconds=TILE_S)
            r = {"uid": uid, "session": s, "tile": k}
            for src, (beats, _hr) in sources.items():
                if beats is None:
                    continue
                r[f"{src}_rmssd"] = win_rmssd(beats, a, z)
                r[f"{src}_valid_ratio"] = valid_ratio(beats, a, z)
            out.append(r)
    return out


def summarize(rec: pd.DataFrame, tiles: pd.DataFrame, beats: pd.DataFrame) -> None:
    def within(e, x):
        e = e.dropna()
        return f"{(e.abs() <= x).mean():.0%} ({len(e)})" if len(e) else "–"

    print("\n[1] 운동 뒤 휴식: 출처 값 ÷ Polar − 1 (RMSSD 회복률·1분 회복분율), HRR60 은 bpm 차이")
    for src in ("samsung", "ppg"):
        for name in [n for _k, n in RECOVERY]:
            part = rec[rec["rest"] == name]
            if f"{src}_rmssd_ratio" not in part:
                continue
            e_rm = part[f"{src}_rmssd_ratio"] / part["polar_rmssd_ratio"] - 1
            e_fr = part[f"{src}_frac_1min"] / part["polar_frac_1min"] - 1
            e_hr = part[f"{src}_hrr60"] - part["polar_hrr60"]
            print(f"  {src:7s} {name}: RMSSD 회복률 오차 중앙 {e_rm.abs().median():.0%} · 20% 안 {within(e_rm, .2)}"
                  f" | 1분 회복분율 오차 중앙 {e_fr.abs().median():.0%} · 20% 안 {within(e_fr, .2)}"
                  f" | HRR60 차이 중앙 {e_hr.abs().median():.1f}bpm")
    print("\n[2] 120초 칸: 삼성 유효 IBI 비율 구간별 RMSSD 오차(삼성 ÷ Polar − 1)")
    t = tiles.dropna(subset=["samsung_rmssd", "polar_rmssd"]).copy()
    t["err"] = t["samsung_rmssd"] / t["polar_rmssd"] - 1
    t["bin"] = pd.cut(t["samsung_valid_ratio"], VALID_BINS, right=False)
    for b, g in t.groupby("bin", observed=True):
        print(f"  유효 {b}: 칸 {len(g)} · 오차 중앙 {g['err'].abs().median():.0%} · 20% 안 {(g['err'].abs() <= .2).mean():.0%}"
              f" · 치우침(중앙 부호 있는 오차) {g['err'].median():+.0%}")
    print("\n[3] 120초 칸 RMSSD ÷ Polar (중앙값 [25~75%]) · 상관")
    for src in ("samsung", "ppg"):
        u = tiles.dropna(subset=[f"{src}_rmssd", "polar_rmssd"])
        q = (u[f"{src}_rmssd"] / u["polar_rmssd"]).quantile([.25, .5, .75])
        print(f"  {src:7s}: {q[.5]:.2f} [{q[.25]:.2f}~{q[.75]:.2f}] · 상관 {u[f'{src}_rmssd'].corr(u['polar_rmssd']):.2f} · 칸 {len(u)}")
    if len(beats):
        print(f"\n[3] 박동 단위 (RR 그래프 상관 {MIN_LAG_CORR} 이상인 사람만): 짝지어진 박동의 간격 차이 |출처 − Polar| (ms)")
        for (src, grp), g in beats.groupby(["source", "group"]):
            m = g[g["matched"]]
            print(f"  {src:7s} {grp:18s}: {g['uid'].nunique()}명 · 박동 {len(g)} · 짝 {g['matched'].mean():.0%} · 차이 중앙 {m['err_ms'].abs().median():.0f}"
                  f" · 20ms 안 {(m['err_ms'].abs() <= 20).mean():.0%}")


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="GalaxyPPG로 회복 지표·품질 기준·HRV 입력 정확도 (검증계획 1~3번)")
    ap.add_argument("dataset", help="풀어 둔 Dataset 폴더")
    ap.add_argument("--config", default=str(Path(__file__).with_name("config.yaml")))
    ap.add_argument("--out", default=str(Path(__file__).with_name("reports") / "public_ppg"))
    ap.add_argument("--only", nargs="*", help="참가자만 (예: P02 P03)")
    args = ap.parse_args(argv)
    cfg = load_config(args.config)
    ibi_cfg, W = dict(cfg.ibi), dict(cfg.windows)
    root, out = Path(args.dataset), Path(args.out)
    out.mkdir(parents=True, exist_ok=True)
    rec, tiles, beats, lags = [], [], [], []
    for p in sorted(root.glob("P*")):
        if args.only and p.name not in args.only:
            continue
        gw, ev = p / "GalaxyWatch", p / "Event.csv"
        if not (gw / "PPG.csv").exists() or not ev.exists() or not (p / "PolarH10" / "IBI.csv").exists():
            print(f"  {p.name}: 워치 PPG·이벤트·Polar IBI 중 없는 것이 있어 건너뜀")
            continue
        ses, _ = sessions(pd.read_csv(ev))
        end_ms = int(pd.read_csv(gw / "PPG.csv", usecols=["timestamp"])["timestamp"].max())
        pb, phr = polar(p / "PolarH10" / "IBI.csv", ibi_cfg)
        sources = {"polar": (pb, phr), "ppg": (ppg_beats(gw / "PPG.csv"), None), "samsung": (None, None)}
        if (gw / "HR.csv").exists():
            shr, sb = samsung(gw / "HR.csv", ibi_cfg)
            sources["samsung"] = (sb, shr)
        # PPG 는 워치 HR 이 없어 회복 심박은 박동 심박(60000/PPI)을 '워치 HR' 자리에 넣는다
        ppgb = sources["ppg"][0]
        sources["ppg"] = (ppgb, pd.DataFrame({"t": ppgb["t"], "hr_device": 60000.0 / ppgb["ibi"], "usable": ppgb["valid"]}))
        spans = [(pd.to_datetime(ses[s][0], unit="ms"), pd.to_datetime(ses[s][1], unit="ms")) for s in SEATED if s in ses]
        rec += recovery_rows(p.name, ses, end_ms, sources, W)
        tiles += tile_rows(p.name, ses, sources)
        for src in ("samsung", "ppg"):
            b = sources[src][0]
            if b is None:
                continue
            lag, corr = best_lag(b, pb, spans)
            lags.append({"uid": p.name, "source": src, "lag_s": lag, "corr": corr})
            m = match_beats(b, pb, lag, spans) if corr >= MIN_LAG_CORR else pd.DataFrame()
            if len(m):
                if src == "samsung":
                    m["group"] = np.select([m["valid"], m["status"] == 0], ["유효(±20% 통과)", "상태 0, 필터에서 빠짐"], "삼성 무효(상태 −1)")
                else:
                    m["group"] = np.where(m["valid"], "유효(±20% 통과)", "필터에서 빠짐")
                m["source"], m["uid"] = src, p.name
                beats.append(m)
        print(f"  {p.name}: 운동 뒤 휴식 {sum(r['uid'] == p.name for r in rec)} · 칸 {sum(r['uid'] == p.name for r in tiles)}"
              f" · 지연 " + ", ".join(f"{l['source']} {l['lag_s']}초(상관 {l['corr']:.2f})" for l in lags if l["uid"] == p.name))
    rec, tiles = pd.DataFrame(rec), pd.DataFrame(tiles)
    beats = pd.concat(beats, ignore_index=True) if beats else pd.DataFrame()
    rec.to_csv(out / "회복지표.csv", index=False, encoding="utf-8-sig")
    tiles.to_csv(out / "창별.csv", index=False, encoding="utf-8-sig")
    pd.DataFrame(lags).to_csv(out / "지연.csv", index=False, encoding="utf-8-sig")
    if len(beats):
        beats.groupby(["uid", "source", "group"]).agg(
            beats=("matched", "size"), matched=("matched", "mean"),
            err_abs_median_ms=("err_ms", lambda e: e.abs().median())).reset_index().to_csv(
            out / "박동짝.csv", index=False, encoding="utf-8-sig")
    summarize(rec, tiles, beats)
    print(f"\n결과: {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())

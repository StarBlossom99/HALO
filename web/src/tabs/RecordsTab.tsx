// '근무 기록' 탭(HALO 시안 월간 근무 기록표, 2026-12-02). 작업자별로 한 달의 근무를 날짜 칸에 보여 주고, 칸을 누르면
// 아래에 그날 근무(시작·종료·휴게·근무 시간)를 보여 준다. 보고 있는 달·구역의 근무 기록을 CSV로 저장한다.
// - 칸 표시는 그날(근무 시작 시각의 한국 날짜) 근무 기록이 있으면 'O', 없으면 '—'다. 시안의 '지각'·'미근무'는 서버에
//   예정 시작 시각과 근무해야 하는 날이 없어 정할 수 없으므로 넣지 않는다(서버·DB 변경 없음, 지금 서버 형식을 따름).
// - 줄은 작업자다. 모든 구역이면 모든 작업자, 구역을 고르면 그 달에 그 구역에서 근무한 작업자만 보인다.
// - 기간은 근무 시작 시각 기준 from 이상 to 미만이다(서버 규칙). 진행 중인 근무가 있을 수 있어 1분마다 다시 불러온다.
// - CSV는 보고 있는 달·구역의 근무 기록이고 열은 전과 같다(폰 manager_csv.dart와 같은 열).

import { useEffect, useMemo, useState } from 'react';
import { api, query } from '../api';
import { ErrorBox, ZoneSelect } from '../components';
import { Icon } from '../icons';
import type { Shift, ShiftPage, Worker, Zone } from '../types';
import { MAX_PAGE_SIZE } from '../types';
import {
  addDays,
  downloadCsv,
  errorText,
  formatFull,
  formatHourMinute,
  kstDateOf,
  kstDayStartIso,
  todayKst,
  usePolling,
  weekdayOf,
} from '../util';

/** 한 달에 받는 최대 쪽 수(200건씩). 넘으면 앞쪽만 보이고 안내한다. */
const MONTH_MAX_PAGES = 25;
/** 진행 중인 근무가 있을 수 있어 1분마다 다시 불러온다. */
const REFRESH_MS = 60_000;
/** 요일 이름(일요일부터). */
const WEEKDAYS = ['일', '월', '화', '수', '목', '금', '토'];

/** 근무 시간(분, 휴게 포함). 종료가 없으면 null. */
function shiftMinutes(shift: Shift): number | null {
  if (!shift.endedAt) return null;
  return Math.round((new Date(shift.endedAt).getTime() - new Date(shift.startedAt).getTime()) / 60000);
}

/** 근무 종료 시각 글자. 시작 날짜와 같으면 시각만, 다음 날이면 '다음 날', 그보다 뒤면 날짜를 붙인다(PR #252 리뷰). */
function endText(startDate: string, endedAt: string): string {
  const endDate = kstDateOf(endedAt);
  const time = formatHourMinute(endedAt);
  if (endDate === startDate) return time;
  if (endDate === addDays(startDate, 1)) return `다음 날 ${time}`;
  return `${Number(endDate.slice(5, 7))}월 ${Number(endDate.slice(8))}일 ${time}`;
}

/** "2026-12"에 [delta]달을 더한다. */
function addMonths(month: string, delta: number): string {
  const [y, m] = month.split('-').map(Number);
  const index = y * 12 + (m - 1) + delta;
  return `${Math.floor(index / 12)}-${String((index % 12) + 1).padStart(2, '0')}`;
}

/** 그 달의 날짜들("2026-12-01" …). */
function daysOf(month: string): string[] {
  const [y, m] = month.split('-').map(Number);
  const count = new Date(Date.UTC(y, m, 0)).getUTCDate();
  return Array.from({ length: count }, (_, i) => `${month}-${String(i + 1).padStart(2, '0')}`);
}

/** 그 달의 근무 기록을 모두 받는다(쪽을 넘기며). 다 받지 못했으면 truncated가 true다. */
async function monthShifts(month: string, zoneId: number | null): Promise<{ items: Shift[]; truncated: boolean }> {
  const params = { zoneId, from: kstDayStartIso(`${month}-01`), to: kstDayStartIso(`${addMonths(month, 1)}-01`) };
  const items: Shift[] = [];
  let page = 0;
  let hasNext = true;
  while (hasNext && page < MONTH_MAX_PAGES) {
    const result = await api<ShiftPage>('GET', `/api/manager/shifts${query({ ...params, page, size: MAX_PAGE_SIZE })}`);
    items.push(...result.items);
    hasNext = result.hasNext;
    page++;
  }
  return { items, truncated: hasNext };
}

/** 기록표 한 줄(작업자). */
interface Row {
  userId: number;
  name: string;
  employeeNo: string;
  zoneName: string | null;
  /** 날짜 → 그날 시작한 근무(시작 순). */
  byDay: Map<string, Shift[]>;
}

export function RecordsTab({ zones, refreshKey }: { zones: Zone[]; refreshKey: number }) {
  const today = todayKst();
  const [month, setMonth] = useState(() => today.slice(0, 7));
  const [zoneId, setZoneId] = useState<number | null>(null);
  // 고른 칸(작업자, 날짜). 근무가 있는 칸만 고를 수 있다.
  const [selected, setSelected] = useState<{ userId: number; date: string } | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  const { data, error } = usePolling(
    async () => {
      const [shifts, workers] = await Promise.all([monthShifts(month, zoneId), api<Worker[]>('GET', '/api/manager/workers')]);
      return { ...shifts, workers };
    },
    REFRESH_MS,
    [month, zoneId],
    refreshKey,
  );

  // 달·구역을 바꾸면 고른 칸을 지운다.
  useEffect(() => setSelected(null), [month, zoneId]);

  const days = useMemo(() => daysOf(month), [month]);

  const rows = useMemo<Row[]>(() => {
    if (!data) return [];
    const map = new Map<number, Row>();
    // 모든 구역이면 근무가 없는 작업자도 줄을 둔다.
    if (zoneId === null) {
      for (const w of data.workers) {
        map.set(w.userId, { userId: w.userId, name: w.name, employeeNo: w.employeeNo, zoneName: w.zoneName, byDay: new Map() });
      }
    }
    // 시작 순으로 넣어 줄의 구역은 그 달 마지막 근무의 구역이 된다.
    const sorted = [...data.items].sort((a, b) => a.startedAt.localeCompare(b.startedAt));
    for (const s of sorted) {
      let row = map.get(s.userId);
      if (!row) {
        row = { userId: s.userId, name: s.workerName, employeeNo: s.employeeNo, zoneName: s.zoneName, byDay: new Map() };
        map.set(s.userId, row);
      }
      if (s.zoneName) row.zoneName = s.zoneName;
      const day = kstDateOf(s.startedAt);
      row.byDay.set(day, [...(row.byDay.get(day) ?? []), s]);
    }
    return [...map.values()].sort((a, b) => a.employeeNo.localeCompare(b.employeeNo));
  }, [data, zoneId]);

  const selectedRow = selected ? rows.find((r) => r.userId === selected.userId) : undefined;
  const selectedShifts = selected && selectedRow ? (selectedRow.byDay.get(selected.date) ?? []) : [];

  const [year, mon] = month.split('-').map(Number);
  const thisYear = Number(today.slice(0, 4));
  const years = [...new Set([thisYear - 1, thisYear, year])].sort((a, b) => a - b);

  /** 지금 달·구역의 근무 기록을 CSV로 저장한다(전과 같은 열). */
  const exportCsv = async () => {
    setBusy(true);
    setNotice(null);
    try {
      const { items, truncated } = await monthShifts(month, zoneId);
      const zoneName = zoneId === null ? '' : `_${zones.find((z) => z.zoneId === zoneId)?.zoneName ?? zoneId}`;
      downloadCsv(
        `근무기록_${month}${zoneName}.csv`,
        ['작업자', '사번', '구역', '근무 시작', '근무 종료', '휴게(분)', '근무 시간(분, 휴게 포함)'],
        [...items]
          .sort((a, b) => b.startedAt.localeCompare(a.startedAt))
          .map((s) => [
            s.workerName,
            s.employeeNo,
            s.zoneName ?? '',
            formatFull(s.startedAt),
            s.endedAt ? formatFull(s.endedAt) : '진행 중 또는 종료 미수신',
            Math.round(s.breakSeconds / 60),
            shiftMinutes(s) ?? '',
          ]),
      );
      if (truncated) setNotice(`${MONTH_MAX_PAGES * MAX_PAGE_SIZE}건까지만 저장했어요. 구역을 골라 나눠 저장해 주세요.`);
    } catch (e) {
      setNotice(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="tab rc">
      <div className="tab-head">
        <h1>근무 기록</h1>
      </div>
      {/* 태블릿·폰에서는 툴팁이 보이지 않으므로 저장 화면에 한 줄로 둔다(step-plan "CSV 저장", PR #252 리뷰 1). */}
      <p className="muted small">저장한 CSV에는 작업자 이름이 들어 있습니다. 팀 밖으로 보내지 말고, 과제가 끝나면 지워 주세요.</p>
      <ErrorBox text={error ?? notice} />
      {data?.truncated && <p className="muted small">이 달 근무 기록이 많아 앞쪽만 보여요. 구역을 골라 보세요.</p>}

      <section className="rc-panel" aria-label="월간 근무 기록표">
        <div className="rc-head">
          <h2>월간 근무 기록표</h2>
          <div className="rc-month">
            <button className="al-nav" onClick={() => setMonth(addMonths(month, -1))} aria-label="이전 달">
              <Icon name="chevronLeft" />
            </button>
            <select className="select" value={year} onChange={(e) => setMonth(`${e.target.value}-${month.slice(5)}`)} aria-label="연도">
              {years.map((y) => (
                <option key={y} value={y}>
                  {y}년
                </option>
              ))}
            </select>
            <select
              className="select"
              value={mon}
              onChange={(e) => setMonth(`${year}-${e.target.value.padStart(2, '0')}`)}
              aria-label="월"
            >
              {Array.from({ length: 12 }, (_, i) => i + 1).map((m) => (
                <option key={m} value={m}>
                  {m}월
                </option>
              ))}
            </select>
            <button className="al-nav" onClick={() => setMonth(addMonths(month, 1))} aria-label="다음 달">
              <Icon name="chevronRight" />
            </button>
          </div>
          <div className="rc-tools">
            <label className="rc-zone">
              <span>구역</span>
              <ZoneSelect zones={zones} value={zoneId} onChange={setZoneId} />
            </label>
            <button
              className="button"
              disabled={busy}
              onClick={exportCsv}
              title="저장한 CSV에는 작업자 이름이 들어 있습니다. 팀 밖으로 보내지 말고, 과제가 끝나면 지워 주세요."
            >
              {mon}월 CSV 저장
            </button>
          </div>
        </div>

        <div className="rc-legend">
          <span>
            <i className="rc-mark worked">O</i>근무
          </span>
          <span>
            <i className="rc-mark">—</i>기록 없음 / 아직 오지 않은 날짜
          </span>
        </div>

        {!data ? (
          !error && <p className="muted rc-pad">불러오는 중…</p>
        ) : rows.length === 0 ? (
          <p className="muted rc-pad">이 달에 근무 기록이 없어요</p>
        ) : (
          <div className="rc-scroll">
            <table className="rc-table">
              <thead>
                <tr>
                  <th className="rc-name" scope="col">
                    작업자
                  </th>
                  {days.map((day) => {
                    const wd = weekdayOf(day);
                    return (
                      <th
                        key={day}
                        scope="col"
                        className={`${wd === 0 ? 'sun' : wd === 6 ? 'sat' : ''}${day === today ? ' today' : ''}`}
                      >
                        <b>{Number(day.slice(8))}</b>
                        <small>{WEEKDAYS[wd]}</small>
                      </th>
                    );
                  })}
                </tr>
              </thead>
              <tbody>
                {rows.map((row) => (
                  <tr key={row.userId}>
                    <th className="rc-name" scope="row">
                      <b>{row.name}</b>
                      <small>{row.zoneName ?? '-'}</small>
                    </th>
                    {days.map((day) => {
                      const wd = weekdayOf(day);
                      const weekend = wd === 0 || wd === 6 ? ' weekend' : '';
                      const shifts = row.byDay.get(day);
                      if (!shifts) {
                        return (
                          <td key={day} className={`rc-cell${weekend}`}>
                            <span aria-label="기록 없음">—</span>
                          </td>
                        );
                      }
                      const isSelected = selected?.userId === row.userId && selected.date === day;
                      return (
                        <td key={day} className={`rc-cell worked${weekend}`}>
                          <button
                            type="button"
                            className={isSelected ? 'selected' : ''}
                            aria-pressed={isSelected}
                            aria-label={`${row.name} ${Number(day.slice(5, 7))}월 ${Number(day.slice(8))}일 근무 ${shifts.length}번`}
                            onClick={() => setSelected(isSelected ? null : { userId: row.userId, date: day })}
                          >
                            O
                          </button>
                        </td>
                      );
                    })}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <p className="muted small rc-pad">
          근무한 날짜 칸을 누르면 아래에서 그날 근무를 볼 수 있습니다. 좁은 화면에서는 표를 좌우로 밀어 날짜를 확인할 수 있습니다.
        </p>
      </section>

      {selected && selectedRow && selectedShifts.length > 0 && (
        <section className="rc-panel rc-detail" aria-label="고른 날짜의 근무">
          <div className="rc-detail-head">
            <div>
              <h2>
                {Number(selected.date.slice(5, 7))}월 {Number(selected.date.slice(8))}일 · {selectedRow.name}
              </h2>
              <p className="muted">
                {selectedRow.employeeNo} · {selectedShifts[selectedShifts.length - 1].zoneName ?? '구역 없음'}
              </p>
            </div>
            <span className="rc-detail-mark">
              <i className="rc-mark worked">O</i>근무{selectedShifts.length > 1 ? ` ${selectedShifts.length}번` : ''}
            </span>
          </div>
          {selectedShifts.map((shift) => {
            const minutes = shiftMinutes(shift);
            return (
              <div key={shift.shiftId} className="rc-boxes">
                <div>
                  <small>근무 시작</small>
                  <b>{formatHourMinute(shift.startedAt)}</b>
                </div>
                <div>
                  <small>근무 종료</small>
                  <b>
                    {shift.endedAt ? (
                      endText(selected.date, shift.endedAt)
                    ) : (
                      <span className="muted">진행 중 또는 종료 미수신</span>
                    )}
                  </b>
                </div>
                <div>
                  <small>휴게</small>
                  <b>{Math.round(shift.breakSeconds / 60)}분</b>
                </div>
                <div>
                  <small>근무 시간(휴게 포함)</small>
                  <b>{minutes === null ? '-' : `${Math.floor(minutes / 60)}시간 ${minutes % 60}분`}</b>
                </div>
              </div>
            );
          })}
        </section>
      )}
    </div>
  );
}

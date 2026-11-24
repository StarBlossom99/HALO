// '근무 기록' 탭. 지난 근무(시작·종료·구역·휴게)를 기간·구역으로 찾아 보여 주고 CSV로 저장한다.
// 기간은 근무 시작 시각 기준 from 이상 to 미만이다(서버 규칙). 기본은 최근 7일이다.

import { useState } from 'react';
import { api, query } from '../api';
import { Empty, ErrorBox, ZoneSelect } from '../components';
import type { Shift, ShiftPage, Zone } from '../types';
import { MAX_PAGE_SIZE } from '../types';
import { addDays, downloadCsv, errorText, formatDateTime, formatFull, kstDayStartIso, todayKst, usePolling } from '../util';

/** 한 쪽 크기. */
const PAGE_SIZE = 50;
/** CSV에 담는 최대 줄 수. */
const CSV_MAX_ROWS = 5000;
/** 진행 중인 근무가 있을 수 있어 1분마다 다시 불러온다. */
const REFRESH_MS = 60_000;

/** 근무 시간(분, 휴게 포함). 종료가 없으면 null. */
function shiftMinutes(shift: Shift): number | null {
  if (!shift.endedAt) return null;
  return Math.round((new Date(shift.endedAt).getTime() - new Date(shift.startedAt).getTime()) / 60000);
}

export function RecordsTab({ zones, refreshKey }: { zones: Zone[]; refreshKey: number }) {
  // 기간(한국 날짜, 끝 날짜 포함)과 구역, 쪽 번호(0부터).
  const [from, setFrom] = useState(() => addDays(todayKst(), -6));
  const [to, setTo] = useState(() => todayKst());
  const [zoneId, setZoneId] = useState<number | null>(null);
  const [page, setPage] = useState(0);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  /** 서버로 보낼 기간·구역 값. 끝 날짜는 다음 날 0시 미만으로 보내 그날까지 포함한다. */
  const params = {
    zoneId,
    from: from ? kstDayStartIso(from) : undefined,
    to: to ? kstDayStartIso(addDays(to, 1)) : undefined,
  };

  const { data, error } = usePolling(
    () => api<ShiftPage>('GET', `/api/manager/shifts${query({ ...params, page, size: PAGE_SIZE })}`),
    REFRESH_MS,
    [from, to, zoneId, page],
    refreshKey,
  );

  /** 필터를 바꾸면 첫 쪽으로 돌아간다. */
  const change = (update: () => void) => {
    update();
    setPage(0);
  };

  /** 지금 기간·구역의 근무 기록을 모두 받아 CSV로 저장한다(폰 manager_csv.dart와 같은 열). */
  const exportCsv = async () => {
    setBusy(true);
    setNotice(null);
    try {
      const all: Shift[] = [];
      let pageNo = 0;
      let hasNext = true;
      while (hasNext && all.length < CSV_MAX_ROWS) {
        const result = await api<ShiftPage>('GET', `/api/manager/shifts${query({ ...params, page: pageNo, size: MAX_PAGE_SIZE })}`);
        all.push(...result.items);
        hasNext = result.hasNext;
        pageNo++;
      }
      downloadCsv(
        `근무기록_${from}_${to}.csv`,
        ['작업자', '사번', '구역', '근무 시작', '근무 종료', '휴게(분)', '근무 시간(분, 휴게 포함)'],
        all.map((s) => [
          s.workerName,
          s.employeeNo,
          s.zoneName ?? '',
          formatFull(s.startedAt),
          s.endedAt ? formatFull(s.endedAt) : '진행 중 또는 종료 미수신',
          Math.round(s.breakSeconds / 60),
          shiftMinutes(s) ?? '',
        ]),
      );
      if (hasNext) setNotice(`${CSV_MAX_ROWS}건까지만 저장했어요. 기간을 줄여 나눠 저장해 주세요.`);
    } catch (e) {
      setNotice(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="tab">
      <div className="tab-head">
        <h1>근무 기록</h1>
        <div className="tab-tools">
          <ZoneSelect zones={zones} value={zoneId} onChange={(value) => change(() => setZoneId(value))} />
          <input className="input" type="date" value={from} onChange={(e) => change(() => setFrom(e.target.value))} aria-label="시작 날짜" />
          <span className="muted">~</span>
          <input className="input" type="date" value={to} onChange={(e) => change(() => setTo(e.target.value))} aria-label="끝 날짜" />
          <button className="button" disabled={busy} onClick={exportCsv}>
            CSV 저장
          </button>
        </div>
      </div>
      <p className="muted small">저장한 CSV에는 작업자 이름이 들어 있습니다. 팀 밖으로 보내지 말고, 과제가 끝나면 지워 주세요.</p>
      <ErrorBox text={error ?? notice} />
      {!data ? (
        !error && <p className="muted">불러오는 중…</p>
      ) : data.items.length === 0 ? (
        <Empty text="이 기간에 근무 기록이 없어요" />
      ) : (
        <>
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>작업자</th>
                  <th>사번</th>
                  <th>구역</th>
                  <th>근무 시작</th>
                  <th>근무 종료</th>
                  <th>휴게</th>
                  <th>근무 시간</th>
                </tr>
              </thead>
              <tbody>
                {data.items.map((shift) => {
                  const minutes = shiftMinutes(shift);
                  return (
                    <tr key={shift.shiftId}>
                      <td>{shift.workerName}</td>
                      <td>{shift.employeeNo}</td>
                      <td>{shift.zoneName ?? '-'}</td>
                      <td>{formatDateTime(shift.startedAt)}</td>
                      <td>{shift.endedAt ? formatDateTime(shift.endedAt) : <span className="muted">진행 중 또는 종료 미수신</span>}</td>
                      <td>{Math.round(shift.breakSeconds / 60)}분</td>
                      <td>{minutes === null ? '-' : `${Math.floor(minutes / 60)}시간 ${minutes % 60}분`}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
          <div className="pager">
            <button className="button" disabled={page === 0} onClick={() => setPage(page - 1)}>
              이전
            </button>
            <span className="muted">{page + 1}쪽</span>
            <button className="button" disabled={!data.hasNext} onClick={() => setPage(page + 1)}>
              다음
            </button>
          </div>
        </>
      )}
    </div>
  );
}

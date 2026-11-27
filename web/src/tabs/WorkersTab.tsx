// '작업자' 탭. 구역 필터(현황과 같은 값)와 이름·사번 검색으로 작업자 목록을 보여 준다.
// 서버가 경고인 작업자를 먼저, 나머지는 사번순으로 준다. 행을 누르면 작업자 상세 창이 열린다.

import { useState } from 'react';
import { api, query } from '../api';
import { Empty, ErrorBox, ReasonChips, StatusBadge, ZoneSelect } from '../components';
import type { Worker, Zone } from '../types';
import { PHASE_LABELS } from '../types';
import { formatAgo, usePolling } from '../util';

/** 목록 새로고침 주기. */
const REFRESH_MS = 15_000;

export function WorkersTab({
  zones,
  zoneId,
  onZoneChange,
  onOpenWorker,
  refreshKey,
}: {
  zones: Zone[];
  zoneId: number | null;
  onZoneChange: (zoneId: number | null) => void;
  onOpenWorker: (userId: number) => void;
  refreshKey: number;
}) {
  // 검색어(이름·사번 일부). 서버에 보내지 않고 받은 목록에서 거른다.
  const [search, setSearch] = useState('');
  const { data, error } = usePolling(
    () => api<Worker[]>('GET', `/api/manager/workers${query({ zoneId })}`),
    REFRESH_MS,
    [zoneId],
    refreshKey,
  );

  const keyword = search.trim();
  const workers = (data ?? []).filter(
    (w) => keyword === '' || w.name.includes(keyword) || w.employeeNo.includes(keyword),
  );

  return (
    <div className="tab">
      <div className="tab-head">
        <h1>작업자</h1>
        <div className="tab-tools">
          <ZoneSelect zones={zones} value={zoneId} onChange={onZoneChange} />
          <input className="input" placeholder="이름·사번 검색" value={search} onChange={(e) => setSearch(e.target.value)} />
        </div>
      </div>
      {zoneId !== null && <p className="muted small">구역을 고르면 그 구역에서 지금 근무 중인 작업자만 보여요.</p>}
      <ErrorBox text={error} />
      {!data ? (
        !error && <p className="muted">불러오는 중…</p>
      ) : workers.length === 0 ? (
        <Empty text="작업자가 없어요" />
      ) : (
        <div className="table-wrap">
          <table className="table">
            <thead>
              <tr>
                <th>이름</th>
                <th>사번</th>
                <th>상태</th>
                <th>사유</th>
                <th>근무</th>
                <th>구역</th>
                <th>워치</th>
                <th>마지막 하트비트</th>
              </tr>
            </thead>
            <tbody>
              {workers.map((worker) => (
                <tr key={worker.userId} className="clickable" onClick={() => onOpenWorker(worker.userId)}>
                  <td>
                    <strong>{worker.name}</strong>
                  </td>
                  <td>{worker.employeeNo}</td>
                  <td>
                    <StatusBadge status={worker.status} reasons={worker.reasons} />
                  </td>
                  <td>
                    <ReasonChips reasons={worker.reasons} />
                  </td>
                  <td>{worker.phase ? PHASE_LABELS[worker.phase] : '-'}</td>
                  <td>{worker.zoneName ?? '-'}</td>
                  <td>
                    {/* 연결 여부와 배터리를 한 칸에 둔다. */}
                    {worker.watchConnected === null
                      ? '-'
                      : `${worker.watchConnected ? '연결' : '끊김'}${worker.watchBattery === null ? '' : ` · ${worker.watchBattery}%`}`}
                  </td>
                  <td>{formatAgo(worker.lastHeartbeatAt)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}

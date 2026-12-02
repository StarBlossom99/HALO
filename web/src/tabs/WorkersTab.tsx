// '작업자' 탭(HALO 시안, 2026-12-02). 위쪽은 이름·사번 검색, 왼쪽은 모든 작업자 목록(근무 밖 작업자 포함),
// 오른쪽은 고른 작업자의 요약(근무 단계·구역·워치·하트비트)과 최근 알림이다. '전체 상세 보기'는 전과 같은 작업자 상세 창을 연다.
// 구역 필터는 두지 않는다(2026-12-02 사용자 결정: 근무 중인 사람만이 아니라 전체 작업자를 보는 탭). 구역 필터는 현장 현황에 있다.
// 서버가 경고인 작업자를 먼저, 나머지는 사번순으로 준다. 처음에는 목록 맨 위 작업자를 고른다.

import { useState } from 'react';
import { api, query } from '../api';
import { Empty, ErrorBox, ReasonChips, StatusBadge } from '../components';
import { Icon } from '../icons';
import type { AlertPage, Worker } from '../types';
import { ALERT_STATUS_LABELS, isOnDuty, PHASE_LABELS, reasonLabel } from '../types';
import { formatAgo, formatDateTime, usePolling } from '../util';

/** 목록·요약 새로고침 주기. */
const REFRESH_MS = 15_000;
/** 요약에 보이는 최근 알림 수. */
const RECENT_ALERTS = 5;

export function WorkersTab({
  onOpenWorker,
  onOpenAlert,
  refreshKey,
}: {
  onOpenWorker: (userId: number) => void;
  onOpenAlert: (alertId: number) => void;
  refreshKey: number;
}) {
  // 검색어(이름·사번 일부). 서버에 보내지 않고 받은 목록에서 거른다.
  const [search, setSearch] = useState('');
  const [selectedId, setSelectedId] = useState<number | null>(null);
  const { data, error } = usePolling(
    () => api<Worker[]>('GET', '/api/manager/workers'),
    REFRESH_MS,
    [],
    refreshKey,
  );

  const keyword = search.trim();
  const workers = (data ?? []).filter(
    (w) => keyword === '' || w.name.includes(keyword) || w.employeeNo.includes(keyword),
  );
  // 고른 작업자가 목록에 없으면(검색으로 빠짐) 맨 위 작업자를 보인다.
  const selected = workers.find((w) => w.userId === selectedId) ?? workers[0];

  // 칸 합이 전체 인원과 같도록 한 사람을 한 칸에만 센다. 상태 보고가 아직 없는 작업자(근무 밖 작업자 등,
  // 배지 '보고 없음')는 따로 센다(PR #252 리뷰 3).
  const sos = workers.filter((w) => w.reasons.includes('SOS')).length;
  const warning = workers.filter((w) => w.status === 'WARNING' && !w.reasons.includes('SOS')).length;
  const normal = workers.filter((w) => w.status === 'NORMAL' && !w.reasons.includes('SOS')).length;
  const unreported = workers.length - sos - warning - normal;

  return (
    <div className="tab wk">
      <div className="tab-head">
        <h1>작업자</h1>
      </div>
      <div className="wk-tools">
        <label className="wk-search">
          <Icon name="search" />
          <input placeholder="이름·사번 검색" value={search} onChange={(e) => setSearch(e.target.value)} aria-label="이름·사번 검색" />
        </label>
      </div>
      <ErrorBox text={error} />

      <div className="wk-grid">
        <section className="wk-panel wk-list-panel" aria-label="작업자 목록">
          <div className="wk-list-head">
            <h2>
              전체 작업자 <span className="wk-count">{workers.length}명</span>
            </h2>
            <div className="wk-summary">
              <span className="wk-pill normal">정상 {normal}명</span>
              <span className="wk-pill warning">확인 필요 {warning}명</span>
              <span className="wk-pill urgent">SOS {sos}명</span>
              {unreported > 0 && <span className="wk-pill muted">보고 없음 {unreported}명</span>}
            </div>
          </div>
          {!data ? (
            !error && <p className="muted">불러오는 중…</p>
          ) : workers.length === 0 ? (
            <Empty text="작업자가 없어요" />
          ) : (
            <ul className="wk-list">
              {workers.map((worker) => {
                const active = worker.userId === selected?.userId;
                return (
                  <li key={worker.userId}>
                    <button
                      type="button"
                      className={`wk-row${active ? ' active' : ''}`}
                      aria-pressed={active}
                      onClick={() => setSelectedId(worker.userId)}
                    >
                      <span className="wk-row-text">
                        <b>{worker.name}</b>
                        <small>
                          {worker.employeeNo} · {worker.zoneName ?? '구역 없음'}
                        </small>
                      </span>
                      <StatusBadge status={worker.status} reasons={worker.reasons} />
                      <Icon name="chevronRight" />
                    </button>
                  </li>
                );
              })}
            </ul>
          )}
        </section>

        <section className="wk-panel wk-side" aria-label="고른 작업자">
          {selected ? (
            <WorkerSummary
              worker={selected}
              onOpenWorker={onOpenWorker}
              onOpenAlert={onOpenAlert}
              refreshKey={refreshKey}
            />
          ) : (
            <p className="muted">작업자를 고르면 여기에 보여요</p>
          )}
        </section>
      </div>
    </div>
  );
}

/** 오른쪽 요약. 작업자 값은 목록의 것을 쓰고, 최근 알림만 따로 받는다. */
function WorkerSummary({
  worker,
  onOpenWorker,
  onOpenAlert,
  refreshKey,
}: {
  worker: Worker;
  onOpenWorker: (userId: number) => void;
  onOpenAlert: (alertId: number) => void;
  refreshKey: number;
}) {
  const { data: alerts, error } = usePolling(
    () => api<AlertPage>('GET', `/api/manager/alerts${query({ userId: worker.userId, size: RECENT_ALERTS })}`),
    REFRESH_MS,
    [worker.userId],
    refreshKey,
  );

  return (
    <>
      <div className="wk-side-head">
        <div>
          <h2>
            {worker.name} ({worker.employeeNo})
          </h2>
          <StatusBadge status={worker.status} reasons={worker.reasons} />
        </div>
        <button className="button" onClick={() => onOpenWorker(worker.userId)}>
          전체 상세 보기
        </button>
      </div>
      <dl className="wk-kv">
        <div>
          <dt>근무 단계</dt>
          <dd>{worker.phase ? PHASE_LABELS[worker.phase] : '-'}</dd>
        </div>
        <div>
          <dt>구역</dt>
          <dd>{worker.zoneName ?? '-'}</dd>
        </div>
        {worker.reasons.length > 0 && (
          <div>
            <dt>열린 사유</dt>
            <dd>
              <ReasonChips reasons={worker.reasons} />
            </dd>
          </div>
        )}
        <div>
          <dt>워치 연결</dt>
          <dd>{worker.watchConnected === null ? '-' : worker.watchConnected ? '연결됨' : '끊김'}</dd>
        </div>
        <div>
          <dt>워치 배터리</dt>
          {/* 서버는 마지막 배터리 값을 남겨 두므로 근무 밖에는 보이지 않는다. */}
          <dd>
            {worker.watchBattery === null || !isOnDuty(worker.phase)
              ? '-'
              : `${worker.watchBattery}%${worker.watchCharging ? ' (충전 중)' : ''}`}
          </dd>
        </div>
        <div>
          <dt>마지막 하트비트</dt>
          <dd>{formatAgo(worker.lastHeartbeatAt)}</dd>
        </div>
      </dl>

      <h3 className="wk-alerts-title">최근 알림</h3>
      <ErrorBox text={error} />
      {!alerts ? (
        !error && <p className="muted">불러오는 중…</p>
      ) : alerts.items.length === 0 ? (
        <Empty text="알림이 없어요" />
      ) : (
        <ul className="wk-alerts">
          {alerts.items.map((alert) => (
            <li key={alert.alertId}>
              <button type="button" onClick={() => onOpenAlert(alert.alertId)}>
                <span className="muted">{formatDateTime(alert.receivedAt)}</span>
                <b>{reasonLabel(alert.reasonCode)}</b>
                <span className="wk-alert-status">{ALERT_STATUS_LABELS[alert.alertStatus]}</span>
              </button>
            </li>
          ))}
        </ul>
      )}
    </>
  );
}

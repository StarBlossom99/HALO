// '위험 알림' 탭. 최신순 알림 목록(커서 페이지)과 처리 단계·기간 필터, 알림 처리 기록 CSV 저장.
// - 첫 쪽은 15초마다 다시 불러오고, '더 보기'로 받은 뒤쪽은 필터를 바꿀 때까지 붙여 둔다.
// - 기간은 서버 수신 시각 기준 from 이상 to 미만이다(서버 규칙). 화면에서는 한국 날짜로 고른다.

import { useEffect, useState } from 'react';
import { api, query } from '../api';
import { Empty, ErrorBox } from '../components';
import type { Alert, AlertPage, AlertStatus } from '../types';
import { ALERT_STATUS_LABELS, MAX_PAGE_SIZE, reasonLabel, RESOLUTION_LABELS } from '../types';
import { addDays, downloadCsv, errorText, formatDateTime, formatFull, kstDayStartIso, todayKst, usePolling } from '../util';

/** 목록 새로고침 주기. */
const REFRESH_MS = 15_000;
/** 한 쪽 크기. */
const PAGE_SIZE = 50;
/** CSV에 담는 최대 줄 수. 너무 긴 기간을 고르면 여기서 멈추고 알려 준다. */
const CSV_MAX_ROWS = 5000;

/** 화면에서 고른 필터. 날짜는 한국 날짜 문자열이고 비우면 기간 제한이 없다. */
interface Filter {
  status: AlertStatus | '';
  from: string;
  to: string;
}

/** 필터를 서버 쿼리 값으로. to 날짜는 그날까지 포함하도록 다음 날 0시 미만으로 보낸다. */
function filterParams(filter: Filter) {
  return {
    status: filter.status,
    from: filter.from ? kstDayStartIso(filter.from) : undefined,
    to: filter.to ? kstDayStartIso(addDays(filter.to, 1)) : undefined,
  };
}

export function AlertsTab({ onOpenAlert, refreshKey }: { onOpenAlert: (alertId: number) => void; refreshKey: number }) {
  const [filter, setFilter] = useState<Filter>({ status: '', from: '', to: '' });
  // '더 보기'로 받은 뒤쪽 알림과 다음 커서.
  const [more, setMore] = useState<Alert[]>([]);
  const [moreCursor, setMoreCursor] = useState<number | null | undefined>(undefined);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  const { data, error } = usePolling(
    () => api<AlertPage>('GET', `/api/manager/alerts${query({ ...filterParams(filter), size: PAGE_SIZE })}`),
    REFRESH_MS,
    [filter.status, filter.from, filter.to, refreshKey],
  );

  // 필터가 바뀌면 붙여 둔 뒤쪽을 버린다.
  useEffect(() => {
    setMore([]);
    setMoreCursor(undefined);
  }, [filter.status, filter.from, filter.to]);

  // 첫 쪽 + 뒤쪽. 새 알림이 와서 첫 쪽이 밀려도 같은 알림이 두 번 보이지 않게 번호로 거른다.
  const firstIds = new Set((data?.items ?? []).map((a) => a.alertId));
  const items = [...(data?.items ?? []), ...more.filter((a) => !firstIds.has(a.alertId))];
  // 다음에 받을 커서: 뒤쪽을 받았으면 그 커서, 아니면 첫 쪽 커서.
  const nextCursor = moreCursor === undefined ? data?.nextCursor ?? null : moreCursor;

  /** 다음 쪽을 받아 붙인다. */
  const loadMore = async () => {
    if (nextCursor === null) return;
    setBusy(true);
    try {
      const page = await api<AlertPage>(
        'GET',
        `/api/manager/alerts${query({ ...filterParams(filter), size: PAGE_SIZE, cursor: nextCursor })}`,
      );
      setMore((prev) => [...prev, ...page.items]);
      setMoreCursor(page.nextCursor);
    } catch (e) {
      setNotice(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  /** 지금 필터의 알림을 모두 받아 CSV로 저장한다(폰 manager_csv.dart와 같은 열). */
  const exportCsv = async () => {
    setBusy(true);
    setNotice(null);
    try {
      const all: Alert[] = [];
      let cursor: number | null = null;
      do {
        const page: AlertPage = await api<AlertPage>(
          'GET',
          `/api/manager/alerts${query({ ...filterParams(filter), size: MAX_PAGE_SIZE, cursor })}`,
        );
        all.push(...page.items);
        cursor = page.nextCursor;
      } while (cursor !== null && all.length < CSV_MAX_ROWS);
      downloadCsv(
        `알림처리기록_${todayKst()}.csv`,
        ['알림 번호', '작업자', '사유', '구분', '발생(작업자 폰)', '수신(서버)', '처리 단계', '확인 시각', '확인자', '완료 시각', '완료자', '처리 결과', '처리 메모', '작업자 취소 시각', '위도', '경도'],
        all.map((a) => [
          a.alertId,
          a.workerName,
          reasonLabel(a.reasonCode),
          a.urgent ? '긴급' : '일반',
          formatFull(a.occurredAt),
          formatFull(a.receivedAt),
          ALERT_STATUS_LABELS[a.alertStatus],
          formatFull(a.acknowledgedAt),
          a.acknowledgedByName,
          formatFull(a.resolvedAt),
          a.resolvedByName,
          a.resolutionResult ? RESOLUTION_LABELS[a.resolutionResult] : '',
          a.resolutionNote,
          formatFull(a.cancelledAt),
          a.latitude,
          a.longitude,
        ]),
      );
      if (cursor !== null) setNotice(`${CSV_MAX_ROWS}건까지만 저장했어요. 기간을 줄여 나눠 저장해 주세요.`);
    } catch (e) {
      setNotice(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="tab">
      <div className="tab-head">
        <h1>위험 알림</h1>
        <div className="tab-tools">
          <select
            className="select"
            value={filter.status}
            onChange={(e) => setFilter({ ...filter, status: e.target.value as AlertStatus | '' })}
            aria-label="처리 단계"
          >
            <option value="">모든 단계</option>
            {(Object.keys(ALERT_STATUS_LABELS) as AlertStatus[]).map((status) => (
              <option key={status} value={status}>
                {ALERT_STATUS_LABELS[status]}
              </option>
            ))}
          </select>
          <input className="input" type="date" value={filter.from} onChange={(e) => setFilter({ ...filter, from: e.target.value })} aria-label="시작 날짜" />
          <span className="muted">~</span>
          <input className="input" type="date" value={filter.to} onChange={(e) => setFilter({ ...filter, to: e.target.value })} aria-label="끝 날짜" />
          <button className="button" disabled={busy} onClick={exportCsv}>
            CSV 저장
          </button>
        </div>
      </div>
      <p className="muted small">저장한 CSV에는 작업자 이름이 들어 있습니다. 팀 밖으로 보내지 말고, 과제가 끝나면 지워 주세요.</p>
      <ErrorBox text={error ?? notice} />
      {!data ? (
        !error && <p className="muted">불러오는 중…</p>
      ) : items.length === 0 ? (
        <Empty text="알림이 없어요" />
      ) : (
        <>
          <div className="table-wrap">
            <table className="table">
              <thead>
                <tr>
                  <th>수신</th>
                  <th>작업자</th>
                  <th>사유</th>
                  <th>구분</th>
                  <th>처리 단계</th>
                  <th>처리자</th>
                </tr>
              </thead>
              <tbody>
                {items.map((alert) => (
                  <tr
                    key={alert.alertId}
                    className={`clickable ${alert.urgent && alert.alertStatus === 'OPEN' ? 'row-urgent' : ''}`}
                    onClick={() => onOpenAlert(alert.alertId)}
                  >
                    <td>{formatDateTime(alert.receivedAt)}</td>
                    <td>{alert.workerName}</td>
                    <td>{reasonLabel(alert.reasonCode)}</td>
                    <td>{alert.urgent ? <span className="badge badge-urgent">긴급</span> : '일반'}</td>
                    <td>
                      <span className={`badge status-${alert.alertStatus.toLowerCase()}`}>{ALERT_STATUS_LABELS[alert.alertStatus]}</span>
                    </td>
                    <td>{alert.resolvedByName ?? alert.acknowledgedByName ?? '-'}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          {nextCursor !== null && (
            <button className="button more-button" disabled={busy} onClick={loadMore}>
              더 보기
            </button>
          )}
        </>
      )}
    </div>
  );
}

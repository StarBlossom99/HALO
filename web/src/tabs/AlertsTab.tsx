// '위험 알림' 탭. 최신순 알림 목록(커서 페이지)과 처리 단계·기간 필터, 알림 처리 기록 CSV 저장.
// - 15초마다, 그리고 알림을 처리할 때마다 '더 보기'로 펼친 쪽까지 모두 다시 불러온다. 뒤쪽만 옛 상태로 남으면
//   이미 처리된 알림이 '확인 필요'로 보여 다른 관리자가 다시 처리하려다 409를 받기 때문이다(PR #142 리뷰).
//   필터를 바꾸면 첫 쪽으로 돌아간다.
// - 기간은 서버 수신 시각 기준 from 이상 to 미만이다(서버 규칙). 화면에서는 한국 날짜로 고른다.

import { useState } from 'react';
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

/** 펼친 쪽까지 이어 받은 알림 목록. [pages]는 실제로 받은 쪽 수다. */
interface LoadedAlerts {
  items: Alert[];
  nextCursor: number | null;
  pages: number;
}

export function AlertsTab({
  preset,
  onOpenAlert,
  refreshKey,
}: {
  /** 처음 필터(현황의 '오늘 대응 완료 보기' 등). App이 key를 바꿔 새로 연다. */
  preset?: { status: AlertStatus | ''; from: string } | null;
  onOpenAlert: (alertId: number) => void;
  refreshKey: number;
}) {
  const [filter, setFilterState] = useState<Filter>(() => ({ status: preset?.status ?? '', from: preset?.from ?? '', to: '' }));
  // 펼쳐 보는 쪽 수('더 보기'를 누를 때마다 1씩 는다).
  const [pages, setPages] = useState(1);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  /** 필터를 바꾸면 첫 쪽으로 돌아간다. */
  const setFilter = (next: Filter) => {
    setFilterState(next);
    setPages(1);
  };

  // 첫 쪽부터 [pages]쪽까지 커서를 따라 받는다. 받는 사이 새 알림이 와서 쪽 경계가 밀려도 같은 알림이 두 번 보이지
  // 않게 번호로 거른다. pages는 refreshKey 쪽에 넣어, 펼칠 때 이미 보이는 목록을 비우지 않는다.
  const { data, error } = usePolling(
    async (): Promise<LoadedAlerts> => {
      const items: Alert[] = [];
      const ids = new Set<number>();
      let cursor: number | null = null;
      let loaded = 0;
      do {
        const page: AlertPage = await api<AlertPage>(
          'GET',
          `/api/manager/alerts${query({ ...filterParams(filter), size: PAGE_SIZE, cursor })}`,
        );
        for (const alert of page.items) {
          if (!ids.has(alert.alertId)) {
            ids.add(alert.alertId);
            items.push(alert);
          }
        }
        cursor = page.nextCursor;
        loaded++;
      } while (cursor !== null && loaded < pages);
      return { items, nextCursor: cursor, pages: loaded };
    },
    REFRESH_MS,
    [filter.status, filter.from, filter.to],
    `${refreshKey}:${pages}`,
  );

  const items = data?.items ?? [];
  const nextCursor = data?.nextCursor ?? null;
  // '더 보기'를 눌렀는데 아직 그 쪽을 받기 전이면 버튼을 잠근다.
  const loadingMore = data !== null && data.pages < pages && data.nextCursor !== null;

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
            <button className="button more-button" disabled={busy || loadingMore} onClick={() => setPages(pages + 1)}>
              더 보기
            </button>
          )}
        </>
      )}
    </div>
  );
}

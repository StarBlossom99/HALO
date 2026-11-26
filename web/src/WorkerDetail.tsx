// 작업자 상세 창. 현재 상태·근무·워치 정보와 그 작업자의 최근 알림을 보여 준다.
// 생체 신호 값은 서버에 없으므로 보여 주지 않는다(CLAUDE.md "생체 신호는 서버에 저장하지 않는다").

import { api, query } from './api';
import { Empty, ErrorBox, Field, Modal, ReasonChips, StatusBadge } from './components';
import type { AlertPage, Worker } from './types';
import { ALERT_STATUS_LABELS, isOnDuty, PHASE_LABELS, reasonLabel } from './types';
import { formatAgo, formatDateTime, usePolling } from './util';

/** 상세 창 새로고침 주기. 목록과 같게 15초다. */
const REFRESH_MS = 15_000;

export function WorkerDetail({
  userId,
  onClose,
  onOpenAlert,
}: {
  userId: number;
  onClose: () => void;
  onOpenAlert: (alertId: number) => void;
}) {
  // 작업자 현재 모습과 최근 알림 10건을 같이 불러온다.
  const { data, error } = usePolling(
    async () => {
      const [worker, alerts] = await Promise.all([
        api<Worker>('GET', `/api/manager/workers/${userId}`),
        api<AlertPage>('GET', `/api/manager/alerts${query({ userId, size: 10 })}`),
      ]);
      return { worker, alerts: alerts.items };
    },
    REFRESH_MS,
    [userId],
  );

  const worker = data?.worker;
  return (
    <Modal title={worker ? `${worker.name} (${worker.employeeNo})` : '작업자'} onClose={onClose}>
      <ErrorBox text={error} />
      {!worker ? (
        !error && <p className="muted">불러오는 중…</p>
      ) : (
        <>
          <div className="detail-grid">
            <Field label="상태">
              <StatusBadge status={worker.status} reasons={worker.reasons} />
            </Field>
            <Field label="열린 사유">
              <ReasonChips reasons={worker.reasons} />
            </Field>
            <Field label="근무 단계">{worker.phase ? PHASE_LABELS[worker.phase] : '-'}</Field>
            <Field label="구역">{worker.zoneName ?? '-'}</Field>
            <Field label="근무 시작">{formatDateTime(worker.shiftStartedAt)}</Field>
            <Field label="출생연도">{worker.birthYear ?? '-'}</Field>
            <Field label="워치 연결">
              {worker.watchConnected === null ? '-' : worker.watchConnected ? '연결됨' : '끊김'}
            </Field>
            <Field label="워치 배터리">
              {/* 서버는 마지막 배터리 값을 남겨 두므로 근무 밖에는 보이지 않는다. */}
              {worker.watchBattery === null || !isOnDuty(worker.phase) ? '-' : `${worker.watchBattery}%${worker.watchCharging ? ' (충전 중)' : ''}`}
            </Field>
            <Field label="워치 마지막 수신">{formatAgo(worker.watchLastReceivedAt)}</Field>
            <Field label="폰 마지막 하트비트">{formatAgo(worker.lastHeartbeatAt)}</Field>
            <Field label="상태 바뀐 시각">{formatDateTime(worker.statusChangedAt)}</Field>
          </div>

          <h3>최근 알림</h3>
          {data.alerts.length === 0 ? (
            <Empty text="알림이 없어요" />
          ) : (
            <table className="table">
              <thead>
                <tr>
                  <th>수신</th>
                  <th>사유</th>
                  <th>처리 단계</th>
                </tr>
              </thead>
              <tbody>
                {data.alerts.map((alert) => (
                  <tr key={alert.alertId} className="clickable" onClick={() => onOpenAlert(alert.alertId)}>
                    <td>{formatDateTime(alert.receivedAt)}</td>
                    <td>{reasonLabel(alert.reasonCode)}</td>
                    <td>{ALERT_STATUS_LABELS[alert.alertStatus]}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          )}
        </>
      )}
    </Modal>
  );
}

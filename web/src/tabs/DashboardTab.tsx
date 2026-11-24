// '현장 현황' 탭. 폰 dashboard_tab.dart(시안 v8 mDash)와 같은 내용을 넓은 화면에 맞춰 보여 준다.
// - 구역을 고르면 그 구역에서 근무 중인 작업자만 센다. 알림은 구역과 상관없이 모두 보인다(서버 규칙과 같음).
// - 웹에는 푸시가 없으므로 15초마다 다시 불러온다(폰은 FCM을 받으면 바로, 그 밖에는 60초마다).

import { api, query } from '../api';
import { Empty, ErrorBox, ReasonChips, ZoneSelect } from '../components';
import type { Alert, AlertPage, Dashboard, Worker, WorkPhase, Zone } from '../types';
import { ALERT_STATUS_LABELS, PHASE_LABELS, reasonLabel } from '../types';
import { formatDateTime, formatTime, usePolling } from '../util';

/** 현황 새로고침 주기. */
const REFRESH_MS = 15_000;

/** 근무 현황 칸 순서(폰 시안과 같음). */
const PHASE_ORDER: WorkPhase[] = ['BEFORE_WORK', 'WORKING', 'BREAK', 'OFF_WORK'];

export function DashboardTab({
  zones,
  zoneId,
  onZoneChange,
  onOpenAlert,
  onOpenWorker,
  onGoAlerts,
  refreshKey,
}: {
  zones: Zone[];
  zoneId: number | null;
  onZoneChange: (zoneId: number | null) => void;
  onOpenAlert: (alertId: number) => void;
  onOpenWorker: (userId: number) => void;
  onGoAlerts: () => void;
  refreshKey: number;
}) {
  // 현황 숫자, 작업자 목록(경고 먼저 옴), 처리 안 끝난 알림(확인 필요·대응 중)을 함께 불러온다.
  const { data, error } = usePolling(
    async () => {
      const [summary, workers, open, acknowledged] = await Promise.all([
        api<Dashboard>('GET', `/api/manager/dashboard${query({ zoneId })}`),
        api<Worker[]>('GET', `/api/manager/workers${query({ zoneId })}`),
        api<AlertPage>('GET', `/api/manager/alerts${query({ status: 'OPEN', size: 20 })}`),
        api<AlertPage>('GET', `/api/manager/alerts${query({ status: 'ACKNOWLEDGED', size: 20 })}`),
      ]);
      // SOS를 먼저, 그다음 최신순으로 한 목록에 합친다.
      const pending: Alert[] = [...open.items, ...acknowledged.items].sort(
        (a, b) => Number(b.urgent) - Number(a.urgent) || b.receivedAt.localeCompare(a.receivedAt),
      );
      return { summary, warningWorkers: workers.filter((w) => w.status === 'WARNING'), pending };
    },
    REFRESH_MS,
    [zoneId],
    refreshKey,
  );

  const summary = data?.summary;
  const hasSos = data?.pending.some((a) => a.urgent && a.alertStatus === 'OPEN') ?? false;

  return (
    <div className="tab">
      <div className="tab-head">
        <h1>현장 현황</h1>
        <div className="tab-tools">
          <ZoneSelect zones={zones} value={zoneId} onChange={onZoneChange} />
          {summary && <span className="muted small">서버 기준 {formatTime(summary.serverTime)}</span>}
        </div>
      </div>
      <ErrorBox text={error} />
      {!summary ? (
        !error && <p className="muted">불러오는 중…</p>
      ) : (
        <>
          {/* 확인이 필요한 작업자 큰 카드. SOS가 열려 있으면 긴급 색이다. */}
          <section className={`card hero ${hasSos ? 'hero-urgent' : summary.warning > 0 ? 'hero-warning' : 'hero-ok'}`}>
            <div className="hero-title">
              {hasSos ? 'SOS 요청이 있어요' : summary.warning > 0 ? '확인이 필요한 작업자' : '지금 보는 구역은 모두 괜찮아요'}
            </div>
            {data.warningWorkers.length > 0 && (
              <div className="hero-list">
                {data.warningWorkers.map((worker) => (
                  <button key={worker.userId} className="hero-item" onClick={() => onOpenWorker(worker.userId)}>
                    <strong>{worker.name}</strong>
                    <ReasonChips reasons={worker.reasons} />
                  </button>
                ))}
              </div>
            )}
          </section>

          <div className="stat-grid">
            <Stat label="경고" value={summary.warning} tone={summary.warning > 0 ? 'warning' : undefined} />
            <Stat label="확인 필요 알림" value={summary.openAlerts} tone={summary.openAlerts > 0 ? 'warning' : undefined} />
            <Stat label="대응 중 알림" value={summary.acknowledgedAlerts} />
            <Stat label="기기 확인 필요" value={summary.deviceIssue} hint={`끊김 ${summary.watchDisconnected} · 미착용 ${summary.offWrist} · 배터리 ${summary.lowBattery}`} />
          </div>

          <section className="card">
            <div className="row-between">
              <h2>근무 현황</h2>
              <span className="muted">
                출근 {summary.onDuty}명 / 전체 {summary.totalWorkers}명
              </span>
            </div>
            <div className="phase-grid">
              {PHASE_ORDER.map((phase) => (
                <div key={phase} className="phase-cell">
                  <div className="phase-value">{summary.phaseCounts[phase] ?? 0}</div>
                  <div className="muted small">{PHASE_LABELS[phase]}</div>
                </div>
              ))}
            </div>
            <p className="muted small">
              {zoneId === null
                ? '모든 구역 기준이에요.'
                : `${zones.find((z) => z.zoneId === zoneId)?.zoneName ?? `구역 ${zoneId}`} 기준이에요(그 구역에서 근무 중인 작업자).`}{' '}
              알림 목록은 구역과 상관없이 모두 보여요.
            </p>
          </section>

          <section className="card">
            <div className="row-between">
              <h2>우선 확인할 알림</h2>
              <button className="link-button" onClick={onGoAlerts}>
                전체 보기
              </button>
            </div>
            {data.pending.length === 0 ? (
              <Empty text="확인할 알림이 없어요" />
            ) : (
              <table className="table">
                <thead>
                  <tr>
                    <th>수신</th>
                    <th>작업자</th>
                    <th>사유</th>
                    <th>처리 단계</th>
                  </tr>
                </thead>
                <tbody>
                  {data.pending.map((alert) => (
                    <tr
                      key={alert.alertId}
                      className={`clickable ${alert.urgent ? 'row-urgent' : ''}`}
                      onClick={() => onOpenAlert(alert.alertId)}
                    >
                      <td>{formatDateTime(alert.receivedAt)}</td>
                      <td>{alert.workerName}</td>
                      <td>{reasonLabel(alert.reasonCode)}</td>
                      <td>
                        <span className={`badge status-${alert.alertStatus.toLowerCase()}`}>
                          {ALERT_STATUS_LABELS[alert.alertStatus]}
                        </span>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            )}
          </section>
        </>
      )}
    </div>
  );
}

/** 숫자 칸 하나. */
function Stat({ label, value, tone, hint }: { label: string; value: number; tone?: 'warning'; hint?: string }) {
  return (
    <div className={`card stat ${tone === 'warning' ? 'stat-warning' : ''}`}>
      <div className="stat-value">{value}</div>
      <div className="stat-label">{label}</div>
      {hint && <div className="muted small">{hint}</div>}
    </div>
  );
}

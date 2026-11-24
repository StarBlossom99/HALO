// 알림 상세와 처리 창. 폰 alert_detail_screen.dart와 같은 규칙을 따른다.
// - '확인'(OPEN → ACKNOWLEDGED)과 '대응 완료'(처리 결과 + 메모 필수, 255자까지)를 할 수 있다.
// - 작업자가 취소한 SOS나 이미 끝난 알림은 처리할 수 없다(서버 409). 다른 관리자가 먼저 처리했을 수 있으므로
//   409면 문구를 보여 주고 새 상태를 다시 불러온다.
// - 웹은 POST /alerts/{id}/delivered를 부르지 않는다. 그 값은 관리자 폰이 푸시를 받은 시각(3초 지연 측정)이다.

import { useEffect, useState } from 'react';
import { api, ApiError } from './api';
import { ErrorBox, Field, Modal } from './components';
import type { Alert, ResolutionResult } from './types';
import { ALERT_STATUS_LABELS, isClosed, reasonLabel, RESOLUTION_LABELS } from './types';
import { errorText, formatDateTime } from './util';

/** 대응 완료 메모 최대 길이(서버 AlertUpdateRequest @Size(max = 255)). */
const NOTE_MAX = 255;

/** 알림 상세 창. 처리하면 [onChanged]로 목록 쪽에 다시 불러오라고 알린다. */
export function AlertDetail({
  alertId,
  onClose,
  onChanged,
}: {
  alertId: number;
  onClose: () => void;
  onChanged: () => void;
}) {
  const [alert, setAlert] = useState<Alert | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  // 대응 완료 입력값.
  const [result, setResult] = useState<ResolutionResult | ''>('');
  const [note, setNote] = useState('');

  /** 알림 한 건을 다시 불러온다. */
  const load = () =>
    api<Alert>('GET', `/api/manager/alerts/${alertId}`)
      .then((value) => {
        setAlert(value);
        setError(null);
      })
      .catch((e) => setError(errorText(e)));

  useEffect(() => {
    load();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [alertId]);

  /** 상태를 바꾼다. 409(이미 처리됨·작업자 취소)면 새 상태를 다시 보여 준다. */
  const update = async (body: { alertStatus: 'ACKNOWLEDGED' | 'RESOLVED'; resolutionResult?: string; resolutionNote?: string }) => {
    setBusy(true);
    setError(null);
    try {
      setAlert(await api<Alert>('PATCH', `/api/manager/alerts/${alertId}`, body));
      onChanged();
    } catch (e) {
      setError(errorText(e));
      if (e instanceof ApiError && e.status === 409) {
        await load();
        onChanged();
      }
    } finally {
      setBusy(false);
    }
  };

  // 대응 완료 버튼을 누를 수 있는지: 처리 결과를 고르고 메모를 적어야 한다(서버도 400으로 막음).
  const canResolve = result !== '' && note.trim().length > 0 && note.length <= NOTE_MAX;

  return (
    <Modal title={alert ? `${alert.workerName} · ${reasonLabel(alert.reasonCode)}` : '알림'} onClose={onClose}>
      <ErrorBox text={error} />
      {!alert ? (
        !error && <p className="muted">불러오는 중…</p>
      ) : (
        <>
          <div className="detail-grid">
            <Field label="구분">
              {alert.urgent ? <span className="badge badge-urgent">긴급</span> : <span className="badge">일반</span>}
            </Field>
            <Field label="처리 단계">
              <span className={`badge status-${alert.alertStatus.toLowerCase()}`}>{ALERT_STATUS_LABELS[alert.alertStatus]}</span>
            </Field>
            <Field label="내용">{alert.message ?? '-'}</Field>
            <Field label="발생(작업자 폰)">{formatDateTime(alert.occurredAt)}</Field>
            <Field label="수신(서버)">{formatDateTime(alert.receivedAt)}</Field>
            <Field label="확인">
              {alert.acknowledgedAt ? `${formatDateTime(alert.acknowledgedAt)} · ${alert.acknowledgedByName ?? '-'}` : '-'}
            </Field>
            <Field label="대응 완료">
              {alert.resolvedAt ? `${formatDateTime(alert.resolvedAt)} · ${alert.resolvedByName ?? '-'}` : '-'}
            </Field>
            {alert.resolutionResult && <Field label="처리 결과">{RESOLUTION_LABELS[alert.resolutionResult]}</Field>}
            {alert.resolutionNote && <Field label="처리 메모">{alert.resolutionNote}</Field>}
            {alert.cancelledAt && <Field label="작업자 취소">{formatDateTime(alert.cancelledAt)}</Field>}
            {alert.latitude !== null && alert.longitude !== null && (
              <Field label="위치">
                {/* SOS를 누른 때의 위도·경도. 외부 지도는 새 탭으로 연다. */}
                <a
                  href={`https://www.google.com/maps?q=${alert.latitude},${alert.longitude}`}
                  target="_blank"
                  rel="noreferrer"
                >
                  {alert.latitude}, {alert.longitude} (지도 보기)
                </a>
              </Field>
            )}
          </div>

          {isClosed(alert.alertStatus) ? (
            <p className="muted">
              {alert.alertStatus === 'CANCELLED' ? '작업자가 취소한 SOS라 처리할 수 없어요.' : '대응이 끝난 알림이에요.'}
            </p>
          ) : (
            <div className="action-box">
              {alert.alertStatus === 'OPEN' && (
                <button className="button" disabled={busy} onClick={() => update({ alertStatus: 'ACKNOWLEDGED' })}>
                  확인했어요 (대응 중으로)
                </button>
              )}
              <h3>대응 완료</h3>
              <div className="radio-row">
                {(Object.keys(RESOLUTION_LABELS) as ResolutionResult[]).map((key) => (
                  <label key={key} className="radio">
                    <input type="radio" name="result" checked={result === key} onChange={() => setResult(key)} />
                    {RESOLUTION_LABELS[key]}
                  </label>
                ))}
              </div>
              <textarea
                className="textarea"
                placeholder="어떻게 대응했는지 적어 주세요 (필수)"
                maxLength={NOTE_MAX}
                value={note}
                onChange={(e) => setNote(e.target.value)}
              />
              <div className="row-between">
                <span className="muted small">
                  {note.length}/{NOTE_MAX}
                </span>
                <button
                  className="button button-primary"
                  disabled={busy || !canResolve}
                  onClick={() => update({ alertStatus: 'RESOLVED', resolutionResult: result, resolutionNote: note.trim() })}
                >
                  대응 완료
                </button>
              </div>
            </div>
          )}
        </>
      )}
    </Modal>
  );
}

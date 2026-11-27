// 여러 탭이 같이 쓰는 화면 부품: 모달, 상태·사유 표시, 구역 선택, 빈 화면·오류 표시.

import { useEffect, useRef, type ReactNode } from 'react';
import type { Zone } from './types';
import { isDeviceCheck, reasonLabel } from './types';

// 열려 있는 모달을 연 순서대로 둔다. Esc는 맨 위(마지막에 연) 모달 하나만 닫는다(작업자 상세 위에 알림 상세가 열린 경우 등).
const openModals: symbol[] = [];

/** 모달이 하나라도 열려 있는지. 모달 밖에서 Esc를 쓰는 곳(현장 현황 지도)이 모달의 Esc를 가로채지 않게 한다. */
export function hasOpenModal(): boolean {
  return openModals.length > 0;
}

/** 화면 가운데 뜨는 창. Esc나 바깥을 누르면 닫는다. 창이 겹치면 Esc는 맨 위 창만 닫는다. */
export function Modal({ title, onClose, children }: { title: string; onClose: () => void; children: ReactNode }) {
  // onClose는 렌더마다 새로 만들어질 수 있다. effect를 다시 돌리면 쌓인 순서가 바뀌므로 ref로 최신 값만 읽는다.
  const onCloseRef = useRef(onClose);
  onCloseRef.current = onClose;

  // Esc로 닫기. 열릴 때 쌓고 닫힐 때 뺀다.
  useEffect(() => {
    const id = Symbol('modal');
    openModals.push(id);
    const onKey = (event: KeyboardEvent) => {
      if (event.key !== 'Escape' || openModals[openModals.length - 1] !== id) return;
      event.stopImmediatePropagation();
      onCloseRef.current();
    };
    window.addEventListener('keydown', onKey);
    return () => {
      window.removeEventListener('keydown', onKey);
      openModals.splice(openModals.indexOf(id), 1);
    };
  }, []);

  return (
    <div className="modal-backdrop" onMouseDown={onClose}>
      {/* 창 안을 누른 것은 바깥 클릭으로 보지 않는다. */}
      <div className="modal" role="dialog" aria-modal="true" aria-label={title} onMouseDown={(e) => e.stopPropagation()}>
        <div className="modal-head">
          <h2>{title}</h2>
          <button className="icon-button" onClick={onClose} aria-label="닫기">
            ✕
          </button>
        </div>
        <div className="modal-body">{children}</div>
      </div>
    </div>
  );
}

/**
 * 작업자 상태 표시(정상·경고·기기 확인). 상태 보고가 아직 없으면 '보고 없음'. 경고인데 기기 사유뿐이면 '기기 확인'으로
 * 보인다(C-9, 2026-11-26, 같은 경고 색).
 */
export function StatusBadge({ status, reasons }: { status: 'NORMAL' | 'WARNING' | null; reasons: string[] }) {
  if (status === 'WARNING') return <span className="badge badge-warning">{isDeviceCheck(reasons) ? '기기 확인' : '경고'}</span>;
  if (status === 'NORMAL') return <span className="badge badge-normal">정상</span>;
  return <span className="badge badge-muted">보고 없음</span>;
}

/** 열린 사유 목록. SOS는 긴급 색으로 보인다. */
export function ReasonChips({ reasons }: { reasons: string[] }) {
  if (reasons.length === 0) return <span className="muted">-</span>;
  return (
    <span className="chips">
      {reasons.map((code) => (
        <span key={code} className={code === 'SOS' ? 'chip chip-urgent' : 'chip'}>
          {reasonLabel(code)}
        </span>
      ))}
    </span>
  );
}

/**
 * 구역 고르기. null은 '모든 구역'이다. 꺼진 구역도 고를 수 있게 '(사용 안 함)'을 붙여 보여 준다
 * (그 구역에서 아직 근무 중인 사람이 있을 수 있음).
 */
export function ZoneSelect({
  zones,
  value,
  onChange,
  allLabel = '모든 구역',
}: {
  zones: Zone[];
  value: number | null;
  onChange: (zoneId: number | null) => void;
  allLabel?: string;
}) {
  return (
    <select
      className="select"
      value={value ?? ''}
      onChange={(e) => onChange(e.target.value === '' ? null : Number(e.target.value))}
      aria-label="구역"
    >
      <option value="">{allLabel}</option>
      {zones.map((zone) => (
        <option key={zone.zoneId} value={zone.zoneId}>
          {zone.zoneName}
          {zone.active ? '' : ' (사용 안 함)'}
        </option>
      ))}
    </select>
  );
}

/** 빈 목록 안내. */
export function Empty({ text }: { text: string }) {
  return <div className="empty">{text}</div>;
}

/** 오류 안내. 새로고침이 다음 주기에 다시 시도하므로 값은 옛것을 그대로 보여 줄 수 있다. */
export function ErrorBox({ text }: { text: string | null }) {
  if (!text) return null;
  return <div className="error-box">{text}</div>;
}

/** 이름·값 한 줄(상세 창용). */
export function Field({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="field">
      <div className="field-label">{label}</div>
      <div className="field-value">{children}</div>
    </div>
  );
}

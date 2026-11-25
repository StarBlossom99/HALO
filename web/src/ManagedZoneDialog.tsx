// 담당 구역 고르기 창(사이드바 아래쪽 관리자 이름에서 연다). 옛 '설정' 탭의 담당 구역 칸을 옮겼다(2026-11-25).
// - 담당 구역은 현황·작업자 화면이 처음 보여 줄 구역이다(PATCH /api/manager/me/zone). 폰과 같은 값이라 폰에도 반영된다.
// - 알림은 담당 구역과 상관없이 모든 관리자가 받는다(CLAUDE.md "DB는 단순하게 둔다").

import { useState } from 'react';
import { api } from './api';
import { ErrorBox, Modal, ZoneSelect } from './components';
import type { Me, Zone } from './types';
import { errorText } from './util';

export function ManagedZoneDialog({
  me,
  zones,
  onSaved,
  onClose,
}: {
  me: Me | null;
  zones: Zone[];
  /**
   * 서버에 저장한 뒤 부른다. App이 화면의 내 정보(드롭다운·사이드바 '담당:')를 바로 고치고 서버에서 다시 읽는다.
   * 다시 읽기가 실패해도 저장한 값이 보이게 하려는 것이다(PR #161 리뷰).
   */
  onSaved: (zoneId: number | null) => void;
  onClose: () => void;
}) {
  const [error, setError] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  /** 담당 구역을 바꾼다. null이면 담당 구역 없음. */
  const save = async (zoneId: number | null) => {
    setBusy(true);
    setError(null);
    setNotice(null);
    try {
      await api('PATCH', '/api/manager/me/zone', { zoneId });
      onSaved(zoneId);
      setNotice('저장했어요. 다음에 로그인하면 이 구역부터 보여요.');
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal title="담당 구역" onClose={onClose}>
      <p className="muted small">현황·작업자 화면이 처음에 이 구역을 보여 줘요. 알림은 구역과 상관없이 모든 관리자가 받아요.</p>
      <ErrorBox text={error} />
      <div className="row">
        <ZoneSelect
          zones={zones.filter((z) => z.active || z.zoneId === me?.managedZoneId)}
          value={me?.managedZoneId ?? null}
          onChange={(zoneId) => !busy && save(zoneId)}
          allLabel="담당 구역 없음"
        />
      </div>
      {notice && <p className="muted small">{notice}</p>}
    </Modal>
  );
}

// '현장 현황' 탭(HALO 시안 `HALO-map-animated-zoom (1).html`, 2026-11-25). 작업자 현황 지도 + 우선 확인할 알림 + 작업자 표.
// - 시안대로 요약 숫자 카드는 두지 않는다(고른 시안에 없음). SOS 띠와 아래 '생체 수치' 문구는 모든 탭에 보이도록 App에 있다.
// - 지도: 전체 배치도에서 동을 고르면 그 동이 떠오르며 근무 중(작업·휴식) 작업자 핀이 보인다. 2D 평면도는 두지 않는다
//   (방 배정은 서버가 모름). 근무 전·종료 작업자는 구역이 없거나 구역을 떠난 것이라 지도에 올리지 않는다.
//   지도 그림은 시안 `HALO-dashboard-compact.html`(2026-11-27)대로다. 전체 배치도는 칠한 곳을 회색 계열로 바꿔 보이고
//   (FactoryColorFilter), 동 표시를 누르면 그 동이 떠올라 동별 컬러 그림(zoneArtwork.tsx)으로 보인다. 그 그림이 crop
//   전체를 덮으므로 옆 동은 시안처럼 그림 속 흑백 바탕으로 보이고, 뒤 배경은 흑백으로 어둡게 둔다. 떠오른 동 바깥 배경을
//   누르거나 Esc를 누르면 내려가며 전체 배치도로 돌아간다.
//   서버 구역 ↔ 그림 속 동은 factoryMap.ts가 잇고, 그림에 없는 구역은 지도 아래 카드로 보인다.
// - 탭(구역) 고르기는 App의 구역 필터와 같은 값이라 작업자 탭에도 이어진다. 처음 값은 담당 구역이다(CLAUDE.md).
// - 알림은 구역과 상관없이 모두 보인다(서버 규칙과 같음). 웹은 푸시가 없어 15초마다 다시 불러온다.
// - 확인 필요 알림은 App이 SOS 띠 감시로 받은 것을 넘겨받고, 받은 작업자 목록은 App에 돌려줘 띠의 구역 이름에 쓴다.
//   같은 목록을 15초마다 두 번씩 받지 않기 위해서다(PR #165 2차 리뷰).

import { useEffect, useMemo, useRef, useState, type CSSProperties, type MouseEvent } from 'react';
import { allAlerts, api, query } from '../api';
import factoryMap from '../assets/factory-map.webp';
import { ErrorBox, hasOpenModal } from '../components';
import { BUILDINGS, buildingOfZone, MAP_HEIGHT, MAP_WIDTH, zoneTabLabel, type BuildingKey } from '../factoryMap';
import { Icon, type IconName } from '../icons';
import type { Alert, AlertPage, AlertStatus, Worker, Zone } from '../types';
import { ALERT_STATUS_LABELS, MAX_PAGE_SIZE, PHASE_LABELS, reasonLabel } from '../types';
import { kstDayStartIso, todayKst, usePolling } from '../util';
import { FactoryColorFilter, ZoneArtwork } from '../zoneArtwork';

/** 작업자 표에서 처음 보여 줄 줄 수(시안과 같음). */
const TABLE_LIMIT = 6;
/** 우선 확인할 알림 수(시안과 같음). */
const QUEUE_LIMIT = 5;
/** 떠오른 동이 내려가는 시간(ms). styles.css의 ov-drop 애니메이션과 같다. */
const DROP_MS = 280;

/** 위험 알림 탭을 어떤 필터로 열지. */
export interface AlertsPreset {
  status: AlertStatus | '';
  from: string;
}

// 화면 시각은 한국 시간이다(util.ts와 같은 규칙).
const hmFormat = new Intl.DateTimeFormat('ko-KR', { timeZone: 'Asia/Seoul', hour: '2-digit', minute: '2-digit', hour12: false });
const yearFormat = new Intl.DateTimeFormat('en-US', { timeZone: 'Asia/Seoul', year: 'numeric' });

/** 작업자 표시 단계: SOS(빨강), 경고(주황), 정상. */
type Tone = 'critical' | 'caution' | 'ok';

/** 근무 중(작업·휴식)인지. 근무 전·종료 작업자는 서버에 지금 구역이 없거나 구역을 떠났다. */
function onDuty(worker: Worker): boolean {
  return worker.phase === 'WORKING' || worker.phase === 'BREAK';
}

/** 사유 우선순위: SOS → 생체 이상 → 그 밖(기기 등). 우선 알림·작업자 대표 사유·표와 핀 정렬이 같이 쓴다. */
function reasonRank(code: string): number {
  return code === 'SOS' ? 0 : code === 'VITAL_ANOMALY' ? 1 : 2;
}

/**
 * 작업자의 표시 단계, 짧은 문구, 정렬 순위(0 SOS · 1 생체 이상 · 2 그 밖의 경고 · 3 정상).
 * reasons는 폰이 사유를 연 순서라 첫 사유가 가장 중요하지 않을 수 있어, 우선순위로 대표 사유를 고른다(PR #165 리뷰).
 */
function workerTone(worker: Worker): { tone: Tone; label: string; rank: number } {
  if (worker.reasons.length > 0) {
    const best = [...worker.reasons].sort((a, b) => reasonRank(a) - reasonRank(b))[0];
    if (best === 'SOS') return { tone: 'critical', label: 'SOS', rank: 0 };
    const more = worker.reasons.length > 1 ? ` 외 ${worker.reasons.length - 1}` : '';
    return { tone: 'caution', label: reasonLabel(best) + more, rank: reasonRank(best) };
  }
  if (worker.status === 'WARNING') return { tone: 'caution', label: '경고', rank: 2 };
  return { tone: 'ok', label: '정상', rank: 3 };
}

/** 알림 우선순위: SOS → 생체 이상 → 그 밖(기기 등), 같으면 확인 필요 먼저, 그다음 최신. */
function alertRank(alert: Alert): number {
  return reasonRank(alert.reasonCode);
}

/** 알림 카드 아이콘과 색 갈래. */
function alertKind(alert: Alert): { icon: IconName; kind: 'sos' | 'health' | 'device' } {
  if (alert.reasonCode === 'SOS') return { icon: 'warning', kind: 'sos' };
  if (alert.reasonCode === 'VITAL_ANOMALY') return { icon: 'pulse', kind: 'health' };
  return { icon: 'watch', kind: 'device' };
}

/** 처리 단계 표시. 확인 필요는 SOS면 빨강, 아니면 주황. */
function StatusPill({ alert }: { alert: Alert }) {
  const tone = alert.alertStatus === 'OPEN' ? (alert.urgent ? 'red' : 'amber') : alert.alertStatus === 'ACKNOWLEDGED' ? '' : 'gray';
  return <span className={`ov-pill ${tone}`}>{ALERT_STATUS_LABELS[alert.alertStatus]}</span>;
}

export function DashboardTab({
  zones,
  zoneId,
  onZoneChange,
  managedZoneId,
  onOpenAlert,
  onOpenWorker,
  onGoAlerts,
  onGoWorkers,
  onZonesStale,
  openAlerts,
  openError,
  openSettled,
  onWorkers,
  onRefresh,
}: {
  zones: Zone[];
  /** 고른 구역. null이면 전체 배치도. */
  zoneId: number | null;
  onZoneChange: (zoneId: number | null) => void;
  managedZoneId: number | null;
  onOpenAlert: (alertId: number) => void;
  onOpenWorker: (userId: number) => void;
  onGoAlerts: (preset?: AlertsPreset) => void;
  onGoWorkers: () => void;
  /**
   * 작업자에게 모르는 구역이 보이면 부른다(App이 구역 목록을 다시 받음). 웹을 연 뒤 생긴 구역이다.
   * 받았으면 true, 실패하면 false.
   */
  onZonesStale: () => Promise<boolean>;
  /** App이 마지막으로 받은 확인 필요 알림(전부). 아직 못 받았으면 null. */
  openAlerts: Alert[] | null;
  openError: string | null;
  /**
   * App의 확인 필요 요청이 끝날 때마다(15초·알림 처리·새로고침, 성공·실패 모두) 바뀐다. 현황은 그때 나머지 목록을 받는다.
   * 실패해도 바뀌므로 확인 필요만 실패하는 동안에도 지도·표·대응 중은 갱신된다(PR #168 리뷰).
   */
  openSettled: number;
  /** 받은 작업자 목록을 App에 알린다(SOS 띠의 구역 이름). 탭을 떠나면 null. */
  onWorkers: (workers: Worker[] | null) => void;
  /** '새로고침': 확인 필요 알림(App)과 현황을 함께 다시 받는다. */
  onRefresh: () => void;
}) {
  const [showAll, setShowAll] = useState(false);

  // 지도와 표는 모든 작업자로 그린다(구역별로 나누는 것은 화면에서). 알림은 구역과 상관없이 받는다.
  // 대응 중은 끝까지 받는다(한 쪽만 받으면 기기 알림이 쌓였을 때 오래된 알림이 빠짐, PR #165 리뷰). 확인 필요는 App이 넘긴다.
  // 스스로 15초마다 받지 않고 App이 확인 필요 목록을 받으려 할 때마다(App의 15초·알림 처리·새로고침) 나머지를 받는다.
  // 받은 값은 그때 App이 가진 확인 필요 목록(실패했으면 마지막으로 받은 것)과 짝으로 둔다. 따로 받으면 다른 관리자가
  // '확인'한 알림이 확인 필요에서는 빠졌는데 대응 중에는 아직 없어 우선 알림에서 최대 15초 빠졌다(PR #167 리뷰).
  // 확인 필요를 한 번도 받지 못했으면 받지 않는다(우선 알림이 비어 SOS가 없는 것처럼 보이지 않게, 오류 상자는 보임).
  const openRef = useRef(openAlerts);
  openRef.current = openAlerts;
  const { data: polled, error } = usePolling(
    async () => {
      const open = openRef.current;
      if (!open) return null;
      const today = todayKst();
      const [workers, acknowledged, resolved] = await Promise.all([
        api<Worker[]>('GET', '/api/manager/workers'),
        allAlerts('ACKNOWLEDGED'),
        api<AlertPage>('GET', `/api/manager/alerts${query({ status: 'RESOLVED', from: kstDayStartIso(today), size: MAX_PAGE_SIZE })}`),
      ]);
      return { open, workers, acknowledged, resolvedToday: { count: resolved.items.length, more: resolved.nextCursor !== null } };
    },
    0,
    [],
    openSettled,
  );

  // 받은 작업자 목록을 App에 돌려준다(SOS 띠가 따로 받지 않게). 탭을 떠나면 App이 다시 직접 받는다.
  useEffect(() => {
    onWorkers(polled?.workers ?? null);
  }, [polled, onWorkers]);
  useEffect(() => () => onWorkers(null), [onWorkers]);

  // 대응 중은 확인 필요보다 뒤에 받으므로 그사이 확인된 알림이 두 목록에 다 있을 수 있다. 번호로 한 번만 두고
  // 대응 중 쪽을 남긴다(처리 단계는 확인 필요 → 대응 중으로만 넘어감).
  const data = useMemo(() => {
    if (!polled) return null;
    const acknowledgedIds = new Set(polled.acknowledged.map((a) => a.alertId));
    return {
      workers: polled.workers,
      pending: [...polled.open.filter((a) => !acknowledgedIds.has(a.alertId)), ...polled.acknowledged],
      resolvedToday: polled.resolvedToday,
    };
  }, [polled]);

  // 웹을 연 뒤 서버에 생긴 구역: 구역 목록을 다시 받기 전까지 작업자가 가진 구역 이름으로 임시 구역을 만들어 보여 준다
  // (빠지면 그 구역의 SOS가 지도·카드·탭 어디에도 안 보임, PR #165 리뷰). 구역 목록이 오면 진짜 값으로 바뀐다.
  const allZones = useMemo(() => {
    if (!data) return zones;
    const known = new Set(zones.map((z) => z.zoneId));
    const extra = new Map<number, Zone>();
    for (const worker of data.workers) {
      if (worker.zoneId !== null && !known.has(worker.zoneId) && !extra.has(worker.zoneId)) {
        extra.set(worker.zoneId, {
          zoneId: worker.zoneId,
          zoneName: worker.zoneName ?? `구역 ${worker.zoneId}`,
          sortOrder: Number.MAX_SAFE_INTEGER,
          active: true,
        });
      }
    }
    return extra.size ? [...zones, ...extra.values()] : zones;
  }, [data, zones]);
  const unknownZones = allZones.length > zones.length ? allZones.slice(zones.length).map((z) => z.zoneId).join(',') : '';
  // 모르는 구역 묶음마다 한 번 받는다(15초마다 같은 요청을 거듭하지 않게). 실패하면 기록을 지워 다음 새로고침에서
  // 다시 받는다(전에는 묶음이 바뀔 때까지 다시 시도하지 않음, PR #165 2차 리뷰).
  const zonesFetch = useRef<{ key: string } | null>(null);
  useEffect(() => {
    if (!unknownZones || zonesFetch.current?.key === unknownZones) return;
    const mine = { key: unknownZones };
    zonesFetch.current = mine;
    void onZonesStale().then((ok) => {
      if (!ok && zonesFetch.current === mine) zonesFetch.current = null;
    });
    // polled: 새로고침마다 실패한 묶음을 다시 시도한다.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [unknownZones, polled]);

  const view = useMemo(() => {
    if (!data) return null;
    const zones = allZones;
    const zoneById = new Map(zones.map((z) => [z.zoneId, z]));
    const onDutyByZone = new Map<number, Worker[]>();
    const noZone: Worker[] = [];
    for (const worker of data.workers) {
      if (!onDuty(worker)) continue;
      if (worker.zoneId === null) noZone.push(worker);
      else onDutyByZone.set(worker.zoneId, [...(onDutyByZone.get(worker.zoneId) ?? []), worker]);
    }
    // 탭에 보일 구역: 사용 중인 구역과, 꺼졌지만 아직 근무 중인 사람이 있는 구역. 서버가 준 순서 그대로.
    const tabZones = zones.filter((z) => z.active || onDutyByZone.has(z.zoneId));
    // SOS 작업자를 누르면 그 SOS 알림을 연다.
    const sosAlertOf = new Map<number, number>();
    for (const alert of data.pending) if (alert.urgent && !sosAlertOf.has(alert.userId)) sosAlertOf.set(alert.userId, alert.alertId);
    const queue = [...data.pending]
      .sort(
        (a, b) =>
          alertRank(a) - alertRank(b) ||
          Number(b.alertStatus === 'OPEN') - Number(a.alertStatus === 'OPEN') ||
          b.receivedAt.localeCompare(a.receivedAt),
      )
      .slice(0, QUEUE_LIMIT);
    const workerById = new Map(data.workers.map((w) => [w.userId, w]));
    return { zoneById, onDutyByZone, noZone, tabZones, sosAlertOf, queue, workerById };
  }, [data, allZones]);

  const selected = zoneId === null ? null : allZones.find((z) => z.zoneId === zoneId) ?? null;

  /** 작업자를 누르면: SOS면 그 알림, 아니면 작업자 상세. */
  const openWorker = (worker: Worker) => {
    const sos = view?.sosAlertOf.get(worker.userId);
    if (sos !== undefined && workerTone(worker).tone === 'critical') onOpenAlert(sos);
    else onOpenWorker(worker.userId);
  };

  /** 구역 안 사람들의 표시: SOS가 있으면 critical, 경고가 있으면 caution. */
  const zoneTone = (workers: Worker[]): Tone | null => {
    const tones = workers.map((w) => workerTone(w).tone);
    return tones.includes('critical') ? 'critical' : tones.includes('caution') ? 'caution' : null;
  };

  return (
    <div className="ov">
      <div className="ov-heading">
        <h1>현장 안전 현황</h1>
      </div>
      <ErrorBox text={error ?? openError} />

      {!data || !view ? (
        // 데이터가 없으면 맵 카드(새로고침 버튼 자리)가 그려지지 않으므로 여기 버튼을 둔다. 첫 불러오기가 실패해도
        // 15초를 기다리지 않고 바로 다시 받을 수 있게 한다(PR #252 리뷰 2).
        <div className="ov-loading">
          {!error && !openError && <p className="muted">불러오는 중…</p>}
          <button className="ov-btn" onClick={onRefresh}>
            <Icon name="refresh" />
            새로고침
          </button>
        </div>
      ) : (
        <>
          <div className="ov-main-grid">
            {/* 작업자 현황 지도 */}
            <section className="ov-panel ov-map-panel">
              <div className="ov-panel-head">
                <h2>작업자 현황 맵</h2>
                {/* 새로고침은 시안처럼 맵 카드 머리에 둔다(확인 필요 알림과 현황을 함께 다시 받는 것은 그대로). */}
                <button className="ov-btn ov-btn-dark" onClick={onRefresh}>
                  <Icon name="refresh" />
                  새로고침
                </button>
              </div>
              <div className="ov-building-tabs" role="group" aria-label="구역 선택">
                <button className="ov-building-tab" aria-pressed={zoneId === null} onClick={() => onZoneChange(null)}>
                  <strong>전체 맵</strong>
                </button>
                {view.tabZones.map((zone) => {
                  const { code, rest } = zoneTabLabel(zone.zoneName);
                  const tone = zoneTone(view.onDutyByZone.get(zone.zoneId) ?? []);
                  return (
                    <button
                      key={zone.zoneId}
                      className="ov-building-tab"
                      aria-pressed={zoneId === zone.zoneId}
                      onClick={() => onZoneChange(zone.zoneId)}
                      title={zone.zoneName}
                    >
                      <strong>{code}</strong>
                      {rest && <span className="ov-tab-rest">{rest}</span>}
                      {zone.zoneId === managedZoneId && <span className="ov-badge assigned">담당</span>}
                      {tone === 'critical' && <span className="ov-badge sos">SOS</span>}
                      {tone === 'caution' && <span className="ov-badge caution">경고</span>}
                    </button>
                  );
                })}
              </div>

              <div className="ov-plan">
                {selected === null ? (
                  <OverviewMap
                    zones={view.tabZones}
                    onDutyByZone={view.onDutyByZone}
                    noZone={view.noZone}
                    zoneTone={zoneTone}
                    onSelect={onZoneChange}
                    onOpenWorker={openWorker}
                  />
                ) : (
                  <ZoneMap
                    key={selected.zoneId}
                    zone={selected}
                    workers={view.onDutyByZone.get(selected.zoneId) ?? []}
                    onOpenWorker={openWorker}
                    onClose={() => onZoneChange(null)}
                  />
                )}
              </div>
              <div className="ov-map-foot">
                <span>시연용 도면</span>
                <div className="ov-legend">
                  <span className="sos">
                    <i className="ov-dot" />
                    SOS
                  </span>
                  <span className="caution">
                    <i className="ov-dot" />
                    경고
                  </span>
                  <span className="ok">
                    <i className="ov-dot" />
                    정상
                  </span>
                </div>
              </div>
            </section>

            {/* 우선 확인할 알림 */}
            <section className="ov-panel ov-queue-panel">
              <div className="ov-panel-head">
                <div>
                  <h2>우선 확인할 알림</h2>
                  <p>전체 구역 · SOS, 생체 이상, 기기 알림 순</p>
                </div>
                <button className="ov-textbtn" onClick={() => onGoAlerts()}>
                  알림 전체
                </button>
              </div>
              <div className="ov-queue">
                {view.queue.length === 0 ? (
                  <p className="ov-empty">확인할 알림이 없습니다.</p>
                ) : (
                  view.queue.map((alert) => {
                    const { icon, kind } = alertKind(alert);
                    const zoneName = view.workerById.get(alert.userId)?.zoneName;
                    return (
                      <button key={alert.alertId} className={`ov-alert-card ${kind}`} onClick={() => onOpenAlert(alert.alertId)}>
                        <Icon name={icon} />
                        <span>
                          <strong>{reasonLabel(alert.reasonCode)}</strong>
                          <small>
                            {alert.workerName} · {zoneName ?? '구역 없음'} · {hmFormat.format(new Date(alert.receivedAt))}
                          </small>
                        </span>
                        <StatusPill alert={alert} />
                      </button>
                    );
                  })
                )}
              </div>
              <div className="ov-queue-foot">
                <button className="ov-btn" onClick={() => onGoAlerts({ status: 'RESOLVED', from: todayKst() })}>
                  <Icon name="check" />
                  오늘 대응 완료 {data.resolvedToday.count}
                  {data.resolvedToday.more ? '+' : ''}건 보기
                </button>
              </div>
            </section>
          </div>

          {/* 작업자 표: 시안대로 전체 배치도일 때만 */}
          {selected === null && (
            <WorkerTable
              workers={data.workers}
              limit={showAll ? Infinity : TABLE_LIMIT}
              onMore={() => setShowAll(true)}
              onOpenWorker={openWorker}
              onGoWorkers={onGoWorkers}
            />
          )}
        </>
      )}
    </div>
  );
}

/** 전체 배치도: 그림 위 동 표시(근무 중 인원, SOS·경고)와, 그림에 없는 구역·구역 없이 근무 중인 사람 카드. */
function OverviewMap({
  zones,
  onDutyByZone,
  noZone,
  zoneTone,
  onSelect,
  onOpenWorker,
}: {
  zones: Zone[];
  onDutyByZone: Map<number, Worker[]>;
  noZone: Worker[];
  zoneTone: (workers: Worker[]) => Tone | null;
  onSelect: (zoneId: number) => void;
  onOpenWorker: (worker: Worker) => void;
}) {
  // 그림 속 동마다 이어진 구역들. 한 동에 구역이 여럿이면 합쳐 세고, 누르면 SOS → 경고 → 근무 중인 사람이 많은 구역 순으로
  // 고른다(첫 구역을 고르면 동에 SOS가 보이는데 SOS 없는 구역이 열릴 수 있음, PR #165 리뷰).
  const pickZone = (linked: Zone[]): Zone => {
    const score = (zone: Zone) => {
      const people = onDutyByZone.get(zone.zoneId) ?? [];
      const tone = zoneTone(people);
      return (tone === 'critical' ? 2 : tone === 'caution' ? 1 : 0) * 10_000 + people.length;
    };
    return [...linked].sort((a, b) => score(b) - score(a))[0];
  };
  const byBuilding = new Map<BuildingKey, Zone[]>();
  const unmapped: Zone[] = [];
  for (const zone of zones) {
    const key = buildingOfZone(zone.zoneName);
    if (key) byBuilding.set(key, [...(byBuilding.get(key) ?? []), zone]);
    else unmapped.push(zone);
  }
  const total = [...onDutyByZone.values()].reduce((sum, list) => sum + list.length, 0) + noZone.length;
  const blocks = (Object.keys(BUILDINGS) as BuildingKey[]).map((key) => {
    const linked = byBuilding.get(key) ?? [];
    const people = linked.flatMap((z) => onDutyByZone.get(z.zoneId) ?? []);
    const tone = zoneTone(people);
    const label = `${key}동${linked.length ? ` (${linked.map((z) => z.zoneName).join(', ')})` : ' (이어진 구역 없음)'}, ${people.length}명 근무 중${tone === 'critical' ? ', SOS' : tone === 'caution' ? ', 경고' : ''}`;
    const select = linked.length > 0 ? () => onSelect(pickZone(linked).zoneId) : null;
    return { key, linked, people, tone, label, select };
  });

  return (
    <>
      <div className="ov-plan-title">
        <h3>공장 전체 배치도</h3>
        <span>{total}명 근무 중</span>
      </div>
      <div className="ov-image-map ov-factory-overview">
        <FactoryColorFilter />
        <img src={factoryMap} alt="A~D동이 표시된 공장 전체 배치도" width={MAP_WIDTH} height={MAP_HEIGHT} draggable={false} />
        {blocks.map(({ key, linked, people, tone, label, select }) => {
          const [x, y] = BUILDINGS[key].center;
          return (
            <button
              key={key}
              className={`ov-factory-block ${tone ?? ''}`}
              data-building={key}
              style={{ left: `${x}%`, top: `${y}%` }}
              disabled={!select}
              onClick={select ?? undefined}
              aria-label={label}
              title={label}
            >
              <strong>{key}동</strong>
              <small>{tone === 'critical' ? 'SOS' : linked.length ? `${people.length}명` : '—'}</small>
            </button>
          );
        })}
      </div>
      {(unmapped.length > 0 || noZone.length > 0) && (
        <div className="ov-zone-cards" aria-label="배치도에 없는 구역">
          {unmapped.map((zone) => {
            const people = onDutyByZone.get(zone.zoneId) ?? [];
            const tone = zoneTone(people);
            return (
              <button key={zone.zoneId} className={`ov-zone-card ${tone ?? ''}`} onClick={() => onSelect(zone.zoneId)}>
                <strong>{zone.zoneName}</strong>
                <small>{tone === 'critical' ? 'SOS · ' : tone === 'caution' ? '경고 · ' : ''}{people.length}명 근무 중</small>
              </button>
            );
          })}
          {noZone.length > 0 && (
            <div className="ov-zone-card no-zone">
              <strong>구역 없이 근무 중</strong>
              <span className="ov-no-zone-list">
                {noZone.map((worker) => (
                  <button key={worker.userId} onClick={() => onOpenWorker(worker)}>
                    {worker.name}
                  </button>
                ))}
              </span>
            </div>
          )}
        </div>
      )}
    </>
  );
}

/** 고른 구역: 그림에 있는 동이면 떠오른 동 위에 핀, 아니면 작업자 목록만. 핀 자리보다 많으면 넘치는 사람은 목록에만. */
function ZoneMap({
  zone,
  workers,
  onOpenWorker,
  onClose,
}: {
  zone: Zone;
  workers: Worker[];
  onOpenWorker: (worker: Worker) => void;
  /** 떠오른 동의 바깥 배경을 누르면: 전체 배치도로 돌아간다. */
  onClose: () => void;
}) {
  const key = buildingOfZone(zone.zoneName);
  // 위험한 사람부터 앞 번호(핀)를 준다: SOS → 생체 이상 → 그 밖의 경고 → 정상.
  const ordered = [...workers].sort((a, b) => workerTone(a).rank - workerTone(b).rank || a.name.localeCompare(b.name, 'ko'));
  const building = key ? BUILDINGS[key] : null;
  const pinned = building ? ordered.slice(0, building.pins.length) : [];
  const overflow = ordered.length - pinned.length;

  return (
    <>
      <div className="ov-plan-title">
        <h3>
          {zone.zoneName} {building ? '3D 배치도' : ''}
        </h3>
        <span>{workers.length}명 근무 중</span>
      </div>
      {building ? (
        <>
          <LiftedBuilding
            buildingKey={key!}
            building={building}
            workers={pinned}
            overflow={overflow}
            onOpenWorker={onOpenWorker}
            onClose={onClose}
          />
          <p className="ov-plan-note">바깥 배경을 누르거나 Esc를 누르면 전체 배치도로 돌아가요.</p>
        </>
      ) : (
        <p className="ov-plan-note">이 구역은 배치도에 없어 작업자 목록만 보여요.</p>
      )}
      {ordered.length === 0 ? (
        <p className="ov-plan-note">지금 이 구역에서 근무 중인 작업자가 없어요.</p>
      ) : (
        <div className="ov-roster" aria-label="구역 작업자 목록">
          {ordered.map((worker, index) => {
            const { tone, label } = workerTone(worker);
            return (
              <div key={worker.userId} className="ov-roster-item">
                <span aria-hidden="true">{index < pinned.length ? index + 1 : ''}</span>
                <button className={`ov-map-worker ${tone}`} onClick={() => onOpenWorker(worker)} aria-label={`${worker.name} ${label}`}>
                  <strong>{worker.name}</strong>
                  <small>{label}</small>
                </button>
              </div>
            );
          })}
        </div>
      )}
      {overflow > 0 && <p className="ov-plan-note">핀 자리보다 많은 {overflow}명은 목록에만 보여요.</p>}
    </>
  );
}


/**
 * 떠오른 동 그림과 핀. 처음 그릴 때 전체 배치도 자리에서 떠오르며 그 동의 컬러 그림이 입혀진다(동이 바뀌면 key로 새로 그림).
 * 바깥 배경을 누르거나 Esc를 누르면 같은 자리로 내려간 뒤 onClose를 부른다. 움직임을 줄인 환경에서는 바로 돌아간다.
 * 내려가는 동안에는 핀을 눌러도 작업자 창을 열지 않는다(창이 열린 뒤 뒤의 지도가 전체 배치도로 바뀌지 않게, PR #195 리뷰).
 */
function LiftedBuilding({
  buildingKey,
  building,
  workers,
  overflow,
  onOpenWorker,
  onClose,
}: {
  buildingKey: BuildingKey;
  building: (typeof BUILDINGS)[BuildingKey];
  workers: Worker[];
  overflow: number;
  onOpenWorker: (worker: Worker) => void;
  onClose: () => void;
}) {
  const [closing, setClosing] = useState(false);
  const closeTimer = useRef<number | null>(null);
  useEffect(
    () => () => {
      if (closeTimer.current !== null) window.clearTimeout(closeTimer.current);
    },
    [],
  );
  const startClose = () => {
    if (closing) return;
    if (window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
      onClose();
      return;
    }
    setClosing(true);
    closeTimer.current = window.setTimeout(onClose, DROP_MS);
  };
  // 배경(무대 자체)을 눌렀을 때만 내려간다. 떠오른 그림·핀을 누른 것은 무시한다.
  const onStageClick = (event: MouseEvent<HTMLDivElement>) => {
    if (event.target === event.currentTarget) startClose();
  };
  // Esc로도 내려간다. 작업자 창 같은 모달이 열려 있으면 Esc는 그 창 몫이다.
  const startCloseRef = useRef(startClose);
  startCloseRef.current = startClose;
  useEffect(() => {
    const onKey = (event: KeyboardEvent) => {
      if (event.key === 'Escape' && !hasOpenModal()) startCloseRef.current();
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, []);

  const [left, top, right, bottom] = building.crop;
  const width = right - left;
  const height = bottom - top;
  const [cx, cy] = building.center;
  const pct = (n: number, whole: number) => `${(n / whole) * 100}%`;
  const stageStyle = { '--lift-x': `${(cx - 50) * 1.25}%`, '--lift-y': `${(cy - 50) * 1.25}%` } as CSSProperties;
  const mapStyle = { aspectRatio: `${width} / ${height}`, '--map-ratio': String(width / height) } as CSSProperties;
  const imageStyle = { width: pct(MAP_WIDTH, width), left: pct(-left, width), top: pct(-top, height) };

  return (
    <div
      className={`ov-lift-stage${closing ? ' closing' : ''}`}
      style={stageStyle}
      onClick={onStageClick}
      title="바깥 배경을 누르거나 Esc를 누르면 전체 배치도로 돌아가요"
    >
      <img className="ov-lift-backdrop ov-map-mono" src={factoryMap} alt="" draggable={false} />
      <div className="ov-image-map ov-lifted-map" style={mapStyle} aria-label={`${buildingKey}동 배치도와 작업자 핀`} title="">
        <img className="ov-map-mono ov-neighboring-zones" src={factoryMap} alt="" draggable={false} style={imageStyle} />
        <ZoneArtwork buildingKey={buildingKey} />
        {workers.map((worker, index) => {
          const [x, y] = building.pins[index];
          const { tone, label } = workerTone(worker);
          const name = `${worker.name} · ${label}`;
          return (
            <button
              key={worker.userId}
              className={`ov-image-pin ${tone}`}
              style={{ left: pct(x - left, width), top: pct(y - top, height) }}
              onClick={() => !closing && onOpenWorker(worker)}
              aria-label={name}
              title={name}
            >
              {index + 1}
            </button>
          );
        })}
        {overflow > 0 && <span className="ov-overflow">+{overflow}명</span>}
      </div>
    </div>
  );
}

/** 작업자 표(시안 '작업자 현황'). 경고인 사람 먼저, 그다음 근무 중, 나머지. */
function WorkerTable({
  workers,
  limit,
  onMore,
  onOpenWorker,
  onGoWorkers,
}: {
  workers: Worker[];
  limit: number;
  onMore: () => void;
  onOpenWorker: (worker: Worker) => void;
  onGoWorkers: () => void;
}) {
  const year = Number(yearFormat.format(new Date()));
  const rows = [...workers].sort(
    (a, b) =>
      workerTone(a).rank - workerTone(b).rank ||
      Number(onDuty(b)) - Number(onDuty(a)) ||
      a.name.localeCompare(b.name, 'ko'),
  );

  return (
    <section className="ov-panel">
      <div className="ov-panel-head">
        <div>
          <h2>작업자 현황</h2>
          <p>전체 · {workers.length}명</p>
        </div>
        <button className="ov-textbtn" onClick={onGoWorkers}>
          작업자 전체
        </button>
      </div>
      <div className="ov-table-wrap" tabIndex={0} aria-label="작업자 현황 표">
        <table className="ov-table">
          <thead>
            <tr>
              <th scope="col">이름 · 나이</th>
              <th scope="col">구역</th>
              <th scope="col">안전 상태</th>
              <th scope="col">근무 단계</th>
              <th scope="col">워치 연결</th>
              <th scope="col">배터리</th>
            </tr>
          </thead>
          <tbody>
            {rows.length === 0 ? (
              <tr>
                <td className="ov-empty" colSpan={6}>
                  작업자가 없습니다.
                </td>
              </tr>
            ) : (
              rows.slice(0, limit).map((worker) => {
                const duty = onDuty(worker);
                const { tone, label } = workerTone(worker);
                return (
                  <tr key={worker.userId}>
                    <td>
                      <button className="ov-namebtn" onClick={() => onOpenWorker(worker)}>
                        {worker.name}
                      </button>{' '}
                      {worker.birthYear !== null && <small>{year - worker.birthYear}세</small>}
                    </td>
                    <td>{duty ? worker.zoneName ?? '구역 없음' : '—'}</td>
                    <td>
                      {tone === 'critical' ? (
                        <span className="ov-pill red">SOS</span>
                      ) : tone === 'caution' ? (
                        <span className="ov-pill amber">{label}</span>
                      ) : duty ? (
                        <span className="ov-pill">정상</span>
                      ) : (
                        <span className="ov-pill gray">대기</span>
                      )}
                    </td>
                    <td>{worker.phase ? PHASE_LABELS[worker.phase] : '근무 전'}</td>
                    <td>{duty ? (worker.watchConnected === null ? '—' : worker.watchConnected ? '연결됨' : '연결 끊김') : '—'}</td>
                    <td>{duty && worker.watchBattery !== null ? `${worker.watchBattery}%` : '—'}</td>
                  </tr>
                );
              })
            )}
          </tbody>
        </table>
      </div>
      {rows.length > limit && (
        <button className="ov-textbtn" onClick={onMore}>
          작업자 더 보기
        </button>
      )}
    </section>
  );
}

// 관리자 웹 대시보드의 뼈대: 로그인 확인, 왼쪽 메뉴·위쪽 줄(HALO 디자인), 상세 창, 새 알림 감시.
// - 탭은 주소의 #(예: #alerts)로 기억해 새로고침해도 같은 탭이 열린다. 서버는 index.html 하나만 내보내면 된다.
// - 현황·작업자 탭이 같이 쓰는 구역 필터는 여기서 들고, 처음 값은 관리자의 담당 구역이다(폰과 같음).
//   담당 구역은 사이드바 아래쪽 관리자 이름을 눌러 바꾼다(옛 '설정' 탭에서 옮김, 2026-11-25).
// - 웹에는 푸시가 없어 '확인 필요' 알림을 15초마다 확인하고, 새로 생기면 위쪽 띠·소리·탭 제목·메뉴 숫자로 알린다.
//   알림을 놓치지 않는 책임은 여전히 관리자 폰(FCM)에 있다.

import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { AlertDetail } from './AlertDetail';
import { allAlerts, api, currentSession, logout, restoreSession, setSessionEndedHandler, type Session } from './api';
import { Icon } from './icons';
import { Login } from './Login';
import { ManagedZoneDialog } from './ManagedZoneDialog';
import { Sidebar, type NavItem } from './Sidebar';
import { AlertsTab } from './tabs/AlertsTab';
import { DashboardTab, type AlertsPreset } from './tabs/DashboardTab';
import { RecordsTab } from './tabs/RecordsTab';
import { ScheduleTab } from './tabs/ScheduleTab';
import { WorkersTab } from './tabs/WorkersTab';
import type { Alert, Me, Worker, Zone } from './types';
import { reasonLabel } from './types';
import { WorkerDetail } from './WorkerDetail';
import { formatTime, usePolling } from './util';

/** 메뉴(주소 # 값, 이름, 아이콘). 순서는 HALO 시안과 같다. */
const TABS = [
  { key: 'dashboard', label: '현장 현황', icon: 'grid' },
  { key: 'alerts', label: '위험 알림', icon: 'bell' },
  { key: 'workers', label: '작업자', icon: 'people' },
  { key: 'schedule', label: '근무 시간표', icon: 'clock' },
  { key: 'records', label: '근무 기록', icon: 'doc' },
] as const satisfies readonly NavItem<string>[];
type TabKey = (typeof TABS)[number]['key'];

/** 옛 주소 값. 즐겨찾기한 #settings는 시간표·구역 관리가 옮겨 간 '근무 시간표'로 연다. */
const OLD_TAB_KEYS: Record<string, TabKey> = { settings: 'schedule' };

/** 브라우저 탭 제목. */
const TITLE = 'HALO 관리자';

/** 새 알림 확인 주기. */
const ALERT_WATCH_MS = 15_000;

/** 주소의 #에서 탭을 읽는다. 모르는 값이면 현황. */
function tabFromHash(): TabKey {
  const key = window.location.hash.replace('#', '');
  // OLD_TAB_KEYS는 일반 객체라 #constructor 같은 내장 이름을 걸러야 한다(PR #161 리뷰).
  const old = Object.hasOwn(OLD_TAB_KEYS, key) ? OLD_TAB_KEYS[key] : undefined;
  return TABS.find((t) => t.key === key)?.key ?? old ?? 'dashboard';
}

// 위쪽 줄 시계. 화면의 다른 시각처럼 브라우저 시간대와 상관없이 한국 시간이다(util.ts).
// 시안처럼 "12월 2일 수 · 09:39"(연도·초 없이)로 보인다.
const clockDate = new Intl.DateTimeFormat('ko-KR', {
  timeZone: 'Asia/Seoul',
  month: 'long',
  day: 'numeric',
  weekday: 'short',
});
const clockTime = new Intl.DateTimeFormat('ko-KR', {
  timeZone: 'Asia/Seoul',
  hour: '2-digit',
  minute: '2-digit',
  hour12: false,
});

/** "12월 2일 수". ko-KR 형식은 요일을 "(수)"로 감싸므로 조각을 이어 붙인다. */
function clockDateText(date: Date): string {
  const parts = Object.fromEntries(clockDate.formatToParts(date).map((p) => [p.type, p.value]));
  return `${parts.month} ${parts.day}일 ${parts.weekday}`;
}

/** 오늘 날짜와 지금 시각(분까지, 1초마다 확인해 분이 바뀌면 바로 보인다). */
function Clock() {
  const [now, setNow] = useState(() => new Date());
  useEffect(() => {
    const timer = window.setInterval(() => setNow(new Date()), 1000);
    return () => window.clearInterval(timer);
  }, []);
  return (
    <time className="now-clock" dateTime={now.toISOString()}>
      <Icon name="calendar" />
      <span>{clockDateText(now)}</span>
      <span aria-hidden="true">·</span>
      <b>{clockTime.format(now)}</b>
    </time>
  );
}

// 알림음용 AudioContext 하나를 만들어 다시 쓴다. 알림마다 새로 만들면, 사용자 동작 전(새로고침으로 로그인을 되살린
// 경우 등)에는 멈춘(suspended) 채 만들어져 소리가 나지 않고 닫히지도 않아 쌓인다(PR #142 리뷰).
let audio: AudioContext | null = null;

/** 공용 AudioContext. 소리를 낼 수 없는 환경이면 null. */
function audioContext(): AudioContext | null {
  if (!audio) {
    try {
      audio = new AudioContext();
    } catch {
      return null;
    }
  }
  return audio;
}

/** 짧은 알림음. 브라우저가 소리를 막고 있으면 내지 않는다(위쪽 '소리 켜기' 안내가 보인다). */
function beep(urgent: boolean): void {
  const context = audio;
  if (!context || context.state !== 'running') return;
  try {
    const oscillator = context.createOscillator();
    const gain = context.createGain();
    oscillator.frequency.value = urgent ? 880 : 660;
    gain.gain.value = 0.15;
    oscillator.connect(gain).connect(context.destination);
    oscillator.start();
    oscillator.stop(context.currentTime + (urgent ? 0.6 : 0.25));
    oscillator.onended = () => {
      oscillator.disconnect();
      gain.disconnect();
    };
  } catch {
    // 소리를 낼 수 없는 환경: 띠와 제목으로만 알린다.
  }
}

/**
 * 알림음 상태. 브라우저는 사용자가 페이지를 한 번 누르기 전에는 소리를 막아 두므로, 페이지를 누르거나 키를 누르면
 * 다시 켠다. 'off'면 화면에 '소리 켜기' 안내를 보이고, 'none'(소리를 낼 수 없는 환경)이면 띠와 제목으로만 알린다.
 */
function useAlertSound(): 'on' | 'off' | 'none' {
  const [state, setState] = useState<'on' | 'off' | 'none'>(() => (audioContext() ? 'off' : 'none'));
  useEffect(() => {
    const context = audioContext();
    if (!context) return;
    const update = () => setState(context.state === 'running' ? 'on' : 'off');
    const unlock = () => {
      if (context.state !== 'running') context.resume().catch(() => undefined);
    };
    context.addEventListener('statechange', update);
    for (const type of ['pointerdown', 'keydown', 'touchend']) window.addEventListener(type, unlock);
    // 로그인 버튼을 누른 직후라면 바로 켜진다.
    unlock();
    update();
    return () => {
      context.removeEventListener('statechange', update);
      for (const type of ['pointerdown', 'keydown', 'touchend']) window.removeEventListener(type, unlock);
    };
  }, []);
  return state;
}

export function App() {
  // undefined: 로그인 되살리는 중, null: 로그인 필요.
  const [session, setSession] = useState<Session | null | undefined>(undefined);

  // 페이지를 열면 sessionStorage의 refresh 토큰으로 로그인을 되살린다.
  useEffect(() => {
    restoreSession().then(setSession);
    // 토큰 갱신이 실패하면(다른 곳에서 비밀번호 변경 등) 로그인 화면으로 돌린다.
    setSessionEndedHandler(() => setSession(null));
    return () => setSessionEndedHandler(null);
  }, []);

  if (session === undefined) return <div className="login-page muted">불러오는 중…</div>;
  if (session === null) return <Login onLoggedIn={setSession} />;
  return (
    <Shell
      session={session}
      onLogout={async () => {
        await logout();
        setSession(null);
      }}
    />
  );
}

/** 로그인한 뒤의 화면. */
function Shell({ session, onLogout }: { session: Session; onLogout: () => void }) {
  const [tab, setTab] = useState<TabKey>(tabFromHash);
  const [me, setMe] = useState<Me | null>(null);
  const [zones, setZones] = useState<Zone[]>([]);
  // 현황·작업자 탭 구역 필터. undefined면 아직 담당 구역으로 정하지 않음.
  const [zoneId, setZoneId] = useState<number | null | undefined>(undefined);
  // 열려 있는 상세 창.
  const [openAlertId, setOpenAlertId] = useState<number | null>(null);
  const [openWorkerId, setOpenWorkerId] = useState<number | null>(null);
  const [zoneDialogOpen, setZoneDialogOpen] = useState(false);
  // 현황에서 위험 알림 탭으로 갈 때 넘길 필터. key를 올려 알림 탭을 그 필터로 새로 연다.
  const [alertsPreset, setAlertsPreset] = useState<AlertsPreset | null>(null);
  const [alertsKey, setAlertsKey] = useState(0);
  // 알림을 처리하면 올려서 목록들이 바로 다시 불러오게 한다.
  const [refreshKey, setRefreshKey] = useState(0);
  const bumpRefresh = useCallback(() => setRefreshKey((k) => k + 1), []);
  // 새로 생긴 '확인 필요' 알림(위쪽 띠).
  const [fresh, setFresh] = useState<Alert[]>([]);
  const sound = useAlertSound();

  // 주소 #과 탭을 맞춘다(뒤로 가기 포함).
  useEffect(() => {
    const onHash = () => setTab(tabFromHash());
    window.addEventListener('hashchange', onHash);
    return () => window.removeEventListener('hashchange', onHash);
  }, []);
  const goTab = (key: TabKey) => {
    window.location.hash = key;
    setTab(key);
  };
  // 위험 알림 탭을 떠나면 현황에서 넘겨받은 필터('오늘 대응 완료')를 지운다. 남아 있으면 메뉴로 다시 열었을 때도
  // 대응 완료만 보여 확인 필요 SOS가 안 보인다(PR #165 리뷰). 주소 #이 바뀔 때 지우면 그 버튼이 넘긴 필터까지 지워진다.
  useEffect(() => {
    if (tab !== 'alerts') setAlertsPreset(null);
  }, [tab]);

  /** 내 정보(담당 구역)를 불러온다. 처음 한 번은 구역 필터를 담당 구역으로 맞춘다. */
  const loadMe = useCallback(() => {
    api<Me>('GET', '/api/me')
      .then((value) => {
        setMe(value);
        setZoneId((current) => (current === undefined ? value.managedZoneId : current));
      })
      .catch(() => setZoneId((current) => (current === undefined ? null : current)));
  }, []);

  /** 구역 목록(꺼진 구역 포함, 관리자용). 받았으면 true, 실패하면 false(현황이 실패한 뒤 다시 시도할 때 씀). */
  const loadZones = useCallback(
    () =>
      api<Zone[]>('GET', '/api/manager/zones')
        .then((value) => {
          setZones(value);
          return true;
        })
        .catch(() => false),
    [],
  );

  useEffect(() => {
    loadMe();
    loadZones();
  }, [loadMe, loadZones]);

  /**
   * 담당 구역을 저장한 뒤: 화면의 내 정보를 저장한 값으로 바로 고치고 서버에서 다시 읽는다.
   * loadMe는 오류를 삼키므로, 다시 읽기가 실패해도 드롭다운·사이드바가 옛 구역으로 남지 않게 먼저 고친다(PR #161 리뷰).
   */
  const onManagedZoneSaved = (zoneId: number | null) => {
    setMe((current) =>
      current && {
        ...current,
        managedZoneId: zoneId,
        managedZoneName: zoneId === null ? null : (zones.find((z) => z.zoneId === zoneId)?.zoneName ?? null),
      },
    );
    loadMe();
  };

  // '확인 필요' 알림 감시. 처음 받은 목록은 이미 있던 것으로 보고, 그 뒤 새 번호만 알린다.
  // 한 쪽만 받으면 기기 알림이 쌓였을 때 오래된 SOS가 빠지므로 끝까지 받는다(PR #165 리뷰).
  // 띠·소리·탭 제목이 다른 응답을 기다리지 않도록 알림만 받는다. SOS 띠의 구역 이름은 아래에서 따로 받는다(PR #165 리뷰).
  const seen = useRef<Set<number> | null>(null);
  // 현장 현황 탭도 이 목록을 넘겨받아 쓴다(같은 목록을 두 번 받지 않게).
  const { data: openAlerts, error: openError, settled: openSettled } = usePolling(
    async () => ({ items: await allAlerts('OPEN') }),
    ALERT_WATCH_MS,
    [],
    refreshKey,
  );
  useEffect(() => {
    if (!openAlerts) return;
    const ids = new Set(openAlerts.items.map((a) => a.alertId));
    if (seen.current) {
      const added = openAlerts.items.filter((a) => !seen.current!.has(a.alertId));
      if (added.length > 0) {
        setFresh((prev) => [...added, ...prev].slice(0, 5));
        beep(added.some((a) => a.urgent));
        bumpRefresh();
      }
    }
    // 이미 처리된 알림은 띠에서 뺀다.
    setFresh((prev) => prev.filter((a) => ids.has(a.alertId)));
    seen.current = new Set([...(seen.current ?? []), ...ids]);
  }, [openAlerts, bumpRefresh]);

  // 탭 제목에 확인 필요 건수를 보인다(다른 창을 보고 있어도 알 수 있게).
  const openCount = openAlerts?.items.length ?? 0;
  useEffect(() => {
    document.title = openCount > 0 ? `(${openCount}) ${TITLE}` : TITLE;
  }, [openCount]);
  // 로그아웃·세션 만료로 로그인 화면에 돌아가면 건수를 지운다(남아 있으면 로그인 화면 탭에 '(3)'이 보임).
  useEffect(() => () => void (document.title = TITLE), []);

  // 구역 필터가 정해지기 전에는 화면을 그리지 않는다(구역 없는 값으로 한 번 더 부르지 않게).
  const zoneReady = zoneId !== undefined;
  const zoneValue = zoneId ?? null;
  const name = me?.name ?? currentSession()?.name ?? session.name;
  // 확인 필요 SOS(최신 먼저). 모든 탭 위에 띠로 보인다(HALO 시안).
  const openSos = (openAlerts?.items ?? []).filter((a) => a.urgent).sort((a, b) => b.receivedAt.localeCompare(a.receivedAt));
  // SOS 띠의 구역 이름(팀 결정 A1: 위치는 구역 이름만). 받기 전에는 '구역 확인 중'이다.
  // 현장 현황을 보는 동안에는 현황이 받은 작업자 목록을 쓰고, 다른 탭에서는 SOS가 있을 때만 직접 받는다
  // (현황과 같은 목록을 15초마다 두 번 받지 않게, PR #165 2차 리뷰).
  const onDashboard = zoneReady && tab === 'dashboard';
  const [dashboardWorkers, setDashboardWorkers] = useState<Worker[] | null>(null);
  const sosUsers = [...new Set(openSos.map((a) => a.userId))].sort((a, b) => a - b).join(',');
  const { data: polledSosZones } = usePolling(
    async () => {
      if (!sosUsers || onDashboard) return null;
      const workers = await api<Worker[]>('GET', '/api/manager/workers');
      return new Map(workers.map((w) => [w.userId, w.zoneName]));
    },
    ALERT_WATCH_MS,
    // 알림 처리 새로고침(refreshKey)과는 묶지 않는다. 새 SOS가 오면 SOS 목록이 바뀐 것과 새로고침이 겹쳐 같은 요청이 두 번
    // 나가고, 서버가 느리면 늦은 쪽만 반영돼 구역 이름이 늦게 채워진다.
    [sosUsers, onDashboard],
  );
  const dashboardZones = useMemo(
    () => (dashboardWorkers ? new Map(dashboardWorkers.map((w) => [w.userId, w.zoneName])) : null),
    [dashboardWorkers],
  );
  const sosZones = onDashboard ? dashboardZones : polledSosZones;
  // 목록에 아직 없는 작업자(목록을 받은 뒤 생긴 SOS)는 다음 목록까지 '구역 확인 중'이다(새 알림이 오면 목록도 다시 받음).
  const sosZoneText = (userId: number) =>
    sosZones?.has(userId) ? (sosZones.get(userId) ?? '구역 없음') : '구역 확인 중';

  /** 위험 알림 탭으로 간다. [preset]이 있으면 그 필터로 새로 연다(현황의 '오늘 대응 완료 보기'). */
  const goAlerts = (preset?: AlertsPreset) => {
    setAlertsPreset(preset ?? null);
    setAlertsKey((k) => k + 1);
    goTab('alerts');
  };

  return (
    <div className="shell">
      <Sidebar
        items={TABS}
        active={tab}
        onSelect={(key) =>
          // 현황에서 넘겨받은 필터로 위험 알림을 보는 중에 메뉴 '위험 알림'을 다시 누르면 필터 없이 새로 연다
          // (탭을 떠나지 않으면 위 effect가 지우지 않음, PR #165 2차 리뷰). 직접 고른 필터는 그대로 둔다.
          key === 'alerts' && tab === 'alerts' && alertsPreset ? goAlerts() : goTab(key)
        }
        openCount={openCount}
        name={name}
        managedZoneName={me ? me.managedZoneName : undefined}
        onOpenManagedZone={() => setZoneDialogOpen(true)}
        onLogout={onLogout}
      />

      <div className="shell-main">
        {fresh.length > 0 && (
          <div className={`fresh-bar ${fresh.some((a) => a.urgent) ? 'fresh-urgent' : ''}`}>
            {fresh.map((alert) => (
              <button key={alert.alertId} className="fresh-item" onClick={() => setOpenAlertId(alert.alertId)}>
                새 알림 · {alert.workerName} · {reasonLabel(alert.reasonCode)}
              </button>
            ))}
            <button className="icon-button" onClick={() => setFresh([])} aria-label="띠 닫기">
              ✕
            </button>
          </div>
        )}

        <main className="content">
          {/* 위쪽 흰 줄 없이 제목 줄 오른쪽에 소리 켜기·시계를 둔다(HALO 시안, 2026-12-02). */}
          <header className="top">
            <div className="top-left">
              {sound === 'off' && (
                // 누르는 것 자체가 사용자 동작이라 useAlertSound의 pointerdown이 소리를 켠다.
                <button className="button sound-off" title="브라우저가 알림음을 막고 있어요. 누르면 새 알림 때 소리가 납니다">
                  <Icon name="soundOff" />
                  소리 켜기
                </button>
              )}
            </div>
            <Clock />
          </header>
          {openSos.length > 0 && (
            <section className="sos-banner" aria-label="긴급 SOS">
              <div className="sos-message" role="alert">
                <Icon name="warning" />
                <div>
                  <strong>
                    SOS 요청 수신{openSos.length > 1 ? ` · ${openSos.length}건 미확인` : ''}
                  </strong>
                  <p>
                    {openSos[0].workerName} · {sosZoneText(openSos[0].userId)} ·{' '}
                    {formatTime(openSos[0].receivedAt)}
                  </p>
                </div>
              </div>
              <button className="sos-banner-button" onClick={() => setOpenAlertId(openSos[0].alertId)}>
                SOS 상세 보기
              </button>
            </section>
          )}
          {!zoneReady ? (
            <p className="muted">불러오는 중…</p>
          ) : tab === 'dashboard' ? (
            <DashboardTab
              zones={zones}
              zoneId={zoneValue}
              onZoneChange={setZoneId}
              managedZoneId={me?.managedZoneId ?? null}
              onOpenAlert={setOpenAlertId}
              onOpenWorker={setOpenWorkerId}
              onGoAlerts={goAlerts}
              onGoWorkers={() => goTab('workers')}
              onZonesStale={loadZones}
              openAlerts={openAlerts?.items ?? null}
              openError={openError}
              openSettled={openSettled}
              onWorkers={setDashboardWorkers}
              onRefresh={bumpRefresh}
            />
          ) : tab === 'workers' ? (
            <WorkersTab
              zones={zones}
              zoneId={zoneValue}
              onZoneChange={setZoneId}
              onOpenWorker={setOpenWorkerId}
              onOpenAlert={setOpenAlertId}
              refreshKey={refreshKey}
            />
          ) : tab === 'alerts' ? (
            <AlertsTab
              key={alertsKey}
              preset={alertsPreset}
              openAlerts={openAlerts?.items ?? null}
              onOpenAlert={setOpenAlertId}
              refreshKey={refreshKey}
            />
          ) : tab === 'records' ? (
            <RecordsTab zones={zones} refreshKey={refreshKey} />
          ) : (
            <ScheduleTab zones={zones} onZonesChanged={loadZones} />
          )}
          <footer className="privacy-foot">
            <Icon name="lock" />
            생체 수치는 작업자 휴대폰에만 저장됩니다.
          </footer>
        </main>
      </div>

      {zoneDialogOpen && (
        <ManagedZoneDialog me={me} zones={zones} onSaved={onManagedZoneSaved} onClose={() => setZoneDialogOpen(false)} />
      )}
      {openWorkerId !== null && (
        <WorkerDetail userId={openWorkerId} onClose={() => setOpenWorkerId(null)} onOpenAlert={setOpenAlertId} />
      )}
      {openAlertId !== null && (
        <AlertDetail alertId={openAlertId} onClose={() => setOpenAlertId(null)} onChanged={bumpRefresh} />
      )}
    </div>
  );
}

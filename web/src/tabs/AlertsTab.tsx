// '위험 알림' 탭(HALO 시안 dashboard_alert.png, 2026-12-01). 왼쪽은 월 달력, 오른쪽은 고른 날짜의 알림 카드다.
// - 달력 칸에는 그날 알림을 처리 단계별 건수로 보인다: SOS(아직 닫히지 않은 SOS), 확인 필요, 대응 중, 종료(대응 완료·
//   자동 해제·작업자 취소). 종료는 시안에 없지만, 지난 날짜에 알림이 있었는지 보이게 더했다.
// - 15초마다, 그리고 알림을 처리할 때마다 보고 있는 달의 알림을 모두 다시 받는다. 일부만 옛 상태로 남으면 이미 처리된
//   알림이 '확인 필요'로 보여 다른 관리자가 다시 처리하려다 409를 받기 때문이다(PR #142 리뷰).
// - 날짜는 서버 수신 시각(receivedAt)의 한국 날짜다. 서버 기간 조회(from 이상 to 미만)도 수신 시각 기준이다.
// - 처리 단계 필터와 CSV 저장은 시안에 없지만 그대로 둔다(7단계 기능, 2026-12-01 결정). CSV는 보고 있는 달을 저장하고,
//   처리 단계를 골랐으면 파일 이름에 붙인다(PR #229 리뷰 3).
// - 보고 있는 달 밖에 아직 처리되지 않은 알림(확인 필요·대응 중)이 있으면 달력 위에 달별로 알리고 누르면 그 달로 간다.
//   확인 필요는 SOS 띠·현장 현황에도 보이지만, 대응 중은 그 달을 열어야만 보였기 때문이다(PR #229 리뷰 2).

import { useState } from 'react';
import { allAlerts, api, query } from '../api';
import { ErrorBox } from '../components';
import { Icon, type IconName } from '../icons';
import type { Alert, AlertPage, AlertStatus } from '../types';
import { ALERT_STATUS_LABELS, isClosed, MAX_PAGE_SIZE, reasonLabel, RESOLUTION_LABELS } from '../types';
import {
  downloadCsv,
  errorText,
  formatFull,
  formatHourMinute,
  kstDateOf,
  kstDayStartIso,
  todayKst,
  usePolling,
  weekdayOf,
} from '../util';

/** 달력 새로고침 주기. */
const REFRESH_MS = 15_000;
/** 한 달에 받는 최대 쪽 수(200건씩). 넘으면 최근 알림만 보이고 안내한다. */
const MONTH_MAX_PAGES = 10;
/** CSV에 담는 최대 줄 수. 넘으면 여기서 멈추고 알려 준다. */
const CSV_MAX_ROWS = 5000;
/** 요일 이름(일요일부터). */
const WEEKDAYS = ['일', '월', '화', '수', '목', '금', '토'];

/** "2026-11"에 [delta]달을 더한다. */
function addMonths(month: string, delta: number): string {
  const [year, mon] = month.split('-').map(Number);
  const date = new Date(Date.UTC(year, mon - 1 + delta, 1));
  return `${date.getUTCFullYear()}-${String(date.getUTCMonth() + 1).padStart(2, '0')}`;
}

/** 그 달의 날짜 수. */
function daysInMonth(month: string): number {
  const [year, mon] = month.split('-').map(Number);
  return new Date(Date.UTC(year, mon, 0)).getUTCDate();
}

/** "2026-11-27"을 "11월 27일 금요일"로. */
function dayTitle(date: string): string {
  const [, mon, day] = date.split('-').map(Number);
  return `${mon}월 ${day}일 ${WEEKDAYS[weekdayOf(date)]}요일`;
}

/** 그 달의 서버 조회 기간(1일 0시 이상, 다음 달 1일 0시 미만, 한국 시간). */
function monthRange(month: string) {
  return { from: kstDayStartIso(`${month}-01`), to: kstDayStartIso(`${addMonths(month, 1)}-01`) };
}

/** 날짜 하나의 처리 단계별 건수. 닫히지 않은 SOS는 확인 필요·대응 중에 넣지 않고 따로 센다. */
interface DayCounts {
  sos: number;
  open: number;
  acknowledged: number;
  closed: number;
}

/** 알림을 수신 날짜별로 센다. */
function countByDay(items: Alert[]): Map<string, DayCounts> {
  const days = new Map<string, DayCounts>();
  for (const alert of items) {
    const date = kstDateOf(alert.receivedAt);
    const counts = days.get(date) ?? { sos: 0, open: 0, acknowledged: 0, closed: 0 };
    if (isClosed(alert.alertStatus)) counts.closed++;
    else if (alert.urgent) counts.sos++;
    else if (alert.alertStatus === 'OPEN') counts.open++;
    else counts.acknowledged++;
    days.set(date, counts);
  }
  return days;
}

/** 날짜 칸 배지(종류, 이름, 건수). 0건은 뺀다. */
function dayBadges(counts: DayCounts | undefined): { tone: string; label: string; count: number }[] {
  if (!counts) return [];
  return [
    { tone: 'sos', label: 'SOS', count: counts.sos },
    { tone: 'open', label: '확인 필요', count: counts.open },
    { tone: 'ack', label: '대응 중', count: counts.acknowledged },
    { tone: 'closed', label: '종료', count: counts.closed },
  ].filter((badge) => badge.count > 0);
}

/** 보고 있는 달 밖의 처리 안 된 알림 한 달치. [alerts]는 그 달의 알림이고 [counts]는 안내에 보일 건수다. */
interface OtherMonth {
  month: string;
  alerts: Alert[];
  counts: DayCounts;
}

/**
 * 확인 필요(App이 받음)와 대응 중(이 탭이 받음) 목록을 합친다. 둘은 따로 받으므로 '확인'한 직후에는 같은 알림이
 * 양쪽에 있을 수 있어, 번호로 거르고 겹치면 대응 중 쪽을 남긴다(PR #232 리뷰).
 */
function mergeUnclosed(open: Alert[], acknowledged: Alert[]): Alert[] {
  const byId = new Map<number, Alert>();
  for (const alert of open) byId.set(alert.alertId, alert);
  for (const alert of acknowledged) byId.set(alert.alertId, alert);
  return [...byId.values()];
}

/** 보고 있는 달([month]) 밖의 알림을 달별로 묶는다(최근 달 먼저). */
function otherMonths(items: Alert[], month: string): OtherMonth[] {
  const months = new Map<string, Alert[]>();
  for (const alert of items) {
    const key = kstDateOf(alert.receivedAt).slice(0, 7);
    if (key === month) continue;
    months.set(key, [...(months.get(key) ?? []), alert]);
  }
  return [...months.entries()]
    .map(([key, alerts]) => {
      const counts: DayCounts = { sos: 0, open: 0, acknowledged: 0, closed: 0 };
      for (const day of countByDay(alerts).values()) {
        counts.sos += day.sos;
        counts.open += day.open;
        counts.acknowledged += day.acknowledged;
      }
      return { month: key, alerts, counts };
    })
    .sort((a, b) => b.month.localeCompare(a.month));
}

/** 카드 순서: 닫히지 않은 SOS → 확인 필요 → 대응 중 → 종료, 같은 단계는 최신 먼저. */
function rank(alert: Alert): number {
  if (isClosed(alert.alertStatus)) return 3;
  if (alert.urgent) return 0;
  return alert.alertStatus === 'OPEN' ? 1 : 2;
}

/** 카드 색. */
function tone(alert: Alert): string {
  if (isClosed(alert.alertStatus)) return 'closed';
  if (alert.urgent) return 'sos';
  return alert.alertStatus === 'OPEN' ? 'open' : 'ack';
}

/** 사유별 아이콘(SOS는 글자 배지라 없음). */
function reasonIcon(code: string): IconName {
  switch (code) {
    case 'VITAL_ANOMALY':
      return 'warning';
    case 'LOW_BATTERY':
      return 'battery';
    case 'PHONE_OFFLINE':
      return 'phoneOff';
    default:
      return 'watch';
  }
}

/** 보고 있는 달의 알림. truncated면 MONTH_MAX_PAGES쪽을 넘어 오래된 알림이 빠졌다. */
interface MonthAlerts {
  items: Alert[];
  truncated: boolean;
}

export function AlertsTab({
  preset,
  openAlerts,
  onOpenAlert,
  refreshKey,
}: {
  /** 처음 필터(현황의 '오늘 대응 완료 보기' 등). from 날짜를 고른 채로 연다. App이 key를 바꿔 새로 연다. */
  preset?: { status: AlertStatus | ''; from: string } | null;
  /** App이 15초마다 받는 '확인 필요' 알림 전체(같은 목록을 두 번 받지 않게 넘겨받음). 받기 전이면 null. */
  openAlerts: Alert[] | null;
  onOpenAlert: (alertId: number) => void;
  refreshKey: number;
}) {
  const today = todayKst();
  const [status, setStatus] = useState<AlertStatus | ''>(preset?.status ?? '');
  const [selected, setSelected] = useState(() => preset?.from || today);
  const [month, setMonth] = useState(() => selected.slice(0, 7));
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  /** 달을 옮긴다. 이번 달이면 오늘을, 아니면 1일을 고른다. */
  const goMonth = (next: string) => {
    setMonth(next);
    setSelected(next === today.slice(0, 7) ? today : `${next}-01`);
  };

  // 보고 있는 달의 알림을 모두 받는다. 받는 사이 새 알림이 와서 쪽 경계가 밀려도 같은 알림이 두 번 보이지 않게 번호로 거른다.
  const { data, error } = usePolling(
    async (): Promise<MonthAlerts> => {
      const items: Alert[] = [];
      const ids = new Set<number>();
      let cursor: number | null = null;
      let pages = 0;
      do {
        const page: AlertPage = await api<AlertPage>(
          'GET',
          `/api/manager/alerts${query({ status, ...monthRange(month), size: MAX_PAGE_SIZE, cursor })}`,
        );
        for (const alert of page.items) {
          if (!ids.has(alert.alertId)) {
            ids.add(alert.alertId);
            items.push(alert);
          }
        }
        cursor = page.nextCursor;
        pages++;
      } while (cursor !== null && pages < MONTH_MAX_PAGES);
      return { items, truncated: cursor !== null };
    },
    REFRESH_MS,
    [month, status],
    refreshKey,
  );

  // '대응 중' 알림 전체. 확인 필요(openAlerts)와 합쳐 보고 있는 달 밖의 처리 안 된 알림을 찾는다.
  const { data: acknowledged } = usePolling(() => allAlerts('ACKNOWLEDGED'), REFRESH_MS, [], refreshKey);
  const elsewhere = otherMonths(mergeUnclosed(openAlerts ?? [], acknowledged ?? []), month);

  /**
   * 다른 달로 가서 가장 최근 알림 날짜를 고른다. 처리 단계 필터는 그 달 알림의 실제 처리 단계로 판단해, 맞는 알림이
   * 있으면 두고 그중 가장 최근 날짜를 고르며, 없으면 푼다(SOS 건수는 확인 필요·대응 중을 함께 세므로 건수로 판단하면
   * 필터가 남아 빈 날짜가 열림, PR #232 리뷰).
   */
  const goOtherMonth = (other: OtherMonth) => {
    const matching = status === '' ? [] : other.alerts.filter((alert) => alert.alertStatus === status);
    if (status !== '' && matching.length === 0) setStatus('');
    const targets = matching.length > 0 ? matching : other.alerts;
    const latest = targets.map((alert) => kstDateOf(alert.receivedAt)).reduce((a, b) => (b > a ? b : a));
    setMonth(other.month);
    setSelected(latest);
  };

  const counts = countByDay(data?.items ?? []);
  const dayAlerts = (data?.items ?? [])
    .filter((alert) => kstDateOf(alert.receivedAt) === selected)
    .sort((a, b) => rank(a) - rank(b) || b.receivedAt.localeCompare(a.receivedAt));

  /** 보고 있는 달·처리 단계의 알림을 모두 받아 CSV로 저장한다(폰 manager_csv.dart와 같은 열). */
  const exportCsv = async () => {
    setBusy(true);
    setNotice(null);
    try {
      const all: Alert[] = [];
      let cursor: number | null = null;
      do {
        const page: AlertPage = await api<AlertPage>(
          'GET',
          `/api/manager/alerts${query({ status, ...monthRange(month), size: MAX_PAGE_SIZE, cursor })}`,
        );
        all.push(...page.items);
        cursor = page.nextCursor;
      } while (cursor !== null && all.length < CSV_MAX_ROWS);
      downloadCsv(
        `알림처리기록_${month}${status ? `_${ALERT_STATUS_LABELS[status].replace(/\s/g, '')}` : ''}.csv`,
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
      if (cursor !== null) setNotice(`${CSV_MAX_ROWS}건까지만 저장했어요.`);
    } catch (e) {
      setNotice(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  // 달력 칸: 1일 앞의 빈칸 + 날짜 + 마지막 주를 채우는 빈칸.
  const [year, mon] = month.split('-').map(Number);
  const leading = weekdayOf(`${month}-01`);
  const total = daysInMonth(month);
  const cells: (string | null)[] = [
    ...Array<null>(leading).fill(null),
    ...Array.from({ length: total }, (_, i) => `${month}-${String(i + 1).padStart(2, '0')}`),
  ];
  while (cells.length % 7 !== 0) cells.push(null);

  return (
    <div className="tab al">
      <div className="tab-head">
        <h1>위험 알림</h1>
      </div>
      {/* 태블릿·폰에서는 툴팁이 보이지 않으므로 저장 화면에 한 줄로 둔다(step-plan "CSV 저장", PR #252 리뷰 1). */}
      <p className="muted small">저장한 CSV에는 작업자 이름이 들어 있습니다. 팀 밖으로 보내지 말고, 과제가 끝나면 지워 주세요.</p>
      <ErrorBox text={error ?? notice} />
      {data?.truncated && (
        <p className="muted small">
          이 달 알림이 {MONTH_MAX_PAGES * MAX_PAGE_SIZE}건을 넘어 최근 {MONTH_MAX_PAGES * MAX_PAGE_SIZE}건만 보여요. 처리 단계를 골라 좁혀 주세요.
        </p>
      )}

      {/* 시안처럼 다른 달 안내와 처리 단계·CSV 저장을 한 줄 띠에 둔다. 다른 달 안내가 없으면 띠 색을 빼고 도구만 오른쪽에 둔다. */}
      <div className={`al-bar${elsewhere.length > 0 ? ' has-notice' : ''}`}>
        {elsewhere.length > 0 && (
          <div className="al-elsewhere" role="status">
            <span>다른 달에 처리되지 않은 알림이 있어요</span>
            {elsewhere.map((other) => {
              const [otherYear, otherMon] = other.month.split('-').map(Number);
              const summary = dayBadges(other.counts)
                .map((b) => `${b.label} ${b.count}건`)
                .join(' · ');
              return (
                <button key={other.month} className="al-elsewhere-button" onClick={() => goOtherMonth(other)}>
                  {otherYear !== year ? `${otherYear}년 ` : ''}
                  {otherMon}월 · {summary}
                  <Icon name="chevronRight" />
                </button>
              );
            })}
          </div>
        )}
        <div className="tab-tools al-bar-tools">
          <select className="select" value={status} onChange={(e) => setStatus(e.target.value as AlertStatus | '')} aria-label="처리 단계">
            <option value="">모든 단계</option>
            {(Object.keys(ALERT_STATUS_LABELS) as AlertStatus[]).map((value) => (
              <option key={value} value={value}>
                {ALERT_STATUS_LABELS[value]}
              </option>
            ))}
          </select>
          <button
            className="button"
            disabled={busy}
            onClick={exportCsv}
            title="저장한 CSV에는 작업자 이름이 들어 있습니다. 팀 밖으로 보내지 말고, 과제가 끝나면 지워 주세요."
          >
            {mon}월 CSV 저장
          </button>
        </div>
      </div>

      <div className="al-grid">
        <section className="al-panel al-calendar" aria-label="알림 달력">
          <div className="al-cal-head">
            <button className="al-nav" onClick={() => goMonth(addMonths(month, -1))} aria-label="이전 달">
              <Icon name="chevronLeft" />
            </button>
            <h2 aria-live="polite">
              {year}년 {mon}월
            </h2>
            <button className="al-nav" onClick={() => goMonth(addMonths(month, 1))} aria-label="다음 달">
              <Icon name="chevronRight" />
            </button>
            <button
              className="al-today"
              onClick={() => {
                setMonth(today.slice(0, 7));
                setSelected(today);
              }}
            >
              오늘
            </button>
            {!data && !error && <span className="muted small">불러오는 중…</span>}
          </div>
          <div className="al-cal">
            {WEEKDAYS.map((name, i) => (
              <div key={name} className={`al-weekday ${i === 0 ? 'sun' : i === 6 ? 'sat' : ''}`} aria-hidden="true">
                {name}
              </div>
            ))}
            {cells.map((date, index) => {
              if (!date) return <div key={`blank-${index}`} className="al-day blank" />;
              const badges = dayBadges(counts.get(date));
              const weekday = index % 7;
              const day = Number(date.slice(8));
              const label = `${mon}월 ${day}일${badges.map((b) => `, ${b.label} ${b.count}건`).join('')}`;
              return (
                <button
                  key={date}
                  className={`al-day ${weekday === 0 ? 'sun' : weekday === 6 ? 'sat' : ''} ${date === today ? 'today' : ''}`}
                  aria-pressed={date === selected}
                  aria-label={label}
                  onClick={() => setSelected(date)}
                >
                  <span className="al-day-num">{day}</span>
                  {badges.map((badge) => (
                    <span key={badge.tone} className={`al-count ${badge.tone}`}>
                      <span className="al-count-label">{badge.label}</span>
                      <span className="al-count-num">
                        {badge.count}
                        <span className="al-count-unit">건</span>
                      </span>
                    </span>
                  ))}
                </button>
              );
            })}
          </div>
        </section>

        <section className="al-panel al-day-panel" aria-label="고른 날짜의 알림">
          <h2>{dayTitle(selected)}</h2>
          {!data ? (
            !error && <p className="muted">불러오는 중…</p>
          ) : dayAlerts.length === 0 ? (
            <div className="al-empty">{status ? `${ALERT_STATUS_LABELS[status]} 알림이 없어요` : '알림이 없어요'}</div>
          ) : (
            <ul className="al-cards">
              {dayAlerts.map((alert) => (
                <li key={alert.alertId}>
                  <button className={`al-card ${tone(alert)}`} onClick={() => onOpenAlert(alert.alertId)}>
                    <span className="al-card-head">
                      {alert.urgent ? <span className="al-sos-pill">SOS</span> : <Icon name={reasonIcon(alert.reasonCode)} className="ico al-card-icon" />}
                      <strong>{reasonLabel(alert.reasonCode)}</strong>
                      <span className={`al-state ${tone(alert)}`}>{ALERT_STATUS_LABELS[alert.alertStatus]}</span>
                    </span>
                    <span className="al-card-rows">
                      <span>작업자</span>
                      <b>{alert.workerName}</b>
                      <span>수신 시각</span>
                      <b>{formatHourMinute(alert.receivedAt)}</b>
                      {(alert.resolvedByName ?? alert.acknowledgedByName) && (
                        <>
                          <span>처리자</span>
                          <b>{alert.resolvedByName ?? alert.acknowledgedByName}</b>
                        </>
                      )}
                    </span>
                  </button>
                </li>
              ))}
            </ul>
          )}
        </section>
      </div>
    </div>
  );
}

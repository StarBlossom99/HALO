// '근무 시간표' 탭. 폰 schedule_tab·zone_manage_screen과 같은 일을 한다.
// HALO 메뉴(2026-11-25)에 맞춰 옛 '설정' 탭을 나눴다. 담당 구역은 사이드바 아래쪽 창(ManagedZoneDialog)으로 옮겼다.
// - 근무 시간표: 날짜·구역별 작업 n분·휴식 m분. 오늘·앞으로의 날짜만 넣을 수 있고, 근무 중에 바꾼 값은 다음 근무 시작부터 쓴다.
//   HALO 시안의 시간표 화면은 보류 중이라(구역 선택이 없음) 지금은 기존 화면을 그대로 둔다.
// - 근무 구역 관리: 추가, 이름·순서 바꾸기, 사용 끄기·켜기. 지우지는 않는다(지난 근무 기록이 구역을 가리킴).
//   시간표를 구역별로 넣으므로 같은 화면에 둔다.

import { useState } from 'react';
import { api, query } from '../api';
import { Empty, ErrorBox, ZoneSelect } from '../components';
import type { Schedule, Zone } from '../types';
import { SCHEDULE_RULES } from '../types';
import { addDays, errorText, formatDateTime, todayKst, usePolling } from '../util';

/** 작업 시간 선택지(30~110분, 10분 단위). */
const WORK_OPTIONS = Array.from(
  { length: (SCHEDULE_RULES.maxWork - SCHEDULE_RULES.minWork) / SCHEDULE_RULES.workStep + 1 },
  (_, i) => SCHEDULE_RULES.minWork + i * SCHEDULE_RULES.workStep,
);
/** 휴식 시간 선택지(10~30분, 5분 단위. 서버도 5분 단위만 받는다, C-10). */
const BREAK_OPTIONS = Array.from(
  { length: (SCHEDULE_RULES.maxBreak - SCHEDULE_RULES.minBreak) / SCHEDULE_RULES.breakStep + 1 },
  (_, i) => SCHEDULE_RULES.minBreak + i * SCHEDULE_RULES.breakStep,
);

/** 분을 "1시간 40분"처럼. */
function minutesText(minutes: number): string {
  const hours = Math.floor(minutes / 60);
  const rest = minutes % 60;
  if (hours === 0) return `${rest}분`;
  return rest === 0 ? `${hours}시간` : `${hours}시간 ${rest}분`;
}

export function ScheduleTab({ zones, onZonesChanged }: { zones: Zone[]; onZonesChanged: () => void }) {
  return (
    <div className="tab">
      <div className="tab-head">
        <h1>근무 시간표</h1>
      </div>
      <SchedulesCard zones={zones} />
      <ZonesCard zones={zones} onChanged={onZonesChanged} />
    </div>
  );
}

/** 구역 목록과 추가·수정. */
function ZonesCard({ zones, onChanged }: { zones: Zone[]; onChanged: () => void }) {
  const [newName, setNewName] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  // 이름을 고치는 중인 구역 번호와 입력값.
  const [editingId, setEditingId] = useState<number | null>(null);
  const [editName, setEditName] = useState('');

  /** 서버 호출 하나를 감싼다(오류 표시·목록 다시 불러오기). */
  const run = async (action: () => Promise<unknown>) => {
    setBusy(true);
    setError(null);
    try {
      await action();
      onChanged();
      return true;
    } catch (e) {
      setError(errorText(e));
      return false;
    } finally {
      setBusy(false);
    }
  };

  /** 새 구역을 맨 뒤 순서로 더한다. */
  const create = async () => {
    const name = newName.trim();
    if (!name) return;
    const nextOrder = zones.reduce((max, z) => Math.max(max, z.sortOrder), 0) + 1;
    if (await run(() => api('POST', '/api/manager/zones', { zoneName: name, sortOrder: nextOrder }))) setNewName('');
  };

  /**
   * 이웃한 구역과 순서를 바꾼다. 순서 값이 겹치거나 비어 있을 수 있어, 바꾼 목록 전체를 1부터 다시 매기고
   * 값이 달라진 구역만 서버에 보낸다.
   */
  const move = (index: number, delta: -1 | 1) => {
    const target = index + delta;
    if (target < 0 || target >= zones.length) return;
    const reordered = [...zones];
    [reordered[index], reordered[target]] = [reordered[target], reordered[index]];
    run(async () => {
      for (const [position, zone] of reordered.entries()) {
        if (zone.sortOrder !== position + 1) {
          await api('PATCH', `/api/manager/zones/${zone.zoneId}`, { sortOrder: position + 1 });
        }
      }
    });
  };

  return (
    <section className="card">
      <h2>근무 구역 관리</h2>
      <p className="muted small">
        작업자는 근무 시작 설문에서 사용 중인 구역 하나를 골라요. 지난 근무 기록이 구역을 가리키므로 지우지 않고 '사용 안 함'으로 꺼요.
      </p>
      <ErrorBox text={error} />
      {zones.length === 0 ? (
        <Empty text="구역이 없어요" />
      ) : (
        <table className="table">
          <thead>
            <tr>
              <th>순서</th>
              <th>이름</th>
              <th>사용</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {zones.map((zone, index) => (
              <tr key={zone.zoneId} className={zone.active ? '' : 'row-muted'}>
                <td className="nowrap">
                  <button className="icon-button" disabled={busy || index === 0} onClick={() => move(index, -1)} aria-label="위로">
                    ▲
                  </button>
                  <button
                    className="icon-button"
                    disabled={busy || index === zones.length - 1}
                    onClick={() => move(index, 1)}
                    aria-label="아래로"
                  >
                    ▼
                  </button>
                </td>
                <td>
                  {editingId === zone.zoneId ? (
                    <span className="row">
                      <input className="input" maxLength={50} value={editName} onChange={(e) => setEditName(e.target.value)} />
                      <button
                        className="button"
                        disabled={busy || editName.trim() === ''}
                        onClick={async () => {
                          if (await run(() => api('PATCH', `/api/manager/zones/${zone.zoneId}`, { zoneName: editName.trim() })))
                            setEditingId(null);
                        }}
                      >
                        저장
                      </button>
                      <button className="button" onClick={() => setEditingId(null)}>
                        취소
                      </button>
                    </span>
                  ) : (
                    zone.zoneName
                  )}
                </td>
                <td>{zone.active ? '사용 중' : '사용 안 함'}</td>
                <td className="nowrap">
                  <button
                    className="button"
                    disabled={busy}
                    onClick={() => {
                      setEditingId(zone.zoneId);
                      setEditName(zone.zoneName);
                    }}
                  >
                    이름 바꾸기
                  </button>{' '}
                  <button
                    className="button"
                    disabled={busy}
                    onClick={() => run(() => api('PATCH', `/api/manager/zones/${zone.zoneId}`, { active: !zone.active }))}
                  >
                    {zone.active ? '사용 끄기' : '다시 사용'}
                  </button>
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      <div className="row">
        <input
          className="input"
          placeholder="새 구역 이름"
          maxLength={50}
          value={newName}
          onChange={(e) => setNewName(e.target.value)}
          onKeyDown={(e) => e.key === 'Enter' && create()}
        />
        <button className="button button-primary" disabled={busy || newName.trim() === ''} onClick={create}>
          구역 추가
        </button>
      </div>
    </section>
  );
}

/** 근무 시간표 보기·입력. */
function SchedulesCard({ zones }: { zones: Zone[] }) {
  const today = todayKst();
  // 입력값: 날짜(오늘 이후), 구역(null = 전체), 작업·휴식 분.
  const [date, setDate] = useState(today);
  const [zoneId, setZoneId] = useState<number | null>(null);
  const [workMinutes, setWorkMinutes] = useState(100);
  const [breakMinutes, setBreakMinutes] = useState(20);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  // 지난 7일 ~ 앞으로 30일의 입력값. 입력하지 않은 날은 직전 날짜 값을 쓰므로 지난 값도 같이 보여 준다.
  const { data, error, reload } = usePolling(
    () => api<Schedule[]>('GET', `/api/manager/schedules${query({ from: addDays(today, -7), to: addDays(today, 30) })}`),
    60_000,
    [today],
  );

  /** 입력값을 저장한다. 같은 날짜·구역에 새 행이 더해지고 최신 값이 쓰인다. */
  const save = async () => {
    setBusy(true);
    setNotice(null);
    try {
      await api('PUT', `/api/manager/schedules/${date}`, { zoneId, workMinutes, breakMinutes });
      setNotice('저장했어요. 근무 중인 작업자는 다음 근무 시작부터 새 값을 써요.');
      reload();
    } catch (e) {
      setNotice(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  /** 구역 번호를 이름으로. null은 전체 값이다. */
  const zoneName = (id: number | null) => (id === null ? '전체' : zones.find((z) => z.zoneId === id)?.zoneName ?? `구역 ${id}`);

  return (
    <section className="card">
      <h2>근무 시간표</h2>
      <p className="muted small">
        작업 {SCHEDULE_RULES.minWork}~{SCHEDULE_RULES.maxWork}분(10분 단위), 휴식 {SCHEDULE_RULES.minBreak}~{SCHEDULE_RULES.maxBreak}분(5분 단위)이에요.
        작업자는 고른 구역의 값을 쓰고, 없으면 전체 값을, 그것도 없으면 기본값(50분 / 10분)을 써요. 입력하지 않은 날은 직전 날짜 값을 써요.
        점심은 근무 시작 4시간 뒤부터 1시간이에요.
      </p>
      <div className="row wrap">
        <input className="input" type="date" min={today} value={date} onChange={(e) => setDate(e.target.value)} aria-label="날짜" />
        <ZoneSelect zones={zones.filter((z) => z.active)} value={zoneId} onChange={setZoneId} allLabel="전체 구역" />
        <label className="row">
          작업
          <select className="select" value={workMinutes} onChange={(e) => setWorkMinutes(Number(e.target.value))}>
            {WORK_OPTIONS.map((m) => (
              <option key={m} value={m}>
                {minutesText(m)}
              </option>
            ))}
          </select>
        </label>
        <label className="row">
          휴식
          <select className="select" value={breakMinutes} onChange={(e) => setBreakMinutes(Number(e.target.value))}>
            {BREAK_OPTIONS.map((m) => (
              <option key={m} value={m}>
                {m}분
              </option>
            ))}
          </select>
        </label>
        <button className="button button-primary" disabled={busy || date < today} onClick={save}>
          저장
        </button>
      </div>
      <ErrorBox text={error ?? notice} />
      {!data ? (
        !error && <p className="muted">불러오는 중…</p>
      ) : data.length === 0 ? (
        <Empty text="최근·앞으로 입력한 시간표가 없어요 (기본값 50분 / 10분)" />
      ) : (
        <table className="table">
          <thead>
            <tr>
              <th>날짜</th>
              <th>구역</th>
              <th>작업 / 휴식</th>
              <th>입력</th>
            </tr>
          </thead>
          <tbody>
            {[...data]
              .sort((a, b) => b.workDate.localeCompare(a.workDate) || (a.zoneId ?? -1) - (b.zoneId ?? -1))
              .map((s) => (
                <tr key={s.scheduleId} className={s.workDate < today ? 'row-muted' : ''}>
                  <td>
                    {s.workDate}
                    {s.workDate === today ? ' (오늘)' : ''}
                  </td>
                  <td>{zoneName(s.zoneId)}</td>
                  <td>
                    {minutesText(s.workMinutes)} / {s.breakMinutes}분
                  </td>
                  <td className="muted small">
                    {s.createdByName ?? '-'} · {formatDateTime(s.createdAt)}
                  </td>
                </tr>
              ))}
          </tbody>
        </table>
      )}
    </section>
  );
}

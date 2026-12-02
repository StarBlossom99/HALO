// '근무 시간표' 탭(HALO 시안 work_table.png, 2026-12-01). 폰 schedule_tab과 같은 일을 한다.
// - 날짜·구역을 고르면 그날 작업자가 쓸 값(현재 적용값)을 보이고, 오른쪽에서 새 값을 저장한다.
//   오늘·앞으로의 날짜만 저장할 수 있고, 근무 중에 바꾼 값은 다음 근무 시작부터 쓴다(서버 ScheduleService.put).
// - 현재 적용값은 서버 ScheduleService.forWorker와 같은 규칙으로 웹에서 고른다: 그날까지의 가장 최근 구역 값과 전체 값 중
//   날짜가 늦은 쪽(같은 날이면 구역 값), 둘 다 없으면 기본값. 조회 API가 366일까지만 주므로 1년 넘게 입력이 없으면
//   기본값으로 보인다(서버는 더 옛 값을 쓸 수 있음).
// - 시안처럼 위쪽 탭으로 '시간표 설정'과 '근무 구역 관리'를 나눈다. 구역 관리는 PR #229에서 뺐다가 같은 날 되살렸다
//   (2026-12-01, 폰 관리자 화면과 같은 기능을 둔다는 팀 결정). 시안의 '최근 저장 이력'은 넣지 않는다(2026-12-01 결정).
// - 근무 구역 관리: 추가, 이름·순서 바꾸기, 사용 끄기·켜기. 지우지는 않는다(지난 근무 기록이 구역을 가리킴).

import { useEffect, useState } from 'react';
import { api, query } from '../api';
import { Empty, ErrorBox, ZoneSelect } from '../components';
import type { Schedule, Zone } from '../types';
import { SCHEDULE_RULES } from '../types';
import { addDays, errorText, todayKst, usePolling } from '../util';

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
/** 아무것도 입력하지 않았을 때의 기본값(서버 DEFAULT_WORK_MINUTES·DEFAULT_BREAK_MINUTES, 2026-11-16). */
const DEFAULT_SCHEDULE = { workMinutes: 50, breakMinutes: 10 };
/** 적용값을 찾으려고 거슬러 보는 날 수(서버 MAX_RANGE_DAYS 366일 미만). */
const LOOKBACK_DAYS = 365;

/** 분을 "1시간 40분"처럼. */
function minutesText(minutes: number): string {
  const hours = Math.floor(minutes / 60);
  const rest = minutes % 60;
  if (hours === 0) return `${rest}분`;
  return rest === 0 ? `${hours}시간` : `${hours}시간 ${rest}분`;
}

/** "2026-11-27"을 "11월 27일"로. */
function shortDate(date: string): string {
  const [, mon, day] = date.split('-').map(Number);
  return `${mon}월 ${day}일`;
}

/** 고른 날짜·구역에 쓰일 값과 출처. SET은 그날 입력, CARRIED는 앞 날짜 값, DEFAULT는 기본값(서버 Source와 같음). */
interface Effective {
  workMinutes: number;
  breakMinutes: number;
  source: 'SET' | 'CARRIED' | 'DEFAULT';
  row: Schedule | null;
}

/** 서버 ScheduleService.forWorker·pick과 같은 규칙으로 [date]·[zoneId]의 적용값을 고른다. */
function effectiveSchedule(rows: Schedule[], date: string, zoneId: number | null): Effective {
  const latest = (wanted: number | null) =>
    rows
      .filter((r) => r.workDate <= date && r.zoneId === wanted)
      .reduce<Schedule | null>(
        (best, r) => (!best || r.workDate > best.workDate || (r.workDate === best.workDate && r.scheduleId > best.scheduleId) ? r : best),
        null,
      );
  const zoneValue = zoneId === null ? null : latest(zoneId);
  const allValue = latest(null);
  const chosen = !zoneValue ? allValue : !allValue ? zoneValue : allValue.workDate > zoneValue.workDate ? allValue : zoneValue;
  if (!chosen) return { ...DEFAULT_SCHEDULE, source: 'DEFAULT', row: null };
  return {
    workMinutes: chosen.workMinutes,
    breakMinutes: chosen.breakMinutes,
    source: chosen.workDate === date ? 'SET' : 'CARRIED',
    row: chosen,
  };
}

/** 출처 표시 문구. */
const SOURCE_LABELS: Record<Effective['source'], string> = {
  SET: '이 날짜 설정',
  CARRIED: '직전 설정 적용',
  DEFAULT: '기본값',
};

/** 위쪽 탭(시안 순서). */
const SECTIONS = [
  { key: 'schedule', label: '시간표 설정' },
  { key: 'zones', label: '근무 구역 관리' },
] as const;
type Section = (typeof SECTIONS)[number]['key'];

export function ScheduleTab({ zones, onZonesChanged }: { zones: Zone[]; onZonesChanged: () => void }) {
  const [section, setSection] = useState<Section>('schedule');
  return (
    <div className="tab sc">
      <div className="tab-head">
        <h1>근무 시간표</h1>
      </div>
      <div className="sc-tabs" role="tablist" aria-label="근무 시간표 메뉴">
        {SECTIONS.map((item) => (
          <button
            key={item.key}
            role="tab"
            id={`sc-tab-${item.key}`}
            aria-selected={section === item.key}
            aria-controls={`sc-panel-${item.key}`}
            className="sc-tab"
            onClick={() => setSection(item.key)}
          >
            {item.label}
          </button>
        ))}
      </div>
      <div role="tabpanel" id={`sc-panel-${section}`} aria-labelledby={`sc-tab-${section}`} className="sc-section">
        {section === 'schedule' ? <ScheduleSettings zones={zones} /> : <ZonesCard zones={zones} onChanged={onZonesChanged} />}
      </div>
    </div>
  );
}

/** 시간표 설정: 고른 날짜·구역의 적용값과 변경. */
function ScheduleSettings({ zones }: { zones: Zone[] }) {
  const today = todayKst();
  const [date, setDate] = useState(today);
  // null = 전체 구역 값.
  const [zoneId, setZoneId] = useState<number | null>(null);
  // 저장할 값. 날짜·구역을 바꾸면 그 적용값으로 다시 채운다([formFor]가 채운 날짜·구역).
  const [workMinutes, setWorkMinutes] = useState<number>(DEFAULT_SCHEDULE.workMinutes);
  const [breakMinutes, setBreakMinutes] = useState<number>(DEFAULT_SCHEDULE.breakMinutes);
  const [formFor, setFormFor] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState<{ text: string; ok: boolean } | null>(null);

  const key = `${date}|${zoneId ?? ''}`;
  // 고른 날짜까지 1년 치. 구역을 고르면 서버가 그 구역 값과 전체 값만 준다. 어느 날짜·구역의 응답인지 같이 둔다
  // (날짜를 바꾼 직후 한 번은 옛 응답이 남아 있어, 그 값으로 새 날짜의 입력칸을 채우지 않게).
  const { data, error, reload } = usePolling(
    async () => ({
      key,
      rows: await api<Schedule[]>(
        'GET',
        `/api/manager/schedules${query({ from: addDays(date, -LOOKBACK_DAYS), to: date, zoneId: zoneId ?? undefined })}`,
      ),
    }),
    60_000,
    [date, zoneId],
  );

  const effective = data && data.key === key ? effectiveSchedule(data.rows, date, zoneId) : null;

  // 날짜·구역이 바뀌어 적용값을 처음 받으면 입력칸을 그 값으로 채운다. 같은 날짜·구역의 주기 새로고침은 입력을 건드리지 않는다.
  useEffect(() => {
    if (!effective || formFor === key) return;
    setWorkMinutes(effective.workMinutes);
    setBreakMinutes(effective.breakMinutes);
    setFormFor(key);
  }, [effective, formFor, key]);

  const past = date < today;
  const unchanged = effective !== null && effective.workMinutes === workMinutes && effective.breakMinutes === breakMinutes;
  const zoneName = (id: number) => zones.find((z) => z.zoneId === id)?.zoneName ?? `구역 ${id}`;

  /** 입력값을 저장한다. 같은 날짜·구역에 새 행이 더해지고 최신 값이 쓰인다. */
  const save = async () => {
    setBusy(true);
    setNotice(null);
    try {
      await api('PUT', `/api/manager/schedules/${date}`, { zoneId, workMinutes, breakMinutes });
      setNotice({ text: '저장했어요. 근무 중인 작업자는 다음 근무 시작부터 새 값을 써요.', ok: true });
      reload();
    } catch (e) {
      setNotice({ text: errorText(e), ok: false });
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <section className="sc-panel sc-filter">
        <label className="sc-field">
          <span>적용 날짜</span>
          <input
            className="input"
            type="date"
            value={date}
            onChange={(e) => {
              if (!e.target.value) return;
              setDate(e.target.value);
              setNotice(null);
            }}
          />
        </label>
        <label className="sc-field">
          <span>구역</span>
          <ZoneSelect
            zones={zones.filter((z) => z.active || z.zoneId === zoneId)}
            value={zoneId}
            onChange={(value) => {
              setZoneId(value);
              setNotice(null);
            }}
            allLabel="전체 구역"
          />
        </label>
      </section>

      <ErrorBox text={error ?? (notice && !notice.ok ? notice.text : null)} />

      <div className="sc-grid">
        <section className="sc-panel" aria-label="현재 적용값">
          <div className="sc-panel-head">
            <h2>현재 적용값</h2>
            {effective && <span className={`sc-source ${effective.source.toLowerCase()}`}>{SOURCE_LABELS[effective.source]}</span>}
          </div>
          {!effective ? (
            !error && <p className="muted">불러오는 중…</p>
          ) : (
            <>
              <div className="sc-tiles">
                <div className="sc-tile">
                  <span>작업</span>
                  <strong>{minutesText(effective.workMinutes)}</strong>
                </div>
                <div className="sc-tile">
                  <span>휴식</span>
                  <strong>{minutesText(effective.breakMinutes)}</strong>
                </div>
              </div>
              <dl className="sc-rows">
                <dt>기준 날짜</dt>
                <dd>{effective.row ? shortDate(effective.row.workDate) : '입력 없음'}</dd>
                {zoneId !== null && (
                  <>
                    <dt>기준 구역</dt>
                    <dd>{effective.row ? (effective.row.zoneId === null ? '전체 구역 값' : zoneName(effective.row.zoneId)) : '-'}</dd>
                  </>
                )}
                <dt>점심 근무 시작</dt>
                <dd>4시간 뒤부터 1시간</dd>
              </dl>
            </>
          )}
        </section>

        <section className="sc-panel" aria-label="시간표 변경">
          <div className="sc-panel-head">
            <div>
              <h2>시간표 변경</h2>
              <p className="sc-sub">
                {past ? '지난 날짜는 바꿀 수 없어요' : notice?.ok && unchanged ? '저장됨' : unchanged ? '현재 값과 같아요' : '저장 전'}
              </p>
            </div>
          </div>
          <label className="sc-select-row">
            <span>작업</span>
            <select className="select" value={workMinutes} disabled={past} onChange={(e) => setWorkMinutes(Number(e.target.value))}>
              {WORK_OPTIONS.map((m) => (
                <option key={m} value={m}>
                  {minutesText(m)}
                </option>
              ))}
            </select>
          </label>
          <label className="sc-select-row">
            <span>휴식</span>
            <select className="select" value={breakMinutes} disabled={past} onChange={(e) => setBreakMinutes(Number(e.target.value))}>
              {BREAK_OPTIONS.map((m) => (
                <option key={m} value={m}>
                  {m}분
                </option>
              ))}
            </select>
          </label>
          <div className="sc-actions">
            {notice?.ok && <span className="sc-saved">{notice.text}</span>}
            <button className="button button-primary sc-save" disabled={busy || past || !effective} onClick={save}>
              시간표 저장
            </button>
          </div>
        </section>
      </div>

      <p className="muted small">
        작업은 {SCHEDULE_RULES.minWork}~{SCHEDULE_RULES.maxWork}분(10분 단위), 휴식은 {SCHEDULE_RULES.minBreak}~{SCHEDULE_RULES.maxBreak}분(5분 단위)으로 설정할 수
        있어요. 구역 설정이 없으면 전체 설정, 둘 다 없으면 기본값(작업 {DEFAULT_SCHEDULE.workMinutes}분·휴식 {DEFAULT_SCHEDULE.breakMinutes}분)을 써요. 입력하지 않은 날은
        직전 설정을 적용해요.
      </p>
    </>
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
    <section className="sc-panel sc-zones">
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

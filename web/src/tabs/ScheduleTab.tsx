// '근무 시간표' 탭(HALO 시안 work_table.png, 2026-12-01). 폰 schedule_tab과 같은 일을 한다.
// - 날짜·구역을 고르면 그날 작업자가 쓸 값(현재 적용값)을 보이고, 오른쪽에서 새 값을 저장한다.
//   오늘·앞으로의 날짜만 저장할 수 있고, 근무 중에 바꾼 값은 다음 근무 시작부터 쓴다(서버 ScheduleService.put).
// - 현재 적용값은 서버 ScheduleService.forWorker와 같은 규칙으로 웹에서 고른다: 그날까지의 가장 최근 구역 값과 전체 값 중
//   날짜가 늦은 쪽(같은 날이면 구역 값), 둘 다 없으면 기본값. 조회 API가 366일까지만 주므로 1년 넘게 입력이 없으면
//   기본값으로 보인다(서버는 더 옛 값을 쓸 수 있음).
// - 시안의 '최근 저장 이력'과 '근무 구역 관리' 탭은 넣지 않는다(2026-12-01 결정). 구역 관리는 폰 관리자 화면에서 한다.

import { useEffect, useState } from 'react';
import { api, query } from '../api';
import { ErrorBox, ZoneSelect } from '../components';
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

export function ScheduleTab({ zones }: { zones: Zone[] }) {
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
    <div className="tab sc">
      <div className="tab-head">
        <h1>근무 시간표</h1>
      </div>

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
        작업 {SCHEDULE_RULES.minWork}~{SCHEDULE_RULES.maxWork}분(10분 단위), 휴식 {SCHEDULE_RULES.minBreak}~{SCHEDULE_RULES.maxBreak}분(5분 단위)이에요.
        작업자는 고른 구역의 값을 쓰고, 없으면 전체 값을, 그것도 없으면 기본값(50분 / 10분)을 써요. 입력하지 않은 날은 직전 날짜 값을 써요.
      </p>
    </div>
  );
}

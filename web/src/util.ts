// 화면 공통 도구: 시각 표시(한국 시간), 날짜 계산, CSV 저장, 주기적 새로고침 훅.
// 서버 시각은 모두 UTC ISO-8601이므로 화면에 쓸 때 한국 시간(Asia/Seoul)으로 바꾼다(docs/guide.md "DB 시각은 UTC다").

import { useCallback, useEffect, useRef, useState } from 'react';

/** 화면 시간대. 현장이 한국이라 브라우저 시간대와 상관없이 한국 시간으로 보여 준다. */
const TIME_ZONE = 'Asia/Seoul';

// 날짜+시각(예: 11. 23. 14:05)과 시각만(14:05:09) 형식.
const dateTimeFormat = new Intl.DateTimeFormat('ko-KR', {
  timeZone: TIME_ZONE,
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  hour12: false,
});
const timeFormat = new Intl.DateTimeFormat('ko-KR', {
  timeZone: TIME_ZONE,
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hour12: false,
});
// CSV용 전체 형식(연도 포함, 엑셀에서 읽기 쉬움).
const fullFormat = new Intl.DateTimeFormat('sv-SE', {
  timeZone: TIME_ZONE,
  year: 'numeric',
  month: '2-digit',
  day: '2-digit',
  hour: '2-digit',
  minute: '2-digit',
  second: '2-digit',
  hour12: false,
});

// 한국 날짜("2026-11-23")와 시·분("14:05") 형식.
const dateFormat = new Intl.DateTimeFormat('sv-SE', { timeZone: TIME_ZONE });
const hourMinuteFormat = new Intl.DateTimeFormat('ko-KR', {
  timeZone: TIME_ZONE,
  hour: '2-digit',
  minute: '2-digit',
  hour12: false,
});

/** 서버 시각을 "11. 23. 14:05"로. 없으면 '-'. */
export function formatDateTime(iso: string | null | undefined): string {
  return iso ? dateTimeFormat.format(new Date(iso)) : '-';
}

/** 서버 시각을 "14:05:09"로. 없으면 '-'. */
export function formatTime(iso: string | null | undefined): string {
  return iso ? timeFormat.format(new Date(iso)) : '-';
}

/** 서버 시각을 "14:05"로. 없으면 '-'. */
export function formatHourMinute(iso: string | null | undefined): string {
  return iso ? hourMinuteFormat.format(new Date(iso)) : '-';
}

/** 서버 시각의 한국 날짜("2026-11-23"). 달력에서 알림을 날짜별로 나눌 때 쓴다. */
export function kstDateOf(iso: string): string {
  return dateFormat.format(new Date(iso));
}

/** CSV용 "2026-11-23 14:05:09"(한국 시간). 없으면 빈칸. */
export function formatFull(iso: string | null | undefined): string {
  return iso ? fullFormat.format(new Date(iso)) : '';
}

/** 지금부터 얼마 전인지("방금", "3분 전", "2시간 전"). 마지막 수신 시각 표시에 쓴다. */
export function formatAgo(iso: string | null | undefined, now: number = Date.now()): string {
  if (!iso) return '-';
  const seconds = Math.max(0, Math.round((now - new Date(iso).getTime()) / 1000));
  if (seconds < 60) return '방금';
  if (seconds < 3600) return `${Math.floor(seconds / 60)}분 전`;
  if (seconds < 86400) return `${Math.floor(seconds / 3600)}시간 전`;
  return `${Math.floor(seconds / 86400)}일 전`;
}

/** 오늘 한국 날짜("2026-11-23"). 날짜 입력칸 기본값과 시간표 조회에 쓴다. */
export function todayKst(): string {
  return dateFormat.format(new Date());
}

/** 한국 날짜 문자열에 [days]일을 더한다. 한국은 서머타임이 없어 +09:00 고정으로 계산한다. */
export function addDays(date: string, days: number): string {
  const base = new Date(`${date}T00:00:00+09:00`);
  base.setUTCDate(base.getUTCDate() + days);
  return dateFormat.format(base);
}

/** 한국 날짜 문자열의 요일 번호(0 = 일요일). */
export function weekdayOf(date: string): number {
  return new Date(`${date}T00:00:00Z`).getUTCDay();
}

/** 한국 날짜의 0시를 서버로 보낼 UTC ISO 문자열로. 기간 조회(from 이상 to 미만)에 쓴다. */
export function kstDayStartIso(date: string): string {
  return new Date(`${date}T00:00:00+09:00`).toISOString();
}

/**
 * CSV 칸 하나. 쉼표·따옴표·줄바꿈이 있으면 따옴표로 감싼다. 문자열이 엑셀 수식으로 읽히는 글자(= + - @, 탭, CR,
 * OWASP CSV Injection 권고)로 시작하면 앞에 작은따옴표를 붙인다. 숫자(경도 -122.4 등)는 숫자로 남게 그대로 둔다.
 */
function csvCell(value: unknown): string {
  if (value === null || value === undefined) return '';
  let text = String(value);
  if (typeof value === 'string' && /^[=+\-@\t\r]/.test(text)) text = `'${text}`;
  return /[",\r\n]/.test(text) ? `"${text.replace(/"/g, '""')}"` : text;
}

/**
 * CSV 파일을 내려받는다. BOM을 붙여 엑셀이 한글을 깨뜨리지 않게 한다(폰 manager_csv.dart와 같은 방식).
 * 파일에 작업자 이름이 들어가므로 팀 밖으로 보내지 않는다는 안내는 화면에 둔다.
 */
export function downloadCsv(fileName: string, header: string[], rows: unknown[][]): void {
  const lines = [header, ...rows].map((row) => row.map(csvCell).join(','));
  const blob = new Blob(['﻿' + lines.join('\r\n')], { type: 'text/csv;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = fileName;
  link.click();
  URL.revokeObjectURL(url);
}

/** 오류를 화면 문구로. */
export function errorText(error: unknown): string {
  return error instanceof Error ? error.message : '알 수 없는 오류가 났습니다';
}

/** usePolling이 돌려주는 값. */
export interface Polled<T> {
  data: T | null;
  error: string | null;
  loading: boolean;
  /**
   * 요청이 끝날 때마다(성공·실패 모두) 1씩 는다. 이 목록을 받으려 할 때마다 다른 목록도 받고 싶을 때 refreshKey로 쓴다
   * (실패하면 data가 그대로라 data로는 알 수 없음). 성공하면 data와 같은 렌더에 바뀐다.
   */
  settled: number;
  /** 지금 바로 다시 불러온다(처리 뒤 새로고침 등). */
  reload: () => void;
}

/**
 * [load]를 처음 한 번, 그 뒤 [intervalMs]마다 다시 부른다. 브라우저 탭이 안 보이면 쉬고, 다시 보이면 바로 부른다.
 * [deps]가 바뀌면(구역 필터 등) 옛 값을 지우고 처음부터 다시 부른다. [refreshKey]가 바뀌면(알림 처리 등) 옛 값을 둔 채
 * 바로 다시 부른다. 그래서 처리할 때마다 목록·배지가 '불러오는 중…'으로 깜박이지 않는다. 늦게 온 옛 응답은 버린다.
 * [intervalMs]가 0이면 처음 한 번과 [refreshKey]가 바뀔 때만 부른다.
 */
export function usePolling<T>(
  load: () => Promise<T>,
  intervalMs: number,
  deps: unknown[],
  refreshKey: unknown = null,
): Polled<T> {
  const [data, setData] = useState<T | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [settled, setSettled] = useState(0);
  // 응답 순서 번호. 마지막으로 보낸 요청의 응답만 화면에 반영한다.
  const sequence = useRef(0);
  // 최신 load 함수(렌더마다 새로 만들어져도 타이머는 그대로 두려고 ref에 둔다).
  const loadRef = useRef(load);
  loadRef.current = load;
  // 마지막으로 반영한 refreshKey. deps와 refreshKey가 한 번에 바뀌면 아래 첫 effect가 이미 불렀으므로 다시 부르지 않는다.
  const lastRefreshKey = useRef(refreshKey);

  const run = useCallback(() => {
    const mine = ++sequence.current;
    loadRef
      .current()
      .then((value) => {
        if (mine !== sequence.current) return;
        setData(value);
        setError(null);
        setSettled((n) => n + 1);
      })
      .catch((e) => {
        if (mine !== sequence.current) return;
        setError(errorText(e));
        setSettled((n) => n + 1);
      })
      .finally(() => {
        if (mine === sequence.current) setLoading(false);
      });
  }, []);

  useEffect(() => {
    // 필터가 바뀌면 옛 값을 지우고 새로 부른다.
    lastRefreshKey.current = refreshKey;
    setData(null);
    setLoading(true);
    run();
    // 주기가 0이면 스스로 다시 부르지 않는다(refreshKey가 바뀔 때만, 다른 목록에 맞춰 받을 때).
    if (intervalMs <= 0) return () => void sequence.current++;
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'visible') run();
    }, intervalMs);
    const onVisible = () => {
      if (document.visibilityState === 'visible') run();
    };
    document.addEventListener('visibilitychange', onVisible);
    return () => {
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', onVisible);
      sequence.current++;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [intervalMs, run, ...deps]);

  // refreshKey만 바뀌면 옛 값을 둔 채 다시 부른다(위 effect 뒤에 두어야 같은 렌더의 중복 호출을 거른다).
  useEffect(() => {
    if (lastRefreshKey.current === refreshKey) return;
    lastRefreshKey.current = refreshKey;
    run();
  }, [refreshKey, run]);

  return { data, error, loading, settled, reload: run };
}

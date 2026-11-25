// 서버 API 호출과 로그인 세션.
//
// - 응답은 {success, message, data} 형식이다. data만 돌려주고, 실패면 서버 message를 담은 ApiError를 던진다.
// - access 토큰은 메모리에만 둔다. refresh 토큰은 sessionStorage에 두어 새로고침해도 로그인이 남고,
//   탭을 닫으면 지워진다(localStorage보다 노출 시간이 짧다). 14일짜리 토큰을 브라우저에 오래 두지 않기 위해서다.
// - 401이면 refresh 토큰으로 한 번 갱신하고 다시 부른다. 갱신은 동시에 한 번만 한다(서버가 refresh 토큰을 회전시키므로).
//   서버가 갱신을 거절했을 때(401·403)만 세션을 끝낸다. 갱신하는 순간 통신이 끊겼거나 서버가 5xx로 답했으면 세션을 두고
//   오류만 알린다(다음 15초 새로고침에서 다시 시도하므로 관리자 모니터링이 끊기지 않는다, PR #142 리뷰).
// - 로그아웃은 POST /api/auth/logout/session(이 세션만)을 쓴다. /api/auth/logout은 같은 관리자의 폰 FCM 토큰까지 지운다.

import type { Alert, AlertPage, AlertStatus, TokenResponse } from './types';
import { MAX_PAGE_SIZE } from './types';

/** sessionStorage에 refresh 토큰을 둘 때 쓰는 키. */
const REFRESH_KEY = 'safeshift.refreshToken';

/** 서버가 실패로 답했거나 통신이 안 될 때 던지는 오류. status 0은 서버에 닿지 못한 경우다. */
export class ApiError extends Error {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super(message);
  }
}

/** 지금 로그인한 관리자. 로그인 전이면 null이다. */
export interface Session {
  userId: number;
  loginId: string;
  name: string;
}

// 메모리에만 두는 access 토큰과 로그인 정보.
let accessToken: string | null = null;
let session: Session | null = null;

/**
 * 토큰 갱신 결과. 'rejected'는 서버가 거절했거나(만료·로그아웃·비밀번호 변경) refresh 토큰이 없는 경우로 세션이 끝난다.
 * 'unavailable'은 서버에 닿지 못했거나 서버 오류(5xx 등)로 답한 경우로, refresh 토큰을 남겨 다음에 다시 시도한다.
 */
type RefreshResult = 'ok' | 'rejected' | 'unavailable';

// 진행 중인 토큰 갱신. 여러 요청이 동시에 401을 받아도 갱신은 한 번만 한다.
let refreshing: Promise<RefreshResult> | null = null;

// 세션이 끝났을 때(갱신 실패) 화면에 알리는 함수. App이 등록한다.
let onSessionEnded: (() => void) | null = null;

/** 세션이 끝나면(갱신 실패·다른 곳에서 로그아웃) 부를 함수를 등록한다. */
export function setSessionEndedHandler(handler: (() => void) | null): void {
  onSessionEnded = handler;
}

/** 지금 로그인 정보. */
export function currentSession(): Session | null {
  return session;
}

/** sessionStorage 읽기. 막힌 브라우저(개인 정보 모드 등)에서도 화면이 죽지 않게 감싼다. */
function readRefreshToken(): string | null {
  try {
    return sessionStorage.getItem(REFRESH_KEY);
  } catch {
    return null;
  }
}

/** sessionStorage 쓰기·지우기. 실패해도 무시한다(새로고침하면 다시 로그인하면 된다). */
function writeRefreshToken(token: string | null): void {
  try {
    if (token) sessionStorage.setItem(REFRESH_KEY, token);
    else sessionStorage.removeItem(REFRESH_KEY);
  } catch {
    // 저장이 막힌 브라우저: 메모리 세션만 쓴다.
  }
}

/** 받은 토큰을 저장한다. 관리자가 아니면 거부한다(웹은 관리자 전용). */
function applyTokens(tokens: TokenResponse): void {
  if (tokens.role !== 'MANAGER') {
    throw new ApiError(403, '관리자 계정만 웹 대시보드를 쓸 수 있습니다');
  }
  accessToken = tokens.accessToken;
  session = { userId: tokens.userId, loginId: tokens.loginId, name: tokens.name };
  writeRefreshToken(tokens.refreshToken);
}

/** 로그인 정보를 모두 지운다. */
function clearSession(): void {
  accessToken = null;
  session = null;
  writeRefreshToken(null);
}

/** fetch 한 번. 응답 봉투를 풀어 data를 돌려준다. 토큰은 붙이지 않는다(호출하는 쪽이 headers로 넘김). */
async function send<T>(method: string, path: string, body: unknown, headers: Record<string, string>): Promise<T> {
  let response: Response;
  try {
    response = await fetch(path, {
      method,
      headers: body === undefined ? headers : { ...headers, 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
      // 브라우저 캐시를 거치지 않는다. 거치면 Chrome·Edge가 같은 주소 GET을 앞 요청이 끝날 때까지 줄 세워(캐시 잠금),
      // 서버가 느릴 때 화면 여러 곳이 같은 목록을 부르면 늦은 요청이 계속 뒤로 밀린다(PR #165 리뷰 확인 중 발견).
      // 서버도 no-store로 답하므로 캐시로 얻는 것은 없다.
      cache: 'no-store',
    });
  } catch {
    throw new ApiError(0, '서버에 연결할 수 없습니다');
  }
  // 서버 오류 응답도 같은 봉투 형식이다. JSON이 아니면(프록시 오류 등) 상태 코드로 문구를 만든다.
  let envelope: { success?: boolean; message?: string; data?: T } | null = null;
  try {
    envelope = await response.json();
  } catch {
    envelope = null;
  }
  if (!response.ok || !envelope || envelope.success === false) {
    throw new ApiError(response.status, envelope?.message ?? `요청이 실패했습니다 (${response.status})`);
  }
  return envelope.data as T;
}

/** refresh 토큰으로 새 토큰을 받는다. 동시에 여러 번 불러도 서버에는 한 번만 보낸다. */
async function refreshTokens(): Promise<RefreshResult> {
  if (!refreshing) {
    refreshing = (async (): Promise<RefreshResult> => {
      const refreshToken = readRefreshToken();
      if (!refreshToken) return 'rejected';
      try {
        applyTokens(await send<TokenResponse>('POST', '/api/auth/refresh', { refreshToken }, {}));
        return 'ok';
      } catch (error) {
        // 서버가 실제로 거절한 경우(401: 만료·로그아웃·비밀번호 변경, 403: 관리자가 아닌 계정 — applyTokens가 던짐)만
        // 세션을 끝낸다. 그 밖(0: 통신 실패, 5xx: 서버 재시작 직후·DB 끊김·개발 서버 프록시 오류 등)은 토큰을 남겨
        // 다음 새로고침에서 다시 시도한다(PR #142 2차 리뷰).
        if (error instanceof ApiError && (error.status === 401 || error.status === 403)) {
          clearSession();
          return 'rejected';
        }
        return 'unavailable';
      }
    })().finally(() => {
      refreshing = null;
    });
  }
  return refreshing;
}

/**
 * 갱신 결과가 'ok'가 아니면 오류를 던진다. 서버가 거절했으면 세션을 끝내고 화면에 알리고, 통신 실패·서버 오류면
 * 세션은 그대로 두고 status 0 오류만 던진다(화면은 옛 값과 오류 안내를 보이고 다음 새로고침에서 다시 시도한다).
 */
function requireRefreshed(result: RefreshResult): void {
  if (result === 'ok') return;
  if (result === 'unavailable') throw new ApiError(0, '서버에 연결할 수 없습니다. 잠시 뒤 다시 시도합니다');
  endSession();
  throw new ApiError(401, '다시 로그인해 주세요');
}

/**
 * 로그인이 필요한 API를 부른다. 401이면 한 번 갱신하고 다시 부른다. 서버가 갱신을 거절하면 세션을 끝내고 화면에 알린다.
 */
export async function api<T>(method: string, path: string, body?: unknown): Promise<T> {
  if (!accessToken) requireRefreshed(await refreshTokens());
  try {
    return await send<T>(method, path, body, { Authorization: `Bearer ${accessToken}` });
  } catch (error) {
    if (!(error instanceof ApiError) || error.status !== 401) throw error;
    requireRefreshed(await refreshTokens());
    return send<T>(method, path, body, { Authorization: `Bearer ${accessToken}` });
  }
}

/** 세션을 지우고 화면을 로그인으로 돌린다. */
function endSession(): void {
  clearSession();
  onSessionEnded?.();
}

/** 아이디·비밀번호로 로그인한다. 작업자 계정이면 바로 그 세션을 끝내고 403 오류를 던진다. */
export async function login(loginId: string, password: string): Promise<Session> {
  const tokens = await send<TokenResponse>('POST', '/api/auth/login', { loginId, password }, {});
  if (tokens.role !== 'MANAGER') {
    // 작업자 계정으로 만든 세션은 남기지 않는다. 이 세션만 끝내므로 작업자 폰 로그인에는 영향이 없다.
    await send('POST', '/api/auth/logout/session', { refreshToken: tokens.refreshToken }, {
      Authorization: `Bearer ${tokens.accessToken}`,
    }).catch(() => undefined);
    throw new ApiError(403, '관리자 계정만 웹 대시보드를 쓸 수 있습니다');
  }
  applyTokens(tokens);
  return session!;
}

/** 페이지를 새로 열었을 때 sessionStorage의 refresh 토큰으로 로그인을 되살린다. 없거나 거절되면 null이다. */
export async function restoreSession(): Promise<Session | null> {
  return (await refreshTokens()) === 'ok' ? session : null;
}

/** 지금 토큰으로 서버에 이 세션의 로그아웃을 보낸다. 토큰이 없으면 401로 본다. */
async function sendSessionLogout(): Promise<void> {
  const refreshToken = readRefreshToken();
  if (!refreshToken) return;
  if (!accessToken) throw new ApiError(401, '다시 로그인해 주세요');
  await send('POST', '/api/auth/logout/session', { refreshToken }, { Authorization: `Bearer ${accessToken}` });
}

/**
 * 이 브라우저 세션만 로그아웃한다. access 토큰이 만료됐으면(탭이 오래 가려져 새로고침이 멈춘 경우 등) 한 번 갱신하고
 * 다시 보낸다. 갱신으로 받은 토큰도 같은 계열이라 서버가 함께 지운다. 그래도 실패하면(통신 끊김 등) 브라우저 쪽 토큰만 지운다.
 */
export async function logout(): Promise<void> {
  try {
    await sendSessionLogout();
  } catch (error) {
    if (error instanceof ApiError && error.status === 401 && (await refreshTokens()) === 'ok') {
      await sendSessionLogout().catch(() => undefined);
    }
  }
  clearSession();
}

/** 쿼리 문자열을 만든다. 값이 없는(undefined·null·'') 항목은 뺀다. */
export function query(params: Record<string, string | number | null | undefined>): string {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null && value !== '') search.set(key, String(value));
  }
  const text = search.toString();
  return text ? `?${text}` : '';
}

/** 처리 단계 하나의 알림을 끝까지 받을 때 최대 쪽 수(200건 × 10쪽). 그 이상 쌓이는 일은 없다고 보고 멈춘다. */
const ALL_ALERT_MAX_PAGES = 10;

/**
 * 처리 단계([status]) 하나의 알림을 서버가 주는 다음 쪽까지 이어 받아 모두 돌려준다(최신순).
 * 확인 필요·대응 중 알림을 한 쪽(50건)만 받으면 기기 알림이 쌓였을 때 오래된 SOS·생체 이상이 빠지기 때문이다(PR #165 리뷰).
 */
export async function allAlerts(status: AlertStatus): Promise<Alert[]> {
  const items: Alert[] = [];
  const seen = new Set<number>();
  let cursor: number | null = null;
  for (let page = 0; page < ALL_ALERT_MAX_PAGES; page++) {
    const result: AlertPage = await api<AlertPage>('GET', `/api/manager/alerts${query({ status, size: MAX_PAGE_SIZE, cursor })}`);
    // 받는 사이 새 알림이 와서 쪽 경계가 밀려도 같은 알림이 두 번 들어가지 않게 번호로 거른다.
    for (const alert of result.items) {
      if (!seen.has(alert.alertId)) {
        seen.add(alert.alertId);
        items.push(alert);
      }
    }
    if (result.nextCursor === null) break;
    cursor = result.nextCursor;
  }
  return items;
}

// 서버 API 호출과 로그인 세션.
//
// - 응답은 {success, message, data} 형식이다. data만 돌려주고, 실패면 서버 message를 담은 ApiError를 던진다.
// - access 토큰은 메모리에만 둔다. refresh 토큰은 sessionStorage에 두어 새로고침해도 로그인이 남고,
//   탭을 닫으면 지워진다(localStorage보다 노출 시간이 짧다). 14일짜리 토큰을 브라우저에 오래 두지 않기 위해서다.
// - 401이면 refresh 토큰으로 한 번 갱신하고 다시 부른다. 갱신은 동시에 한 번만 한다(서버가 refresh 토큰을 회전시키므로).
// - 로그아웃은 POST /api/auth/logout/session(이 세션만)을 쓴다. /api/auth/logout은 같은 관리자의 폰 FCM 토큰까지 지운다.

import type { TokenResponse } from './types';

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

// 진행 중인 토큰 갱신. 여러 요청이 동시에 401을 받아도 갱신은 한 번만 한다.
let refreshing: Promise<boolean> | null = null;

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

/** refresh 토큰으로 새 토큰을 받는다. 성공하면 true. 동시에 여러 번 불러도 서버에는 한 번만 보낸다. */
async function refreshTokens(): Promise<boolean> {
  if (!refreshing) {
    refreshing = (async () => {
      const refreshToken = readRefreshToken();
      if (!refreshToken) return false;
      try {
        applyTokens(await send<TokenResponse>('POST', '/api/auth/refresh', { refreshToken }, {}));
        return true;
      } catch (error) {
        // 서버가 거절(401)했거나 관리자가 아니면 세션을 끝낸다. 통신 실패면 토큰을 남겨 다음에 다시 시도한다.
        if (error instanceof ApiError && error.status !== 0) clearSession();
        return false;
      }
    })().finally(() => {
      refreshing = null;
    });
  }
  return refreshing;
}

/**
 * 로그인이 필요한 API를 부른다. 401이면 한 번 갱신하고 다시 부르고, 그래도 안 되면 세션을 끝내고 화면에 알린다.
 */
export async function api<T>(method: string, path: string, body?: unknown): Promise<T> {
  if (!accessToken && !(await refreshTokens())) {
    endSession();
    throw new ApiError(401, '다시 로그인해 주세요');
  }
  try {
    return await send<T>(method, path, body, { Authorization: `Bearer ${accessToken}` });
  } catch (error) {
    if (!(error instanceof ApiError) || error.status !== 401) throw error;
    if (!(await refreshTokens())) {
      endSession();
      throw new ApiError(401, '다시 로그인해 주세요');
    }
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
  return (await refreshTokens()) ? session : null;
}

/** 이 브라우저 세션만 로그아웃한다. 서버 호출이 실패해도 브라우저 쪽 토큰은 지운다. */
export async function logout(): Promise<void> {
  const refreshToken = readRefreshToken();
  if (refreshToken && accessToken) {
    await send('POST', '/api/auth/logout/session', { refreshToken }, { Authorization: `Bearer ${accessToken}` }).catch(
      () => undefined,
    );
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

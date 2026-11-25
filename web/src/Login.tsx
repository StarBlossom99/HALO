// 로그인 화면(HALO 디자인, 2026-11-25). 관리자 계정만 들어갈 수 있다(작업자 계정이면 api.login이 거부함).
// 회원가입·비밀번호 찾기는 없고 계정은 미리 만들어 나눠 준다(CLAUDE.md). 첫 비밀번호 변경은 폰 앱에서 한다.
// - 서버는 작업자의 실제 위치를 모른다(SOS 때 위도·경도만 남김). 소개 문구에 위치 추적처럼 읽히는 말을 넣지 않는다.
// - 웹은 푸시 없이 15초마다 다시 불러온다. '실시간'·'즉시'·'바로'처럼 웹이 곧바로 알리는 것으로 읽히는 말도 넣지 않는다.
// - '아이디 저장'은 이 브라우저에만 아이디를 남기는 편의 기능이다. 비밀번호·토큰은 여기에 두지 않는다.

import { useState, type FormEvent, type ReactNode } from 'react';
import { login, type Session } from './api';
import { errorText } from './util';
import logo from './assets/halo-logo.png';

/** '아이디 저장'을 켰을 때 아이디를 남기는 localStorage 키. */
const SAVED_ID_KEY = 'safeshift.web.savedLoginId';

/** 저장해 둔 아이디. 사생활 보호 창 등에서 저장소를 못 쓰면 빈 값이다. */
function readSavedId(): string {
  try {
    return localStorage.getItem(SAVED_ID_KEY) ?? '';
  } catch {
    return '';
  }
}

/** 아이디를 저장하거나 지운다. 저장소를 못 써도 로그인은 그대로 진행한다. */
function writeSavedId(loginId: string | null): void {
  try {
    if (loginId) localStorage.setItem(SAVED_ID_KEY, loginId);
    else localStorage.removeItem(SAVED_ID_KEY);
  } catch {
    // 무시
  }
}

/** 줄 아이콘(24px 격자). 시안의 SVG 경로를 그대로 쓴다. */
function Icon({ children, className }: { children: ReactNode; className?: string }) {
  return (
    <svg
      className={className}
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.8"
      strokeLinecap="round"
      strokeLinejoin="round"
      aria-hidden="true"
    >
      {children}
    </svg>
  );
}

/** 왼쪽 소개의 기능 목록. 웹이 실제로 하는 일만 적는다(위치 추적·푸시 없음). */
const FEATURES: { text: string; icon: ReactNode }[] = [
  {
    text: '구역별 작업자 상태 확인',
    icon: <path d="M3 3h7v7H3z M14 3h7v7h-7z M3 14h7v7H3z M14 14h7v7h-7z" />,
  },
  {
    text: 'SOS · 위험 알림 확인과 대응',
    icon: <path d="M5 16h14l-2-3V9a5 5 0 0 0-10 0v4z M10 20h4" />,
  },
  {
    text: '근무 · 휴식 시간 관리와 기록',
    icon: (
      <>
        <path d="M12 7v5l3 2" />
        <circle cx="12" cy="12" r="10" />
      </>
    ),
  },
];

export function Login({ onLoggedIn }: { onLoggedIn: (session: Session) => void }) {
  const [savedId] = useState(readSavedId);
  const [loginId, setLoginId] = useState(savedId);
  const [password, setPassword] = useState('');
  const [remember, setRemember] = useState(savedId !== '');
  const [showPassword, setShowPassword] = useState(false);
  /** 빈 칸으로 누른 뒤에만 칸 아래 안내를 보인다. */
  const [checked, setChecked] = useState(false);
  /** 폼 위 안내(로그인 실패, 비밀번호 찾기 안내). */
  const [notice, setNotice] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const idMissing = checked && !loginId.trim();
  const passwordMissing = checked && !password;

  /** 로그인 버튼·Enter. 빈 칸이 있으면 그 칸으로 보낸다. */
  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (busy) return;
    const id = loginId.trim();
    if (!id || !password) {
      setChecked(true);
      document.getElementById(id ? 'login-password' : 'login-id')?.focus();
      return;
    }
    setBusy(true);
    setNotice(null);
    try {
      const session = await login(id, password);
      writeSavedId(remember ? id : null);
      onLoggedIn(session);
    } catch (e) {
      setNotice(errorText(e));
      setBusy(false);
    }
  };

  return (
    <main className="halo-login">
      <section className="halo-login-brand" aria-hidden="true">
        <div className="halo-login-rings">
          <span />
          <span />
          <span />
          <span />
        </div>
        <div className="halo-login-top">
          <img src={logo} alt="" width={40} height={40} />
          <b>HALO</b>
        </div>
        <div className="halo-login-hero">
          <img className="halo-login-icon" src={logo} alt="" width={112} height={112} />
          {/* 이 영역은 스크린리더에서 숨기므로 제목(h1)으로 두지 않는다. 페이지 제목은 오른쪽 '관리자 로그인'이다(PR #161 리뷰). */}
          <div className="halo-login-title">
            현장의 모든 작업자를
            <br />
            <em>지킵니다</em>
          </div>
          <p>갤럭시 워치로 작업자 상태를 살피고, 위험 알림을 확인하고 대응하세요.</p>
          <ul className="halo-login-features">
            {FEATURES.map((feature) => (
              <li key={feature.text}>
                <Icon>{feature.icon}</Icon>
                {feature.text}
              </li>
            ))}
          </ul>
        </div>
        <div className="halo-login-pulse">
          <svg viewBox="0 0 440 40" preserveAspectRatio="none">
            <path d="M0 22H170l8-10 7 14 9-24 10 34 8-20 7 6H440" />
          </svg>
        </div>
        <div className="halo-login-foot">© 2026 HALO · 산업 안전 관제</div>
      </section>

      <section className="halo-login-form-side">
        <form className="halo-login-card" onSubmit={submit} noValidate>
          <div className="halo-login-mobile-brand">
            <img src={logo} alt="" width={38} height={38} />
            <div>
              <b>HALO</b>
              <small>산업 안전 관제</small>
            </div>
          </div>
          <h1>관리자 로그인</h1>
          <p className="halo-login-lead">발급받은 관리자 계정으로 로그인해 주세요.</p>

          {notice && (
            <div className="halo-login-alert" role="alert">
              <Icon>
                <circle cx="12" cy="12" r="10" />
                <path d="M12 7v6M12 16.5v.5" />
              </Icon>
              <span>{notice}</span>
            </div>
          )}

          <div className={`halo-login-field${idMissing ? ' invalid' : ''}`}>
            <label htmlFor="login-id">아이디</label>
            <div className="halo-login-input">
              <Icon className="halo-login-lead-icon">
                <circle cx="12" cy="8" r="4" />
                <path d="M4 21a8 8 0 0 1 16 0" />
              </Icon>
              <input
                id="login-id"
                type="text"
                autoComplete="username"
                placeholder="아이디"
                value={loginId}
                onChange={(e) => {
                  setLoginId(e.target.value);
                  setNotice(null);
                }}
                aria-invalid={idMissing}
                aria-describedby={idMissing ? 'login-id-error' : undefined}
                autoFocus={!savedId}
              />
            </div>
            {idMissing && (
              <div className="halo-login-error" id="login-id-error">
                아이디를 입력해 주세요.
              </div>
            )}
          </div>

          <div className={`halo-login-field${passwordMissing ? ' invalid' : ''}`}>
            <label htmlFor="login-password">비밀번호</label>
            <div className="halo-login-input">
              <Icon className="halo-login-lead-icon">
                <rect x="4" y="10" width="16" height="11" rx="2" />
                <path d="M8 10V7a4 4 0 0 1 8 0v3" />
              </Icon>
              <input
                id="login-password"
                type={showPassword ? 'text' : 'password'}
                autoComplete="current-password"
                placeholder="비밀번호"
                value={password}
                onChange={(e) => {
                  setPassword(e.target.value);
                  setNotice(null);
                }}
                aria-invalid={passwordMissing}
                aria-describedby={passwordMissing ? 'login-password-error' : undefined}
                autoFocus={!!savedId}
              />
              <button
                type="button"
                className="halo-login-peek"
                onClick={() => setShowPassword((shown) => !shown)}
                aria-label={showPassword ? '비밀번호 숨기기' : '비밀번호 보기'}
                aria-pressed={showPassword}
              >
                {showPassword ? (
                  <Icon>
                    <path d="M3 3l18 18" />
                    <path d="M10.6 5.1A10 10 0 0 1 12 5c6.4 0 10 7 10 7a17 17 0 0 1-3.2 4.1M6.6 6.6C3.8 8.4 2 12 2 12s3.6 7 10 7a9.6 9.6 0 0 0 5.4-1.6" />
                    <path d="M9.9 9.9a3 3 0 0 0 4.2 4.2" />
                  </Icon>
                ) : (
                  <Icon>
                    <path d="M2 12s3.6-7 10-7 10 7 10 7-3.6 7-10 7S2 12 2 12z" />
                    <circle cx="12" cy="12" r="3" />
                  </Icon>
                )}
              </button>
            </div>
            {passwordMissing && (
              <div className="halo-login-error" id="login-password-error">
                비밀번호를 입력해 주세요.
              </div>
            )}
          </div>

          <div className="halo-login-row">
            <label className="halo-login-check">
              <input type="checkbox" checked={remember} onChange={(e) => setRemember(e.target.checked)} />
              아이디 저장
            </label>
            <button
              type="button"
              className="halo-login-link"
              onClick={() => setNotice('비밀번호 초기화는 현장 안전관리 담당자에게 요청해 주세요.')}
            >
              비밀번호 찾기
            </button>
          </div>

          <button className="halo-login-submit" type="submit" disabled={busy}>
            {busy && <span className="halo-login-spinner" aria-hidden="true" />}
            {busy ? '로그인 중…' : '로그인'}
          </button>

          <div className="halo-login-help">
            <p>
              계정이 없거나 로그인이 안 되면
              <br />
              현장 안전관리 담당자에게 문의해 주세요.
            </p>
            <p>첫 로그인 비밀번호 변경은 폰 앱에서 해 주세요.</p>
            <p>알림 푸시는 관리자 폰 앱으로 받아요. 웹은 15초마다 새로 불러와요.</p>
          </div>
        </form>
      </section>
    </main>
  );
}

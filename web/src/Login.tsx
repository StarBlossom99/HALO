// 로그인 화면. 관리자 계정만 들어갈 수 있다(작업자 계정이면 api.login이 거부함).
// 회원가입은 없고 계정은 미리 만들어 나눠 준다(CLAUDE.md). 첫 비밀번호 변경은 폰 앱에서 한다.

import { useState, type FormEvent } from 'react';
import { login, type Session } from './api';
import { errorText } from './util';

export function Login({ onLoggedIn }: { onLoggedIn: (session: Session) => void }) {
  const [loginId, setLoginId] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  /** 로그인 버튼·Enter. */
  const submit = async (event: FormEvent) => {
    event.preventDefault();
    setBusy(true);
    setError(null);
    try {
      onLoggedIn(await login(loginId.trim(), password));
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <div className="login-page">
      <form className="card login-card" onSubmit={submit}>
        <div className="brand brand-large">SAFE SHIFT</div>
        <p className="muted">관리자 대시보드</p>
        <label className="label">
          아이디
          <input className="input" autoComplete="username" value={loginId} onChange={(e) => setLoginId(e.target.value)} autoFocus />
        </label>
        <label className="label">
          비밀번호
          <input
            className="input"
            type="password"
            autoComplete="current-password"
            value={password}
            onChange={(e) => setPassword(e.target.value)}
          />
        </label>
        {error && <div className="error-box">{error}</div>}
        <button className="button button-primary button-block" disabled={busy || !loginId.trim() || !password}>
          {busy ? '로그인 중…' : '로그인'}
        </button>
        <p className="muted small">알림 푸시는 관리자 폰 앱으로 받아요. 웹은 15초마다 새로 불러와요.</p>
      </form>
    </div>
  );
}

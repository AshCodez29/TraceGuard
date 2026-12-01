import { useState } from 'react';
import { useAuth } from '../auth/AuthContext';
import { Icon } from '../components/ui';

export default function Login() {
  const { login, sessionNotice } = useAuth();
  const [u, setU] = useState(''); const [p, setP] = useState('');
  const [err, setErr] = useState(''); const [busy, setBusy] = useState(false);
  const submit = async (e) => {
    e.preventDefault();
    if (!u || !p) return setErr('Enter your username and password.');
    setBusy(true); setErr('');
    try { await login(u, p); } catch (x) { setErr(x.message); } finally { setP(''); setBusy(false); }
  };
  return (
    <div className="gate"><form className="card" style={{ width: 'min(360px,92vw)' }} onSubmit={submit}>
      <div className="logo" style={{ marginBottom: 6 }}><i><Icon k="home" /></i>TraceGuard</div>
      <p className="sub" style={{ marginBottom: 16 }}>Sign in to continue.</p>
      <div style={{ display: 'grid', gap: 10 }}>
        {sessionNotice && <div className="err" role="alert" style={{ padding: 0 }}>{sessionNotice}</div>}
        <input className="inp" placeholder="Username" aria-label="Username" maxLength={50} value={u} onChange={(e) => setU(e.target.value)} autoComplete="username" />
        <input className="inp" type="password" placeholder="Password" aria-label="Password" maxLength={256} value={p} onChange={(e) => setP(e.target.value)} autoComplete="current-password" />
        {err && <div className="err" role="alert" style={{ padding: 0 }}>{err}</div>}
        <button className="btn" disabled={busy}>{busy ? 'Signing in…' : 'Sign in'}</button>
      </div>
    </form></div>
  );
}

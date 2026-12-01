import { createContext, useContext, useEffect, useState } from 'react';
import { api } from '../api';
import { TOKEN_KEY } from '../api/client';

const Ctx = createContext(null);
export const useAuth = () => useContext(Ctx);

// Token + display info live in sessionStorage (survives refresh, cleared when the tab closes). Passwords are never stored.
export function AuthProvider({ children }) {
  const [sessionNotice, setSessionNotice] = useState('');
  const [user, setUser] = useState(() => {
    try { return sessionStorage.getItem(TOKEN_KEY) ? JSON.parse(sessionStorage.getItem('tg_user')) : null; } catch { return null; }
  });
  const clear = () => { sessionStorage.removeItem(TOKEN_KEY); sessionStorage.removeItem('tg_user'); sessionStorage.removeItem('tg_project'); setUser(null); };
  const handleUnauthenticated = () => {
    clear();
    setSessionNotice('Your session is no longer valid. Please sign in again.');
  };
  const login = async (username, password) => {
    const r = await api.login(username, password);
    sessionStorage.setItem(TOKEN_KEY, r.accessToken);
    sessionStorage.setItem('tg_user', JSON.stringify(r.user));
    setSessionNotice('');
    setUser(r.user);
  };
  const logout = async () => { try { await api.logout(); } catch { /* token is cleared regardless */ } clear(); setSessionNotice(''); };
  useEffect(() => { window.addEventListener('tg:unauth', handleUnauthenticated); return () => window.removeEventListener('tg:unauth', handleUnauthenticated); }, []);
  const can = (...roles) => !!user && roles.includes(user.role); // UI convenience only; the backend enforces permissions
  return <Ctx.Provider value={{ user, login, logout, can, sessionNotice }}>{children}</Ctx.Provider>;
}

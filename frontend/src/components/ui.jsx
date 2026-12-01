import { createContext, useContext, useEffect, useState } from 'react';

const P = {
  home: 'M3 11l9-8 9 8v10H3z', conn: 'M4 5v14c0 1.7 3.6 3 8 3s8-1.3 8-3V5M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3M4 5c0-1.7 3.6-3 8-3s8 1.3 8 3-3.6 3-8 3-8-1.3-8-3',
  scan: 'M4 8V5a1 1 0 011-1h3M16 4h3a1 1 0 011 1v3M20 16v3a1 1 0 01-1 1h-3M8 20H5a1 1 0 01-1-1v-3M4 12h16', schema: 'M3 4h18v16H3zM3 10h18M9 4v16',
  trace: 'M5 6h.01M19 12h.01M5 18h.01M7 6l10 6M7 18l10-6', find: 'M12 3l10 18H2zM12 10v4M12 17.5v.1', ai: 'M12 3l2 6 6 2-6 2-2 6-2-6-6-2 6-2z',
  rep: 'M6 3h8l4 4v14H6zM14 3v4h4M9 13h6M9 17h6', users: 'M9 11a3 3 0 100-6 3 3 0 000 6zM3 20c0-4 3-6 6-6s6 2 6 6', user: 'M12 12a4 4 0 100-8 4 4 0 000 8zM4 21c0-4 4-6 8-6s8 2 8 6',
  proj: 'M3 7h6l2 2h10v10H3z', clock: 'M12 7v5l3 2M12 3a9 9 0 100 18 9 9 0 000-18z', out: 'M9 4H5v16h4M16 8l4 4-4 4M20 12H9', gear: 'M12 9a3 3 0 100 6 3 3 0 000-6zM12 2v3M12 19v3M2 12h3M19 12h3',
  bell: 'M6 17V11a6 6 0 0112 0v6l2 2H4zM10 21h4', search: 'M11 4a7 7 0 100 14 7 7 0 000-14zM21 21l-5-5',
};
export const Icon = ({ k }) => <svg viewBox="0 0 24 24" aria-hidden="true"><path d={P[k]} /></svg>;
export const Chip = ({ tone, children }) => <span className={`chip ${tone}`}>{children}</span>;
export const Header = ({ title, sub, action }) => (
  <div className="hd"><div><h1>{title}</h1><div className="sub">{sub}</div></div>{action}</div>
);

// Handles loading / error / empty for any state from useAsync
export function Async({ state, empty = 'Nothing to show yet.', children }) {
  if (!state || typeof state !== 'object') return <div className="err" role="alert">The data state is unavailable.</div>;
  if (state.error) return <div className="err" role="alert">{state.error?.message || 'The request failed.'}</div>;
  if (state.loading) return <div aria-busy="true"><div className="sk" /><div className="sk" style={{ width: '70%' }} /><div className="sk" style={{ width: '85%' }} /></div>;
  if (state.data == null) return <div className="err" role="alert">The request returned no data.</div>;
  if (Array.isArray(state.data) && !state.data.length) return <div className="empty">{empty}</div>;
  return children(state.data);
}
export function useAsync(fn, deps = []) {
  const [s, set] = useState({ loading: true });
  useEffect(() => { let ok = true; set({ loading: true }); fn().then((data) => ok && set({ data }), (error) => ok && set({ error })); return () => { ok = false; }; }, deps);
  return s;
}

const T = createContext(() => {});
export const useToast = () => useContext(T);
export function ToastProvider({ children }) {
  const [m, setM] = useState('');
  const show = (x) => { setM(x); setTimeout(() => setM(''), 2200); };
  return <T.Provider value={show}>{children}{m && <div role="status" style={{ position: 'fixed', left: '50%', bottom: 24, transform: 'translateX(-50%)', background: 'var(--lime)', color: 'var(--lime-tx)', padding: '10px 20px', borderRadius: 99, zIndex: 30 }}>{m}</div>}</T.Provider>;
}

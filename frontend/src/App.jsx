import { useState } from 'react';
import { NavLink, Link, Navigate, Route, Routes, useNavigate } from 'react-router-dom';
import { useAuth } from './auth/AuthContext';
import { Icon } from './components/ui';
import { useProject } from './project/ProjectContext';
import { Overview, Projects, Scans, Schema, Findings, Soon, Users, Profile } from './pages/Pages';
import Login from './pages/Login';

const NAV = [
  ['/overview', 'Overview', 'home'], ['/projects', 'Projects', 'conn'], ['/scans', 'Scans & analysis', 'scan'], ['/schema', 'Schema explorer', 'schema'],
  ['/traceability', 'Traceability', 'trace'], ['/findings', 'Findings', 'find'], ['/advisor', 'AI advisor', 'ai'], ['/reports', 'Reports', 'rep'],
];

export default function App() {
  const { user, logout, can } = useAuth();
  const { projects, project, select } = useProject();
  const [menu, setMenu] = useState(false);
  const [theme, setTheme] = useState(document.documentElement.dataset.theme || '');
  const nav = useNavigate();
  if (!user) return <Login />;
  const pick = (t) => { document.documentElement.dataset.theme = t; setTheme(t); };
  return (
    <>
      <header className="top">
        <div className="logo"><i><Icon k="home" /></i>TraceGuard</div>
        <label className="search"><Icon k="proj" /><select aria-label="Current project" value={project?.project_id || ''} onChange={(e) => select(Number(e.target.value))} style={{ flex: 1, background: 'transparent' }}><option value="" disabled>Select a project…</option>{projects.map((p) => <option key={p.project_id} value={p.project_id}>{p.name}</option>)}</select></label>
        <div className="tools">
          <button className="ib" aria-label="Notifications"><Icon k="bell" /></button>
          <button className={`ib${menu ? ' on' : ''}`} aria-label="Account menu" aria-expanded={menu} onClick={() => setMenu(!menu)}><Icon k="gear" /></button>
          <div className="av" title={`${user.username} · ${user.role}`}>{user.username[0].toUpperCase()}</div>
        </div>
      </header>
      {menu && (
        <div className="menu" role="menu" onClick={() => setMenu(false)}>
          <div className="mh"><div className="av">{user.username[0].toUpperCase()}</div><div><b style={{ fontWeight: 500 }}>{user.username}</b><div className="sub">{user.role}</div></div></div>
          <Link to="/profile" role="menuitem"><Icon k="user" />Profile</Link>
          <div className="mt" onClick={(e) => e.stopPropagation()}><span style={{ flex: 1 }}>Theme</span>
            <div className="seg"><button className={theme === 'dark' ? 'on' : ''} onClick={() => pick('dark')}>Dark</button><button className={theme === 'light' ? 'on' : ''} onClick={() => pick('light')}>Light</button></div></div>
          <button role="menuitem" className="out" onClick={async () => { await logout(); nav('/'); }}><Icon k="out" />Log out</button>
        </div>
      )}
      <div className="shell">
        <nav className="rail" aria-label="Main">
          {NAV.map(([to, l, ic]) => <NavLink key={to} to={to} data-l={l} aria-label={l} className={({ isActive }) => (isActive ? 'on' : '')}><Icon k={ic} /></NavLink>)}
          {can('ADMIN') && <><div className="sp" /><NavLink to="/users" data-l="User management" aria-label="User management" className={({ isActive }) => (isActive ? 'on' : '')}><Icon k="users" /></NavLink></>}
        </nav>
        <main>
          <Routes>
            <Route path="/" element={<Navigate to="/overview" replace />} />
            <Route path="/overview" element={<Overview />} /><Route path="/projects" element={<Projects />} />
            <Route path="/scans" element={<Scans />} /><Route path="/schema" element={<Schema />} />
            <Route path="/traceability" element={<Soon title="Traceability" note="The backend has no traceability endpoint yet." />} /><Route path="/findings" element={<Findings />} />
            <Route path="/advisor" element={<Soon title="AI advisor" note="No AI explanation endpoint exists yet. Explanations will appear here and inside each finding once it does." />} /><Route path="/reports" element={<Soon title="Reports" note="The backend has no report or download endpoint yet." />} />
            <Route path="/users" element={can('ADMIN') ? <Users /> : <Navigate to="/overview" replace />} />
            <Route path="/profile" element={<Profile />} />
            <Route path="*" element={<div className="empty">Page not found.</div>} />
          </Routes>
        </main>
      </div>
    </>
  );
}

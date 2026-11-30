import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { api } from '../api';
import { useAuth } from '../auth/AuthContext';
import { useProject } from '../project/ProjectContext';
import { Async, Chip, Header, Icon, useAsync, useToast } from '../components/ui';

const label = (t = '') => t.replace(/_/g, ' ').toLowerCase().replace(/^./, (c) => c.toUpperCase());
const fmt = (v) => { if (v == null) return '—'; const d = new Date(v); return Number.isNaN(d.getTime()) ? String(v) : d.toLocaleString(); };
const sevClass = (s) => String(s || '').toUpperCase();
const ScanChip = ({ s }) => <Chip tone={s === 'COMPLETED' ? 'ok' : s === 'FAILED' ? 'CRITICAL' : 'MEDIUM'}>{label(s)}</Chip>;
const parseSample = (s) => { try { const o = typeof s === 'string' ? JSON.parse(s) : s; const { _traceguard, ...rest } = o || {}; return rest; } catch { return { raw: String(s) }; } };
const latest = (scans = []) => scans.reduce((a, s) => (!a || s.scan_id > a.scan_id ? s : a), null);

function NeedProject({ children }) {
  const { project, projects, loading, error } = useProject();
  const nav = useNavigate();
  if (loading) return <div className="sk" />;
  if (error) return <div className="err" role="alert">{error.message}</div>;
  if (!project) return <div className="card empty">{projects.length ? 'Select a project in the top bar.' : 'No projects yet.'} <button className="btn" style={{ marginLeft: 8 }} onClick={() => nav('/projects')}>Go to projects</button></div>;
  return children(project);
}

function FindingRow({ f, onOpen }) {
  return (
    <button className="row" onClick={() => onOpen(f)}>
      <div className="t">{label(f.issue_type)}<span>{f.table_name}{f.column_name ? `.${f.column_name}` : ''}{f.related_table ? ` → ${f.related_table}` : ''}</span></div>
      <span className="sub">{f.affected_rows} rows</span><Chip tone={sevClass(f.severity)}>{label(f.severity)}</Chip>
    </button>
  );
}

// Detail drawer: deterministic evidence + reserved AI area (no AI endpoint exists yet)
function Drawer({ f, onClose }) {
  if (!f) return null;
  return (<>
    <div className="scrim show" onClick={onClose} />
    <aside className="drawer show" aria-label="Finding detail">
      <button className="ib" aria-label="Close" onClick={onClose} style={{ float: 'right' }}>✕</button>
      <Chip tone={sevClass(f.severity)}>{label(f.severity)}</Chip>
      <h3 style={{ fontSize: 20, margin: '12px 0 2px' }}>{label(f.issue_type)}</h3>
      <div className="sub">{f.table_name}{f.column_name ? `.${f.column_name}` : ''}{f.related_table ? ` → ${f.related_table}${f.related_column ? `.${f.related_column}` : ''}` : ''}</div>
      {f.description && <p className="sub" style={{ marginTop: 8 }}>{f.description}</p>}
      <h3 style={{ marginTop: 20 }}>Evidence</h3>
      <div className="sub">{f.affected_rows} affected of {f.total_rows?.toLocaleString()} rows · status {label(f.status)}</div>
      <div className="bar" style={{ margin: '6px 0' }}><i style={{ width: `${f.total_rows ? Math.max(3, Math.min(100, (f.affected_rows / f.total_rows) * 100)) : 0}%` }} /></div>
      {f.evidence?.length ? f.evidence.map((e) => <div className="pre" key={e.sample_id}>{JSON.stringify(parseSample(e.sample_json), null, 1)}</div>) : <div className="sub">No evidence samples returned.</div>}
      <h3 style={{ marginTop: 20 }}>AI advisor</h3>
      {['Explanation', 'Potential impact', 'Recommended action', 'Remediation priority'].map((x) => <div className="row" key={x}><div className="t">{x}<span>Not generated yet</span></div></div>)}
    </aside>
  </>);
}

const ScanTable = ({ d, onPick }) => (
  <table><thead><tr><th>Scan</th><th>Started</th><th>Finished</th><th>Issues</th><th>Status</th></tr></thead>
    <tbody>{d.map((x) => <tr key={x.scan_id} className={onPick ? 'link' : ''} onClick={() => onPick?.(x)}><td>#{x.scan_id}</td><td>{fmt(x.started_at)}</td><td>{fmt(x.finished_at)}</td><td>{x.issues_found}</td><td><ScanChip s={x.status} />{x.error_message && <div className="sub">{x.error_message}</div>}</td></tr>)}</tbody></table>
);

export function Overview() {
  return <NeedProject>{(p) => <OverviewFor p={p} />}</NeedProject>;
}
function OverviewFor({ p }) {
  const [open, setOpen] = useState(null);
  const scans = useAsync(() => api.scans(p.project_id), [p.project_id]);
  const ls = latest(scans.data);
  const issues = useAsync(() => (ls ? api.scanIssues(ls.scan_id) : Promise.resolve([])), [ls?.scan_id, scans.loading]);
  return (<>
    <Header title={p.name} sub={ls ? `Latest scan #${ls.scan_id} · ${fmt(ls.finished_at)}` : 'No scans yet'} />
    <Async state={issues} empty="No findings in the latest scan.">{(d) => (<>
      <div className="grid g4">
        <div className="card stat hi"><span>Findings</span><div><b>{d.length}</b></div></div>
        <div className="card stat"><span>Critical</span><div><b>{d.filter((x) => sevClass(x.severity) === 'CRITICAL').length}</b></div></div>
        <div className="card stat"><span>Affected rows (sum)</span><div><b>{d.reduce((a, x) => a + (x.affected_rows || 0), 0)}</b></div></div>
      </div>
      <div className="card" style={{ marginTop: 16 }}><h3>Findings</h3>{d.map((x) => <FindingRow key={x.issue_id} f={x} onOpen={setOpen} />)}</div></>)}</Async>
    <div className="card tbl" style={{ marginTop: 16 }}><h3>Scan history</h3><Async state={scans} empty="No scans yet. Start one from Scans & analysis.">{(d) => <ScanTable d={d} />}</Async></div>
    <Drawer f={open} onClose={() => setOpen(null)} />
  </>);
}

export function Projects() {
  const { can } = useAuth(); const toast = useToast(); const nav = useNavigate();
  const { projects, loading, error, project, select, reload } = useProject();
  const [pf, setPf] = useState({ name: '', description: '' });
  const [cf, setCf] = useState({ name: '', host: 'localhost', port: '3306', database: '', username: '', password: '' });
  const [n, setN] = useState(0);
  const conns = useAsync(() => (project ? api.connections(project.project_id) : Promise.resolve([])), [project?.project_id, n]);
  const guard = async (fn, ok) => { try { const r = await fn(); toast(r?.message || ok); return true; } catch (e) { toast(e.message); return false; } };
  const conn = { engine: 'mysql', host: cf.host, port: Number(cf.port), database: cf.database, username: cf.username, password: cf.password };
  return (<>
    <Header title="Projects" sub="Each project is one database you audit" />
    {can('ADMIN', 'DEVELOPER') && <div className="card"><h3>New project</h3>
      <div className="fm"><label>Name<input className="inp" value={pf.name} onChange={(e) => setPf({ ...pf, name: e.target.value })} /></label><label>Description<input className="inp" value={pf.description} onChange={(e) => setPf({ ...pf, description: e.target.value })} /></label></div>
      <button className="btn" disabled={!pf.name.trim()} onClick={async () => { if (await guard(() => api.createProject(pf), 'Project created')) { setPf({ name: '', description: '' }); reload(); } }}>Create project</button></div>}
    <h3 style={{ margin: '22px 4px 12px' }}>Your projects</h3>
    {loading ? <div className="sk" /> : error ? <div className="err" role="alert">{error.message}</div> : !projects.length ? <div className="empty">No projects yet.</div> :
      <div className="grid g2">{projects.map((x) => <div className="card" key={x.project_id}><div className="row" style={{ border: 0, paddingTop: 0 }}><div className="t"><b style={{ fontWeight: 500 }}>{x.name}</b><span>{x.description || 'No description'} · owner {x.owner_username}</span></div><Chip tone={x.status === 'ACTIVE' ? 'ok' : 'LOW'}>{label(x.status)}</Chip></div>
        <div style={{ display: 'flex', gap: 8, marginTop: 14 }}><button className="btn" onClick={() => { select(x.project_id); nav('/overview'); }}>Open</button><button className={`btn ghost`} onClick={() => select(x.project_id)}>{project?.project_id === x.project_id ? 'Selected' : 'Select'}</button></div></div>)}</div>}
    {project && <div className="card" style={{ marginTop: 16 }}><h3>Datasources · {project.name}</h3>
      <Async state={conns} empty="No datasource registered for this project.">{(d) => d.map((c) => <div className="row" key={c.source_id}><div className="t">{c.name}<span>schema {c.schema_name} · added {fmt(c.created_at)}</span></div></div>)}</Async>
      {can('ADMIN', 'DEVELOPER') && <><h3 style={{ marginTop: 20 }}>Add datasource (MySQL)</h3>
        <div className="fm">{[['name', 'Connection name'], ['host', 'Host'], ['port', 'Port'], ['database', 'Database / schema'], ['username', 'Read-only username']].map(([k, l]) => <label key={k}>{l}<input className="inp" value={cf[k]} onChange={(e) => setCf({ ...cf, [k]: e.target.value })} /></label>)}
          <label>Password<input className="inp" type="password" autoComplete="off" value={cf.password} onChange={(e) => setCf({ ...cf, password: e.target.value })} /></label></div>
        <p className="sub">The password is sent to the backend only and is never stored in the browser.</p>
        <div style={{ display: 'flex', gap: 8, marginTop: 8 }}>
          <button className="btn ghost" onClick={() => guard(() => api.validate(conn), 'Connection is valid')}>Validate</button>
          <button className="btn" onClick={async () => { if (await guard(() => api.addConnection(project.project_id, { name: cf.name, jdbcUrl: `jdbc:mysql://${cf.host}:${cf.port}/${cf.database}`, username: cf.username, password: cf.password, schemaName: cf.database }), 'Datasource added')) { setCf({ ...cf, password: '' }); setN(n + 1); } }}>Add datasource</button></div></>}
    </div>}
  </>);
}

export function Scans() {
  return <NeedProject>{(p) => <ScansFor p={p} />}</NeedProject>;
}
function ScansFor({ p }) {
  const { can } = useAuth(); const nav = useNavigate();
  const [n, setN] = useState(0); const [busy, setBusy] = useState(false); const [err, setErr] = useState(''); const [done, setDone] = useState(null);
  const scans = useAsync(() => api.scans(p.project_id), [p.project_id, n]);
  const start = async () => {
    setBusy(true); setErr(''); setDone(null);
    try { setDone(await api.startScan(p.project_id)); } catch (e) { setErr(e.message); } finally { setBusy(false); setN((x) => x + 1); } // refresh: a scan row may exist even after an error
  };
  return (<>
    <Header title="Scans & analysis" sub={p.name} />
    <div className="card">
      {can('ADMIN', 'DEVELOPER') && <button className="btn" onClick={start} disabled={busy}>{busy ? 'Scan running… please wait' : 'Start scan'}</button>}
      <p className="sub" style={{ marginTop: 8 }}>The scan runs inside this request and may take a while. Do not click again.</p>
      {done && <p style={{ marginTop: 8 }}><ScanChip s={done.status} /> Scan #{done.scan_id} found {done.issues_found} issue(s). <button className="btn ghost" onClick={() => nav(`/findings?scan=${done.scan_id}`)}>View findings</button></p>}
      {err && <div className="err" role="alert">{err}</div>}</div>
    <div className="card tbl" style={{ marginTop: 16 }}><h3>History</h3><Async state={scans} empty="No scans yet.">{(d) => <ScanTable d={d} onPick={(s) => nav(`/findings?scan=${s.scan_id}`)} />}</Async></div>
  </>);
}

export function Schema() {
  return <NeedProject>{(p) => <SchemaFor p={p} />}</NeedProject>;
}
function SchemaFor({ p }) {
  const s = useAsync(() => api.schema(p.project_id), [p.project_id]);
  return (<><Header title="Schema explorer" sub={s.data ? `${s.data.schema} · ${s.data.tables.length} tables` : p.name} />
    <Async state={s}>{(d) => !d.tables.length ? <div className="empty">No tables discovered.</div> : <div className="grid g4">{d.tables.map((t) => <div className="tc" style={{ position: 'static', width: 'auto' }} key={t.name}><div className="th" style={{ background: 'var(--lime)', color: '#1b1b1b' }}><span>{t.name}</span></div>
      {t.columns.map((c) => { const fk = t.foreignKeys.find((f) => f.column === c.name); const k = c.primaryKey ? 'PK' : fk ? 'FK' : ''; return <div className="tr" key={c.name} title={fk ? `→ ${fk.referencedTable}.${fk.referencedColumn}` : ''}><b className={`k ${k}`}>{k}</b><span>{c.name}</span><i>{c.type}</i></div>; })}</div>)}</div>}</Async></>);
}

export function Findings() {
  return <NeedProject>{(p) => <FindingsFor p={p} />}</NeedProject>;
}
function FindingsFor({ p }) {
  const qs = new URLSearchParams(window.location.search).get('scan');
  const scans = useAsync(() => api.scans(p.project_id), [p.project_id]);
  const [pick, setPick] = useState(qs ? Number(qs) : null);
  const sid = pick || latest(scans.data)?.scan_id;
  const f = useAsync(() => (sid ? api.scanIssues(sid) : Promise.resolve([])), [sid]);
  const [sev, setSev] = useState('ALL'); const [open, setOpen] = useState(null);
  const sevs = ['ALL', ...new Set((f.data || []).map((x) => sevClass(x.severity)))];
  return (<><Header title="Findings" sub="What, where and how many rows" action={scans.data?.length ? <select aria-label="Scan" value={sid || ''} onChange={(e) => setPick(Number(e.target.value))}>{scans.data.map((s) => <option key={s.scan_id} value={s.scan_id}>Scan #{s.scan_id}</option>)}</select> : null} />
    <div className="tabs">{sevs.map((v) => <button key={v} className={sev === v ? 'on' : ''} onClick={() => setSev(v)}>{label(v)}</button>)}</div>
    <div className="card"><Async state={f} empty={sid ? 'No findings. This scan found no issues.' : 'No scans yet.'}>{(d) => { const l = d.filter((x) => sev === 'ALL' || sevClass(x.severity) === sev); return l.length ? l.map((x) => <FindingRow key={x.issue_id} f={x} onOpen={setOpen} />) : <div className="empty">No findings at this severity.</div>; }}</Async></div>
    <Drawer f={open} onClose={() => setOpen(null)} /></>);
}

export const Soon = ({ title, note }) => (<><Header title={title} sub="" /><div className="card soon"><div style={{ color: 'var(--pur)', display: 'inline-block' }}><Icon k="ai" /></div><h3 style={{ marginTop: 10 }}>Not available yet</h3><p className="sub">{note}</p></div></>);

export function Users() {
  const toast = useToast(); const [n, setN] = useState(0);
  const u = useAsync(async () => { const r = await api.users(); return r.users || r.content || []; }, [n]);
  const [f, setF] = useState({ username: '', email: '', password: '', role: 'DEVELOPER' });
  const run = async (fn, ok) => { try { await fn(); toast(ok); setN(n + 1); return true; } catch (e) { toast(e.message); return false; } };
  return (<><Header title="User management" sub="Admin only" />
    <div className="card"><h3>New user</h3><div className="fm">
      {[['username', 'Username'], ['email', 'Email'], ['password', 'Password (12+ characters)']].map(([k, l]) => <label key={k}>{l}<input className="inp" type={k === 'password' ? 'password' : 'text'} autoComplete="off" value={f[k]} onChange={(e) => setF({ ...f, [k]: e.target.value })} /></label>)}
      <label>Role<select value={f.role} onChange={(e) => setF({ ...f, role: e.target.value })}>{['ADMIN', 'DEVELOPER', 'AUDITOR'].map((r) => <option key={r}>{r}</option>)}</select></label></div>
      <button className="btn" onClick={async () => { if (await run(() => api.createUser(f), 'User created')) setF({ ...f, username: '', email: '', password: '' }); }}>Create user</button></div>
    <div className="card tbl" style={{ marginTop: 16 }}><Async state={u} empty="No users.">{(d) => <table><thead><tr><th>User</th><th>Email</th><th>Role</th><th>Status</th><th /></tr></thead><tbody>{d.map((x) => <tr key={x.id}><td>{x.username}</td><td className="sub">{x.email}</td><td>{label(x.role)}</td><td><Chip tone={x.enabled ? 'ok' : 'LOW'}>{x.enabled ? 'Active' : 'Disabled'}</Chip></td><td><button className="btn ghost" onClick={() => run(() => api.updateUser(x.id, { enabled: !x.enabled }), x.enabled ? 'User disabled' : 'User enabled')}>{x.enabled ? 'Disable' : 'Enable'}</button></td></tr>)}</tbody></table>}</Async></div></>);
}

export function Profile() {
  const { user } = useAuth();
  return (<><Header title="Profile" sub="Your account" /><div className="card"><div style={{ display: 'flex', gap: 16, alignItems: 'center' }}><div className="av" style={{ width: 64, height: 64, fontSize: 24 }}>{user.username[0].toUpperCase()}</div><div><h3 style={{ margin: '0 0 4px' }}>{user.username}</h3><Chip tone="ok">{label(user.role)}</Chip><div className="sub">{user.organization}</div></div></div></div></>);
}

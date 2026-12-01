import { useEffect, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { useSearchParams } from 'react-router-dom';
import { api } from '../api';
import { useAuth } from '../auth/AuthContext';
import { useProject } from '../project/ProjectContext';
import { Async, Chip, Header, Icon, useAsync, useToast } from '../components/ui';
import { EvidenceSamples } from '../components/EvidenceSamples.js';
import { RecommendationRunStatus } from '../components/RecommendationRunStatus.js';
import { canWriteProject, recommendationAction, recommendationFailure } from './presentation';

const label = (t = '') => t.replace(/_/g, ' ').toLowerCase().replace(/^./, (c) => c.toUpperCase());
const fmt = (v) => { if (v == null) return '—'; const d = new Date(v); return Number.isNaN(d.getTime()) ? String(v) : d.toLocaleString(); };
const sevClass = (s) => String(s || '').toUpperCase();
const ScanChip = ({ s }) => <Chip tone={s === 'COMPLETED' ? 'ok' : s === 'FAILED' ? 'CRITICAL' : 'MEDIUM'}>{label(s)}</Chip>;
const scanTime = (scan) => new Date(scan.finished_at || scan.started_at || 0).getTime() || Number(scan.scan_id || 0);
const latest = (scans = []) => scans.reduce((a, s) => (!a || scanTime(s) > scanTime(a) ? s : a), null);
const statusTone = (s) => s === 'COMPLETED' ? 'ok' : s === 'FAILED' ? 'CRITICAL' : s === 'PARTIAL' ? 'MEDIUM' : 'LOW';

function NeedProject({ children }) {
  const { project, projects, loading, error } = useProject();
  const nav = useNavigate();
  if (loading) return <div className="sk" />;
  if (error) return <div className="err" role="alert">{error.message}</div>;
  if (!project) return <div className="card empty">{projects.length ? 'Select a project in the top bar.' : 'No projects yet.'} <button className="btn" style={{ marginLeft: 8 }} onClick={() => nav('/projects')}>Go to projects</button></div>;
  return children(project);
}

function FindingRow({ f, onOpen, projectName }) {
  return (
    <button className="row" onClick={() => onOpen(f)}>
      <div className="t">{label(f.issue_type)}<span>{projectName ? `${projectName} · ` : ''}{f.table_name || 'Unknown table'}{f.column_name ? `.${f.column_name}` : ''}{f.related_table ? ` → ${f.related_table}` : ''}</span></div>
      <span className="sub">{f.affected_rows} rows</span><Chip tone={sevClass(f.severity)}>{label(f.severity)}</Chip>
    </button>
  );
}

// Keep deterministic finding evidence visually separate from advisory AI recommendations.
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
      <EvidenceSamples samples={f.evidence || []} />
      <p className="sub" style={{ marginTop: 18 }}>AI recommendations are shown separately and are advisory. They never change this finding or its severity.</p>
    </aside>
  </>);
}

const ScanTable = ({ d, onPick, projectNames = {} }) => (
  <table><thead><tr><th>Scan</th><th>Project</th><th>Started</th><th>Finished</th><th>Issues</th><th>Status</th><th /></tr></thead>
    <tbody>{d.map((x) => <tr key={`${x.project_id}-${x.scan_id}`}><td>#{x.scan_id}</td><td>{projectNames[x.project_id] || x.project_name || '—'}</td><td>{fmt(x.started_at)}</td><td>{fmt(x.finished_at)}</td><td>{Number(x.issues_found || 0)}</td><td><ScanChip s={x.status} />{x.error_message && <div className="sub">{x.error_message}</div>}</td><td>{onPick && <button className="btn ghost" onClick={() => onPick(x)}>View findings</button>}</td></tr>)}</tbody></table>
);

const emptyOverviewSummary = () => ({ projects: [], scans: [], recentScans: [], findings: [], failures: [], findingFailures: 0 });

export async function loadOverviewSummary(projects, overviewApi = api) {
  const accessibleProjects = Array.isArray(projects) ? projects.filter((project) => project && typeof project === 'object') : [];
  if (!accessibleProjects.length) return emptyOverviewSummary();

  const projectResults = await Promise.all(accessibleProjects.map(async (project) => {
    try {
      const scans = await overviewApi.scans(project.project_id);
      if (!Array.isArray(scans)) throw new Error('Scan history returned an unexpected response.');
      return { project, scans };
    } catch (error) {
      return { project, scans: [], error };
    }
  }));
  const projectById = Object.fromEntries(accessibleProjects.map((project) => [project.project_id, project]));
  const scans = projectResults.flatMap(({ project, scans: projectScans }) => projectScans.map((scan) => ({
    ...scan,
    project_id: project.project_id,
    project_name: project.name,
  }))).sort((a, b) => scanTime(b) - scanTime(a));
  const recentScans = scans.slice(0, 5);
  const findingResults = await Promise.all(recentScans.map(async (scan) => {
    try {
      const findings = await overviewApi.scanIssues(scan.scan_id);
      if (!Array.isArray(findings)) throw new Error('Findings returned an unexpected response.');
      return findings.map((finding) => ({
        ...finding,
        project_id: scan.project_id,
        project_name: projectById[scan.project_id]?.name || scan.project_name,
      }));
    } catch (error) {
      return [{ loadError: error?.message || 'Findings could not be loaded.', scan_id: scan.scan_id }];
    }
  }));
  const findings = findingResults.flat().filter((finding) => !finding.loadError)
    .sort((a, b) => new Date(b.created_at || 0).getTime() - new Date(a.created_at || 0).getTime());

  return {
    projects: projectResults,
    scans,
    recentScans,
    findings: findings.slice(0, 8),
    failures: projectResults.filter((result) => result.error).map((result) => result.project.name || 'Unnamed project'),
    findingFailures: findingResults.flat().filter((finding) => finding.loadError).length,
  };
}

export function OverviewContent({ data, onOpenScan, onOpenProject }) {
  const raw = data && typeof data === 'object' ? data : {};
  const projects = Array.isArray(raw.projects) ? raw.projects.filter((result) => result?.project && typeof result.project === 'object') : [];
  const scans = Array.isArray(raw.scans) ? raw.scans.filter((scan) => scan && typeof scan === 'object') : [];
  const recentScans = Array.isArray(raw.recentScans)
    ? raw.recentScans.filter((scan) => scan && typeof scan === 'object')
    : scans.slice(0, 5);
  const findings = Array.isArray(raw.findings) ? raw.findings.filter((finding) => finding && typeof finding === 'object') : [];
  const failures = Array.isArray(raw.failures) ? raw.failures.filter((failure) => typeof failure === 'string' && failure.length > 0) : [];
  const findingFailures = Number.isFinite(Number(raw.findingFailures)) ? Math.max(0, Number(raw.findingFailures)) : 0;

  return <>
    {failures.length > 0 && <div className="banner" role="status">Scan history could not be loaded for: {failures.join(', ')}. Other project data is shown.</div>}
    {findingFailures > 0 && <div className="banner" role="status">Findings could not be loaded for {findingFailures} recent scan(s). The remaining results are shown.</div>}
    <div className="grid g4">
      <div className="card stat hi"><span>Accessible projects</span><div><b>{projects.length}</b></div></div>
      <div className="card stat"><span>Recent scans shown</span><div><b>{recentScans.length}</b></div><span className="sub">Latest five across accessible projects</span></div>
      <div className="card stat"><span>Findings in recent scans</span><div><b>{recentScans.reduce((n, scan) => n + Number(scan.issues_found || 0), 0)}</b></div><span className="sub">Backend issue counts</span></div>
    </div>
    <div className="card" style={{ marginTop: 16 }}><h3>Projects</h3>{projects.map(({ project, scans: projectScans }) => {
      const newest = latest(Array.isArray(projectScans) ? projectScans : []);
      return <div className="row" key={project.project_id}><div className="t"><b>{project.name || 'Unnamed project'}</b><span>{newest ? `Latest scan #${newest.scan_id} · ${Number(newest.issues_found || 0)} issues · ${fmt(newest.finished_at || newest.started_at)}` : 'No scans yet'}</span></div>{newest ? <ScanChip s={newest.status} /> : <Chip tone="LOW">No scans</Chip>}<button className="btn ghost" onClick={() => onOpenProject?.(project.project_id)}>Open project</button></div>;
    })}{projects.length === 0 && <div className="empty">No project summaries are available yet.</div>}</div>
    <div className="card tbl" style={{ marginTop: 16 }}><h3>Recent scans</h3>{scans.length ? <ScanTable d={scans.slice(0, 5)} onPick={onOpenScan} /> : <div className="empty">No scans yet. Start one from Scans &amp; analysis.</div>}</div>
    <div className="card" style={{ marginTop: 16 }}><h3>Recent findings</h3>{findings.length ? findings.map((finding) => <FindingRow key={`${finding.scan_id}-${finding.issue_id}`} f={finding} onOpen={() => onOpenScan?.({ project_id: finding.project_id, scan_id: finding.scan_id })} projectName={finding.project_name} />) : <div className="empty">No findings in the recent scans.</div>}</div>
  </>;
}

export function Overview() {
  const { projects, loading: projectsLoading, error: projectsError, select } = useProject();
  const nav = useNavigate();
  const summary = useAsync(() => loadOverviewSummary(projects), [projects]);
  const openScan = (scan) => { select(scan.project_id); nav(`/findings?scan=${scan.scan_id}`); };
  const openProject = (projectId) => { select(projectId); nav('/projects'); };
  if (projectsLoading) return <><Header title="Overview" sub="Loading your projects…" /><div className="sk" /></>;
  if (projectsError) return <><Header title="Overview" sub="Dashboard" /><div className="err" role="alert">{projectsError.message}</div></>;
  if (!projects.length) return <><Header title="Overview" sub="Your database integrity workspace" /><div className="card empty">No accessible projects yet. Create a project to begin. <button className="btn" onClick={() => nav('/projects')}>Go to projects</button></div></>;
  return (<>
    <Header title="Overview" sub="Recent activity across your accessible projects" action={<button className="btn ghost" onClick={() => nav('/projects')}>Projects</button>} />
    <Async state={summary}>{(data) => <OverviewContent data={data} onOpenScan={openScan} onOpenProject={openProject} />}</Async>
  </>);
}

export function Projects() {
  const { can, user } = useAuth(); const toast = useToast(); const nav = useNavigate();
  const { projects, loading, error, project, select, reload } = useProject();
  const [pf, setPf] = useState({ name: '', description: '' });
  const [cf, setCf] = useState({ name: '', host: 'localhost', port: '3306', database: '', username: '', password: '' });
  const [n, setN] = useState(0); const [projectBusy, setProjectBusy] = useState(false);
  const [connectionBusy, setConnectionBusy] = useState(false); const connectionLock = useRef(false);
  const [connectionError, setConnectionError] = useState(''); const [connectionResult, setConnectionResult] = useState(null); const [discovery, setDiscovery] = useState(null);
  const [editing, setEditing] = useState(null); const [editForm, setEditForm] = useState({ name: '', description: '' });
  const detail = useAsync(() => (project ? api.project(project.project_id) : Promise.resolve(null)), [project?.project_id, n]);
  const conns = useAsync(() => (project ? api.connections(project.project_id) : Promise.resolve([])), [project?.project_id, n]);
  const canWrite = canWriteProject(user, project);
  const conn = { engine: 'mysql', host: cf.host, port: Number(cf.port), database: cf.database, username: cf.username, password: cf.password };
  const changeConnection = (key, value) => { setCf((old) => ({ ...old, [key]: value })); setDiscovery(null); setConnectionError(''); setConnectionResult(null); };
  const createProject = async () => {
    if (projectBusy || !pf.name.trim()) return;
    setProjectBusy(true);
    try { await api.createProject({ name: pf.name.trim(), description: pf.description || null }); setPf({ name: '', description: '' }); toast('Project created'); reload().catch(() => {}); }
    catch (e) { toast(e.message); } finally { setProjectBusy(false); }
  };
  const editProject = async (id) => {
    if (projectBusy) return;
    setProjectBusy(true);
    try { await api.updateProject(id, { name: editForm.name, description: editForm.description }); setEditing(null); toast('Project updated'); reload().catch(() => {}); setN((x) => x + 1); }
    catch (e) { toast(e.message); } finally { setProjectBusy(false); }
  };
  const submitConnection = async (kind) => {
    if (connectionLock.current) return;
    connectionLock.current = true; setConnectionBusy(true); setConnectionError(''); setConnectionResult(null);
    try {
      if (!cf.password || !cf.username || !cf.host || !cf.database || !Number.isInteger(Number(cf.port))) throw new Error('Enter the MySQL host, port, database, username, and password.');
      if (kind === 'add' && cf.database !== 'northwind_broken') throw new Error('This backend currently accepts project datasources only for the northwind_broken demo schema.');
      if (kind === 'validate') { const result = await api.validate(conn); setConnectionResult(result); toast(result?.message || 'Connection is valid'); }
      if (kind === 'discover') { setDiscovery(await api.discover(conn)); toast('Schema discovery completed'); }
      if (kind === 'add') {
        await api.addConnection(project.project_id, { name: cf.name, jdbcUrl: `jdbc:mysql://${cf.host}:${cf.port}/${cf.database}`, username: cf.username, password: cf.password, schemaName: cf.database });
        setN((x) => x + 1); setDiscovery(null); toast('Datasource added');
      }
    } catch (e) { setConnectionError(e.message); }
    finally { setCf((value) => ({ ...value, password: '' })); setConnectionBusy(false); connectionLock.current = false; }
  };
  return (<>
    <Header title="Projects" sub="Each project is one database you audit" />
    {can('ADMIN', 'DEVELOPER') && <div className="card"><h3>New project</h3>
      <div className="fm"><label>Name<input className="inp" maxLength={120} value={pf.name} onChange={(e) => setPf({ ...pf, name: e.target.value })} /></label><label>Description<input className="inp" maxLength={2000} value={pf.description} onChange={(e) => setPf({ ...pf, description: e.target.value })} /></label></div>
      <button className="btn" disabled={!pf.name.trim() || projectBusy} onClick={createProject}>{projectBusy ? 'Saving…' : 'Create project'}</button></div>}
    <h3 style={{ margin: '22px 4px 12px' }}>Your projects</h3>
    {loading ? <div className="sk" /> : error ? <div className="err" role="alert">{error.message}</div> : !projects.length ? <div className="empty">No projects yet.</div> :
      <div className="grid g2">{projects.map((x) => <div className="card" key={x.project_id}><div className="row" style={{ border: 0, paddingTop: 0 }}><div className="t"><b style={{ fontWeight: 500 }}>{x.name}</b><span>{x.description || 'No description'} · owner {x.owner_username}</span></div><Chip tone={x.status === 'ACTIVE' ? 'ok' : 'LOW'}>{label(x.status)}</Chip></div>
        <div style={{ display: 'flex', gap: 8, marginTop: 14, flexWrap: 'wrap' }}><button className="btn" onClick={() => { select(x.project_id); nav('/overview'); }}>Open</button><button className="btn ghost" onClick={() => select(x.project_id)}>{project?.project_id === x.project_id ? 'Selected' : 'Select'}</button>{canWriteProject(user, x) && <button className="btn ghost" onClick={() => { setEditing(x.project_id); setEditForm({ name: x.name, description: x.description || '' }); }}>Edit project</button>}</div></div>)}</div>}
    {editing && <div className="card" style={{ marginTop: 16 }}><h3>Edit project</h3><div className="fm"><label>Name<input className="inp" maxLength={120} value={editForm.name} onChange={(e) => setEditForm({ ...editForm, name: e.target.value })} /></label><label>Description<input className="inp" maxLength={2000} value={editForm.description} onChange={(e) => setEditForm({ ...editForm, description: e.target.value })} /></label></div><div style={{ display: 'flex', gap: 8 }}><button className="btn" disabled={projectBusy || !editForm.name.trim()} onClick={() => editProject(editing)}>Save changes</button><button className="btn ghost" onClick={() => setEditing(null)}>Cancel</button></div></div>}
    {project && <div className="card" style={{ marginTop: 16 }}><h3>Project details · {project.name}</h3><Async state={detail}>{(d) => <div className="sub">{d.description || 'No description'} · {label(d.status)} · Owner {d.owner_username}</div>}</Async>
      <h3 style={{ marginTop: 20 }}>Datasources</h3>
      <Async state={conns} empty="No datasource registered for this project.">{(d) => d.map((c) => <div className="row" key={c.source_id}><div className="t">{c.name}<span>schema {c.schema_name} · added {fmt(c.created_at)}</span></div></div>)}</Async>
      {canWrite && <><h3 style={{ marginTop: 20 }}>Add datasource (MySQL)</h3>
        <div className="banner">MySQL only. Registration currently requires the fixed <code>northwind_broken</code> demo schema. Datasource update and delete are not supported.</div>
        <div className="fm"><label>Connection name<input className="inp" maxLength={80} value={cf.name} onChange={(e) => changeConnection('name', e.target.value)} /></label>
          <label>Host<input className="inp" maxLength={253} value={cf.host} onChange={(e) => changeConnection('host', e.target.value)} /></label>
          <label>Port<input className="inp" type="number" min="1" max="65535" step="1" value={cf.port} onChange={(e) => changeConnection('port', e.target.value)} /></label>
          <label>Database / schema<input className="inp" maxLength={64} value={cf.database} onChange={(e) => changeConnection('database', e.target.value)} /></label>
          <label>Read-only username<input className="inp" maxLength={80} value={cf.username} onChange={(e) => changeConnection('username', e.target.value)} /></label>
          <label>Password<input className="inp" type="password" maxLength={256} autoComplete="off" value={cf.password} onChange={(e) => changeConnection('password', e.target.value)} /></label></div>
        <p className="sub">Credentials are sent only to the authenticated backend request. The password is cleared from this form after every submission.</p>
        <div style={{ display: 'flex', gap: 8, marginTop: 8 }}>
          <button className="btn ghost" disabled={connectionBusy} onClick={() => submitConnection('validate')}>{connectionBusy ? 'Working…' : 'Validate connection'}</button>
          <button className="btn ghost" disabled={connectionBusy} onClick={() => submitConnection('discover')}>Discover schema</button>
          <button className="btn" disabled={connectionBusy || !cf.name.trim()} onClick={() => submitConnection('add')}>Add datasource</button></div>
        {connectionResult && <p className="connection-ok" role="status">{connectionResult.valid ? 'Connection validated successfully.' : 'Connection could not be validated.'} {connectionResult.message}</p>}
        {connectionError && <div className="err" role="alert">{connectionError}</div>}
        {discovery && <div style={{ marginTop: 16 }}><h3>Discovered schema · {discovery.database}</h3><p className="sub">{discovery.tableCount} tables · {discovery.relationships.length} foreign-key relationships · structural metadata only</p>
          <div className="schema-preview">{discovery.tables.slice(0, 20).map((table) => <div key={table.name}><b>{table.name}</b>
            {table.primaryKey?.columns?.length > 0 && <span>Primary key: {table.primaryKey.columns.join(', ')}</span>}
            <span>{table.columns.slice(0, 12).map((column) => `${column.name} (${column.typeName || column.jdbcType || 'unknown'})${column.nullable === false ? ' required' : ''}`).join(' · ')}</span>
            {table.indexes?.length > 0 && <span>Indexes: {table.indexes.slice(0, 6).map((index) => `${index.name || 'unnamed'}${index.unique ? ' (unique)' : ''}`).join(' · ')}</span>}
          </div>)}</div>{discovery.tables.length > 20 && <p className="sub">Showing first 20 of {discovery.tables.length} tables.</p>}
          {discovery.relationships.length > 0 && <div className="schema-preview">{discovery.relationships.slice(0, 20).map((relationship, index) => <div key={`${relationship.name || 'relationship'}-${index}`}><b>{relationship.table} → {relationship.referencedTable}</b><span>{relationship.columns.map((mapping) => `${mapping.columnName} → ${mapping.referencedColumn}`).join(' · ')}</span></div>)}</div>}
        </div>}
        </>}
      {!canWrite && <div className="sub" style={{ marginTop: 14 }}>Datasource registration is available to project owners and administrators. The project-list API does not expose contributor assignment access levels; the backend will enforce permissions for any direct request.</div>}
    </div>}
  </>);
}

export function Scans() {
  return <NeedProject>{(p) => <ScansFor p={p} />}</NeedProject>;
}
function ScansFor({ p }) {
  const { user } = useAuth(); const nav = useNavigate();
  const [n, setN] = useState(0); const [busy, setBusy] = useState(false); const busyRef = useRef(false);
  const [err, setErr] = useState(''); const [done, setDone] = useState(null); const [doneFindings, setDoneFindings] = useState([]); const [findingsError, setFindingsError] = useState('');
  const scans = useAsync(() => api.scans(p.project_id), [p.project_id, n]);
  const start = async () => {
    if (busyRef.current) return;
    busyRef.current = true; setBusy(true); setErr(''); setFindingsError(''); setDone(null); setDoneFindings([]);
    try {
      const result = await api.startScan(p.project_id);
      setDone(result);
      try { setDoneFindings(await api.scanIssues(result.scan_id)); } catch (e) { setFindingsError(`Scan completed, but findings could not be refreshed: ${e.message}`); }
    } catch (e) { setErr(e.message); }
    finally { busyRef.current = false; setBusy(false); setN((x) => x + 1); } // refresh: a scan row may exist even after an error
  };
  return (<>
    <Header title="Scans & analysis" sub={p.name} />
    <div className="card">
      {canWriteProject(user, p) && <button className="btn" onClick={start} disabled={busy} aria-busy={busy}>{busy ? 'Scan running… please wait' : 'Start scan'}</button>}
      <p className="sub" style={{ marginTop: 8 }}>{canWriteProject(user, p) ? 'The scan executes synchronously. This button stays disabled until the backend returns; no artificial progress or polling is used.' : 'You have read-only access to this project. An administrator or project owner can start a scan.'}</p>
      {done && <p style={{ marginTop: 8 }}><ScanChip s={done.status} /> Scan #{done.scan_id} found {done.issues_found} issue(s). <button className="btn ghost" onClick={() => nav(`/findings?scan=${done.scan_id}`)}>View findings</button></p>}
      {done?.detectionSummary && <p className="sub">Detectors reported {done.detectionSummary.issuesFound} finding records. Original issue severity remains deterministic.</p>}
      {err && <div className="err" role="alert">{err}</div>}{findingsError && <div className="err" role="alert">{findingsError}</div>}</div>
    {done && <div className="card" style={{ marginTop: 16 }}><h3>Findings from scan #{done.scan_id}</h3>{doneFindings.length ? doneFindings.slice(0, 8).map((finding) => <FindingRow key={finding.issue_id} f={finding} onOpen={() => nav(`/findings?scan=${done.scan_id}`)} />) : !findingsError ? <div className="empty">This completed scan has no findings.</div> : null}</div>}
    <div className="card tbl" style={{ marginTop: 16 }}><h3>History</h3><Async state={scans} empty="No scans yet.">{(d) => <ScanTable d={d.map((s) => ({ ...s, project_id: p.project_id, project_name: p.name }))} onPick={(s) => nav(`/findings?scan=${s.scan_id}`)} />}</Async></div>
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
  const [searchParams, setSearchParams] = useSearchParams();
  const queryScan = Number(searchParams.get('scan')) || null;
  const scans = useAsync(() => api.scans(p.project_id), [p.project_id]);
  const [pick, setPick] = useState(queryScan);
  useEffect(() => { setPick(queryScan); }, [queryScan, p.project_id]);
  const selectedIsInProject = scans.data?.some((scan) => scan.scan_id === pick);
  const sid = selectedIsInProject ? pick : latest(scans.data)?.scan_id;
  const scanDetail = useAsync(() => (sid ? api.scan(sid) : Promise.resolve(null)), [sid]);
  const f = useAsync(() => (sid ? api.scanIssues(sid) : Promise.resolve([])), [sid]);
  const [sev, setSev] = useState('ALL'); const [open, setOpen] = useState(null);
  const sevs = ['ALL', ...new Set((f.data || []).map((x) => sevClass(x.severity)))];
  const chooseScan = (id) => { setPick(id); setSearchParams({ scan: String(id) }); setOpen(null); };
  return (<><Header title="Findings" sub="Deterministic findings, evidence, and optional advisory AI recommendations" action={scans.data?.length ? <select aria-label="Scan" value={sid || ''} onChange={(e) => chooseScan(Number(e.target.value))}>{scans.data.map((s) => <option key={s.scan_id} value={s.scan_id}>Scan #{s.scan_id} · {label(s.status)}</option>)}</select> : null} />
    {scans.error && <div className="err" role="alert">Scan history could not be loaded: {scans.error.message}</div>}
    {sid && <div className="scan-detail-banner"><span>Scan #{sid}</span><ScanChip s={scanDetail.data?.status || 'LOADING'} /><span>{Number(scanDetail.data?.issues_found || 0)} issue records</span><span>Finished {fmt(scanDetail.data?.finished_at)}</span>{scanDetail.error && <span role="alert">Scan detail unavailable: {scanDetail.error.message}</span>}</div>}
    {sid && <RecommendationPanel key={sid} scanId={sid} scanComplete={scanDetail.data?.status === 'COMPLETED'} />}
    <div className="tabs">{sevs.map((v) => <button key={v} className={sev === v ? 'on' : ''} onClick={() => setSev(v)}>{label(v)}</button>)}</div>
    <div className="card"><Async state={f} empty={sid ? 'No findings. This scan found no issues.' : 'No scans yet.'}>{(d) => { const l = d.filter((x) => sev === 'ALL' || sevClass(x.severity) === sev); return l.length ? l.map((x) => <div id={`finding-${x.issue_id}`} key={x.issue_id}><FindingRow f={x} onOpen={setOpen} /></div>) : <div className="empty">No findings at this severity.</div>; }}</Async></div>
    <Drawer f={open} onClose={() => setOpen(null)} /></>);
}

function RecommendationPanel({ scanId, scanComplete }) {
  const [reload, setReload] = useState(0); const [runId, setRunId] = useState(null);
  const [state, setState] = useState({ loading: true, run: null, history: [], error: null });
  const [generating, setGenerating] = useState(false); const requestLock = useRef(false);
  useEffect(() => {
    let active = true;
    setState((old) => ({ ...old, loading: true, error: null }));
    api.recommendations(scanId, runId || undefined)
      .then((data) => { if (active) setState((old) => ({ loading: false, run: data.latestRun, history: runId ? old.history : (data.history || []), error: null })); })
      .catch((error) => { if (active) setState({ loading: false, run: null, history: [], error }); });
    return () => { active = false; };
  }, [scanId, runId, reload]);

  const generate = async () => {
    if (requestLock.current || generating) return;
    requestLock.current = true; setGenerating(true); setState((old) => ({ ...old, error: null }));
    try {
      const response = await api.generateRecommendations(scanId, recommendationAction(state.run?.status) === 'regenerate');
      setRunId(null); setState((old) => ({ ...old, run: response, error: null })); setReload((n) => n + 1);
    } catch (error) {
      setState((old) => ({ ...old, error: { message: recommendationFailure(error), status: error.status } }));
      // A failed POST may still have created a terminal run. GET retrieves it without generating.
      try {
        const saved = await api.recommendations(scanId);
        setRunId(null); setState((old) => ({ ...old, run: saved.latestRun, history: saved.history || [], error: { message: recommendationFailure(error), status: error.status } }));
      } catch { /* Keep the sanitized POST error visible. */ }
    } finally { requestLock.current = false; setGenerating(false); }
  };

  const run = state.run;
  const action = recommendationAction(run?.status);
  const canGenerate = action && scanComplete && !state.loading && !generating && ![401, 403, 404].includes(state.error?.status);
  return <section className="card ai-panel" aria-label="AI recommendations" aria-busy={state.loading || generating}>
    <div className="ai-panel-head"><div><h3>AI recommendations</h3><p className="sub">Optional Gemini analysis. Findings and severity remain deterministic; nothing is applied automatically.</p></div>
      {run && <Chip tone={statusTone(run.status)}>{label(run.status)}</Chip>}</div>
    <div className="ai-controls">
      {run && <span className="sub">Run #{run.runId} · {run.completedFindings} of {run.totalFindings} findings · {run.modelName}</span>}
      {state.history.length > 1 && <label className="sub">Run history <select aria-label="Recommendation run history" value={runId || ''} onChange={(e) => setRunId(Number(e.target.value) || null)}><option value="">Latest run</option>{state.history.map((entry) => <option key={entry.runId} value={entry.runId}>Run #{entry.runId} · {label(entry.status)}</option>)}</select></label>}
      <button className="btn ghost" disabled={state.loading || generating} onClick={() => setReload((n) => n + 1)}>{state.loading ? 'Loading…' : 'Refresh results'}</button>
      {canGenerate && <button className="btn" disabled={generating} onClick={generate}>{generating ? 'Generating recommendations…' : action === 'generate' ? 'Generate AI Recommendations' : 'Regenerate AI Recommendations'}</button>}
    </div>
    {state.loading && <div aria-live="polite"><div className="sk" /><div className="sk" style={{ width: '72%' }} /></div>}
    {state.error && <div className="err" role="alert">{state.error.message}</div>}
    {!scanComplete && <p className="sub">Recommendations are available after the scan is completed.</p>}
    <RecommendationRunStatus run={run} />
    {!state.loading && !run && !state.error && <p className="sub">No recommendations have been generated. Choose Generate to explicitly send the approved minimized metadata to Gemini.</p>}
    {run?.recommendations?.length > 0 && <div className="recommendation-list">{run.recommendations.map((rec) => <article className="recommendation" key={`${run.runId}-${rec.issueId}`}>
      <div className="recommendation-title"><h4>{rec.issueType.replaceAll('_', ' ')} · issue #{rec.issueId}</h4><Chip tone={sevClass(rec.originalSeverity)}>Original {label(rec.originalSeverity)}</Chip><Chip tone={sevClass(rec.recommendedPriority)}>Suggested priority {label(rec.recommendedPriority)}</Chip></div>
      <a href={`#finding-${rec.issueId}`} className="sub">View deterministic finding and evidence</a>
      <p>{rec.explanation}</p><p><b>Potential impact:</b> {rec.businessImpact}</p>
      {rec.likelyCauses?.length > 0 && <div><b>Possible causes</b><ul>{rec.likelyCauses.map((x, i) => <li key={i}>{x}</li>)}</ul></div>}
      {rec.recommendedActions?.map((actionItem, i) => <div className="action-advisory" key={i}><div className="recommendation-title"><b>{actionItem.title}</b><Chip tone={sevClass(actionItem.riskLevel)}>Action risk {label(actionItem.riskLevel)}</Chip></div><p>{actionItem.description}</p><p>{actionItem.suggestedApproach}</p>{actionItem.illustrativeSql && <><span className="sub">Illustrative SQL — review only; TraceGuard will not execute it.</span><pre className="pre">{actionItem.illustrativeSql}</pre></>}</div>)}
      {rec.risks?.length > 0 && <p><b>Risks and limitations:</b> {rec.risks.join(' · ')}</p>}
      {rec.verificationSteps?.length > 0 && <div><b>Suggested verification</b><ul>{rec.verificationSteps.map((x, i) => <li key={i}>{x}</li>)}</ul></div>}
    </article>)}</div>}
    {run?.status === 'PARTIAL' && <p className="sub">Some findings do not have a saved recommendation in this run. Existing saved results are shown above.</p>}
  </section>;
}

export const Soon = ({ title, note }) => (<><Header title={title} sub="" /><div className="card soon"><div style={{ color: 'var(--pur)', display: 'inline-block' }}><Icon k="ai" /></div><h3 style={{ marginTop: 10 }}>Not available yet</h3><p className="sub">{note}</p></div></>);

export function Users() {
  const toast = useToast(); const [n, setN] = useState(0); const [busy, setBusy] = useState(false); const lock = useRef(false);
  const u = useAsync(async () => { const r = await api.users(); return r.users || r.content || []; }, [n]);
  const [f, setF] = useState({ username: '', email: '', password: '', role: 'DEVELOPER' });
  const run = async (fn, ok) => {
    if (lock.current) return false;
    lock.current = true; setBusy(true);
    try { await fn(); toast(ok); setN((x) => x + 1); return true; }
    catch (e) { toast(e.message); return false; }
    finally { lock.current = false; setBusy(false); }
  };
  const createUser = async () => {
    try { if (await run(() => api.createUser(f), 'User created')) setF((old) => ({ ...old, username: '', email: '' })); }
    finally { setF((old) => ({ ...old, password: '' })); }
  };
  return (<><Header title="User management" sub="Admin only" />
    <div className="card"><h3>New user</h3><div className="fm">
      {[['username', 'Username', 50], ['email', 'Email', 120], ['password', 'Password (12+ characters)', 256]].map(([k, l, maxLength]) => <label key={k}>{l}<input className="inp" type={k === 'password' ? 'password' : 'text'} maxLength={maxLength} autoComplete="off" value={f[k]} onChange={(e) => setF({ ...f, [k]: e.target.value })} /></label>)}
      <label>Role<select value={f.role} onChange={(e) => setF({ ...f, role: e.target.value })}>{['ADMIN', 'DEVELOPER', 'AUDITOR'].map((r) => <option key={r}>{r}</option>)}</select></label></div>
      <button className="btn" disabled={busy || !f.username.trim() || !f.email.trim() || f.password.length < 12} onClick={createUser}>{busy ? 'Saving…' : 'Create user'}</button></div>
    <div className="card tbl" style={{ marginTop: 16 }}><Async state={u} empty="No users.">{(d) => <table><thead><tr><th>User</th><th>Email</th><th>Role</th><th>Status</th><th /></tr></thead><tbody>{d.map((x) => <tr key={x.id}><td>{x.username}</td><td className="sub">{x.email}</td><td>{label(x.role)}</td><td><Chip tone={x.enabled ? 'ok' : 'LOW'}>{x.enabled ? 'Active' : 'Disabled'}</Chip></td><td><button className="btn ghost" disabled={busy} onClick={() => run(() => api.updateUser(x.id, { enabled: !x.enabled }), x.enabled ? 'User disabled' : 'User enabled')}>{x.enabled ? 'Disable' : 'Enable'}</button></td></tr>)}</tbody></table>}</Async></div></>);
}

export function Profile() {
  const { user } = useAuth();
  return (<><Header title="Profile" sub="Your account" /><div className="card"><div style={{ display: 'flex', gap: 16, alignItems: 'center' }}><div className="av" style={{ width: 64, height: 64, fontSize: 24 }}>{user.username[0].toUpperCase()}</div><div><h3 style={{ margin: '0 0 4px' }}>{user.username}</h3><Chip tone="ok">{label(user.role)}</Chip><div className="sub">{user.organization}</div></div></div></div></>);
}
